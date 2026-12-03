//! A clone's live agent sessions, read straight off the clone's own files, with a live tail of
//! each session's transcript and two ways to put text into one
//! (`/api/hosts/:id/sessions*`).
//!
//! **Discovery** is [`crate::stuck`]'s: the Claude Code registry, Codex rollouts held open by a
//! live process, and Cursor conversations rebuilt from the hook log, folded into per-session
//! facts by [`stuck::build_session_view`]. A clone's sessions are read at most once a second
//! whoever asks ([`Book`]), and the monitor refreshes them in the background so the watch
//! summary has counts without anyone asking.
//!
//! **The tail** is the ledger's reader ([`ledger::read_new_lines`] plus [`ledger::distill_line`])
//! run once a second, or sooner on an inotify event, against the session's main transcript and
//! its subagent transcripts. One tailer per session is shared by every subscriber through a
//! broadcast channel, and it stops once the last subscriber leaves.
//!
//! **Delivery** prefers tmux, which is a real user turn and can answer a dialog. Without a pane,
//! a Claude Code session takes the text on its messaging socket as a message from another
//! session, wrapped so the session's inbound gate delivers it rather than holding it. A session
//! with a dialog open is never typed into unless the caller asked to interrupt it, because the
//! keys would answer the dialog (see [`deliver`]). Codex publishes no `waiting`, so a Codex with
//! a tool call open counts as one that may have its approval prompt open.

use std::collections::{HashMap, HashSet, VecDeque};
use std::convert::Infallible;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, LazyLock, Mutex};
use std::time::{Duration, Instant};

use axum::{
    Json,
    extract::{Path as AxPath, Query, State},
    http::StatusCode,
    response::sse::{Event, KeepAlive, Sse},
};
use futures::stream::Stream;
use serde::Deserialize;
use serde_json::{Value, json};
use tokio::sync::broadcast;
use wire::session::{
    AgentKind, AgentSession, Priority, Rec, RecKind, SendVia, SessionDetail, SessionKeys,
    SessionList, SessionMessage, SessionMessageSent, SessionPending, SessionStatus, SessionTool,
};
use wire::watch::SessionCounts;

use crate::app::App;
use crate::ledger::{self, FileState, LineFacts};
use crate::stuck;

/// How old a clone's session read may be when a route serves it.
pub(crate) const FRESH: Duration = Duration::from_secs(1);
/// How old a read may get before the monitor refreshes it in the background.
const MONITOR_REFRESH: Duration = Duration::from_secs(10);
/// How old a read may be and still give the watch summary its session counts.
const COUNTS_MAX_AGE: Duration = Duration::from_secs(60);
/// A clone read that takes longer than this is abandoned (a wedged mount inside the clone).
const READ_TIMEOUT: Duration = Duration::from_secs(10);
/// How old a read a tailer judges its session by may be. The tail itself polls every second.
const TAIL_VIEW_EVERY: Duration = Duration::from_secs(3);
/// The longest `lastSaid`, in characters. The hook probe keeps the same.
const LAST_SAID_MAX: usize = 700;
/// How much of the main transcript a new subscriber's backfill reads.
const BACKFILL_BYTES: u64 = 256 * 1024;
/// The furthest a backfill reads back to find a record behind one very long line.
const BACKFILL_MAX: u64 = 16 * 1024 * 1024;
/// How much of a transcript first seen is read for its title and permission mode.
const FACTS_WINDOW: u64 = 2 * 1024 * 1024;
/// How far before that window a transcript first seen is searched for its permission mode,
/// when the window has none.
const MODE_LOOKBACK: u64 = 64 * 1024 * 1024;
/// A record's text in a list, in characters.
const CLIP: usize = 280;
/// A record's text with `full=1`.
const CLIP_FULL: usize = 4000;
/// Records a tailer keeps for its next subscriber's backfill.
const RING: usize = 400;
/// The default `tail`.
const DEFAULT_TAIL: usize = 40;
/// The tailer's poll, under its inotify wake.
const TAIL_POLL: Duration = Duration::from_secs(1);
/// Bytes one transcript may give one tail round. The rest comes next round.
const ROUND_BYTES: u64 = 4 * 1024 * 1024;
/// Most subagent transcripts one session's tailer follows.
const MAX_SUBAGENT_FILES: usize = 2048;
/// The SSE `ping` cadence of a session stream, the web app's watchdog pattern.
const PING_EVERY: Duration = Duration::from_secs(5);
/// How long a command run inside the clone for delivery may take.
const EXEC_TIMEOUT: Duration = Duration::from_secs(10);
/// What an `Escape` gets before the text that follows it, so the interrupt lands first.
const INTERRUPT_SETTLE: Duration = Duration::from_millis(300);
/// The longest text, in bytes, typed as one `send-keys` argument. The tmux client refuses a
/// command over its 16 KB message size ("command too long"), so longer text goes in as a paste.
const SEND_KEYS_MAX: usize = 8 * 1024;
/// The marker every message sent through RMNG carries, which is also how the tail recognises
/// one when the session writes it back.
pub(crate) const OPERATOR_PREFIX: &str = "[From the operator, via RMNG] ";
/// The clone's agent user.
const CLONE_UID: &str = "1000";

// ---------------------------------------------------------------------------------------
// One clone's sessions
// ---------------------------------------------------------------------------------------

/// One live session as the server knows it: the wire view, plus what the tail and delivery
/// need and the wire does not carry.
#[derive(Debug, Clone, PartialEq)]
pub(crate) struct Found {
    pub(crate) view: AgentSession,
    /// The main transcript, under the container root.
    pub(crate) transcript: Option<PathBuf>,
    /// Claude Code's messaging socket, as a path inside the clone.
    pub(crate) socket: Option<String>,
    pub(crate) pane: Option<Pane>,
    /// The tool use id of the open main-agent call, the one `view.pending` or `view.tool`
    /// describes, when the hook gave one.
    pub(crate) call: Option<String>,
}

/// A tmux pane inside the clone.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct Pane {
    /// The tmux server's socket (`TMUX`'s first field), or `None` for the default server.
    pub(crate) socket: Option<String>,
    /// The pane id, `%3`.
    pub(crate) target: String,
}

#[cfg(test)]
thread_local! {
    /// How many reads on this thread walked the clone's transcript trees.
    static FULL_READS: std::cell::Cell<usize> = const { std::cell::Cell::new(0) };
}

/// Every live session under `root`, once per session id, busy and waiting first, then newest
/// status change first. Blocking file IO.
pub(crate) fn read_found(root: &Path) -> Vec<Found> {
    let (sessions, events, now) = stuck::read_live(root);
    if sessions.is_empty() {
        return Vec::new();
    }
    // A clone whose every session is an idle Claude Code, with its transcript where the CLI
    // files it, needs none of the walk of every transcript tree. The judge stops at the same
    // point (`stuck::read_clone_at`), and most of a fleet is idle at any moment.
    let idle: Option<Vec<(String, PathBuf)>> = sessions
        .iter()
        .map(|(agent, s)| match (agent, s.status.as_deref()) {
            (AgentKind::Claude, Some("idle")) => {
                claude_transcript(root, s).map(|p| (s.session_id.clone(), p))
            }
            _ => None,
        })
        .collect();
    let facts = match idle {
        Some(transcripts) => stuck::CloneFacts::of_transcripts(&events, now, transcripts),
        None => {
            #[cfg(test)]
            FULL_READS.with(|n| n.set(n.get() + 1));
            stuck::CloneFacts::read(root, &events, now)
        }
    };
    let boundaries = turn_boundaries(&events);
    let pids: HashSet<i64> = sessions.iter().map(|(_, s)| s.pid).collect();
    let mut out: Vec<Found> = sessions
        .iter()
        .map(|(agent, s)| {
            let view = stuck::build_session_view(s, &facts, now);
            let transcript = facts
                .transcript_path(&s.session_id)
                .map(Path::to_path_buf)
                .or_else(|| claude_transcript(root, s));
            let tail = transcript
                .as_deref()
                .map(transcript_facts)
                .unwrap_or_default();
            let pane =
                find_pane(root, *agent, s).filter(|_| !started_by_session(root, s.pid, &pids));
            // A socket from a Claude Code that speaks the peer protocol.
            let socket = match agent {
                AgentKind::Claude if s.peer_protocol.is_some_and(|v| v >= 1) => {
                    s.messaging_socket_path.clone()
                }
                _ => None,
            };
            let permission_mode = tail.mode.clone().or_else(|| match agent {
                AgentKind::Claude => cmdline_mode(root, s.pid),
                _ => None,
            });
            let since = s.status_updated_at.or(s.updated_at).or_else(|| {
                boundaries
                    .get(s.session_id.as_str())
                    .map(|ts| (ts * 1000.0) as i64)
            });
            Found {
                view: project_session(
                    *agent,
                    s,
                    &view,
                    Projected {
                        title: tail.title,
                        last_text: tail.last_text,
                        permission_mode,
                        since,
                        pane: pane.is_some(),
                        socket: socket.is_some(),
                    },
                ),
                transcript,
                socket,
                pane,
                call: facts.main_call_id(&s.session_id).map(str::to_string),
            }
        })
        .collect();
    sort_found(&mut out);
    // Two processes can share a session id, such as a resumed session still running in
    // another pane. The first as sorted stays, the active one, which is the one `find` returns.
    let mut seen = HashSet::new();
    out.retain(|f| seen.insert(f.view.id.clone()));
    out
}

/// What [`project_session`] takes besides the registry record and the judge's view.
#[derive(Debug, Default)]
struct Projected {
    title: Option<String>,
    last_text: Option<String>,
    permission_mode: Option<String>,
    since: Option<i64>,
    pane: bool,
    socket: bool,
}

/// The wire view of one session, from its registry record, the view
/// [`stuck::build_session_view`] built for it, and what its transcript says.
fn project_session(
    agent: AgentKind,
    s: &stuck::Session,
    view: &Value,
    p: Projected,
) -> AgentSession {
    let main_tool = view["in_flight_tool_calls"]
        .as_array()
        .into_iter()
        .flatten()
        .rfind(|t| t["by"] == "main agent");
    let generating = view["session"]["generating"].as_bool().unwrap_or(false);
    let status = match s.status.as_deref() {
        Some("busy") => SessionStatus::Busy,
        Some("idle") => SessionStatus::Idle,
        Some("waiting") => SessionStatus::Waiting,
        Some("shell") => SessionStatus::Shell,
        // A statusless entrypoint: mid-turn when its transcript moved within the minute or a
        // tool call is open, which is the same reading the judge gets.
        _ if generating || main_tool.is_some() => SessionStatus::Busy,
        _ => SessionStatus::Unknown,
    };
    let tool_name = |t: &Value| t["tool"].as_str().unwrap_or("tool").to_string();
    // The hook's input is JSON, cut to 400 characters. A person reads it by its command or path.
    let tool_input = |t: &Value| {
        t["input"]
            .as_str()
            .map(|i| ledger::tool_headline(i).unwrap_or_else(|| i.to_string()))
    };
    let (tool, pending) = match (main_tool, status) {
        (Some(t), SessionStatus::Waiting) => (
            None,
            Some(SessionPending {
                tool: tool_name(t),
                input: tool_input(t),
                full: None,
            }),
        ),
        (Some(t), _) => (
            Some(SessionTool {
                name: tool_name(t),
                input: tool_input(t),
                running_for_seconds: t["running_for_seconds"].as_f64().unwrap_or(0.0).max(0.0)
                    as u64,
            }),
            None,
        ),
        (None, _) => (None, None),
    };
    let last_said = view["session"]["agent_last_said"]
        .as_str()
        .map(str::to_string)
        .or(p.last_text)
        .filter(|t| !t.trim().is_empty())
        .map(|t| clip(t.trim(), LAST_SAID_MAX));
    let send = match (p.pane, p.socket) {
        (true, _) => Some(SendVia::Tmux),
        (false, true) => Some(SendVia::Socket),
        _ => None,
    };
    AgentSession {
        id: s.session_id.clone(),
        agent,
        name: s.name.clone(),
        title: p.title.filter(|t| !t.is_empty()),
        cwd: s.cwd.clone(),
        entrypoint: s.entrypoint.clone(),
        status,
        waiting_for: s
            .waiting_for
            .clone()
            .filter(|_| status == SessionStatus::Waiting),
        since: p.since,
        started_at: s.started_at,
        last_said,
        tool,
        pending,
        permission_mode: p.permission_mode,
        send,
        keys: p.pane,
        tmux: s.tmux.clone(),
    }
}

/// Busy and waiting first, then by the last status change, newest first.
fn sort_found(found: &mut [Found]) {
    let active = |s: &AgentSession| {
        matches!(
            s.status,
            SessionStatus::Busy | SessionStatus::Waiting | SessionStatus::Shell
        )
    };
    found.sort_by(|a, b| {
        active(&b.view)
            .cmp(&active(&a.view))
            .then(b.view.since.cmp(&a.view.since))
    });
}

/// Each session's newest turn boundary on the clone's clock, in seconds: when a session that
/// publishes no status last changed state.
fn turn_boundaries(events: &[stuck::HookEvent]) -> HashMap<&str, f64> {
    let mut out: HashMap<&str, f64> = HashMap::new();
    for e in events.iter().filter(|e| e.agent_id.is_none()) {
        if matches!(
            e.hook_event_name.as_str(),
            "UserPromptSubmit" | "Stop" | "StopFailure"
        ) {
            if let Some(sid) = e.session_id.as_deref() {
                let at = out.entry(sid).or_insert(e.ts);
                *at = at.max(e.ts);
            }
        }
    }
    out
}

/// The longest project directory name Claude Code writes before it cuts the name and adds a
/// hash of the whole cwd.
const PROJECT_SLUG_MAX: usize = 200;

/// A Claude Code session's transcript by the CLI's own naming rule, without walking the
/// transcript tree.
///
/// Claude Code 2.1.332 names a project directory after the cwd with every character outside
/// `[A-Za-z0-9]` turned into `-`, one per UTF-16 unit, as JavaScript counts. A name longer than
/// [`PROJECT_SLUG_MAX`] is cut there and given `-<hash>`, which is matched here as any one
/// directory that starts with the cut name and a `-`.
fn claude_transcript(root: &Path, s: &stuck::Session) -> Option<PathBuf> {
    let projects = root
        .join(crate::transcript::HOME)
        .join(crate::transcript::CLAUDE_PROJECTS);
    let file = format!("{}.jsonl", s.session_id);
    let slug = project_slug(s.cwd.as_deref()?);
    if slug.len() <= PROJECT_SLUG_MAX {
        let path = projects.join(slug).join(file);
        return path.is_file().then_some(path);
    }
    let prefix = format!("{}-", &slug[..PROJECT_SLUG_MAX]);
    std::fs::read_dir(&projects)
        .ok()?
        .flatten()
        .filter(|d| {
            d.file_name()
                .to_str()
                .is_some_and(|n| n.starts_with(&prefix))
        })
        .map(|d| d.path().join(&file))
        .find(|p| p.is_file())
}

/// A cwd as Claude Code's project directory name, before any cut.
fn project_slug(cwd: &str) -> String {
    let mut slug = String::with_capacity(cwd.len());
    for c in cwd.chars() {
        match c.is_ascii_alphanumeric() {
            true => slug.push(c),
            false => slug.extend(std::iter::repeat_n('-', c.len_utf16())),
        }
    }
    slug
}

/// The permission mode a Claude Code process was started in, from its command line. Read for
/// a session whose transcript records no user turn yet.
fn cmdline_mode(root: &Path, pid: i64) -> Option<String> {
    mode_from_args(&cmdline(root, pid))
}

/// The process's command line, empty when it cannot be read.
fn cmdline(root: &Path, pid: i64) -> Vec<String> {
    let Ok(raw) = std::fs::read(root.join("proc").join(pid.to_string()).join("cmdline")) else {
        return Vec::new();
    };
    raw.split(|b| *b == 0)
        .filter(|a| !a.is_empty())
        .map(|a| String::from_utf8_lossy(a).into_owned())
        .collect()
}

fn mode_from_args(args: &[String]) -> Option<String> {
    let mut mode = None;
    for (i, a) in args.iter().enumerate() {
        if a == "--dangerously-skip-permissions" {
            mode = Some("bypassPermissions".to_string());
        } else if let Some(m) = a.strip_prefix("--permission-mode=") {
            mode = Some(m.to_string());
        } else if a == "--permission-mode" {
            mode = args.get(i + 1).cloned();
        }
    }
    mode
}

/// The tmux pane a session runs in.
///
/// Claude Code says so itself: its registry `tmux` field. The process environment says which
/// tmux server (`TMUX`) and pane (`TMUX_PANE`), and for Codex it is the only evidence, taken
/// only when a tmux server is the process's ancestor. A Claude Code that is not the terminal
/// CLI (the editor panel, an SDK caller) has no pane of its own even when its editor was
/// started from one, so it never gets one here, and neither does Cursor's agent.
///
/// The environment is inherited, so it names a pane the process may not own. A pane is taken
/// only for a process in the foreground of its terminal ([`owns_terminal`]), and for Codex
/// only for the interactive UI ([`codex_interactive`]). [`read_found`] also takes it from a
/// session another session started ([`started_by_session`]).
fn find_pane(root: &Path, agent: AgentKind, s: &stuck::Session) -> Option<Pane> {
    let registry = s
        .tmux
        .as_deref()
        .and_then(|t| t.rsplit_once('.'))
        .map(|(_, pane)| pane.to_string())
        .filter(|p| p.starts_with('%'));
    match agent {
        AgentKind::Cursor => None,
        AgentKind::Claude if s.entrypoint.as_deref() != Some("cli") => None,
        _ if !owns_terminal(&root.join("proc"), s.pid) => None,
        AgentKind::Codex if !codex_interactive(&cmdline(root, s.pid)) => None,
        AgentKind::Claude => {
            let env = pane_env(root, s.pid);
            match (env, registry) {
                (Some((socket, target)), _) => Some(Pane { socket, target }),
                (None, Some(target)) => Some(Pane {
                    socket: None,
                    target,
                }),
                (None, None) => None,
            }
        }
        AgentKind::Codex => {
            let (socket, target) = pane_env(root, s.pid)?;
            under_tmux(root, s.pid).then_some(Pane { socket, target })
        }
    }
}

/// Whether the process is in the foreground of its terminal: it has a controlling terminal,
/// and its process group is the one the terminal gives keys to. A Claude Code suspended with
/// Ctrl+Z, or anything run in the background of a pane's shell, is not, so text typed into the
/// pane would reach the shell instead.
fn owns_terminal(proc: &Path, pid: i64) -> bool {
    let Ok(raw) = std::fs::read_to_string(proc.join(pid.to_string()).join("stat")) else {
        return false;
    };
    // Fields 5 (pgrp), 7 (tty_nr) and 8 (tpgid), counted after the last `)`, which closes
    // field 2 (comm, which may hold spaces and parentheses) and is followed by field 3.
    let fields: Vec<&str> = raw
        .rsplit_once(')')
        .map_or(Vec::new(), |(_, rest)| rest.split_whitespace().collect());
    match (fields.get(2), fields.get(4), fields.get(5)) {
        (Some(pgrp), Some(tty), Some(tpgid)) => *tty != "0" && pgrp == tpgid,
        _ => false,
    }
}

/// Whether a Codex command line runs the interactive terminal UI. `codex exec` (alias `e`),
/// `codex review` and the servers run without one, so a pane in their environment belongs to
/// whatever started them.
fn codex_interactive(args: &[String]) -> bool {
    /// The options of Codex 0.144.6 that take a value as the next word.
    const TAKES_VALUE: [&str; 20] = [
        "-c",
        "--config",
        "--enable",
        "--disable",
        "--remote",
        "--remote-auth-token-env",
        "-i",
        "--image",
        "-m",
        "--model",
        "--local-provider",
        "-p",
        "--profile",
        "-s",
        "--sandbox",
        "-C",
        "--cd",
        "--add-dir",
        "-a",
        "--ask-for-approval",
    ];
    const HEADLESS: [&str; 6] = [
        "exec",
        "e",
        "review",
        "mcp-server",
        "app-server",
        "exec-server",
    ];
    let mut words = args.iter().skip(1);
    while let Some(w) = words.next() {
        if w == "--" {
            return true;
        }
        if w.starts_with('-') {
            if TAKES_VALUE.contains(&w.as_str()) {
                words.next();
            }
            continue;
        }
        // The first word that is no option is the subcommand, or the prompt.
        return !HEADLESS.contains(&w.as_str());
    }
    true
}

/// Whether another listed session is among the process's ancestors. A `codex exec` or a
/// `claude -p` run from an agent's own shell tool inherits that agent's `TMUX_PANE`, and the
/// pane is the agent's.
fn started_by_session(root: &Path, pid: i64, sessions: &HashSet<i64>) -> bool {
    let proc = root.join("proc");
    let mut at = pid;
    for _ in 0..16 {
        let Some(parent) = parent_pid(&proc, at) else {
            return false;
        };
        if sessions.contains(&parent) {
            return true;
        }
        at = parent;
    }
    false
}

/// `(TMUX socket, TMUX_PANE)` from the process's environment, or the nearest ancestor's.
fn pane_env(root: &Path, pid: i64) -> Option<(Option<String>, String)> {
    let proc = root.join("proc");
    let mut pid = pid;
    for _ in 0..8 {
        if let Ok(raw) = std::fs::read(proc.join(pid.to_string()).join("environ")) {
            let mut pane = None;
            let mut socket = None;
            for var in raw.split(|b| *b == 0) {
                let var = String::from_utf8_lossy(var);
                if let Some(p) = var.strip_prefix("TMUX_PANE=") {
                    pane = Some(p.to_string());
                } else if let Some(t) = var.strip_prefix("TMUX=") {
                    socket = t
                        .split(',')
                        .next()
                        .filter(|s| !s.is_empty())
                        .map(str::to_string);
                }
            }
            if let Some(pane) = pane.filter(|p| p.starts_with('%')) {
                return Some((socket, pane));
            }
        }
        pid = parent_pid(&proc, pid)?;
    }
    None
}

/// Whether a tmux server is among the process's ancestors.
fn under_tmux(root: &Path, pid: i64) -> bool {
    let proc = root.join("proc");
    let mut pid = pid;
    for _ in 0..12 {
        let Some(ppid) = parent_pid(&proc, pid) else {
            return false;
        };
        let comm =
            std::fs::read_to_string(proc.join(ppid.to_string()).join("comm")).unwrap_or_default();
        if comm.starts_with("tmux") {
            return true;
        }
        pid = ppid;
    }
    false
}

/// Field 4 of `stat`, read after the last `)` because `comm` may hold spaces and parentheses.
fn parent_pid(proc: &Path, pid: i64) -> Option<i64> {
    let raw = std::fs::read_to_string(proc.join(pid.to_string()).join("stat")).ok()?;
    let ppid: i64 = raw
        .rsplit_once(')')?
        .1
        .split_whitespace()
        .nth(1)?
        .parse()
        .ok()?;
    (ppid > 1).then_some(ppid)
}

// ---------------------------------------------------------------------------------------
// What a transcript says about its session
// ---------------------------------------------------------------------------------------

/// A transcript's title, permission mode and last assistant text.
#[derive(Debug, Default, Clone)]
struct TranscriptFacts {
    title: Option<String>,
    mode: Option<String>,
    last_text: Option<String>,
}

/// A transcript read up to `st.offset`, with what it said so far.
#[derive(Default)]
struct FactsCursor {
    st: FileState,
    started: bool,
    mode: Option<String>,
    last_text: Option<String>,
}

/// Each transcript's cursor, keyed by path, with when it was last asked for. A clone's
/// transcripts are read once and then only for what was appended, the hook log's bargain.
type SharedFacts = Arc<Mutex<FactsCursor>>;
static TRANSCRIPTS: LazyLock<Mutex<HashMap<PathBuf, (Instant, SharedFacts)>>> =
    LazyLock::new(Default::default);

/// A cursor nobody asked for in this long belongs to a session that is gone.
const TRANSCRIPT_KEEP: Duration = Duration::from_secs(600);

fn transcript_facts(path: &Path) -> TranscriptFacts {
    let cursor = {
        let mut all = TRANSCRIPTS.lock().unwrap_or_else(|e| e.into_inner());
        all.retain(|_, (used, _)| used.elapsed() < TRANSCRIPT_KEEP);
        let entry = all
            .entry(path.to_path_buf())
            .or_insert_with(|| (Instant::now(), Arc::default()));
        entry.0 = Instant::now();
        entry.1.clone()
    };
    let mut c = cursor.lock().unwrap_or_else(|e| e.into_inner());
    advance_facts(path, &mut c);
    TranscriptFacts {
        title: Some(c.st.last_title.clone()).filter(|t| !t.is_empty()),
        mode: c.mode.clone(),
        last_text: c.last_text.clone(),
    }
}

fn advance_facts(path: &Path, c: &mut FactsCursor) {
    use std::os::unix::fs::MetadataExt;
    let Ok(meta) = std::fs::metadata(path) else {
        return;
    };
    let mut skip_partial = false;
    let mut first_sight = false;
    if !c.started || c.st.inode != meta.ino() || meta.len() < c.st.offset {
        // First sight: only the end, which is where the newest title and mode are.
        *c = FactsCursor {
            started: true,
            st: FileState {
                inode: meta.ino(),
                offset: meta.len().saturating_sub(FACTS_WINDOW),
                ..Default::default()
            },
            ..Default::default()
        };
        skip_partial = c.st.offset > 0;
        first_sight = true;
    }
    // Where the first whole line of a first sight's window starts.
    let mut window_start = c.st.offset;
    let now = ledger::now_rfc3339();
    for _ in 0..4 {
        let Some(new) = ledger::read_new_lines(path, &mut c.st, 8 * 1024 * 1024) else {
            break;
        };
        let mut bytes = &new.bytes[..];
        if std::mem::take(&mut skip_partial) {
            let cut = bytes
                .iter()
                .position(|b| *b == b'\n')
                .map_or(bytes.len(), |i| i + 1);
            window_start += cut as u64;
            bytes = &bytes[cut..];
        }
        for line in bytes.split(|b| *b == b'\n') {
            let Ok(text) = std::str::from_utf8(line) else {
                continue;
            };
            if text.trim().is_empty() {
                continue;
            }
            let (recs, facts) = ledger::distill_line("", "", text, &mut c.st, &now);
            if let Some(mode) = facts.permission_mode {
                c.mode = Some(mode);
            }
            if let Some(said) = recs.iter().rev().find(|r| r.kind == "assistant") {
                c.last_text = Some(clip(&said.text, LAST_SAID_MAX));
            }
        }
        c.st.offset += new.consumed;
    }
    // Only prompt lines and `permission-mode` lines carry the mode, and a long autonomous turn
    // can push the last one out of the window. A server that just started sees every
    // transcript for the first time.
    if first_sight && c.mode.is_none() && window_start > 0 {
        c.mode = mode_before(path, window_start);
    }
}

/// The newest `permissionMode` in the transcript's lines that end before byte `end`, which
/// starts a line. Read backwards a [`FACTS_WINDOW`] at a time, at most [`MODE_LOOKBACK`], and
/// only lines that hold the key are parsed.
fn mode_before(path: &Path, end: u64) -> Option<String> {
    use std::io::{Read, Seek, SeekFrom};
    const KEY: &[u8] = b"\"permissionMode\"";
    let mut file = std::fs::File::open(path).ok()?;
    let floor = end.saturating_sub(MODE_LOOKBACK);
    let now = ledger::now_rfc3339();
    let mut hi = end;
    while hi > floor {
        let lo = hi.saturating_sub(FACTS_WINDOW).max(floor);
        let mut buf = vec![0u8; (hi - lo) as usize];
        file.seek(SeekFrom::Start(lo)).ok()?;
        file.read_exact(&mut buf).ok()?;
        // The chunk's first line may start before the chunk, so it is read with the next one.
        // At the floor it is searched as it is, and a cut line fails to parse.
        let first = if lo > floor {
            buf.iter()
                .position(|b| *b == b'\n')
                .map_or(buf.len(), |i| i + 1)
        } else {
            0
        };
        let region = &buf[first..];
        let mut upto = region.len();
        while let Some(at) = region[..upto].windows(KEY.len()).rposition(|w| w == KEY) {
            let start = region[..at]
                .iter()
                .rposition(|b| *b == b'\n')
                .map_or(0, |i| i + 1);
            let stop = region[at..]
                .iter()
                .position(|b| *b == b'\n')
                .map_or(region.len(), |i| at + i);
            if let Ok(line) = std::str::from_utf8(&region[start..stop]) {
                let mut st = FileState::default();
                let (_, facts) = ledger::distill_line("", "", line, &mut st, &now);
                if facts.permission_mode.is_some() {
                    return facts.permission_mode;
                }
            }
            upto = start;
        }
        // A line longer than a chunk is passed over.
        hi = match lo + first as u64 {
            next if next < hi => next,
            _ => lo,
        };
    }
    None
}

// ---------------------------------------------------------------------------------------
// Records
// ---------------------------------------------------------------------------------------

/// A record as the tail keeps it, clipped only to the `full=1` size, so each subscriber
/// projects it to its own size.
#[derive(Debug, Clone, PartialEq)]
pub(crate) struct RawRec {
    k: RecKind,
    t: i64,
    text: String,
    /// The text's length in bytes before clipping. For a tool result, the result's own length,
    /// from before the ledger kept only its two ends.
    bytes: usize,
    tool: Option<String>,
    sc: bool,
    a: Option<String>,
    op: bool,
}

impl RawRec {
    fn project(&self, full: bool) -> Rec {
        let x = match (self.k, full) {
            (_, true) => self.text.clone(),
            (RecKind::Result, false) => {
                let first = self.text.lines().next().unwrap_or_default();
                let rest = self.bytes.saturating_sub(first.len());
                match rest {
                    // The line break the first line ended in is not news.
                    0 | 1 => clip(first, CLIP),
                    _ => format!("{} (+{rest} bytes)", clip(first, CLIP)),
                }
            }
            (_, false) => clip(&self.text, CLIP),
        };
        Rec {
            k: self.k,
            t: self.t,
            x,
            tool: self.tool.clone(),
            sc: self.sc,
            a: self.a.clone(),
            op: self.op,
        }
    }
}

/// One ledger record as a tail record, or `None` for what the tail leaves out: meta user lines
/// nobody typed (skill bodies, hook output), unless they are messages from another session.
pub(crate) fn to_raw(
    rec: ledger::LedgerRecord,
    facts: &LineFacts,
    label: Option<&str>,
) -> Option<RawRec> {
    let k = match rec.kind.as_str() {
        "user" => RecKind::User,
        "assistant" => RecKind::Assistant,
        "toolUse" => RecKind::Tool,
        "toolResult" => RecKind::Result,
        "title" => RecKind::Title,
        "compact" => RecKind::Compact,
        _ => return None,
    };
    let mut text = rec.text;
    let mut op = false;
    if k == RecKind::User {
        match (facts.is_meta, facts.origin.as_deref()) {
            // A message from another session, or from RMNG: the sender's own text, without the
            // header the receiving session wraps it in.
            (true, Some("peer")) => {
                let body = facts.body.clone().unwrap_or(text);
                text = match body.strip_prefix(OPERATOR_PREFIX) {
                    Some(rest) => {
                        op = true;
                        rest.to_string()
                    }
                    None => body,
                };
            }
            (true, _) => return None,
            (false, Some("human")) => op = true,
            _ => {}
        }
    }
    if k == RecKind::Tool && !rec.summary.is_empty() {
        text = rec.summary;
    }
    let t = crate::transcript::ts_secs(&rec.ts).map_or_else(now_secs, |s| s as i64);
    let bytes = match k {
        RecKind::Result => ledger::result_len(&text),
        _ => text.len(),
    };
    Some(RawRec {
        k,
        t,
        text: clip(&text, CLIP_FULL),
        bytes,
        tool: Some(rec.tool).filter(|t| !t.is_empty()),
        sc: rec.sidechain,
        a: label.map(str::to_string).filter(|_| rec.sidechain),
        op,
    })
}

/// `s` cut to `max` characters, the last one an ellipsis when anything was cut.
fn clip(s: &str, max: usize) -> String {
    match s.char_indices().nth(max.saturating_sub(1)) {
        Some((cut, _)) if s[cut..].chars().nth(1).is_some() => format!("{}…", &s[..cut]),
        _ => s.to_string(),
    }
}

fn now_secs() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| d.as_secs() as i64)
}

/// The tail records of `bytes`, whole lines read from one transcript.
fn distill_bytes(
    bytes: &[u8],
    st: &mut FileState,
    sidechain: bool,
    agent: &str,
    label: Option<&str>,
) -> Vec<RawRec> {
    let now = ledger::now_rfc3339();
    let mut out = Vec::new();
    for line in bytes.split(|b| *b == b'\n') {
        let Ok(text) = std::str::from_utf8(line) else {
            continue;
        };
        if text.trim().is_empty() {
            continue;
        }
        let (recs, facts) = ledger::distill_line("", "", text, st, &now);
        for rec in ledger::own_records(recs, sidechain, agent) {
            out.extend(to_raw(rec, &facts, label));
        }
    }
    out
}

/// The newest records of a main transcript: its last [`BACKFILL_BYTES`], from the first whole
/// line in that window. Also the cursor a tailer continues from. A window with no record in it
/// (the tail of one line longer than the window, such as a tool result that holds a screenshot)
/// grows fourfold, up to [`BACKFILL_MAX`], until it reaches back to a record.
fn backfill(path: &Path) -> (Vec<RawRec>, FileState) {
    use std::os::unix::fs::MetadataExt;
    let Ok(meta) = std::fs::metadata(path) else {
        return (Vec::new(), FileState::default());
    };
    let mut window = BACKFILL_BYTES;
    loop {
        let start = meta.len().saturating_sub(window);
        let mut st = FileState {
            inode: meta.ino(),
            offset: start,
            ..Default::default()
        };
        let Some(new) = ledger::read_new_lines(path, &mut st, window) else {
            return (Vec::new(), st);
        };
        let mut bytes = &new.bytes[..];
        if start > 0 {
            let cut = bytes
                .iter()
                .position(|b| *b == b'\n')
                .map_or(bytes.len(), |i| i + 1);
            bytes = &bytes[cut..];
        }
        let mut recs = distill_bytes(bytes, &mut st, false, "", None);
        st.offset += new.consumed;
        if recs.is_empty() && start > 0 && window < BACKFILL_MAX {
            window = (window * 4).min(BACKFILL_MAX);
            continue;
        }
        if recs.len() > RING {
            recs.drain(..recs.len() - RING);
        }
        return (recs, st);
    }
}

/// The directory a session's subagent transcripts sit under: `<slug>/<session>/` beside a Claude
/// Code transcript, the conversation's own directory for Cursor.
fn session_dir(main: &Path) -> Option<PathBuf> {
    let stem = main.file_stem()?.to_str()?;
    let parent = main.parent()?;
    if parent.file_name().and_then(|n| n.to_str()) == Some(stem) {
        return Some(parent.to_path_buf());
    }
    Some(main.with_extension(""))
}

/// A subagent's label: a workflow agent's `description` from the `agent-<id>.meta.json` beside
/// its transcript, else the first 8 characters of its id.
fn subagent_label(path: &Path) -> String {
    let id = path
        .file_stem()
        .and_then(|s| s.to_str())
        .map(|s| s.strip_prefix("agent-").unwrap_or(s))
        .unwrap_or_default();
    let meta = path.with_extension("meta.json");
    std::fs::read_to_string(&meta)
        .ok()
        .and_then(|raw| serde_json::from_str::<Value>(&raw).ok())
        .and_then(|v| {
            v["description"]
                .as_str()
                .or_else(|| v["agentType"].as_str())
                .map(str::to_string)
        })
        .filter(|d| !d.is_empty())
        .unwrap_or_else(|| id.chars().take(8).collect())
}

// ---------------------------------------------------------------------------------------
// The book: each clone's newest read, and the tailers
// ---------------------------------------------------------------------------------------

/// One clone's newest read.
#[derive(Debug, Clone)]
pub(crate) struct Entry {
    at: Instant,
    /// The container root the read went through, `None` when the clone is not running or
    /// could not be read.
    pub(crate) root: Option<PathBuf>,
    /// The read could not see the clone: Docker did not answer, the clone's home was not
    /// visible, or the read failed or ran past [`READ_TIMEOUT`]. `found` is then empty and says
    /// nothing about the clone's sessions. A clone whose container is not running is not blind:
    /// it has no sessions.
    pub(crate) blind: bool,
    pub(crate) found: Arc<Vec<Found>>,
}

/// What a clone is read through.
#[derive(Debug, Clone)]
pub(crate) enum Sight {
    /// The clone's container root.
    Root(PathBuf),
    /// The container is not running, so the clone has no sessions.
    Stopped,
    /// Docker did not answer, or the clone's home is not visible (yet).
    Blind,
}

/// What reads one clone's sessions under its container root.
type Reader = Arc<dyn Fn(&Path) -> Vec<Found> + Send + Sync>;

/// Each clone's sessions as last read, and the session tailers.
///
/// One read per clone is in flight at a time, and a reader that finds a read young enough
/// takes it instead of reading again, so the routes, the tailers and the monitor never read
/// one clone twice within [`FRESH`]. A read abandoned at [`READ_TIMEOUT`] still counts as in
/// flight until it returns.
#[derive(Default)]
pub struct Book {
    latest: Mutex<HashMap<String, Entry>>,
    gates: Mutex<HashMap<String, Arc<tokio::sync::Mutex<()>>>>,
    /// Each clone's read that ran past [`READ_TIMEOUT`], while it has not returned. Its thread
    /// cannot be stopped, so no second read of that clone starts beside it.
    stalled: Mutex<HashMap<String, tokio::task::JoinHandle<Vec<Found>>>>,
    tails: Mutex<HashMap<(String, String), Arc<Tail>>>,
    refreshing: AtomicBool,
    /// What a test reads each clone through, in place of asking Docker.
    #[cfg(test)]
    sights: Mutex<HashMap<String, Sight>>,
    #[cfg(test)]
    knobs: Mutex<Knobs>,
}

/// What a test changes about how a [`Book`] reads.
#[cfg(test)]
#[derive(Default)]
pub(crate) struct Knobs {
    /// In place of [`read_found`].
    pub(crate) reader: Option<Reader>,
    /// In place of [`READ_TIMEOUT`].
    pub(crate) read_timeout: Option<Duration>,
    /// In place of [`TAIL_VIEW_EVERY`].
    pub(crate) view_every: Option<Duration>,
    /// Run first in each tail round and backfill, on the blocking pool, to make one stall.
    pub(crate) stall: Option<Arc<dyn Fn() + Send + Sync>>,
}

impl Book {
    pub fn new() -> Self {
        Self::default()
    }

    /// Read `id` through `root` from now on, in place of asking Docker.
    #[cfg(test)]
    pub(crate) fn pin_root(&self, id: &str, root: &Path) {
        self.pin_sight(id, Sight::Root(root.to_path_buf()));
    }

    /// Read `id` as `sight` from now on, in place of asking Docker.
    #[cfg(test)]
    pub(crate) fn pin_sight(&self, id: &str, sight: Sight) {
        self.sights.lock().unwrap().insert(id.to_string(), sight);
    }

    #[cfg(test)]
    pub(crate) fn knobs(&self) -> std::sync::MutexGuard<'_, Knobs> {
        self.knobs.lock().unwrap()
    }

    fn reader(&self) -> Reader {
        #[cfg(test)]
        if let Some(r) = self.knobs().reader.clone() {
            return r;
        }
        Arc::new(read_found)
    }

    fn read_timeout(&self) -> Duration {
        #[cfg(test)]
        if let Some(t) = self.knobs().read_timeout {
            return t;
        }
        READ_TIMEOUT
    }

    fn view_every(&self) -> Duration {
        #[cfg(test)]
        if let Some(t) = self.knobs().view_every {
            return t;
        }
        TAIL_VIEW_EVERY
    }

    /// `f` on the blocking pool, where a tail round or a backfill reads the clone's files.
    fn spawn_read<T: Send + 'static>(
        &self,
        f: impl FnOnce() -> T + Send + 'static,
    ) -> tokio::task::JoinHandle<T> {
        #[cfg(test)]
        let stall = self.knobs().stall.clone();
        tokio::task::spawn_blocking(move || {
            #[cfg(test)]
            if let Some(stall) = stall {
                stall();
            }
            f()
        })
    }

    /// A backfill: `f` read on the blocking pool, `None` when it failed or ran past
    /// [`READ_TIMEOUT`]. A read past the timeout keeps its thread until it returns.
    async fn backfill_of<T: Send + 'static>(
        &self,
        f: impl FnOnce() -> T + Send + 'static,
    ) -> Option<T> {
        self.backfill_within(self.read_timeout(), f).await
    }

    /// [`Self::backfill_of`] with `limit` in place of [`READ_TIMEOUT`], when that is shorter.
    async fn backfill_within<T: Send + 'static>(
        &self,
        limit: Duration,
        f: impl FnOnce() -> T + Send + 'static,
    ) -> Option<T> {
        let limit = limit.min(self.read_timeout());
        match tokio::time::timeout(limit, self.spawn_read(f)).await {
            Ok(Ok(v)) => Some(v),
            _ => None,
        }
    }

    fn fresh(&self, id: &str, max_age: Duration) -> Option<Entry> {
        self.latest
            .lock()
            .unwrap()
            .get(id)
            .filter(|e| e.at.elapsed() <= max_age)
            .cloned()
    }

    async fn sight_of(&self, app: &App, id: &str) -> Sight {
        #[cfg(test)]
        if let Some(sight) = self.sights.lock().unwrap().get(id) {
            return sight.clone();
        }
        match app.docker.inspect_runtime(id).await {
            Ok(rt) => match rt.pid {
                None => Sight::Stopped,
                Some(pid) => stuck::container_root(pid).map_or(Sight::Blind, Sight::Root),
            },
            Err(e) => {
                tracing::debug!(clone = id, "reading the clone's agent sessions: {e:#}");
                Sight::Blind
            }
        }
    }

    /// `id`'s sessions, read now unless a read is at most `max_age` old.
    pub(crate) async fn read(&self, app: &App, id: &str, max_age: Duration) -> Entry {
        if let Some(e) = self.fresh(id, max_age) {
            return e;
        }
        let gate = self
            .gates
            .lock()
            .unwrap()
            .entry(id.to_string())
            .or_default()
            .clone();
        let _held = gate.lock().await;
        if let Some(e) = self.fresh(id, max_age) {
            return e;
        }
        let (root, found) = match self.sight_of(app, id).await {
            Sight::Stopped => (None, Some(Vec::new())),
            Sight::Blind => (None, None),
            Sight::Root(root) => {
                let found = self.read_root(id, root.clone()).await;
                (Some(root), found)
            }
        };
        let entry = Entry {
            at: Instant::now(),
            // A read that failed keeps no root and is blind, so it reads as "could not see"
            // rather than as a clone with no sessions.
            root: root.filter(|_| found.is_some()),
            blind: found.is_none(),
            found: Arc::new(found.unwrap_or_default()),
        };
        self.latest
            .lock()
            .unwrap()
            .insert(id.to_string(), entry.clone());
        entry
    }

    /// The sessions under `root`, read on the blocking pool, or `None` when the read failed,
    /// ran past [`READ_TIMEOUT`], or an earlier read of the clone that did is still running.
    ///
    /// A read that blocks for good (a wedged mount, a process whose memory lock is held) keeps
    /// its thread, so it is kept here until it returns. Each request starting a read of its own
    /// beside it would park one more thread per request, until the blocking pool is full and
    /// nothing in the server that needs it runs.
    async fn read_root(&self, id: &str, root: PathBuf) -> Option<Vec<Found>> {
        let earlier = self.stalled.lock().unwrap().remove(id);
        if let Some(read) = earlier {
            if !read.is_finished() {
                self.stalled.lock().unwrap().insert(id.to_string(), read);
                tracing::debug!(clone = id, "an earlier session read is still running");
                return None;
            }
            // It returned since: its answer is from when it started, so read again.
        }
        let reader = self.reader();
        let mut read = tokio::task::spawn_blocking(move || reader(&root));
        match tokio::time::timeout(self.read_timeout(), &mut read).await {
            Ok(Ok(found)) => Some(found),
            Ok(Err(e)) => {
                tracing::warn!(clone = id, "reading the clone's agent sessions failed: {e}");
                None
            }
            Err(_) => {
                tracing::warn!(
                    clone = id,
                    "reading the clone's agent sessions timed out, and no other read of it starts until this one returns"
                );
                self.stalled.lock().unwrap().insert(id.to_string(), read);
                None
            }
        }
    }

    /// Session counts for the watch summary, from a read at most [`COUNTS_MAX_AGE`] old.
    pub fn counts(&self, id: &str) -> Option<SessionCounts> {
        let e = self.fresh(id, COUNTS_MAX_AGE)?;
        e.root.as_ref()?;
        Some(count(&e.found))
    }

    /// The newest thing one of the clone's agents said, from the last read.
    pub fn last_said(&self, id: &str) -> Option<String> {
        let e = self.fresh(id, COUNTS_MAX_AGE)?;
        let mut best: Option<&AgentSession> = None;
        for f in e.found.iter().filter(|f| f.view.last_said.is_some()) {
            if best.is_none_or(|b| f.view.since > b.since) {
                best = Some(&f.view);
            }
        }
        best.and_then(|s| s.last_said.clone())
    }

    /// Refresh the reads older than [`MONITOR_REFRESH`] of every clone in `ids`, in the
    /// background, one refresh pass at a time. The monitor calls this each tick.
    pub fn refresh_in_background(app: &App, ids: Vec<String>) {
        let book = app.sessions.clone();
        if book.refreshing.swap(true, Ordering::AcqRel) {
            return;
        }
        let app = app.clone();
        tokio::spawn(async move {
            let live: HashSet<String> = ids.iter().cloned().collect();
            futures::future::join_all(ids.iter().map(|id| book.read(&app, id, MONITOR_REFRESH)))
                .await;
            book.latest
                .lock()
                .unwrap()
                .retain(|id, _| live.contains(id));
            book.gates.lock().unwrap().retain(|id, _| live.contains(id));
            book.stalled
                .lock()
                .unwrap()
                .retain(|id, read| live.contains(id) || !read.is_finished());
            book.refreshing.store(false, Ordering::Release);
        });
    }
}

/// Sessions by status for the watch. `shell` counts as busy, `unknown` is left out.
fn count(found: &[Found]) -> SessionCounts {
    let mut c = SessionCounts::default();
    for f in found {
        match f.view.status {
            SessionStatus::Busy | SessionStatus::Shell => c.busy += 1,
            SessionStatus::Waiting => c.waiting += 1,
            SessionStatus::Idle => c.idle += 1,
            SessionStatus::Unknown => {}
        }
    }
    c
}

/// A session id, or a unique prefix of at least four characters of one.
fn find<'a>(found: &'a [Found], sid: &str) -> Option<&'a Found> {
    if let Some(f) = found.iter().find(|f| f.view.id == sid) {
        return Some(f);
    }
    if sid.chars().count() < 4 {
        return None;
    }
    let mut hits = found.iter().filter(|f| f.view.id.starts_with(sid));
    match (hits.next(), hits.next()) {
        (Some(f), None) => Some(f),
        _ => None,
    }
}

// ---------------------------------------------------------------------------------------
// Tailers
// ---------------------------------------------------------------------------------------

#[derive(Debug, Clone)]
enum TailEvent {
    Rec(RawRec),
    Session(Box<AgentSession>),
    Gone,
}

/// One session's tailer, shared by every subscriber.
struct Tail {
    tx: broadcast::Sender<TailEvent>,
    state: Mutex<TailState>,
}

struct TailState {
    recent: VecDeque<RawRec>,
    session: AgentSession,
}

/// One transcript the tailer follows.
struct Cursor {
    st: FileState,
    sidechain: bool,
    agent: String,
    label: Option<String>,
}

/// Everything one tail round reads, moved onto the blocking pool and back.
struct Files {
    main: Option<(PathBuf, Cursor)>,
    subs: HashMap<PathBuf, Cursor>,
    /// Whether the subagent directory was listed once, so a file seen first after that is new
    /// work and read from its start, while one that was already there is followed from its end.
    listed: bool,
}

impl Files {
    fn round(&mut self) -> Vec<RawRec> {
        let mut out = Vec::new();
        let dir = self.main.as_ref().and_then(|(p, _)| session_dir(p));
        if let Some((path, c)) = self.main.as_mut() {
            out.extend(read_cursor(path, c));
        }
        if let Some(dir) = dir {
            for (_, path) in ledger::subagent_paths(&dir, MAX_SUBAGENT_FILES) {
                if !self.subs.contains_key(&path) {
                    let start = match self.listed {
                        true => 0,
                        false => std::fs::metadata(&path).map_or(0, |m| m.len()),
                    };
                    let agent = path
                        .file_stem()
                        .and_then(|s| s.to_str())
                        .map(|s| s.strip_prefix("agent-").unwrap_or(s).to_string())
                        .unwrap_or_default();
                    self.subs.insert(
                        path.clone(),
                        Cursor {
                            st: FileState {
                                inode: inode_of(&path),
                                offset: start,
                                ..Default::default()
                            },
                            sidechain: true,
                            agent,
                            label: Some(subagent_label(&path)),
                        },
                    );
                }
                if let Some(c) = self.subs.get_mut(&path) {
                    out.extend(read_cursor(&path, c));
                }
            }
            self.listed = true;
        }
        out
    }
}

fn inode_of(path: &Path) -> u64 {
    use std::os::unix::fs::MetadataExt;
    std::fs::metadata(path).map_or(0, |m| m.ino())
}

fn read_cursor(path: &Path, c: &mut Cursor) -> Vec<RawRec> {
    let Some(new) = ledger::read_new_lines(path, &mut c.st, ROUND_BYTES) else {
        return Vec::new();
    };
    let recs = distill_bytes(
        &new.bytes,
        &mut c.st,
        c.sidechain,
        &c.agent,
        c.label.as_deref(),
    );
    c.st.offset += new.consumed;
    recs
}

/// The records, session and receiver a subscriber starts from.
type Joined = (Vec<RawRec>, AgentSession, broadcast::Receiver<TailEvent>);

/// 503 for a backfill that failed or ran past [`READ_TIMEOUT`].
fn backfill_failed() -> HttpError {
    (
        StatusCode::SERVICE_UNAVAILABLE,
        "reading the session's transcript failed or took over 10 s".into(),
    )
}

/// Subscribe to `found`'s tail, starting its tailer when nobody else follows it yet. Gives the
/// records a backfill shows, the session as the tailer last saw it, and the live receiver.
/// 503 when the backfill failed or ran past [`READ_TIMEOUT`].
async fn subscribe(app: &App, clone: &str, found: &Found) -> Result<Joined, HttpError> {
    let key = (clone.to_string(), found.view.id.clone());
    let book = app.sessions.clone();
    if let Some(got) = join_tail(&book, &key) {
        return Ok(got);
    }
    let (recs, st) = match found.transcript.clone() {
        Some(path) => book
            .backfill_of(move || backfill(&path))
            .await
            .ok_or_else(backfill_failed)?,
        None => (Vec::new(), FileState::default()),
    };
    let mut tails = book.tails.lock().unwrap();
    if let Some(tail) = tails.get(&key) {
        let s = tail.state.lock().unwrap();
        return Ok((
            s.recent.iter().cloned().collect(),
            s.session.clone(),
            tail.tx.subscribe(),
        ));
    }
    let (tx, rx) = broadcast::channel(256);
    let tail = Arc::new(Tail {
        tx,
        state: Mutex::new(TailState {
            recent: recs.iter().cloned().collect(),
            session: found.view.clone(),
        }),
    });
    tails.insert(key.clone(), tail.clone());
    let files = Files {
        main: found.transcript.clone().map(|p| {
            (
                p,
                Cursor {
                    st,
                    sidechain: false,
                    agent: String::new(),
                    label: None,
                },
            )
        }),
        subs: HashMap::new(),
        listed: false,
    };
    tokio::spawn(run_tail(app.clone(), key, tail, files));
    Ok((recs, found.view.clone(), rx))
}

fn join_tail(book: &Book, key: &(String, String)) -> Option<Joined> {
    let tails = book.tails.lock().unwrap();
    let tail = tails.get(key)?;
    let s = tail.state.lock().unwrap();
    Some((
        s.recent.iter().cloned().collect(),
        s.session.clone(),
        tail.tx.subscribe(),
    ))
}

/// The paths a tailer's inotify watch covers: the main transcript and the subagent tree.
fn watch_paths(files: &Files) -> Vec<(PathBuf, bool)> {
    let Some((main, _)) = files.main.as_ref() else {
        return Vec::new();
    };
    let mut out = vec![(main.clone(), false)];
    if let Some(dir) = session_dir(main)
        .map(|d| d.join("subagents"))
        .filter(|d| d.is_dir())
    {
        out.push((dir, true));
    }
    out
}

fn watcher(
    paths: &[(PathBuf, bool)],
    wake: tokio::sync::mpsc::Sender<()>,
) -> Option<notify::RecommendedWatcher> {
    use notify::{RecursiveMode, Watcher};
    let mut w = notify::recommended_watcher(move |res: notify::Result<notify::Event>| {
        if res.is_ok() {
            let _ = wake.try_send(());
        }
    })
    .ok()?;
    for (path, recursive) in paths {
        let mode = match recursive {
            true => RecursiveMode::Recursive,
            false => RecursiveMode::NonRecursive,
        };
        let _ = w.watch(path, mode);
    }
    Some(w)
}

/// The paths a tailer's inotify watch covers, each with whether it is watched recursively.
type WatchPaths = Vec<(PathBuf, bool)>;

/// What one tail round gives back from the blocking pool.
struct Round {
    files: Files,
    recs: Vec<RawRec>,
    /// The paths now watched and their watcher, when they changed.
    watch: Option<(WatchPaths, Option<notify::RecommendedWatcher>)>,
}

/// One tail round, on the blocking pool with every file system call it makes: follow `seen`
/// when the transcript followed so far is gone, renew the inotify watch when its paths
/// changed, and read what every transcript gained.
fn tail_round(
    mut fs: Files,
    seen: Option<PathBuf>,
    watched: WatchPaths,
    wake: tokio::sync::mpsc::Sender<()>,
) -> Round {
    // A session's transcript appears with its first message. Once followed, a file is given up
    // only when it is gone, so two copies of one id under two projects cannot make the tail
    // jump between them.
    if let Some(path) = seen {
        if fs
            .main
            .as_ref()
            .is_none_or(|(p, _)| *p != path && !p.exists())
        {
            fs.main = Some((
                path,
                Cursor {
                    st: FileState::default(),
                    sidechain: false,
                    agent: String::new(),
                    label: None,
                },
            ));
        }
    }
    let paths = watch_paths(&fs);
    let watch = (paths != watched).then(|| {
        let w = watcher(&paths, wake);
        (paths, w)
    });
    let recs = fs.round();
    Round {
        files: fs,
        recs,
        watch,
    }
}

/// One session's tailer: reads what its transcripts gained on each wake or poll, judges the
/// session by a read at most [`TAIL_VIEW_EVERY`] old, and stops when nobody listens or the
/// session is gone.
///
/// A round that runs past [`READ_TIMEOUT`] (a wedged mount inside the clone) keeps its thread,
/// and no other round starts until it returns. The tailer keeps checking for subscribers
/// meanwhile, so it still stops when the last one leaves.
async fn run_tail(app: App, key: (String, String), tail: Arc<Tail>, files: Files) {
    let book = app.sessions.clone();
    let (wake_tx, mut wake) = tokio::sync::mpsc::channel::<()>(1);
    let mut files = Some(files);
    let mut watched: Vec<(PathBuf, bool)> = Vec::new();
    let mut _watcher = None;
    let mut parked: Option<tokio::task::JoinHandle<Round>> = None;
    let mut misses = 0u32;
    // The read last judged, so a read taken twice from the cache counts once.
    let mut judged: Option<Instant> = None;
    loop {
        tokio::select! {
            _ = wake.recv() => {}
            _ = tokio::time::sleep(TAIL_POLL) => {}
        }
        {
            let mut tails = book.tails.lock().unwrap();
            if tail.tx.receiver_count() == 0 {
                tails.remove(&key);
                return;
            }
        }
        // The session itself: gone after two reads that saw the clone and do not list it, a
        // changed view sent. A read that could not see the clone says nothing either way.
        let entry = book.read(&app, &key.0, book.view_every()).await;
        let fresh = !entry.blind && judged != Some(entry.at);
        if fresh {
            judged = Some(entry.at);
        }
        // The transcript the read lists for the session.
        let mut seen: Option<PathBuf> = None;
        match fresh.then(|| find(&entry.found, &key.1)) {
            None => {}
            Some(Some(f)) => {
                misses = 0;
                let changed = {
                    let mut s = tail.state.lock().unwrap();
                    let changed = s.session != f.view;
                    if changed {
                        s.session = f.view.clone();
                    }
                    changed
                };
                if changed {
                    let _ = tail.tx.send(TailEvent::Session(Box::new(f.view.clone())));
                }
                seen = f.transcript.clone();
            }
            Some(None) => {
                misses += 1;
                if misses >= 2 {
                    let mut tails = book.tails.lock().unwrap();
                    let _ = tail.tx.send(TailEvent::Gone);
                    tails.remove(&key);
                    return;
                }
            }
        }
        let mut round = match parked.take() {
            Some(round) => round,
            None => {
                let Some(fs) = files.take() else {
                    return;
                };
                let (watched, wake) = (watched.clone(), wake_tx.clone());
                book.spawn_read(move || tail_round(fs, seen, watched, wake))
            }
        };
        let (fs, recs) = match tokio::time::timeout(book.read_timeout(), &mut round).await {
            Err(_) => {
                parked = Some(round);
                continue;
            }
            Ok(Ok(r)) => {
                if let Some((paths, w)) = r.watch {
                    watched = paths;
                    _watcher = w;
                }
                (r.files, r.recs)
            }
            Ok(Err(_)) => (
                Files {
                    main: None,
                    subs: HashMap::new(),
                    listed: false,
                },
                Vec::new(),
            ),
        };
        files = Some(fs);
        if recs.is_empty() {
            continue;
        }
        let mut s = tail.state.lock().unwrap();
        for r in recs {
            if s.recent.len() == RING {
                s.recent.pop_front();
            }
            s.recent.push_back(r.clone());
            let _ = tail.tx.send(TailEvent::Rec(r));
        }
    }
}

// ---------------------------------------------------------------------------------------
// Delivery
// ---------------------------------------------------------------------------------------

/// Where delivery runs a command: inside the clone as its agent user, or (for the live test)
/// on this machine.
pub(crate) enum Runner<'a> {
    Clone(&'a App, &'a str),
    #[cfg(test)]
    Local,
    /// Runs nothing: keeps each command line, and answers it with exit 0.
    #[cfg(test)]
    Record(Mutex<Vec<Vec<String>>>),
}

impl Runner<'_> {
    async fn run(&self, argv: Vec<String>, stdin: Option<Vec<u8>>) -> Result<String, String> {
        let r = match self {
            Runner::Clone(app, clone) => {
                let env = [format!("XDG_RUNTIME_DIR=/run/user/{CLONE_UID}")];
                let run =
                    app.docker
                        .exec_capture(clone, &argv, CLONE_UID, None, &env, stdin.as_deref());
                match tokio::time::timeout(EXEC_TIMEOUT, run).await {
                    Ok(Ok(r)) => r,
                    Ok(Err(e)) => return Err(format!("{}: {e}", argv[0])),
                    Err(_) => return Err(format!("{} timed out", argv[0])),
                }
            }
            #[cfg(test)]
            Runner::Record(ran) => {
                ran.lock().unwrap().push(argv);
                return Ok(String::new());
            }
            #[cfg(test)]
            Runner::Local => {
                use tokio::io::AsyncWriteExt;
                let mut cmd = tokio::process::Command::new(&argv[0]);
                cmd.args(&argv[1..])
                    .stdin(std::process::Stdio::piped())
                    .stdout(std::process::Stdio::piped())
                    .stderr(std::process::Stdio::piped());
                let mut child = cmd.spawn().map_err(|e| format!("{}: {e}", argv[0]))?;
                if let (Some(mut pipe), Some(bytes)) = (child.stdin.take(), stdin) {
                    pipe.write_all(&bytes).await.map_err(|e| e.to_string())?;
                }
                let out = tokio::time::timeout(EXEC_TIMEOUT, child.wait_with_output())
                    .await
                    .map_err(|_| format!("{} timed out", argv[0]))?
                    .map_err(|e| e.to_string())?;
                wire::ExecResult {
                    exit_code: out.status.code().unwrap_or(-1) as i64,
                    stdout: String::from_utf8_lossy(&out.stdout).into_owned(),
                    stderr: String::from_utf8_lossy(&out.stderr).into_owned(),
                }
            }
        };
        match r.exit_code {
            0 => Ok(r.stdout),
            code => Err(format!("{} exited {code}: {}", argv[0], r.stderr.trim())),
        }
    }
}

/// `tmux [-S <socket>] <args...>` for one pane's server.
///
/// tmux reads a command's argument that ends in `;` as the end of that command and drops the
/// `;`, and reads a closing `\;` as a plain `;`. So an argument ending in `;` goes in with a
/// `\` before that `;`, and reaches the command as it was given.
fn tmux_argv(pane: &Pane, args: &[&str]) -> Vec<String> {
    let mut argv = vec!["tmux".to_string()];
    if let Some(socket) = &pane.socket {
        argv.extend(["-S".to_string(), socket.clone()]);
    }
    argv.extend(args.iter().map(|a| match a.strip_suffix(';') {
        Some(head) => format!("{head}\\;"),
        None => a.to_string(),
    }));
    argv
}

/// Leave copy mode, or any other mode, in the pane. Keys sent to a pane in a mode run as that
/// mode's commands and never reach the program in it: an operator who scrolled the pane back
/// and left it there would otherwise lose every message.
async fn leave_mode(runner: &Runner<'_>, pane: &Pane) -> Result<(), String> {
    runner
        .run(
            tmux_argv(pane, &["copy-mode", "-q", "-t", &pane.target]),
            None,
        )
        .await
        .map(|_| ())
}

/// Type `text` into the pane and press Enter, a real user turn. `now` presses Escape first, which
/// interrupts a running turn and dismisses an open dialog.
///
/// One line goes in as literal keys. Text with line breaks goes in as a bracketed paste, which
/// the agent's input box takes as one paste rather than as an Enter per line. So does one line
/// longer than [`SEND_KEYS_MAX`], which tmux would refuse as a `send-keys` argument.
async fn deliver_tmux(
    runner: &Runner<'_>,
    pane: &Pane,
    text: &str,
    priority: Priority,
) -> Result<(), String> {
    let t = pane.target.as_str();
    leave_mode(runner, pane).await?;
    if priority == Priority::Now {
        runner
            .run(tmux_argv(pane, &["send-keys", "-t", t, "Escape"]), None)
            .await?;
        tokio::time::sleep(INTERRUPT_SETTLE).await;
    }
    if text.contains('\n') || text.len() > SEND_KEYS_MAX {
        let buffer = format!("rmng-{}", uuid_v4());
        runner
            .run(
                tmux_argv(pane, &["load-buffer", "-b", &buffer, "-"]),
                Some(text.as_bytes().to_vec()),
            )
            .await?;
        runner
            .run(
                tmux_argv(pane, &["paste-buffer", "-p", "-d", "-b", &buffer, "-t", t]),
                None,
            )
            .await?;
        // The paste is read before the Enter that submits it.
        tokio::time::sleep(Duration::from_millis(200)).await;
    } else {
        runner
            .run(
                tmux_argv(pane, &["send-keys", "-t", t, "-l", "--", text]),
                None,
            )
            .await?;
    }
    runner
        .run(tmux_argv(pane, &["send-keys", "-t", t, "Enter"]), None)
        .await?;
    Ok(())
}

/// The frame a Claude Code messaging socket takes as a user message from another session.
///
/// The `<cross-session-message>` wrapper is what the session's inbound gate reads: a
/// `from-mode` that matches the session's own permission class delivers the message, and a
/// mismatch (or none, on a bypass session) holds it behind a Deny/Deliver dialog. Probed on
/// Claude Code 2.1.332: `from="rmng"` with no `from-name` delivers in bypass, default and auto
/// mode, the model acts on it, and its reply lands in the transcript.
pub(crate) fn socket_frame(
    text: &str,
    permission_mode: Option<&str>,
    priority: Priority,
    msg_id: &str,
) -> String {
    let class = match permission_mode {
        Some("bypassPermissions") => "bypass",
        _ => "prompting",
    };
    let content = format!(
        "<cross-session-message from=\"rmng\" from-mode=\"{class}\">\n{OPERATOR_PREFIX}{text}\n</cross-session-message>"
    );
    let priority = match priority {
        Priority::Next => "next",
        Priority::Now => "now",
    };
    json!({
        "type": "user",
        "msg_id": msg_id,
        "priority": priority,
        "message": {"role": "user", "content": content},
    })
    .to_string()
}

/// The sender the fallback runs inside the clone: stdin to the socket named by `argv[1]`.
const SOCKET_SEND_PY: &str = "import socket,sys\ns=socket.socket(socket.AF_UNIX,socket.SOCK_STREAM)\ns.settimeout(5)\ns.connect(sys.argv[1])\ns.sendall(sys.stdin.buffer.read())\ns.close()\n";

/// Write `line` to the session's socket: straight through the container root first, else from
/// inside the clone with `python3`, else `socat`.
async fn deliver_socket(
    runner: &Runner<'_>,
    root: &Path,
    socket: &str,
    line: String,
) -> Result<(), String> {
    let direct = root.join(socket.trim_start_matches('/'));
    let bytes = format!("{line}\n").into_bytes();
    let sent = {
        let bytes = bytes.clone();
        tokio::task::spawn_blocking(move || -> std::io::Result<()> {
            use std::io::Write;
            let mut s = std::os::unix::net::UnixStream::connect(&direct)?;
            s.set_write_timeout(Some(Duration::from_secs(5)))?;
            s.write_all(&bytes)?;
            s.shutdown(std::net::Shutdown::Write)
        })
        .await
        .map_err(|e| e.to_string())
        .and_then(|r| r.map_err(|e| e.to_string()))
    };
    let Err(direct_err) = sent else {
        return Ok(());
    };
    tracing::debug!(
        "socket {socket}: direct connect failed ({direct_err}), sending from inside the clone"
    );
    let py = vec![
        "python3".to_string(),
        "-c".to_string(),
        SOCKET_SEND_PY.to_string(),
        socket.to_string(),
    ];
    match runner.run(py, Some(bytes.clone())).await {
        Ok(_) => Ok(()),
        Err(py_err) => {
            let socat = vec![
                "socat".to_string(),
                "-".to_string(),
                format!("UNIX-CONNECT:{socket}"),
            ];
            runner
                .run(socat, Some(bytes))
                .await
                .map(|_| ())
                .map_err(|socat_err| {
                    format!("direct: {direct_err}; python3: {py_err}; socat: {socat_err}")
                })
        }
    }
}

/// A random version 4 UUID.
fn uuid_v4() -> String {
    use std::io::Read;
    let mut b = [0u8; 16];
    if std::fs::File::open("/dev/urandom")
        .and_then(|mut f| f.read_exact(&mut b))
        .is_err()
    {
        let n = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map_or(0, |d| d.as_nanos());
        b = n.to_le_bytes();
    }
    b[6] = (b[6] & 0x0f) | 0x40;
    b[8] = (b[8] & 0x3f) | 0x80;
    let h: String = b.iter().map(|x| format!("{x:02x}")).collect();
    format!(
        "{}-{}-{}-{}-{}",
        &h[..8],
        &h[8..12],
        &h[12..16],
        &h[16..20],
        &h[20..]
    )
}

/// Deliver `text` to `found` the way its `send` says. 409 when it takes no messages, or has a
/// dialog open that typed text would answer. 502 when the delivery itself failed.
///
/// A `waiting` session has a dialog open in its pane, and keys typed there answer it rather
/// than reaching the input box. On Claude Code 2.1.332 the letters are dropped and the Enter
/// picks the focused option, which on a permission prompt is "Yes", so the tool call the text
/// may have been sent to stop runs. With priority `next` such a session gets the text on its
/// messaging socket, which queues it and leaves the dialog open. Without a socket it is
/// refused. Priority `now` presses Escape first, which dismisses the dialog as a refusal.
///
/// Codex publishes no `waiting`. A Codex with a main-agent tool call open may be sitting on its
/// approval prompt, where a plain `y`, `a`, `p`, `d`, `n` or digit in the text picks an option
/// and the Enter takes the focused one, "Yes, proceed". So it is refused the same way: Codex
/// has no socket.
pub(crate) async fn deliver(
    runner: &Runner<'_>,
    root: &Path,
    found: &Found,
    text: &str,
    priority: Priority,
) -> Result<SendVia, HttpError> {
    let failed = |e: String| (StatusCode::BAD_GATEWAY, e);
    let codex_call = found.view.agent == AgentKind::Codex && found.view.tool.is_some();
    let dialog =
        priority == Priority::Next && (found.view.status == SessionStatus::Waiting || codex_call);
    match (found.view.send, &found.pane, &found.socket) {
        (Some(SendVia::Tmux), Some(pane), _) if !dialog => {
            deliver_tmux(runner, pane, text, priority)
                .await
                .map_err(failed)?;
            Ok(SendVia::Tmux)
        }
        (Some(SendVia::Tmux), Some(_), None) if codex_call => Err((
            StatusCode::CONFLICT,
            "the Codex session has a tool call open, which may be its approval prompt, and text \
             typed into its pane could answer it: answer it with keys, or send with priority now, \
             which presses Escape first"
                .into(),
        )),
        (Some(SendVia::Tmux), Some(_), None) => Err((
            StatusCode::CONFLICT,
            format!(
                "the session has a dialog open ({}), and text typed into its pane would answer it: \
                 answer it with keys, or send with priority now, which dismisses it with Escape first",
                found.view.waiting_for.as_deref().unwrap_or("waiting")
            ),
        )),
        (Some(_), _, Some(socket)) => {
            let line = socket_frame(
                text,
                found.view.permission_mode.as_deref(),
                priority,
                &uuid_v4(),
            );
            deliver_socket(runner, root, socket, line)
                .await
                .map_err(failed)?;
            Ok(SendVia::Socket)
        }
        _ => Err((
            StatusCode::CONFLICT,
            "this session takes no messages: it has no tmux pane and no messaging socket".into(),
        )),
    }
}

/// Press `keys` in `found`'s pane, after leaving any mode the pane is in.
pub(crate) async fn press(
    runner: &Runner<'_>,
    found: &Found,
    keys: &[String],
) -> Result<(), String> {
    let pane = found.pane.as_ref().ok_or("this session has no tmux pane")?;
    leave_mode(runner, pane).await?;
    let mut args: Vec<&str> = vec!["send-keys", "-t", &pane.target];
    args.extend(keys.iter().map(String::as_str));
    runner.run(tmux_argv(pane, &args), None).await.map(|_| ())
}

// ---------------------------------------------------------------------------------------
// Routes
// ---------------------------------------------------------------------------------------

type HttpError = (StatusCode, String);

/// The clone, when it exists and is not archived.
fn live_clone(app: &App, id: &str) -> Result<wire::RmngClone, HttpError> {
    let host = app
        .store
        .get()
        .hosts
        .into_iter()
        .find(|h| h.id == id)
        .ok_or((StatusCode::NOT_FOUND, format!("no clone '{id}'")))?;
    if host.archived {
        return Err((
            StatusCode::CONFLICT,
            format!("clone '{id}' is archived; unarchive it first"),
        ));
    }
    Ok(host)
}

/// The clone's newest read, or 503 when it could not see the clone, so a read that failed
/// never answers as a clone with no sessions.
async fn read_clone(app: &App, id: &str) -> Result<Entry, HttpError> {
    live_clone(app, id)?;
    let entry = app.sessions.read(app, id, FRESH).await;
    if entry.blind {
        return Err((
            StatusCode::SERVICE_UNAVAILABLE,
            format!(
                "could not read the agent sessions of clone '{id}': Docker did not answer, its \
                 home is not visible yet, or the read failed or took over {} s. Try again",
                READ_TIMEOUT.as_secs()
            ),
        ));
    }
    Ok(entry)
}

/// The clone's newest read and the session `sid` in it.
async fn session_of(app: &App, id: &str, sid: &str) -> Result<(Entry, Found), HttpError> {
    let entry = read_clone(app, id).await?;
    let found = find(&entry.found, sid).cloned().ok_or((
        StatusCode::NOT_FOUND,
        format!("no live session '{sid}' in clone '{id}'"),
    ))?;
    Ok((entry, found))
}

#[derive(Debug, Default, Deserialize)]
pub(crate) struct TailQuery {
    tail: Option<usize>,
    full: Option<String>,
}

impl TailQuery {
    fn tail(&self) -> usize {
        self.tail.unwrap_or(DEFAULT_TAIL).min(RING)
    }

    fn full(&self) -> bool {
        matches!(self.full.as_deref(), Some("1" | "true"))
    }
}

fn newest(recs: &[RawRec], tail: usize, full: bool) -> Vec<Rec> {
    recs[recs.len().saturating_sub(tail)..]
        .iter()
        .map(|r| r.project(full))
        .collect()
}

/// `GET /api/hosts/:id/sessions`.
pub(crate) async fn list(
    State(app): State<App>,
    AxPath(id): AxPath<String>,
) -> Result<Json<SessionList>, HttpError> {
    let entry = read_clone(&app, &id).await?;
    Ok(Json(SessionList {
        sessions: entry.found.iter().map(|f| f.view.clone()).collect(),
    }))
}

/// `GET /api/hosts/:id/sessions/:sid`.
pub(crate) async fn detail(
    State(app): State<App>,
    AxPath((id, sid)): AxPath<(String, String)>,
    Query(q): Query<TailQuery>,
) -> Result<Json<SessionDetail>, HttpError> {
    detail_of(&app, &id, &sid, q.tail(), q.full())
        .await
        .map(Json)
}

/// The session `sid` of clone `id` with its newest `tail` records, and with `pending.full` set
/// while it waits. What `GET /api/hosts/:id/sessions/:sid` answers, and what Talk reads.
pub(crate) async fn detail_of(
    app: &App,
    id: &str,
    sid: &str,
    tail: usize,
    full: bool,
) -> Result<SessionDetail, HttpError> {
    let (_, mut found) = session_of(app, id, sid).await?;
    let key = (id.to_string(), found.view.id.clone());
    let recs = match join_tail(&app.sessions, &key) {
        Some((recs, _, _)) => recs,
        None => match found.transcript.clone() {
            Some(path) => app
                .sessions
                .backfill_of(move || backfill(&path).0)
                .await
                .ok_or_else(backfill_failed)?,
            None => Vec::new(),
        },
    };
    if let (Some(pending), Some(path)) = (found.view.pending.as_mut(), found.transcript.clone()) {
        let tool = pending.tool.clone();
        let call = found.call.clone();
        let headline = pending.input.clone();
        // A read that fails or runs past PENDING_READ_TIMEOUT leaves `full` unset: the hook's
        // short input still stands.
        pending.full = app
            .sessions
            .backfill_within(PENDING_READ_TIMEOUT, move || {
                pending_full(&path, &tool, call.as_deref(), headline.as_deref())
            })
            .await
            .flatten();
    }
    Ok(SessionDetail {
        session: found.view,
        records: newest(&recs, tail.min(RING), full),
    })
}

/// How long [`detail_of`] waits for [`pending_full`]. It is optional, so it gets less than
/// [`READ_TIMEOUT`]: a slow read adds at most 2 s to the session detail and to Talk's start.
const PENDING_READ_TIMEOUT: Duration = Duration::from_secs(2);
/// How much of a main transcript's end [`pending_full`] reads for the open call.
const PENDING_WINDOW: u64 = 512 * 1024;
/// The longest `pending.full`, in bytes.
pub(crate) const PENDING_FULL_MAX: usize = 16 * 1024;

/// The whole input of the open `tool` call in the last [`PENDING_WINDOW`] of a transcript, as
/// [`open_call_input`] finds it.
fn pending_full(
    path: &Path,
    tool: &str,
    call: Option<&str>,
    headline: Option<&str>,
) -> Option<String> {
    use std::io::{Read, Seek, SeekFrom};
    let mut f = std::fs::File::open(path).ok()?;
    let len = f.metadata().ok()?.len();
    let start = len.saturating_sub(PENDING_WINDOW);
    f.seek(SeekFrom::Start(start)).ok()?;
    let mut bytes = Vec::new();
    f.take(PENDING_WINDOW).read_to_end(&mut bytes).ok()?;
    open_call_input(&String::from_utf8_lossy(&bytes), tool, call, headline)
}

/// The input JSON of the open Claude Code call named `tool` in `text`, a run of transcript
/// lines, cut to [`PENDING_FULL_MAX`] bytes with `…`. The open call is the `tool_use` block
/// whose id is `call`, the hook's tool use id. Without an id it is the newest block whose
/// headline starts with `headline`, the hook's own reading of the call, and without either
/// there is none. One assistant message can hold several calls of one tool, and only the
/// first runs while a later one is already written, so the newest block alone can be the
/// wrong call. The first line may be the tail of a longer one, which does not parse and is
/// skipped.
pub(crate) fn open_call_input(
    text: &str,
    tool: &str,
    call: Option<&str>,
    headline: Option<&str>,
) -> Option<String> {
    let needle = format!("\"name\":\"{tool}\"");
    let headline = headline
        .map(|h| h.trim().trim_end_matches('…').trim_end())
        .filter(|h| !h.is_empty());
    if call.is_none() && headline.is_none() {
        return None;
    }
    text.lines().rev().find_map(|line| {
        if !line.contains("\"tool_use\"") || !line.replace(": ", ":").contains(&needle) {
            return None;
        }
        if call.is_some_and(|id| !line.contains(id)) {
            return None;
        }
        let v: Value = serde_json::from_str(line).ok()?;
        let blocks = v.pointer("/message/content")?.as_array()?;
        blocks
            .iter()
            .rev()
            .filter(|b| b["type"] == "tool_use" && b["name"] == tool)
            .find_map(|b| {
                let input = b.get("input")?.to_string();
                let open = match (call, headline) {
                    (Some(id), _) => b["id"] == id,
                    (None, Some(h)) => {
                        ledger::tool_headline(&input).is_some_and(|got| got.trim().starts_with(h))
                    }
                    (None, None) => false,
                };
                open.then(|| clip_bytes(&input, PENDING_FULL_MAX))
            })
    })
}

/// `s` cut to at most `max` bytes on a character boundary, with `…` when cut.
fn clip_bytes(s: &str, max: usize) -> String {
    if s.len() <= max {
        return s.to_string();
    }
    let mut cut = max.saturating_sub('…'.len_utf8());
    while !s.is_char_boundary(cut) {
        cut -= 1;
    }
    format!("{}…", &s[..cut])
}

/// `GET /api/hosts/:id/sessions/:sid/events`.
pub(crate) async fn events(
    State(app): State<App>,
    AxPath((id, sid)): AxPath<(String, String)>,
    Query(q): Query<TailQuery>,
) -> Result<Sse<impl Stream<Item = Result<Event, Infallible>>>, HttpError> {
    let (_, found) = session_of(&app, &id, &sid).await?;
    let (recs, session, rx) = subscribe(&app, &id, &found).await?;
    let full = q.full();
    let first = serde_json::to_string(&SessionDetail {
        session,
        records: newest(&recs, q.tail(), full),
    })
    .unwrap_or_default();
    struct St {
        rx: broadcast::Receiver<TailEvent>,
        ping: tokio::time::Interval,
        first: Option<String>,
        done: bool,
    }
    let st = St {
        rx,
        ping: tokio::time::interval_at(tokio::time::Instant::now() + PING_EVERY, PING_EVERY),
        first: Some(first),
        done: false,
    };
    let stream = futures::stream::unfold(st, move |mut st| async move {
        if let Some(first) = st.first.take() {
            return Some((Ok(Event::default().data(first)), st));
        }
        if st.done {
            return None;
        }
        loop {
            tokio::select! {
                _ = st.ping.tick() => {
                    return Some((Ok(Event::default().event("ping").data("{}")), st));
                }
                got = st.rx.recv() => {
                    let event = match got {
                        Ok(TailEvent::Rec(r)) => Event::default()
                            .event("record")
                            .data(serde_json::to_string(&r.project(full)).unwrap_or_default()),
                        Ok(TailEvent::Session(s)) => Event::default()
                            .event("session")
                            .data(serde_json::to_string(&s).unwrap_or_default()),
                        Ok(TailEvent::Gone) | Err(broadcast::error::RecvError::Closed) => {
                            st.done = true;
                            Event::default().event("gone").data("{}")
                        }
                        // A subscriber this far behind has lost records. It keeps the stream
                        // and the records that follow.
                        Err(broadcast::error::RecvError::Lagged(_)) => continue,
                    };
                    return Some((Ok(event), st));
                }
            }
        }
    });
    Ok(Sse::new(stream).keep_alive(
        KeepAlive::new()
            .interval(Duration::from_secs(20))
            .text("ping"),
    ))
}

/// What a [`Follower`] sees: a new record (as `full=1` shows it), a changed session view, or
/// the session's end.
pub(crate) enum Followed {
    Rec(Rec),
    Session(Box<AgentSession>),
    Gone,
}

/// One subscriber to a session's tail, for a server-side reader such as Talk's notes.
pub(crate) struct Follower {
    rx: broadcast::Receiver<TailEvent>,
}

impl Follower {
    /// The next event. After [`Followed::Gone`] the tail is over.
    pub(crate) async fn next(&mut self) -> Followed {
        loop {
            match self.rx.recv().await {
                Ok(TailEvent::Rec(r)) => return Followed::Rec(r.project(true)),
                Ok(TailEvent::Session(s)) => return Followed::Session(s),
                Ok(TailEvent::Gone) | Err(broadcast::error::RecvError::Closed) => {
                    return Followed::Gone;
                }
                Err(broadcast::error::RecvError::Lagged(_)) => continue,
            }
        }
    }
}

/// Follow session `sid` of clone `id`: the session as the tailer last saw it, and a follower
/// of its tail. The same 404, 409 and 503 as the event stream.
pub(crate) async fn follow(
    app: &App,
    id: &str,
    sid: &str,
) -> Result<(AgentSession, Follower), HttpError> {
    let (_, found) = session_of(app, id, sid).await?;
    let (_, session, rx) = subscribe(app, id, &found).await?;
    Ok((session, Follower { rx }))
}

/// `POST /api/hosts/:id/sessions/:sid/message`.
pub(crate) async fn message(
    State(app): State<App>,
    AxPath((id, sid)): AxPath<(String, String)>,
    Json(req): Json<SessionMessage>,
) -> Result<Json<SessionMessageSent>, HttpError> {
    let text = req.text.trim();
    if text.is_empty() {
        return Err((StatusCode::BAD_REQUEST, "text must not be empty".into()));
    }
    let (entry, found) = session_of(&app, &id, &sid).await?;
    let root = entry.root.clone().unwrap_or_default();
    let via = deliver(&Runner::Clone(&app, &id), &root, &found, text, req.priority).await?;
    Ok(Json(SessionMessageSent { ok: true, via }))
}

/// `POST /api/hosts/:id/sessions/:sid/keys`.
pub(crate) async fn keys(
    State(app): State<App>,
    AxPath((id, sid)): AxPath<(String, String)>,
    Json(req): Json<SessionKeys>,
) -> Result<StatusCode, HttpError> {
    if req.keys.is_empty() {
        return Err((StatusCode::BAD_REQUEST, "keys must not be empty".into()));
    }
    let (_, found) = session_of(&app, &id, &sid).await?;
    if found.pane.is_none() {
        return Err((StatusCode::CONFLICT, "this session has no tmux pane".into()));
    }
    press(&Runner::Clone(&app, &id), &found, &req.keys)
        .await
        .map_err(|e| (StatusCode::BAD_GATEWAY, e))?;
    Ok(StatusCode::NO_CONTENT)
}

#[cfg(test)]
mod tests {
    use super::*;

    /// A fake container root: one Claude Code registry record, its process, and its transcript.
    struct FakeRoot {
        dir: PathBuf,
    }

    impl Drop for FakeRoot {
        fn drop(&mut self) {
            std::fs::remove_dir_all(&self.dir).ok();
        }
    }

    impl FakeRoot {
        fn new() -> Self {
            static N: std::sync::atomic::AtomicU32 = std::sync::atomic::AtomicU32::new(0);
            let dir = std::env::temp_dir().join(format!(
                "rmng-sessions-test-{}-{}",
                std::process::id(),
                N.fetch_add(1, Ordering::Relaxed)
            ));
            std::fs::create_dir_all(dir.join("home/rmng/.claude/sessions")).unwrap();
            Self { dir }
        }

        /// A live process `pid` with `environ` and `cmdline`, its start time 777, in the
        /// foreground of its terminal.
        fn process(&self, pid: i64, environ: &[&str], cmdline: &[&str]) {
            self.process_as(pid, 1, Fg::Yes, environ, cmdline);
        }

        /// [`FakeRoot::process`] with its parent and its place on the terminal.
        fn process_as(&self, pid: i64, ppid: i64, fg: Fg, environ: &[&str], cmdline: &[&str]) {
            let p = self.dir.join("proc").join(pid.to_string());
            std::fs::create_dir_all(&p).unwrap();
            // Fields 5 to 8: pgrp, session, tty_nr, tpgid.
            let (pgrp, tty, tpgid) = match fg {
                Fg::Yes => (pid, 34816, pid),
                Fg::Background => (pid, 34816, pid + 1),
                Fg::NoTerminal => (pid, 0, -1),
            };
            std::fs::write(
                p.join("stat"),
                format!(
                    "{pid} (claude) S {ppid} {pgrp} {pgrp} {tty} {tpgid} 6 7 8 9 10 11 12 13 14 15 16 17 18 777 0\n"
                ),
            )
            .unwrap();
            std::fs::write(p.join("environ"), environ.join("\0")).unwrap();
            std::fs::write(p.join("cmdline"), cmdline.join("\0")).unwrap();
        }

        /// A tmux server process `pid`.
        fn tmux_server(&self, pid: i64) {
            self.process_as(pid, 1, Fg::NoTerminal, &[], &["tmux"]);
            std::fs::write(
                self.dir.join("proc").join(pid.to_string()).join("comm"),
                "tmux: server\n",
            )
            .unwrap();
        }

        fn registry(&self, pid: i64, json: Value) {
            std::fs::write(
                self.dir
                    .join(format!("home/rmng/.claude/sessions/{pid}.json")),
                json.to_string(),
            )
            .unwrap();
        }

        fn transcript(&self, slug: &str, sid: &str, lines: &[Value]) -> PathBuf {
            let d = self.dir.join("home/rmng/.claude/projects").join(slug);
            std::fs::create_dir_all(&d).unwrap();
            let path = d.join(format!("{sid}.jsonl"));
            let body: String = lines.iter().map(|l| format!("{l}\n")).collect();
            std::fs::write(&path, body).unwrap();
            path
        }
    }

    /// Where a fake process stands on its terminal.
    #[derive(Clone, Copy)]
    enum Fg {
        Yes,
        /// Stopped with Ctrl+Z, or run in the background of a shell.
        Background,
        NoTerminal,
    }

    fn record(pid: i64, sid: &str) -> Value {
        json!({
            "pid": pid, "sessionId": sid, "cwd": "/work", "startedAt": 1000, "procStart": "777",
            "version": "2.1.332", "peerProtocol": 1, "kind": "interactive", "entrypoint": "cli",
            "messagingSocketPath": format!("/run/user/1000/cc-socks/{pid}.sock"),
            "name": "work-1a", "status": "idle", "updatedAt": 2000, "statusUpdatedAt": 3000,
        })
    }

    /// The registry's new fields parse, and an unknown one is ignored.
    #[test]
    fn the_registry_record_parses_with_tmux_and_socket() {
        let mut r = record(5, "s1");
        r["tmux"] = json!("probe:@0.%0");
        r["peerFeatures"] = json!(["notify_idle"]);
        let s: stuck::Session = serde_json::from_value(r).unwrap();
        assert_eq!(s.tmux.as_deref(), Some("probe:@0.%0"));
        assert_eq!(s.cwd.as_deref(), Some("/work"));
        assert_eq!(s.name.as_deref(), Some("work-1a"));
        assert_eq!(
            (s.started_at, s.updated_at, s.status_updated_at),
            (Some(1000), Some(2000), Some(3000))
        );
        assert_eq!(s.entrypoint.as_deref(), Some("cli"));
        assert_eq!(
            s.messaging_socket_path.as_deref(),
            Some("/run/user/1000/cc-socks/5.sock")
        );
        assert_eq!(s.peer_protocol, Some(1));
    }

    /// One tmux session read end to end: the pane and its server from the environment, the
    /// title, mode and last text from the transcript.
    #[test]
    fn a_session_in_tmux_reads_with_pane_title_and_mode() {
        let root = FakeRoot::new();
        let mut r = record(100, "sess-tmux");
        r["tmux"] = json!("probe:@0.%3");
        root.registry(100, r);
        root.process(
            100,
            &["TMUX=/tmp/tmux-1000/probe,99,0", "TMUX_PANE=%3"],
            &["claude"],
        );
        root.transcript(
            "-work",
            "sess-tmux",
            &[
                json!({"type": "user", "timestamp": "2026-11-29T06:00:00Z", "permissionMode": "bypassPermissions",
                       "origin": {"kind": "human"}, "message": {"role": "user", "content": "go"}}),
                json!({"type": "assistant", "timestamp": "2026-11-29T06:00:01Z",
                       "message": {"content": [{"type": "text", "text": "All done."}]}}),
                json!({"type": "ai-title", "aiTitle": "Fix login redirect", "sessionId": "sess-tmux"}),
            ],
        );
        let found = read_found(&root.dir);
        assert_eq!(found.len(), 1);
        let f = &found[0];
        assert_eq!(f.view.agent, AgentKind::Claude);
        assert_eq!(f.view.status, SessionStatus::Idle);
        assert_eq!(f.view.title.as_deref(), Some("Fix login redirect"));
        assert_eq!(f.view.permission_mode.as_deref(), Some("bypassPermissions"));
        assert_eq!(f.view.last_said.as_deref(), Some("All done."));
        assert_eq!(f.view.since, Some(3000));
        assert_eq!(f.view.send, Some(SendVia::Tmux));
        assert!(f.view.keys);
        assert_eq!(
            f.pane,
            Some(Pane {
                socket: Some("/tmp/tmux-1000/probe".into()),
                target: "%3".into()
            })
        );
    }

    /// No pane: a cli session takes messages on its socket, the mode comes from the command line
    /// before the transcript has a user turn, and a dead process is not listed.
    #[test]
    fn a_session_without_a_pane_takes_the_socket() {
        let root = FakeRoot::new();
        root.registry(200, record(200, "sess-sock"));
        root.process(
            200,
            &[],
            &[
                "claude",
                "--model",
                "haiku",
                "--dangerously-skip-permissions",
            ],
        );
        let mut dead = record(201, "sess-dead");
        dead["procStart"] = json!("1");
        root.registry(201, dead);
        root.process(201, &[], &["claude"]);
        let found = read_found(&root.dir);
        assert_eq!(found.len(), 1);
        assert_eq!(found[0].view.send, Some(SendVia::Socket));
        assert!(!found[0].view.keys);
        assert_eq!(
            found[0].view.permission_mode.as_deref(),
            Some("bypassPermissions")
        );
        assert_eq!(
            found[0].socket.as_deref(),
            Some("/run/user/1000/cc-socks/200.sock")
        );
    }

    /// A registry record that does not parse is no session: it has no id to list or address.
    #[test]
    fn an_unreadable_registry_record_is_not_listed() {
        let root = FakeRoot::new();
        root.registry(210, record(210, "sess-ok"));
        root.process(210, &[], &["claude"]);
        std::fs::write(
            root.dir.join("home/rmng/.claude/sessions/211.json"),
            r#"{"pid":"#,
        )
        .unwrap();
        let found = read_found(&root.dir);
        let ids: Vec<&str> = found.iter().map(|f| f.view.id.as_str()).collect();
        assert_eq!(ids, ["sess-ok"]);
    }

    /// The editor panel has no pane of its own even when its environment names one.
    #[test]
    fn the_editor_panel_is_never_given_a_pane() {
        let root = FakeRoot::new();
        let mut r = record(300, "sess-vscode");
        r["entrypoint"] = json!("claude-vscode");
        r["tmux"] = json!("main:@0.%0");
        root.registry(300, r);
        root.process(
            300,
            &["TMUX=/tmp/tmux-1000/default,1,0", "TMUX_PANE=%0"],
            &["claude"],
        );
        let found = read_found(&root.dir);
        assert_eq!(found[0].view.send, Some(SendVia::Socket));
        assert_eq!(found[0].pane, None);
    }

    /// The newest mode is found behind more than a window of tool results, which carry none,
    /// so a socket message to a session that entered bypass mode goes out as `bypass`.
    #[test]
    fn the_mode_is_found_before_the_window() {
        let root = FakeRoot::new();
        let mode =
            |m: &str| json!({"type": "permission-mode", "permissionMode": m, "sessionId": "s"});
        let result = json!({"type": "user", "timestamp": "2026-11-29T06:00:00Z",
            "message": {"role": "user", "content": [
                {"type": "tool_result", "tool_use_id": "t", "content": "z".repeat(50_000)}]}});
        let mut lines = vec![mode("default")];
        lines.extend(std::iter::repeat_n(result.clone(), 20));
        lines.push(mode("bypassPermissions"));
        // Lines of 50 KB over more than two windows, so a chunk boundary falls inside a line.
        lines.extend(std::iter::repeat_n(result, 110));
        let path = root.transcript("-long", "sess-long", &lines);
        assert!(std::fs::metadata(&path).unwrap().len() > 2 * FACTS_WINDOW + 50_000);
        let facts = transcript_facts(&path);
        assert_eq!(facts.mode.as_deref(), Some("bypassPermissions"));
        let frame = socket_frame("go", facts.mode.as_deref(), Priority::Next, "m");
        assert!(frame.contains(r#"from-mode=\"bypass\""#), "{frame}");

        // A transcript with no mode in it reads none, and is searched to its start.
        let none = root.transcript(
            "-long",
            "sess-none",
            &vec![
                json!({"type": "assistant", "message": {"content": [
                {"type": "text", "text": "y".repeat(50_000)}]}});
                60
            ],
        );
        assert_eq!(transcript_facts(&none).mode, None);
    }

    #[test]
    fn modes_from_the_command_line() {
        let args = |a: &[&str]| a.iter().map(|s| s.to_string()).collect::<Vec<_>>();
        assert_eq!(
            mode_from_args(&args(&["claude", "--dangerously-skip-permissions"])).as_deref(),
            Some("bypassPermissions")
        );
        assert_eq!(
            mode_from_args(&args(&["claude", "--permission-mode", "plan"])).as_deref(),
            Some("plan")
        );
        assert_eq!(
            mode_from_args(&args(&["claude", "--permission-mode=auto"])).as_deref(),
            Some("auto")
        );
        // The editor allows bypass without entering it.
        assert_eq!(
            mode_from_args(&args(&["claude", "--allow-dangerously-skip-permissions"])),
            None
        );
    }

    fn view(id: &str, status: SessionStatus, since: Option<i64>) -> Found {
        Found {
            view: AgentSession {
                id: id.into(),
                agent: AgentKind::Claude,
                name: None,
                title: None,
                cwd: None,
                entrypoint: None,
                status,
                waiting_for: None,
                since,
                started_at: None,
                last_said: None,
                tool: None,
                pending: None,
                permission_mode: None,
                send: None,
                keys: false,
                tmux: None,
            },
            transcript: None,
            socket: None,
            pane: None,
            call: None,
        }
    }

    #[test]
    fn busy_and_waiting_sort_first_then_newest() {
        let mut found = vec![
            view("idle-new", SessionStatus::Idle, Some(50)),
            view("busy-old", SessionStatus::Busy, Some(1)),
            view("idle-old", SessionStatus::Idle, Some(2)),
            view("waiting", SessionStatus::Waiting, Some(10)),
        ];
        sort_found(&mut found);
        let ids: Vec<&str> = found.iter().map(|f| f.view.id.as_str()).collect();
        assert_eq!(ids, vec!["waiting", "busy-old", "idle-new", "idle-old"]);
        assert_eq!(
            count(&found),
            SessionCounts {
                busy: 1,
                waiting: 1,
                idle: 2
            }
        );
    }

    #[test]
    fn a_session_is_found_by_a_unique_prefix_of_four() {
        let found = vec![
            view("abcd1234", SessionStatus::Idle, None),
            view("abce9999", SessionStatus::Idle, None),
        ];
        assert!(find(&found, "abcd").is_some());
        assert!(find(&found, "abc").is_none(), "too short");
        assert!(find(&found, "ab").is_none());
        assert!(find(&found, "abcd1234").is_some());
        let found = vec![
            view("abcd1", SessionStatus::Idle, None),
            view("abcd2", SessionStatus::Idle, None),
        ];
        assert!(find(&found, "abcd").is_none(), "ambiguous");
    }

    fn rec(kind: &str, text: &str) -> ledger::LedgerRecord {
        ledger::LedgerRecord {
            kind: kind.into(),
            text: text.into(),
            ts: "2026-11-29T06:00:00Z".into(),
            ..Default::default()
        }
    }

    #[test]
    fn records_are_clipped_and_results_keep_their_first_line() {
        let long = "x".repeat(500);
        let r = to_raw(rec("assistant", &long), &LineFacts::default(), None).unwrap();
        let short = r.project(false);
        assert_eq!(short.k, RecKind::Assistant);
        assert_eq!(short.x.chars().count(), CLIP);
        assert!(short.x.ends_with('…'));
        assert_eq!(r.project(true).x, long);
        assert_eq!(short.t, 1795932000);

        let result = to_raw(
            rec("toolResult", "ok 12 passed\nline two\nline three"),
            &LineFacts::default(),
            None,
        )
        .unwrap();
        assert_eq!(result.project(false).x, "ok 12 passed (+20 bytes)");
        assert_eq!(result.project(true).x, "ok 12 passed\nline two\nline three");
        let one = to_raw(rec("toolResult", "done"), &LineFacts::default(), None).unwrap();
        assert_eq!(one.project(false).x, "done");

        let mut tool = rec("toolUse", r#"{"command":"cargo test","description":"run"}"#);
        tool.tool = "Bash".into();
        tool.summary = "cargo test".into();
        let t = to_raw(tool, &LineFacts::default(), None)
            .unwrap()
            .project(false);
        assert_eq!(
            (t.k, t.x.as_str(), t.tool.as_deref()),
            (RecKind::Tool, "cargo test", Some("Bash"))
        );
    }

    #[test]
    fn meta_lines_drop_and_the_operator_is_marked() {
        let meta = LineFacts {
            is_meta: true,
            ..Default::default()
        };
        assert!(to_raw(rec("user", "skill text"), &meta, None).is_none());

        let human = LineFacts {
            origin: Some("human".into()),
            ..Default::default()
        };
        assert!(to_raw(rec("user", "go"), &human, None).unwrap().op);
        assert!(
            !to_raw(rec("user", "go"), &LineFacts::default(), None)
                .unwrap()
                .op
        );

        let peer = LineFacts {
            is_meta: true,
            origin: Some("peer".into()),
            body: Some(format!("{OPERATOR_PREFIX}continue please")),
            ..Default::default()
        };
        let r = to_raw(
            rec("user", "Another Claude session sent a message: ..."),
            &peer,
            None,
        )
        .unwrap();
        assert_eq!((r.text.as_str(), r.op), ("continue please", true));
        let other = LineFacts {
            body: Some("from a teammate".into()),
            ..peer
        };
        let r = to_raw(rec("user", "header"), &other, None).unwrap();
        assert_eq!((r.text.as_str(), r.op), ("from a teammate", false));
    }

    #[test]
    fn a_subagent_record_carries_its_label() {
        let mut r = rec("assistant", "found it");
        r.sidechain = true;
        let p = to_raw(r, &LineFacts::default(), Some("read:api"))
            .unwrap()
            .project(false);
        assert!(p.sc);
        assert_eq!(p.a.as_deref(), Some("read:api"));
        let main = to_raw(
            rec("assistant", "x"),
            &LineFacts::default(),
            Some("read:api"),
        )
        .unwrap();
        assert_eq!(main.a, None, "a main record has no label");
    }

    #[test]
    fn a_workflow_agent_is_labelled_from_its_meta_file() {
        let root = FakeRoot::new();
        let run = root.dir.join("s/subagents/workflows/run1");
        std::fs::create_dir_all(&run).unwrap();
        let agent = run.join("agent-ab824b01d258.jsonl");
        std::fs::write(&agent, "").unwrap();
        std::fs::write(
            run.join("agent-ab824b01d258.meta.json"),
            r#"{"description":"read:api"}"#,
        )
        .unwrap();
        assert_eq!(subagent_label(&agent), "read:api");
        let plain = root.dir.join("s/subagents/agent-1234567890.jsonl");
        std::fs::write(&plain, "").unwrap();
        assert_eq!(subagent_label(&plain), "12345678");
    }

    /// A newest line longer than the backfill window (a tool result that holds a screenshot)
    /// does not hide the records before it, and the cursor ends after it.
    #[test]
    fn a_backfill_reaches_back_past_one_very_long_line() {
        let root = FakeRoot::new();
        let text = |t: &str| json!({"type": "assistant", "timestamp": "2026-11-29T06:00:00Z", "message": {"content": [{"type": "text", "text": t}]}});
        let image = "A".repeat(BACKFILL_BYTES as usize + 4096);
        let shot = json!({"type": "user", "timestamp": "2026-11-29T06:00:01Z", "message": {"content": [{"type": "tool_result", "tool_use_id": "t1", "content": [{"type": "image", "source": {"type": "base64", "media_type": "image/jpeg", "data": image}}]}]}});
        let main = root.transcript("-w", "s1", &[text("before the screenshot"), shot]);
        let (recs, st) = backfill(&main);
        assert!(
            recs.iter()
                .any(|r| r.text.contains("before the screenshot")),
            "the record before the long line is backfilled: {recs:?}"
        );
        assert_eq!(st.offset, std::fs::metadata(&main).unwrap().len());
    }

    /// The tail reads the main transcript's new lines and every subagent tree, workflow agents
    /// included, and a subagent file that was there before the tail started is followed from
    /// its end.
    #[test]
    fn a_tail_round_reads_main_and_workflow_subagents() {
        let root = FakeRoot::new();
        let line = |text: &str| json!({"type": "assistant", "timestamp": "2026-11-29T06:00:00Z", "message": {"content": [{"type": "text", "text": text}]}});
        let main = root.transcript("-w", "s1", &[line("old")]);
        let (recs, st) = backfill(&main);
        assert_eq!(recs.len(), 1);
        let run = root
            .dir
            .join("home/rmng/.claude/projects/-w/s1/subagents/workflows/r1");
        std::fs::create_dir_all(&run).unwrap();
        std::fs::write(
            run.join("agent-before.jsonl"),
            format!("{}\n", line("history")),
        )
        .unwrap();
        let mut files = Files {
            main: Some((
                main.clone(),
                Cursor {
                    st,
                    sidechain: false,
                    agent: String::new(),
                    label: None,
                },
            )),
            subs: HashMap::new(),
            listed: false,
        };
        assert!(files.round().is_empty());
        let append = |p: &Path, text: &str| {
            use std::io::Write;
            let mut f = std::fs::OpenOptions::new()
                .append(true)
                .create(true)
                .open(p)
                .unwrap();
            writeln!(f, "{}", line(text)).unwrap();
        };
        append(&main, "new main");
        append(&run.join("agent-before.jsonl"), "more");
        append(&run.join("agent-after1234.jsonl"), "fresh");
        let got: Vec<(String, bool, Option<String>)> = files
            .round()
            .into_iter()
            .map(|r| (r.text, r.sc, r.a))
            .collect();
        assert_eq!(
            got,
            vec![
                ("new main".to_string(), false, None),
                ("fresh".to_string(), true, Some("after123".to_string())),
                ("more".to_string(), true, Some("before".to_string())),
            ]
        );
    }

    #[test]
    fn the_socket_frame_matches_the_session_mode() {
        let frame: Value = serde_json::from_str(&socket_frame(
            "go on",
            Some("bypassPermissions"),
            Priority::Next,
            "m1",
        ))
        .unwrap();
        assert_eq!(frame["type"], "user");
        assert_eq!(frame["msg_id"], "m1");
        assert_eq!(frame["priority"], "next");
        assert_eq!(frame["message"]["role"], "user");
        assert_eq!(
            frame["message"]["content"],
            "<cross-session-message from=\"rmng\" from-mode=\"bypass\">\n[From the operator, via RMNG] go on\n</cross-session-message>"
        );
        for mode in [Some("default"), Some("auto"), None] {
            let frame: Value =
                serde_json::from_str(&socket_frame("stop", mode, Priority::Now, "m2")).unwrap();
            assert_eq!(frame["priority"], "now");
            assert!(
                frame["message"]["content"]
                    .as_str()
                    .unwrap()
                    .contains("from-mode=\"prompting\"")
            );
        }
    }

    #[test]
    fn tmux_commands_name_the_pane_server() {
        let pane = Pane {
            socket: Some("/tmp/tmux-1000/probe".into()),
            target: "%3".into(),
        };
        assert_eq!(
            tmux_argv(&pane, &["send-keys", "-t", "%3", "Enter"]),
            vec![
                "tmux",
                "-S",
                "/tmp/tmux-1000/probe",
                "send-keys",
                "-t",
                "%3",
                "Enter"
            ]
        );
        let default = Pane {
            socket: None,
            target: "%0".into(),
        };
        assert_eq!(
            tmux_argv(&default, &["send-keys"]),
            vec!["tmux", "send-keys"]
        );
    }

    #[test]
    fn a_uuid_is_version_4() {
        let u = uuid_v4();
        assert_eq!(u.len(), 36);
        assert_eq!(&u[14..15], "4");
        assert_ne!(u, uuid_v4());
    }

    fn app_with(hosts: Vec<wire::RmngClone>) -> App {
        let app = App::test_app();
        app.store.mutate(|s| s.hosts = hosts);
        app
    }

    fn host(id: &str, archived: bool) -> wire::RmngClone {
        wire::RmngClone {
            id: id.into(),
            archived,
            managed: true,
            ..Default::default()
        }
    }

    #[tokio::test]
    async fn routes_404_an_unknown_clone_and_409_an_archived_one() {
        let app = app_with(vec![host("old", true)]);
        let e = list(State(app.clone()), AxPath("nope".into()))
            .await
            .unwrap_err();
        assert_eq!(e.0, StatusCode::NOT_FOUND);
        let e = list(State(app.clone()), AxPath("old".into()))
            .await
            .unwrap_err();
        assert_eq!(e.0, StatusCode::CONFLICT);
        let e = detail(
            State(app),
            AxPath(("old".into(), "s".into())),
            Query(TailQuery::default()),
        )
        .await
        .unwrap_err();
        assert_eq!(e.0, StatusCode::CONFLICT);
    }

    #[tokio::test]
    async fn message_and_keys_answer_400_404_and_409() {
        let root = FakeRoot::new();
        let mut r = record(400, "sess-ro");
        r["messagingSocketPath"] = Value::Null;
        root.registry(400, r);
        root.process(400, &[], &["claude"]);
        let app = app_with(vec![host("c", false)]);
        app.sessions.pin_root("c", &root.dir);

        let got = list(State(app.clone()), AxPath("c".into())).await.unwrap();
        assert_eq!(got.sessions.len(), 1);
        assert_eq!(got.sessions[0].send, None);

        let msg = |text: &str| {
            Json(SessionMessage {
                text: text.into(),
                priority: Priority::Next,
            })
        };
        let e = message(
            State(app.clone()),
            AxPath(("c".into(), "sess-ro".into())),
            msg("  "),
        )
        .await
        .unwrap_err();
        assert_eq!(e.0, StatusCode::BAD_REQUEST);
        let e = message(
            State(app.clone()),
            AxPath(("c".into(), "nope".into())),
            msg("hi"),
        )
        .await
        .unwrap_err();
        assert_eq!(e.0, StatusCode::NOT_FOUND);
        let e = message(
            State(app.clone()),
            AxPath(("c".into(), "sess-ro".into())),
            msg("hi"),
        )
        .await
        .unwrap_err();
        assert_eq!(e.0, StatusCode::CONFLICT);
        let e = keys(
            State(app.clone()),
            AxPath(("c".into(), "sess-ro".into())),
            Json(SessionKeys {
                keys: vec!["1".into()],
            }),
        )
        .await
        .unwrap_err();
        assert_eq!(e.0, StatusCode::CONFLICT);
        let e = keys(
            State(app),
            AxPath(("c".into(), "sess-ro".into())),
            Json(SessionKeys { keys: vec![] }),
        )
        .await
        .unwrap_err();
        assert_eq!(e.0, StatusCode::BAD_REQUEST);
    }

    #[tokio::test]
    async fn detail_backfills_the_newest_records() {
        let root = FakeRoot::new();
        root.registry(500, record(500, "sess-d"));
        root.process(500, &[], &["claude"]);
        let lines: Vec<Value> = (0..60)
            .map(|i| json!({"type": "assistant", "timestamp": "2026-11-29T06:00:00Z", "message": {"content": [{"type": "text", "text": format!("line {i}")}]}}))
            .collect();
        root.transcript("-work", "sess-d", &lines);
        let app = app_with(vec![host("c", false)]);
        app.sessions.pin_root("c", &root.dir);
        let q = TailQuery {
            tail: Some(3),
            full: None,
        };
        let d = detail(
            State(app.clone()),
            AxPath(("c".into(), "sess".into())),
            Query(q),
        )
        .await
        .unwrap();
        let texts: Vec<&str> = d.records.iter().map(|r| r.x.as_str()).collect();
        assert_eq!(texts, vec!["line 57", "line 58", "line 59"]);
        assert_eq!(
            app.sessions.counts("c"),
            Some(SessionCounts {
                busy: 0,
                waiting: 0,
                idle: 1
            })
        );
    }

    /// Two Bash calls in one message, written as Claude Code writes them, one line each. The
    /// first asks while the second is already in the transcript, and `pending.full` is the
    /// first, by the hook's tool use id.
    #[tokio::test]
    async fn detail_reads_the_full_input_of_the_call_that_asks() {
        let root = FakeRoot::new();
        let mut r = record(510, "sess-w");
        r["status"] = json!("waiting");
        r["waitingFor"] = json!("permission prompt");
        root.registry(510, r);
        root.process(510, &[], &["claude"]);
        let call = |id: &str, cmd: &str| json!({"type": "assistant", "timestamp": "2026-11-29T06:00:00Z", "message": {"content": [{"type": "tool_use", "id": id, "name": "Bash", "input": {"command": cmd}}]}});
        root.transcript(
            "-work",
            "sess-w",
            &[
                call("toolu_a", "rm -rf dist"),
                call("toolu_b", "npm run build"),
            ],
        );
        let hook = json!({"hook_event_name": "PreToolUse", "session_id": "sess-w", "cwd": "/work",
            "ts": 100.0, "tool_name": "Bash", "tool_use_id": "toolu_a",
            "tool_input": "{\"command\": \"rm -rf dist\"}"});
        let log = root.dir.join("home/rmng/.rmng");
        std::fs::create_dir_all(&log).unwrap();
        std::fs::write(log.join("agent-events.jsonl"), format!("{hook}\n")).unwrap();
        let app = app_with(vec![host("c", false)]);
        app.sessions.pin_root("c", &root.dir);
        let d = detail_of(&app, "c", "sess-w", 0, false).await.unwrap();
        let p = d.session.pending.expect("pending");
        assert_eq!(p.input.as_deref(), Some("rm -rf dist"));
        assert_eq!(p.full.as_deref(), Some(r#"{"command":"rm -rf dist"}"#));
    }

    /// A slow read of the open call's whole input gives up after [`PENDING_READ_TIMEOUT`], well
    /// before [`READ_TIMEOUT`], and leaves `pending.full` unset.
    #[tokio::test]
    async fn a_slow_full_input_read_gives_up_early() {
        let root = FakeRoot::new();
        let mut r = record(511, "sess-w");
        r["status"] = json!("waiting");
        r["waitingFor"] = json!("permission prompt");
        root.registry(511, r);
        root.process(511, &[], &["claude"]);
        root.transcript(
            "-work",
            "sess-w",
            &[json!({"type": "assistant", "timestamp": "2026-11-29T06:00:00Z", "message": {"content": [
                {"type": "tool_use", "id": "toolu_a", "name": "Bash", "input": {"command": "rm -rf dist"}}]}})],
        );
        let hook = json!({"hook_event_name": "PreToolUse", "session_id": "sess-w", "cwd": "/work",
            "ts": 100.0, "tool_name": "Bash", "tool_use_id": "toolu_a",
            "tool_input": "{\"command\": \"rm -rf dist\"}"});
        let log = root.dir.join("home/rmng/.rmng");
        std::fs::create_dir_all(&log).unwrap();
        std::fs::write(log.join("agent-events.jsonl"), format!("{hook}\n")).unwrap();
        let app = app_with(vec![host("c", false)]);
        app.sessions.pin_root("c", &root.dir);
        // Every backfill takes past PENDING_READ_TIMEOUT and well within READ_TIMEOUT.
        app.sessions.knobs().stall =
            Some(
                Arc::new(|| std::thread::sleep(PENDING_READ_TIMEOUT + Duration::from_millis(300)))
                    as Arc<dyn Fn() + Send + Sync>,
            );
        let d = detail_of(&app, "c", "sess-w", 0, false).await.unwrap();
        let p = d.session.pending.expect("pending");
        assert_eq!(p.input.as_deref(), Some("rm -rf dist"));
        assert_eq!(p.full, None);
    }

    /// A question that arrives during a Talk call: the tail's view has only the hook's cut
    /// input, and the spoken note gets every option from `pending.full`.
    #[tokio::test]
    async fn a_mid_call_question_note_reads_the_whole_question() {
        let root = FakeRoot::new();
        let mut r = record(520, "sess-q");
        r["status"] = json!("waiting");
        r["waitingFor"] = json!("input needed");
        root.registry(520, r);
        root.process(520, &[], &["claude"]);
        let input = json!({"questions": [{"question": "Which database?", "header": "DB",
            "multiSelect": false, "options": [
                {"label": "Postgres", "description": "x".repeat(300)},
                {"label": "SQLite", "description": "One file"}]}]});
        root.transcript(
            "-work",
            "sess-q",
            &[json!({"type": "assistant", "timestamp": "2026-11-29T06:00:00Z", "message": {"content": [
                {"type": "tool_use", "id": "toolu_q", "name": "AskUserQuestion", "input": input}]}})],
        );
        let cut: String = input.to_string().chars().take(400).collect();
        let hook = json!({"hook_event_name": "PreToolUse", "session_id": "sess-q", "cwd": "/work",
            "ts": 100.0, "tool_name": "AskUserQuestion", "tool_use_id": "toolu_q",
            "tool_input": cut});
        let log = root.dir.join("home/rmng/.rmng");
        std::fs::create_dir_all(&log).unwrap();
        std::fs::write(log.join("agent-events.jsonl"), format!("{hook}\n")).unwrap();
        let app = app_with(vec![host("c", false)]);
        app.sessions.pin_root("c", &root.dir);
        let (_, found) = session_of(&app, "c", "sess-q").await.unwrap();
        let mut now = found.view;
        assert_eq!(now.pending.as_ref().unwrap().full, None);
        let mut before = now.clone();
        before.status = SessionStatus::Busy;
        before.pending = None;
        assert!(crate::voice_prompt::asks_anew(&before, &now));
        crate::voice::with_full(&app, "c", &mut now).await;
        let note = crate::voice_prompt::session_note(&before, &now).unwrap();
        assert!(
            note.text.contains("Option 2, SQLite: One file"),
            "{}",
            note.text
        );
    }

    /// The stream opens with the backfill, then sends each appended record as a `record`
    /// event, and a session that leaves the registry ends it with `gone`.
    #[tokio::test]
    async fn the_event_stream_backfills_then_follows_then_ends() {
        use axum::response::IntoResponse;
        use futures::StreamExt;
        let root = FakeRoot::new();
        root.registry(600, record(600, "sess-e"));
        root.process(600, &[], &["claude"]);
        let line = |text: &str| json!({"type": "assistant", "timestamp": "2026-11-29T06:00:00Z", "message": {"content": [{"type": "text", "text": text}]}});
        let main = root.transcript("-work", "sess-e", &[line("before")]);
        let app = app_with(vec![host("c", false)]);
        app.sessions.pin_root("c", &root.dir);

        let sse = events(
            State(app.clone()),
            AxPath(("c".into(), "sess-e".into())),
            Query(TailQuery::default()),
        )
        .await
        .unwrap();
        let mut body = sse.into_response().into_body().into_data_stream();
        async fn chunk(body: &mut axum::body::BodyDataStream) -> String {
            let got = tokio::time::timeout(Duration::from_secs(10), body.next()).await;
            String::from_utf8_lossy(&got.unwrap().unwrap().unwrap()).into_owned()
        }
        let first = chunk(&mut body).await;
        assert!(
            first.starts_with("data: ") && first.contains("\"before\""),
            "{first}"
        );

        {
            use std::io::Write;
            let mut f = std::fs::OpenOptions::new()
                .append(true)
                .open(&main)
                .unwrap();
            writeln!(f, "{}", line("after")).unwrap();
        }
        let mut got = String::new();
        while !got.contains("event: record") {
            got = chunk(&mut body).await;
        }
        assert!(got.contains("\"x\":\"after\""), "{got}");

        std::fs::remove_file(root.dir.join("home/rmng/.claude/sessions/600.json")).unwrap();
        let mut got = String::new();
        while !got.contains("event: gone") {
            got = chunk(&mut body).await;
        }
    }

    // -----------------------------------------------------------------------------------
    // Reads that cannot see the clone, stalled reads, and the reads a tailer makes
    // -----------------------------------------------------------------------------------

    /// A registry field the judge never decides on, of a type it did not have before, reads as
    /// absent rather than turning the whole record unreadable.
    #[test]
    fn a_registry_field_of_an_unexpected_type_reads_as_absent() {
        let mut r = record(5, "s1");
        r["peerProtocol"] = json!("2");
        r["startedAt"] = json!(1.5e12);
        r["tmux"] = json!({"pane": "%0"});
        let s: stuck::Session = serde_json::from_value(r).unwrap();
        assert_eq!(s.status.as_deref(), Some("idle"));
        assert_eq!(s.session_id, "s1");
        assert_eq!((s.peer_protocol, s.started_at, s.tmux), (None, None, None));
        assert_eq!(s.cwd.as_deref(), Some("/work"));
    }

    #[tokio::test]
    async fn a_read_that_cannot_see_the_clone_answers_503_not_an_empty_list() {
        let app = app_with(vec![host("c", false), host("d", false)]);
        app.sessions.pin_sight("c", Sight::Blind);
        let e = list(State(app.clone()), AxPath("c".into()))
            .await
            .unwrap_err();
        assert_eq!(e.0, StatusCode::SERVICE_UNAVAILABLE);
        assert!(e.1.contains("could not read"), "{}", e.1);
        let e = detail(
            State(app.clone()),
            AxPath(("c".into(), "sess".into())),
            Query(TailQuery::default()),
        )
        .await
        .unwrap_err();
        assert_eq!(e.0, StatusCode::SERVICE_UNAVAILABLE);
        assert_eq!(app.sessions.counts("c"), None);
        // A stopped container has no sessions, which is an answer.
        app.sessions.pin_sight("d", Sight::Stopped);
        let got = list(State(app.clone()), AxPath("d".into())).await.unwrap();
        assert!(got.sessions.is_empty());
    }

    /// A read past its timeout keeps running, and no second read of the clone starts beside it
    /// until it returns.
    #[tokio::test]
    async fn a_read_that_stalls_is_not_started_again_beside_itself() {
        use std::sync::atomic::AtomicUsize;
        let app = app_with(vec![host("c", false)]);
        app.sessions.pin_root("c", Path::new("/nonexistent"));
        let calls = Arc::new(AtomicUsize::new(0));
        let release = Arc::new(AtomicBool::new(false));
        {
            let (calls, release) = (calls.clone(), release.clone());
            let mut k = app.sessions.knobs();
            k.read_timeout = Some(Duration::from_millis(100));
            k.reader = Some(Arc::new(move |_: &Path| {
                calls.fetch_add(1, Ordering::SeqCst);
                while !release.load(Ordering::SeqCst) {
                    std::thread::sleep(Duration::from_millis(10));
                }
                Vec::new()
            }));
        }
        assert!(app.sessions.read(&app, "c", Duration::ZERO).await.blind);
        for _ in 0..3 {
            assert!(app.sessions.read(&app, "c", Duration::ZERO).await.blind);
        }
        assert_eq!(
            calls.load(Ordering::SeqCst),
            1,
            "one thread, however many asked"
        );
        release.store(true, Ordering::SeqCst);
        let mut seen = false;
        for _ in 0..100 {
            tokio::time::sleep(Duration::from_millis(20)).await;
            if !app.sessions.read(&app, "c", Duration::ZERO).await.blind {
                seen = true;
                break;
            }
        }
        assert!(
            seen,
            "the clone is read again once the stalled read returned"
        );
        assert_eq!(calls.load(Ordering::SeqCst), 2);
    }

    /// Whether `rx` hears its session end within `secs`.
    async fn ends(rx: &mut broadcast::Receiver<TailEvent>, secs: u64) -> bool {
        let end = tokio::time::Instant::now() + Duration::from_secs(secs);
        loop {
            match tokio::time::timeout_at(end, rx.recv()).await {
                Ok(Ok(TailEvent::Gone)) | Ok(Err(broadcast::error::RecvError::Closed)) => {
                    return true;
                }
                Ok(_) => continue,
                Err(_) => return false,
            }
        }
    }

    /// Reads that cannot see the clone say nothing about the session, so the stream stays
    /// open. A container that stopped ends it.
    #[tokio::test]
    async fn a_read_that_cannot_see_the_clone_does_not_end_the_stream() {
        let root = FakeRoot::new();
        root.registry(700, record(700, "sess-b"));
        root.process(700, &[], &["claude"]);
        let app = app_with(vec![host("c", false)]);
        app.sessions.pin_root("c", &root.dir);
        app.sessions.knobs().view_every = Some(Duration::from_millis(100));
        let (_, found) = session_of(&app, "c", "sess-b").await.unwrap();
        let (_, _, mut rx) = subscribe(&app, "c", &found).await.unwrap();
        app.sessions.pin_sight("c", Sight::Blind);
        assert!(
            !ends(&mut rx, 4).await,
            "a blind read is not the session ending"
        );
        app.sessions.pin_sight("c", Sight::Stopped);
        assert!(
            ends(&mut rx, 10).await,
            "a stopped container ends the stream"
        );
    }

    /// A tailer judges its session by a read up to [`TAIL_VIEW_EVERY`] old, so an open stream
    /// does not read the whole clone every second.
    #[tokio::test]
    async fn the_tailer_judges_its_session_every_few_seconds() {
        use std::sync::atomic::AtomicUsize;
        let root = FakeRoot::new();
        root.registry(710, record(710, "sess-v"));
        root.process(710, &[], &["claude"]);
        let app = app_with(vec![host("c", false)]);
        app.sessions.pin_root("c", &root.dir);
        let calls = Arc::new(AtomicUsize::new(0));
        {
            let calls = calls.clone();
            app.sessions.knobs().reader = Some(Arc::new(move |r: &Path| {
                calls.fetch_add(1, Ordering::SeqCst);
                read_found(r)
            }));
        }
        let (_, found) = session_of(&app, "c", "sess-v").await.unwrap();
        let (_, _, _rx) = subscribe(&app, "c", &found).await.unwrap();
        tokio::time::sleep(Duration::from_millis(2500)).await;
        assert_eq!(calls.load(Ordering::SeqCst), 1, "only the route's read");
    }

    /// A backfill or tail round that stalls (a wedged mount inside the clone) holds no runtime
    /// thread. The routes answer 503 after the read timeout, and a tailer whose round is
    /// parked starts no second round and still stops when its last subscriber leaves.
    #[tokio::test]
    async fn a_stalled_tail_read_answers_503_and_its_tailer_still_stops() {
        use std::sync::atomic::AtomicUsize;
        /// Lets every stalled read return however the test ends, so the runtime can shut down.
        struct Release(Vec<Arc<AtomicBool>>);
        impl Drop for Release {
            fn drop(&mut self) {
                self.0.iter().for_each(|r| r.store(true, Ordering::SeqCst));
            }
        }
        let stall = |calls: &Arc<AtomicUsize>, release: &Arc<AtomicBool>| {
            let (calls, release) = (calls.clone(), release.clone());
            Some(Arc::new(move || {
                calls.fetch_add(1, Ordering::SeqCst);
                while !release.load(Ordering::SeqCst) {
                    std::thread::sleep(Duration::from_millis(10));
                }
            }) as Arc<dyn Fn() + Send + Sync>)
        };
        let root = FakeRoot::new();
        root.registry(730, record(730, "sess-w"));
        root.process(730, &[], &["claude"]);
        root.transcript(
            "-work",
            "sess-w",
            &[
                json!({"type": "assistant", "timestamp": "2026-11-29T06:00:01Z",
                     "message": {"content": [{"type": "text", "text": "Ready."}]}}),
            ],
        );
        let app = app_with(vec![host("c", false)]);
        app.sessions.pin_root("c", &root.dir);
        let (backfills, rounds) = (Arc::new(AtomicUsize::new(0)), Arc::new(AtomicUsize::new(0)));
        let (backfilled, rounded) = (
            Arc::new(AtomicBool::new(false)),
            Arc::new(AtomicBool::new(false)),
        );
        let _release = Release(vec![backfilled.clone(), rounded.clone()]);
        {
            let mut k = app.sessions.knobs();
            k.read_timeout = Some(Duration::from_millis(200));
            k.view_every = Some(Duration::from_millis(100));
            k.stall = stall(&backfills, &backfilled);
        }
        let e = detail(
            State(app.clone()),
            AxPath(("c".into(), "sess-w".into())),
            Query(TailQuery::default()),
        )
        .await
        .unwrap_err();
        assert_eq!(e.0, StatusCode::SERVICE_UNAVAILABLE);
        let (_, found) = session_of(&app, "c", "sess-w").await.unwrap();
        let e = subscribe(&app, "c", &found).await.unwrap_err();
        assert_eq!(e.0, StatusCode::SERVICE_UNAVAILABLE);
        assert_eq!(backfills.load(Ordering::SeqCst), 2);

        backfilled.store(true, Ordering::SeqCst);
        app.sessions.knobs().stall = None;
        let (recs, _, rx) = subscribe(&app, "c", &found).await.unwrap();
        assert_eq!(recs.len(), 1);
        app.sessions.knobs().stall = stall(&rounds, &rounded);
        let key = ("c".to_string(), "sess-w".to_string());
        tokio::time::sleep(Duration::from_millis(2500)).await;
        assert_eq!(
            rounds.load(Ordering::SeqCst),
            1,
            "no round beside the parked one"
        );
        assert!(app.sessions.tails.lock().unwrap().contains_key(&key));
        drop(rx);
        let mut stopped = false;
        for _ in 0..50 {
            tokio::time::sleep(Duration::from_millis(100)).await;
            if !app.sessions.tails.lock().unwrap().contains_key(&key) {
                stopped = true;
                break;
            }
        }
        assert!(stopped, "the tailer stops with its round still parked");
    }

    /// A clone whose sessions are all idle is read without the walk of its transcript trees,
    /// and reads the same.
    #[test]
    fn an_idle_clone_is_read_without_walking_its_transcripts() {
        let root = FakeRoot::new();
        root.registry(800, record(800, "sess-idle"));
        root.process(800, &[], &["claude"]);
        root.transcript(
            "-work",
            "sess-idle",
            &[
                json!({"type": "assistant", "timestamp": "2026-11-29T06:00:01Z",
                       "message": {"content": [{"type": "text", "text": "Ready."}]}}),
                json!({"type": "ai-title", "aiTitle": "Idle work", "sessionId": "sess-idle"}),
            ],
        );
        let walks = || FULL_READS.with(std::cell::Cell::get);
        let before = walks();
        let found = read_found(&root.dir);
        assert_eq!(walks(), before, "no walk");
        assert_eq!(found[0].view.title.as_deref(), Some("Idle work"));
        assert_eq!(found[0].view.last_said.as_deref(), Some("Ready."));
        assert!(found[0].transcript.is_some());
        let mut busy = record(800, "sess-idle");
        busy["status"] = json!("busy");
        root.registry(800, busy);
        assert_eq!(read_found(&root.dir)[0].view.status, SessionStatus::Busy);
        assert_eq!(walks(), before + 1, "a busy session gets the whole read");
    }

    /// Two live processes on one session id, such as a resumed session still open in another
    /// pane, list as one session: the waiting one, which is the one `find` addresses.
    #[test]
    fn two_processes_on_one_session_id_list_once() {
        let root = FakeRoot::new();
        let mut idle = record(810, "sess-shared");
        idle["statusUpdatedAt"] = json!(9000);
        root.registry(810, idle);
        root.process(810, &[], &["claude"]);
        let mut waiting = record(811, "sess-shared");
        waiting["status"] = json!("waiting");
        waiting["waitingFor"] = json!("permission prompt");
        root.registry(811, waiting);
        root.process(811, &[], &["claude"]);
        let found = read_found(&root.dir);
        assert_eq!(found.len(), 1);
        assert_eq!(found[0].view.status, SessionStatus::Waiting);
        assert_eq!(
            found[0].socket.as_deref(),
            Some("/run/user/1000/cc-socks/811.sock")
        );
        let c = count(&found);
        assert_eq!((c.waiting, c.idle), (1, 0));
        assert!(find(&found, "sess").is_some(), "a prefix is not ambiguous");
    }

    // -----------------------------------------------------------------------------------
    // Which pane a session owns, and its transcript
    // -----------------------------------------------------------------------------------

    /// The pane in a process's environment is its own only while the process is in the
    /// foreground of the pane's terminal.
    #[test]
    fn a_pane_is_taken_only_by_the_terminal_s_foreground() {
        let root = FakeRoot::new();
        for (pid, fg) in [(900, Fg::Yes), (901, Fg::Background), (902, Fg::NoTerminal)] {
            let mut r = record(pid, &format!("sess-{pid}"));
            r["tmux"] = json!("w:@0.%1");
            root.registry(pid, r);
            root.process_as(
                pid,
                1,
                fg,
                &["TMUX=/tmp/tmux-1000/default,9,0", "TMUX_PANE=%1"],
                &["claude"],
            );
        }
        let found = read_found(&root.dir);
        let of = |sid: &str| found.iter().find(|f| f.view.id == sid).unwrap();
        assert_eq!(of("sess-900").view.send, Some(SendVia::Tmux));
        for stopped in ["sess-901", "sess-902"] {
            assert_eq!(of(stopped).pane, None, "{stopped}");
            assert_eq!(of(stopped).view.send, Some(SendVia::Socket), "{stopped}");
            assert!(!of(stopped).view.keys, "{stopped}");
        }
    }

    /// `codex exec` holds a rollout open like the interactive UI, and inherits the pane of
    /// whatever ran it.
    #[test]
    fn codex_exec_is_never_given_the_pane_it_inherited() {
        let root = FakeRoot::new();
        root.tmux_server(50);
        let codex = |pid: i64, cmd: &[&str]| {
            root.process_as(
                pid,
                50,
                Fg::Yes,
                &["TMUX=/tmp/tmux-1000/default,50,0", "TMUX_PANE=%2"],
                cmd,
            );
            stuck::Session {
                pid,
                ..Default::default()
            }
        };
        let ui = codex(60, &["codex", "--model", "gpt-5", "fix the build"]);
        assert_eq!(
            find_pane(&root.dir, AgentKind::Codex, &ui),
            Some(Pane {
                socket: Some("/tmp/tmux-1000/default".into()),
                target: "%2".into()
            })
        );
        for cmd in [
            &["codex", "exec", "fix it"][..],
            &["codex", "-c", "model=\"o3\"", "e", "go"],
            &["/usr/lib/codex/codex", "review"],
        ] {
            let s = codex(61, cmd);
            assert_eq!(find_pane(&root.dir, AgentKind::Codex, &s), None, "{cmd:?}");
        }
        let words = |w: &[&str]| w.iter().map(|s| s.to_string()).collect::<Vec<_>>();
        assert!(codex_interactive(&words(&["codex", "resume", "--last"])));
        assert!(codex_interactive(&words(&["codex", "--", "exec"])));
        assert!(codex_interactive(&words(&["codex"])));
    }

    /// A Claude Code run from another session's shell tool shares that session's pane in its
    /// environment, and the pane is the other session's.
    #[test]
    fn a_session_another_session_started_takes_no_pane() {
        let root = FakeRoot::new();
        let env = ["TMUX=/tmp/tmux-1000/default,9,0", "TMUX_PANE=%0"];
        root.registry(1000, record(1000, "sess-parent"));
        root.process(1000, &env, &["claude"]);
        root.process_as(1001, 1000, Fg::Yes, &env, &["bash"]);
        root.registry(1002, record(1002, "sess-child"));
        root.process_as(1002, 1001, Fg::Yes, &env, &["claude"]);
        let found = read_found(&root.dir);
        let of = |sid: &str| found.iter().find(|f| f.view.id == sid).unwrap();
        assert!(of("sess-parent").pane.is_some());
        assert_eq!(of("sess-child").pane, None);
        assert_eq!(of("sess-child").view.send, Some(SendVia::Socket));
    }

    /// Claude Code turns every character outside `[A-Za-z0-9]` into `-`, and cuts a long name.
    #[test]
    fn the_transcript_is_found_by_claude_code_s_own_project_name() {
        let root = FakeRoot::new();
        let path = root.transcript("-home-rmng-my-app--x", "s1", &[]);
        let mut s = stuck::Session {
            session_id: "s1".into(),
            cwd: Some("/home/rmng/my_app/ x".into()),
            ..Default::default()
        };
        assert_eq!(claude_transcript(&root.dir, &s), Some(path));
        // One `-` per UTF-16 unit, as JavaScript counts: the emoji is two.
        assert_eq!(project_slug("/a\u{1F600}\u{e9}"), "-a---");
        let cwd = format!("/{}", "d".repeat(250));
        let cut = format!("{}-1x2y3z", &project_slug(&cwd)[..PROJECT_SLUG_MAX]);
        root.transcript(&format!("{}-other", &project_slug(&cwd)[..150]), "s2", &[]);
        let long = root.transcript(&cut, "s2", &[]);
        s.session_id = "s2".into();
        s.cwd = Some(cwd);
        assert_eq!(claude_transcript(&root.dir, &s), Some(long));
    }

    // -----------------------------------------------------------------------------------
    // What a record and a tool call show
    // -----------------------------------------------------------------------------------

    /// A result's `(+N bytes)` counts the result, not the ledger's two ends of it.
    #[test]
    fn a_long_result_counts_its_real_size() {
        let out = format!("running 400 tests\n{}", "test ok\n".repeat(200_000));
        let line =
            json!({"type": "user", "timestamp": "2026-11-29T06:00:00Z", "message": {"content": [
            {"type": "tool_result", "tool_use_id": "t", "content": out}]}})
            .to_string();
        let recs = distill_bytes(line.as_bytes(), &mut FileState::default(), false, "", None);
        assert_eq!(
            recs[0].project(false).x,
            format!("running 400 tests (+{} bytes)", out.len() - 17)
        );
    }

    /// A tool call shows its path or pattern even when its input is long, and a waiting
    /// session's pending call shows its command rather than its input JSON.
    #[test]
    fn a_tool_call_shows_its_command_or_path() {
        let big = "z".repeat(5_000);
        let line = json!({"type": "assistant", "timestamp": "2026-11-29T06:00:00Z", "message": {"content": [
            {"type": "tool_use", "id": "w", "name": "Write", "input": {"file_path": "/w/big.rs", "content": big}},
            {"type": "tool_use", "id": "g", "name": "Grep", "input": {"path": "/w/src", "pattern": "fn main"}}]}})
        .to_string();
        let recs = distill_bytes(line.as_bytes(), &mut FileState::default(), false, "", None);
        let shown: Vec<String> = recs.iter().map(|r| r.project(false).x).collect();
        assert_eq!(shown, ["/w/big.rs", "fn main"]);

        let mut s = stuck::Session {
            session_id: "s".into(),
            status: Some("waiting".into()),
            ..Default::default()
        };
        let view = json!({
            "in_flight_tool_calls": [{"by": "main agent", "tool": "Bash",
                "input": "{\"command\": \"git push --force-with-lease\", \"description\": \"pu"}],
            "session": {},
        });
        let got = project_session(AgentKind::Claude, &s, &view, Projected::default());
        assert_eq!(
            got.pending.unwrap().input.as_deref(),
            Some("git push --force-with-lease")
        );
        s.status = Some("busy".into());
        let got = project_session(AgentKind::Claude, &s, &view, Projected::default());
        assert_eq!(
            got.tool.unwrap().input.as_deref(),
            Some("git push --force-with-lease")
        );
    }

    /// `pending.full` is the open call of the pending tool, whole: every question and every
    /// option description, which the hook's 400 characters cut off.
    #[test]
    fn the_full_pending_input_is_the_open_call_of_its_tool() {
        let ask = |id: &str, q: &str| {
            json!({"type": "assistant", "message": {"content": [
                {"type": "text", "text": "One question first."},
                {"type": "tool_use", "id": id, "name": "AskUserQuestion", "input": {"questions": [
                    {"question": q, "header": "DB", "multiSelect": false, "options": [
                        {"label": "Postgres", "description": "x".repeat(300)},
                        {"label": "SQLite", "description": "Single file"}]},
                    {"question": "Second?", "options": [{"label": "Yes"}, {"label": "No"}]}]}}]}})
            .to_string()
        };
        let other = json!({"type": "assistant", "message": {"content": [
            {"type": "tool_use", "id": "b", "name": "Bash", "input": {"command": "ls"}}]}})
        .to_string();
        // The window's first line is cut and does not parse.
        let text = format!(
            "e\":1}}\n{}\n{}\n{}\n",
            ask("t1", "Old?"),
            ask("t2", "Which database?"),
            other
        );
        let got = open_call_input(&text, "AskUserQuestion", Some("t2"), None).unwrap();
        let v: Value = serde_json::from_str(&got).unwrap();
        assert_eq!(v["questions"][0]["question"], "Which database?");
        assert_eq!(v["questions"][1]["options"][1]["label"], "No");
        assert_eq!(
            v["questions"][0]["options"][0]["description"]
                .as_str()
                .unwrap()
                .len(),
            300
        );
        let old = open_call_input(&text, "AskUserQuestion", Some("t1"), None).unwrap();
        assert!(old.contains("Old?"));
        assert_eq!(
            open_call_input(&text, "Bash", Some("b"), None).as_deref(),
            Some(r#"{"command":"ls"}"#)
        );
        assert_eq!(open_call_input(&text, "Write", Some("b"), None), None);
        // A question has no headline, so without the id nothing says which call is open.
        assert_eq!(
            open_call_input(&text, "AskUserQuestion", None, Some("{\"questions\": [")),
            None
        );

        let huge = json!({"type": "assistant", "message": {"content": [
            {"type": "tool_use", "id": "w", "name": "Write", "input": {"content": "é".repeat(20_000)}}]}})
        .to_string();
        let got = open_call_input(&huge, "Write", Some("w"), None).unwrap();
        assert!(got.len() <= PENDING_FULL_MAX);
        assert!(got.ends_with('…'));
    }

    /// One message with two Bash calls: the first runs and asks while the second is already
    /// in the transcript. `pending.full` is the first, never the newest.
    #[test]
    fn the_full_pending_input_is_never_a_later_call_of_the_same_tool() {
        let text = json!({"type": "assistant", "message": {"content": [
            {"type": "tool_use", "id": "toolu_a", "name": "Bash", "input": {"command": "rm -rf dist"}},
            {"type": "tool_use", "id": "toolu_b", "name": "Bash", "input": {"command": "npm run build"}}]}})
        .to_string();
        let rm = Some(r#"{"command":"rm -rf dist"}"#);
        assert_eq!(
            open_call_input(&text, "Bash", Some("toolu_a"), None).as_deref(),
            rm
        );
        // Without the id, the hook's headline picks the call, cut short or not.
        assert_eq!(
            open_call_input(&text, "Bash", None, Some("rm -rf dist")).as_deref(),
            rm
        );
        assert_eq!(
            open_call_input(&text, "Bash", None, Some("rm -rf d…")).as_deref(),
            rm
        );
        // A call the window does not hold, or no way to tell, leaves `full` unset.
        assert_eq!(open_call_input(&text, "Bash", Some("toolu_z"), None), None);
        assert_eq!(
            open_call_input(&text, "Bash", None, Some("git status")),
            None
        );
        assert_eq!(open_call_input(&text, "Bash", None, None), None);
    }

    // -----------------------------------------------------------------------------------
    // Delivery
    // -----------------------------------------------------------------------------------

    /// The command lines a [`Runner::Record`] kept since it was last asked.
    fn ran(r: &Runner<'_>) -> Vec<Vec<String>> {
        match r {
            Runner::Record(m) => std::mem::take(&mut *m.lock().unwrap()),
            _ => unreachable!("not a recording runner"),
        }
    }

    fn argv(a: &[&str]) -> Vec<String> {
        a.iter().map(|s| s.to_string()).collect()
    }

    /// A session at status `status`, in pane `%3` of the default server, with `socket`.
    fn at_pane(status: SessionStatus, socket: Option<&str>) -> Found {
        let mut f = view("sess-p", status, None);
        f.view.waiting_for = (status == SessionStatus::Waiting).then(|| "permission prompt".into());
        f.view.send = Some(SendVia::Tmux);
        f.view.keys = true;
        f.pane = Some(Pane {
            socket: None,
            target: "%3".into(),
        });
        f.socket = socket.map(str::to_string);
        f
    }

    /// Typed into a pane with a dialog open, the text would answer the dialog, so a `waiting`
    /// session gets it on its socket, or not at all, unless the caller interrupts.
    #[tokio::test]
    async fn a_session_with_a_dialog_open_is_not_typed_into() {
        use std::io::Read;
        let runner = Runner::Record(Mutex::default());
        let root = FakeRoot::new();
        let waiting = at_pane(SessionStatus::Waiting, None);
        let e = deliver(&runner, &root.dir, &waiting, "stop", Priority::Next)
            .await
            .unwrap_err();
        assert_eq!(e.0, StatusCode::CONFLICT);
        assert!(e.1.contains("dialog open (permission prompt)"), "{}", e.1);
        assert!(ran(&runner).is_empty(), "nothing typed");

        std::fs::create_dir_all(root.dir.join("run")).unwrap();
        let listener = std::os::unix::net::UnixListener::bind(root.dir.join("run/w.sock")).unwrap();
        let with_socket = at_pane(SessionStatus::Waiting, Some("/run/w.sock"));
        let via = deliver(&runner, &root.dir, &with_socket, "stop", Priority::Next)
            .await
            .unwrap();
        assert_eq!(via, SendVia::Socket);
        let mut got = String::new();
        listener
            .accept()
            .unwrap()
            .0
            .read_to_string(&mut got)
            .unwrap();
        assert!(got.contains("[From the operator, via RMNG] stop"), "{got}");
        assert!(ran(&runner).is_empty(), "the dialog is left open");

        let via = deliver(&runner, &root.dir, &waiting, "stop", Priority::Now)
            .await
            .unwrap();
        assert_eq!(via, SendVia::Tmux);
        assert_eq!(
            ran(&runner),
            vec![
                argv(&["tmux", "copy-mode", "-q", "-t", "%3"]),
                argv(&["tmux", "send-keys", "-t", "%3", "Escape"]),
                argv(&["tmux", "send-keys", "-t", "%3", "-l", "--", "stop"]),
                argv(&["tmux", "send-keys", "-t", "%3", "Enter"]),
            ]
        );
    }

    /// Codex never reads `waiting`. A Codex with a tool call open may be at its approval
    /// prompt, where typed text picks an option, so only priority `now` types into it.
    #[tokio::test]
    async fn a_codex_with_a_tool_call_open_is_not_typed_into() {
        let runner = Runner::Record(Mutex::default());
        let root = FakeRoot::new();
        let mut codex = at_pane(SessionStatus::Busy, None);
        codex.view.agent = AgentKind::Codex;
        codex.view.tool = Some(SessionTool {
            name: "shell".into(),
            input: Some("rm -rf build".into()),
            running_for_seconds: 4,
        });
        let e = deliver(&runner, &root.dir, &codex, "stop", Priority::Next)
            .await
            .unwrap_err();
        assert_eq!(e.0, StatusCode::CONFLICT);
        assert!(e.1.contains("approval prompt"), "{}", e.1);
        assert!(ran(&runner).is_empty(), "nothing typed");

        let via = deliver(&runner, &root.dir, &codex, "stop", Priority::Now)
            .await
            .unwrap();
        assert_eq!(via, SendVia::Tmux);
        assert_eq!(
            ran(&runner),
            vec![
                argv(&["tmux", "copy-mode", "-q", "-t", "%3"]),
                argv(&["tmux", "send-keys", "-t", "%3", "Escape"]),
                argv(&["tmux", "send-keys", "-t", "%3", "-l", "--", "stop"]),
                argv(&["tmux", "send-keys", "-t", "%3", "Enter"]),
            ]
        );

        // Between calls, a Codex takes the text as typed, and so does a Claude Code in a tool.
        codex.view.tool = None;
        deliver(&runner, &root.dir, &codex, "go on", Priority::Next)
            .await
            .unwrap();
        assert_eq!(ran(&runner).len(), 3);
        let mut claude = at_pane(SessionStatus::Busy, None);
        claude.view.tool = Some(SessionTool {
            name: "Bash".into(),
            input: None,
            running_for_seconds: 4,
        });
        deliver(&runner, &root.dir, &claude, "go on", Priority::Next)
            .await
            .unwrap();
        assert_eq!(ran(&runner).len(), 3);
    }

    /// The route answers 409 for a waiting session it can only type into.
    #[tokio::test]
    async fn the_message_route_refuses_to_type_into_an_open_dialog() {
        let root = FakeRoot::new();
        let mut r = record(720, "sess-dialog");
        r["status"] = json!("waiting");
        r["waitingFor"] = json!("permission prompt");
        r["messagingSocketPath"] = Value::Null;
        r["tmux"] = json!("w:@0.%3");
        root.registry(720, r);
        root.process(
            720,
            &["TMUX=/tmp/tmux-1000/default,9,0", "TMUX_PANE=%3"],
            &["claude"],
        );
        let app = app_with(vec![host("c", false)]);
        app.sessions.pin_root("c", &root.dir);
        let e = message(
            State(app),
            AxPath(("c".into(), "sess-dialog".into())),
            Json(SessionMessage {
                text: "stop, do not run that".into(),
                priority: Priority::Next,
            }),
        )
        .await
        .unwrap_err();
        assert_eq!(e.0, StatusCode::CONFLICT);
        assert!(e.1.contains("dialog open"), "{}", e.1);
    }

    /// Text and keys leave any tmux mode first, and a text's closing `;` survives tmux's parser.
    #[tokio::test]
    async fn typing_leaves_copy_mode_and_keeps_a_closing_semicolon() {
        let runner = Runner::Record(Mutex::default());
        let idle = at_pane(SessionStatus::Idle, None);
        deliver(
            &runner,
            Path::new("/"),
            &idle,
            "run the tests;",
            Priority::Next,
        )
        .await
        .unwrap();
        assert_eq!(
            ran(&runner),
            vec![
                argv(&["tmux", "copy-mode", "-q", "-t", "%3"]),
                argv(&[
                    "tmux",
                    "send-keys",
                    "-t",
                    "%3",
                    "-l",
                    "--",
                    r"run the tests\;"
                ]),
                argv(&["tmux", "send-keys", "-t", "%3", "Enter"]),
            ]
        );
        press(&runner, &idle, &["1".into(), "Enter".into()])
            .await
            .unwrap();
        assert_eq!(
            ran(&runner),
            vec![
                argv(&["tmux", "copy-mode", "-q", "-t", "%3"]),
                argv(&["tmux", "send-keys", "-t", "%3", "1", "Enter"]),
            ]
        );
        let pane = Pane {
            socket: Some("/s".into()),
            target: "%3".into(),
        };
        assert_eq!(
            tmux_argv(&pane, &["send-keys", "-l", "--", r"path C:\;", "a;b"]),
            argv(&[
                "tmux",
                "-S",
                "/s",
                "send-keys",
                "-l",
                "--",
                r"path C:\\;",
                "a;b"
            ])
        );
    }

    /// The same against a real tmux server, when this machine has tmux: a pane left in copy
    /// mode still gets the text, `;` and all.
    #[tokio::test]
    async fn a_real_pane_in_copy_mode_gets_the_whole_text() {
        if std::process::Command::new("tmux")
            .arg("-V")
            .output()
            .is_err()
        {
            eprintln!("no tmux here: skipped");
            return;
        }
        let root = FakeRoot::new();
        let server = format!("rmng-test-{}", std::process::id());
        let got = root.dir.join("got");
        let tmux = |args: &[&str]| {
            std::process::Command::new("tmux")
                .args(["-L", &server, "-f", "/dev/null"])
                .args(args)
                .output()
                .unwrap()
        };
        struct Kill<'a>(&'a str);
        impl Drop for Kill<'_> {
            fn drop(&mut self) {
                let _ = std::process::Command::new("tmux")
                    .args(["-L", self.0, "kill-server"])
                    .status();
            }
        }
        let _kill = Kill(&server);
        let cat = format!("stty -echo; cat > {}", got.display());
        assert!(
            tmux(&["new", "-d", "-s", "t", "-x", "80", "-y", "10", &cat])
                .status
                .success()
        );
        let id = String::from_utf8(tmux(&["display", "-p", "-t", "t", "#{pane_id}"]).stdout)
            .unwrap()
            .trim()
            .to_string();
        let socket =
            String::from_utf8(tmux(&["display", "-p", "-t", "t", "#{socket_path}"]).stdout)
                .unwrap()
                .trim()
                .to_string();
        let mut found = at_pane(SessionStatus::Idle, None);
        found.pane = Some(Pane {
            socket: Some(socket),
            target: id,
        });
        tokio::time::sleep(Duration::from_millis(300)).await;
        assert!(tmux(&["copy-mode", "-t", "t"]).status.success());
        assert_eq!(
            String::from_utf8_lossy(&tmux(&["display", "-p", "-t", "t", "#{pane_in_mode}"]).stdout)
                .trim(),
            "1"
        );
        deliver(
            &Runner::Local,
            Path::new("/"),
            &found,
            "run the tests;",
            Priority::Next,
        )
        .await
        .unwrap();
        let line = wait_for(5, || {
            std::fs::read_to_string(&got)
                .ok()
                .filter(|s| s.ends_with('\n'))
        })
        .await;
        assert_eq!(line.as_deref(), Some("run the tests;\n"));
    }

    /// One line too long for a `send-keys` argument goes in as a paste, as text with line
    /// breaks does.
    #[tokio::test]
    async fn a_long_line_goes_in_as_a_paste() {
        let runner = Runner::Record(Mutex::default());
        let idle = at_pane(SessionStatus::Idle, None);
        let long = "x".repeat(SEND_KEYS_MAX + 1);
        deliver(&runner, Path::new("/"), &idle, &long, Priority::Next)
            .await
            .unwrap();
        let ran = ran(&runner);
        let verbs: Vec<&str> = ran.iter().map(|a| a[1].as_str()).collect();
        assert_eq!(
            verbs,
            ["copy-mode", "load-buffer", "paste-buffer", "send-keys"]
        );
        assert_eq!(ran[3], argv(&["tmux", "send-keys", "-t", "%3", "Enter"]));
        assert!(ran.iter().all(|a| !a.contains(&long)), "not an argument");
    }

    /// The same against a real tmux server, which refuses a `send-keys` argument of 20,000
    /// characters as "command too long".
    #[tokio::test]
    async fn a_real_pane_gets_a_long_line_whole() {
        if std::process::Command::new("tmux")
            .arg("-V")
            .output()
            .is_err()
        {
            eprintln!("no tmux here: skipped");
            return;
        }
        let root = FakeRoot::new();
        let server = format!("rmng-test-long-{}", std::process::id());
        let got = root.dir.join("got");
        let tmux = |args: &[&str]| {
            std::process::Command::new("tmux")
                .args(["-L", &server, "-f", "/dev/null"])
                .args(args)
                .output()
                .unwrap()
        };
        struct Kill<'a>(&'a str);
        impl Drop for Kill<'_> {
            fn drop(&mut self) {
                let _ = std::process::Command::new("tmux")
                    .args(["-L", self.0, "kill-server"])
                    .status();
            }
        }
        let _kill = Kill(&server);
        // Not canonical: the terminal's line editor holds at most 4096 bytes of one line.
        let cat = format!("stty -echo -icanon; cat > {}", got.display());
        assert!(
            tmux(&["new", "-d", "-s", "t", "-x", "80", "-y", "10", &cat])
                .status
                .success()
        );
        let id = String::from_utf8(tmux(&["display", "-p", "-t", "t", "#{pane_id}"]).stdout)
            .unwrap()
            .trim()
            .to_string();
        let socket =
            String::from_utf8(tmux(&["display", "-p", "-t", "t", "#{socket_path}"]).stdout)
                .unwrap()
                .trim()
                .to_string();
        let mut found = at_pane(SessionStatus::Idle, None);
        found.pane = Some(Pane {
            socket: Some(socket),
            target: id,
        });
        tokio::time::sleep(Duration::from_millis(300)).await;
        let long = "y".repeat(20_000);
        let via = deliver(
            &Runner::Local,
            Path::new("/"),
            &found,
            &long,
            Priority::Next,
        )
        .await
        .unwrap();
        assert_eq!(via, SendVia::Tmux);
        let line = wait_for(5, || {
            std::fs::read_to_string(&got)
                .ok()
                .filter(|s| s.ends_with('\n'))
        })
        .await;
        assert_eq!(line, Some(format!("{long}\n")));
    }

    // -----------------------------------------------------------------------------------
    // Live: a real Claude Code session in a private tmux server
    // -----------------------------------------------------------------------------------

    /// Wait up to `secs` for `f` to answer.
    async fn wait_for<T>(secs: u64, mut f: impl FnMut() -> Option<T>) -> Option<T> {
        let end = Instant::now() + Duration::from_secs(secs);
        while Instant::now() < end {
            if let Some(v) = f() {
                return Some(v);
            }
            tokio::time::sleep(Duration::from_millis(500)).await;
        }
        None
    }

    /// The next assistant record saying `want`, from `rx`.
    async fn hear(rx: &mut broadcast::Receiver<TailEvent>, want: &str, secs: u64) -> bool {
        let end = tokio::time::Instant::now() + Duration::from_secs(secs);
        loop {
            match tokio::time::timeout_at(end, rx.recv()).await {
                Ok(Ok(TailEvent::Rec(r))) if r.k == RecKind::Assistant && r.text.contains(want) => {
                    return true;
                }
                Ok(Ok(_)) | Ok(Err(broadcast::error::RecvError::Lagged(_))) => continue,
                _ => return false,
            }
        }
    }

    /// Kills the probe's tmux server and removes what the probe left, however the test ends.
    struct Probe {
        server: String,
        dir: PathBuf,
        pid: Option<i64>,
    }

    impl Drop for Probe {
        fn drop(&mut self) {
            let _ = std::process::Command::new("tmux")
                .args(["-L", &self.server, "kill-server"])
                .status();
            // SAFETY: getuid cannot fail.
            let uid = unsafe { libc::getuid() };
            std::fs::remove_file(format!("/tmp/tmux-{uid}/{}", self.server)).ok();
            if let Some(pid) = self.pid {
                std::fs::remove_file(format!("/run/user/1000/cc-socks/{pid}.sock")).ok();
            }
            std::fs::remove_dir_all(&self.dir).ok();
        }
    }

    /// Treats `/` as the container root: starts a Haiku Claude Code session in bypass mode in a
    /// private tmux server, lists it, sends one message through tmux and one through the
    /// messaging socket, and hears each reply in the live tail.
    ///
    /// `cargo test -p control-server live_probe_session -- --ignored --nocapture`. Needs `claude`
    /// signed in and `tmux` on this machine. `RMNG_PROBE_DIR` picks the scratch directory.
    #[tokio::test]
    #[ignore]
    async fn live_probe_session() {
        let base = std::env::var("RMNG_PROBE_DIR")
            .map(PathBuf::from)
            .unwrap_or_else(|_| std::env::temp_dir());
        let server = format!("rmng-live-{}", std::process::id());
        let dir = base.join(&server);
        std::fs::create_dir_all(&dir).unwrap();
        let mut probe = Probe {
            server: server.clone(),
            dir: dir.clone(),
            pid: None,
        };
        let home = std::env::var("HOME").unwrap();
        let path = format!("{home}/.local/bin:/usr/local/bin:/usr/bin:/bin");
        // A clean environment: a claude started from another Claude session's shell inherits its
        // messaging socket and entrypoint.
        let status = std::process::Command::new("env")
            .args([
                "-i",
                &format!("HOME={home}"),
                "USER=rmng",
                "LOGNAME=rmng",
                "SHELL=/bin/bash",
                &format!("PATH={path}"),
                "TERM=xterm-256color",
                "LANG=C.UTF-8",
                "XDG_RUNTIME_DIR=/run/user/1000",
            ])
            .args([
                "tmux", "-L", &server, "new", "-d", "-s", "live", "-x", "200", "-y", "50", "-c",
            ])
            .arg(&dir)
            .arg("claude --model haiku --dangerously-skip-permissions")
            .status()
            .unwrap();
        assert!(status.success());
        let tmux = |args: &[&str]| {
            std::process::Command::new("tmux")
                .args(["-L", &server])
                .args(args)
                .output()
                .unwrap()
        };
        let trust = wait_for(30, || {
            let out = String::from_utf8_lossy(&tmux(&["capture-pane", "-p", "-t", "live"]).stdout)
                .into_owned();
            out.contains("trust this folder").then_some(())
        })
        .await;
        if trust.is_some() {
            tmux(&["send-keys", "-t", "live", "Down"]);
            tokio::time::sleep(Duration::from_millis(300)).await;
            tmux(&["send-keys", "-t", "live", "Enter"]);
        }

        let app = app_with(vec![host("probe", false)]);
        app.sessions.pin_root("probe", Path::new("/"));
        // This probe's session: the pane on this test's own tmux server.
        let found = wait_for(30, || {
            read_found(Path::new("/")).into_iter().find(|f| {
                f.pane
                    .as_ref()
                    .and_then(|p| p.socket.as_deref())
                    .is_some_and(|s| s.ends_with(&format!("/{server}")))
            })
        })
        .await
        .expect("the probe session registers");
        probe.pid = found
            .socket
            .as_deref()
            .and_then(|s| Path::new(s).file_stem()?.to_str()?.parse().ok());
        eprintln!("probe session {} pid {:?}", found.view.id, probe.pid);

        // Listed by the route, with tmux as its delivery.
        let listed = list(State(app.clone()), AxPath("probe".into()))
            .await
            .unwrap();
        let mine = listed
            .sessions
            .iter()
            .find(|s| s.id == found.view.id)
            .expect("listed");
        assert_eq!(mine.send, Some(SendVia::Tmux));
        assert!(mine.keys);

        let (_, _, mut rx) = subscribe(&app, "probe", &found).await.unwrap();

        // 1. tmux: a real user turn.
        let via = deliver(
            &Runner::Local,
            Path::new("/"),
            &found,
            "Reply with exactly: LIVE-TMUX-OK",
            Priority::Next,
        )
        .await
        .unwrap();
        assert_eq!(via, SendVia::Tmux);
        assert!(
            hear(&mut rx, "LIVE-TMUX-OK", 90).await,
            "the tmux reply arrives in the tail"
        );

        // 2. The socket, on the same session read again so its permission mode is the
        // transcript's.
        let entry = app.sessions.read(&app, "probe", Duration::ZERO).await;
        let mut by_socket = find(&entry.found, &found.view.id)
            .cloned()
            .expect("still live");
        assert_eq!(
            by_socket.view.permission_mode.as_deref(),
            Some("bypassPermissions")
        );
        by_socket.pane = None;
        by_socket.view.send = Some(SendVia::Socket);
        let via = deliver(
            &Runner::Local,
            Path::new("/"),
            &by_socket,
            "Reply with exactly: LIVE-SOCKET-OK",
            Priority::Next,
        )
        .await
        .unwrap();
        assert_eq!(via, SendVia::Socket);
        assert!(
            hear(&mut rx, "LIVE-SOCKET-OK", 90).await,
            "the socket reply arrives in the tail"
        );

        // 3. A multi-line message through tmux arrives as one paste.
        deliver(
            &Runner::Local,
            Path::new("/"),
            &found,
            "Two lines follow.\nReply with exactly: LIVE-PASTE-OK",
            Priority::Next,
        )
        .await
        .unwrap();
        assert!(
            hear(&mut rx, "LIVE-PASTE-OK", 90).await,
            "the pasted message is one turn"
        );
        drop(rx);
        drop(probe);
    }
}
