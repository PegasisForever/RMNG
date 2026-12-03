//! Is a clone going to make progress on its own, or is it waiting on a person?
//!
//! One question, two answers. **Stuck** means Claude Code will not get further without a
//! human giving it more input. **Working** means something machine-driven will move it
//! along. That definition collapses most of what used to need judgement: an agent sitting
//! at its prompt having finished the task is stuck, because it needs the next instruction;
//! so is one that asked a question, and so is one that started a dev server and handed back,
//! because the server runs forever and will never wake anybody.
//!
//! **The unit of judgement is one session, never a clone.** A clone runs as many agent
//! sessions as its operator opened, they are independent, and the clone is working when any
//! single one of them is. So each session is decided on its own evidence and the clone takes
//! the OR ([`resolve_fleet`]). Deciding a clone from the union of its sessions is what let one
//! abandoned dialog mark a busy clone stuck, and one interrupted tool call mark it hung.
//!
//! Most sessions are decided from files, with no model involved:
//!
//! | condition | verdict |
//! |---|---|
//! | container down | `Offline`, for the whole clone |
//! | no live agent session | `Stuck`, for the whole clone: nothing is running to wake anything |
//! | this session says `waiting` | `Stuck`, a dialog is up and needs a person |
//! | this session says `idle` | `Stuck`, it is sitting at its prompt |
//! | anything else | `Ask` |
//!
//! The `idle` shortcut is safe because Claude Code publishes `shell`, not `idle`, the moment
//! a background task, dialog, or queued request exists. So an `idle` session has nothing that
//! could wake it, and that is the commonest state in a fleet: free and certain.
//!
//! Every fold over the hook log is scoped to an owner, which is `(session, agent)`, and one
//! rule retires all of them: a turn boundary on a session (`Stop`, `UserPromptSubmit`,
//! `SessionEnd`) ends that session's main-agent evidence, and a subagent's evidence ends at its
//! own `SubagentStop` or `StopFailure`, or as soon as a `Stop` of its session lists what is
//! still running and leaves it out. Evidence that outlives its owner is the failure this module
//! has hit four separate times, most recently a subagent that died mid-call without firing
//! `SubagentStop` and left a `Bash` reading as in flight for 40 hours.
//!
//! The model gets the remaining case, and it is a narrow question: of the work still
//! outstanding, will any of it finish without the operator doing something? That is mostly a
//! property of a command rather than a reading of intent. `cargo build` returns.
//! `npm run dev` does not. `cat /tmp/ci.fifo` returns only if whatever feeds the pipe is a
//! machine and not the person you would be notifying.
//!
//! GPT answers it, on an imported Codex account's ChatGPT plan. There is no key to set and no
//! provider to pick: the server already holds that account's token to run the clones.
//!
//! [`Verdict::Working`] is produced from the pi-background activity file (see
//! [`pi_background_active`]) or from the model's answer via [`apply_verdict`]. That is what
//! makes "no Codex account imported" behave correctly with no branch for it: with nothing
//! to answer [`Verdict::Ask`], no Claude/Codex/Cursor clone is ever reported working.
//!
//! Pi sessions are not parsed here at all. A pi running with the pi-background extension
//! writes `~/.pi/agent/state/<pid>.json` with `status` `active` or `idle` plus the `procStart`
//! that proves its pid is still the same process. Any live `active` file means the clone is
//! working, no model call needed. This replaces the old transcript parser, the `.pi/tasks`
//! walker and the wake-flag heuristics, which are deleted.
//!
//! The model's answer is taken as given with one exception, [`overruled`]. An agent inside a
//! tool call four seconds old has not hung, whatever the model says, and the prompt has
//! forbidden that reading since the first pilot without stopping it. So it is enforced instead:
//! over the 6,661 idle verdicts logged so far the floor overrules 13, all of them a `Bash`
//! between 1 and 39 seconds old, and it leaves every one of the 145 verdicts that were sitting
//! in an `AskUserQuestion` alone. It only ever lifts `Idle`, and only where a model answered,
//! so an unconfigured rig still reports nothing as working.
//!
//! Nothing here is read back between ticks except the answer cache. Every verdict is recomputed
//! from the session registry, the hook log, and file mtimes, so there is no history to reconcile
//! and nothing to race. [`crate::stucklog`] writes each decision down as it is made, which no
//! tick ever reads: that file exists to tell an operator afterwards what this module believed at
//! the time, which is the one thing recomputation can never recover.
//!
//! Measured against a replay oracle over two runs on a live 32-clone fleet (2955 scorable
//! samples, 25 real stalls): 96.7% accurate against token idle's 90.9%, 44 missed stuck
//! clones against 250, and a median 31s to flag a stall against 331s. That was the earlier
//! design, which pooled a clone's sessions into one view and asked one question about the
//! pool, and those figures were taken against clone-level truth.
//!
//! Deciding per session was then measured against pooling on 2303 samples rebuilt from those
//! same two runs, with truth taken per session and a clone's truth the OR of its sessions'.
//! Both arms ran `gpt-5.6-luna` at medium effort, each with its own prompt:
//!
//! | | accuracy | missed a stuck clone | false alarm |
//! |---|---|---|---|
//! | pooled | 97.8% | 12 | 38 |
//! | per session | 98.2% | 14 | 27 |
//!
//! They disagree on 15 samples and the per-session answer is right on 12 (sign test p=0.035).
//! It costs nothing: the same number of calls, over 467 distinct questions against 517,
//! because a view carrying no session id is shared by every session in the same state.
//!
//! What that corpus cannot measure is the retirement rule below. It holds no interrupted tool
//! call at all, so the fold change is worth exactly zero points there. It was found on a live
//! clone instead, where one such call had been reading as an `ssh` hung for 3.4 hours.
//!
//! An interrupt with no turn after it was found the same way, on `pega-dev-351` on 2026-08-07.
//! Escape during two `Agent` calls fires no hook whatever, and nobody typed again, so the fold
//! had no boundary to retire them at and the judge answered `working` for 24 minutes over two
//! subagents that were already dead. The transcript is the only record of that interrupt, and
//! [`ends_interrupted`] is where this module reads one.

use std::collections::{HashMap, HashSet, VecDeque};
use std::os::unix::fs::{FileExt, MetadataExt};
use std::path::{Path, PathBuf};
use std::sync::{LazyLock, Mutex, RwLock as StdRwLock};
use std::time::{Duration, Instant, SystemTime};

use anyhow::{Result, bail};
use serde::Deserialize;
use serde_json::{Value, json};

use crate::ledger::lenient;
use crate::transcript::{self, ClaudeRecord, CodexRecord, Walk};

/// Re-exported because [`crate::ledger`] reads a rollout's name the same way this module does,
/// and it has always reached the function through here.
pub(crate) use crate::transcript::codex_session_id;

/// How fresh a file has to be to count as still producing. The sample window for "is it
/// moving right now", not a policy about how long anything may take.
const MOVING_WINDOW_S: f64 = 60.0;

/// How long a tool call gets before anyone may call it hung.
///
/// The prompt has said this since the first pilot, where it was worth 24 of 43 false alarms, and
/// the model still breaks it: over 3,392 views whose main agent sat inside a call younger than
/// this, 13 came back `idle` on a `Bash` seen as briefly as four seconds old. Under a minute
/// there is nothing to tell a slow command from a hung one, so this is enforced rather than
/// asked, and [`overruled`] is where.
const HANG_GRACE_S: f64 = 60.0;

/// Tools that ARE the agent asking a person, so being inside one is the definition of stuck
/// rather than evidence against it. [`HANG_GRACE_S`] must never cover these.
///
/// `AskUserQuestion` is the measured one: of 42 views called idle inside the grace window, 29
/// were sitting in it, every one correctly. `ExitPlanMode` is here by inspection rather than
/// measurement, never having appeared in flight in the logs read so far. Both wait on the
/// operator and on nothing else.
const HUMAN_WAITS: [&str; 2] = ["AskUserQuestion", "ExitPlanMode"];

/// Bounded so one slow provider cannot stall a monitor tick.
const ASK_TIMEOUT: Duration = Duration::from_secs(30);

/// The Responses endpoint a ChatGPT plan reaches GPT through: the same one the Codex CLI
/// calls, with the same OAuth access token the server already holds for the clones.
const CODEX_RESPONSES: &str = "https://chatgpt.com/backend-api/codex/responses";
/// Reasoning effort for the GPT path. Measured at 3.5s per call on `gpt-5.6-luna`, well
/// inside [`ASK_TIMEOUT`].
const CODEX_EFFORT: &str = "medium";
/// Reasoning effort on the ChatGPT path for a watch alert summary ([`complete_text`]).
const BRIEF_EFFORT: &str = "low";
/// Fixed model for the ChatGPT path.
const CODEX_MODEL: &str = "gpt-5.6-luna";
/// Fixed model for the Gemini path.
const GEMINI_MODEL: &str = "gemini-3.5-flash-lite";
/// Thinking level for the Gemini path.
const GEMINI_THINKING: &str = "minimal";

/// A clone's answer.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Verdict {
    Offline,
    Stuck,
    /// The files prove the clone is working. Produced only from the pi-background
    /// activity file (see [`pi_background_active`]); never from a registry status.
    Working,
    /// The files cannot decide. Hand this clone to the model.
    Ask,
}

/// How many consecutive ticks a clone keeps its last answer while its home cannot be read.
///
/// [`crate::homes`] links an ordinary uid-1000 pid inside the clone and repoints only every 15
/// seconds, so an exited process blinds every read under that root until the next reconcile. At
/// the monitor's 4-second tick this covers that gap with room to spare, and it is deliberately
/// short: holding a stale `Working` is the one failure this module must never produce, so a home
/// that stays unreadable falls back to `Idle` inside half a minute.
const BLIND_TICKS: u8 = 6;

/// What each clone last actually read as, for the ticks when its home cannot be read at all.
///
/// Without this an unreadable home asserts `Idle`, which on a working clone is a false alarm
/// that also clears its notification. Measured over 15.5 hours on CT 105 and CT 106: 75
/// `working` to `idle` and back inside a minute, and 53 sessions closed while their last answer
/// had been `working`.
#[derive(Default)]
pub struct LastSeen {
    /// clone id -> (what it last really read as, consecutive blind ticks since).
    seen: StdRwLock<HashMap<String, (wire::MonitorState, u8)>>,
}

impl LastSeen {
    pub fn new() -> Self {
        Self::default()
    }

    /// Record an answer this tick actually reached, clearing any blind streak.
    pub fn settled(&self, id: &str, state: wire::MonitorState) {
        self.seen
            .write()
            .unwrap()
            .insert(id.to_string(), (state, 0));
    }

    /// What to report for a clone whose home could not be read, and count the tick.
    ///
    /// Holds the last real answer while the streak is short, then gives up and says `Idle`. A
    /// clone nobody has ever settled has nothing to hold and reads `Idle` from the first tick.
    pub fn blind(&self, id: &str, degraded: bool) -> wire::MonitorState {
        let mut seen = self.seen.write().unwrap();
        let Some((state, blind)) = seen.get_mut(id) else {
            return wire::MonitorState::Idle;
        };
        *blind = blind.saturating_add(1);
        match (*blind <= BLIND_TICKS, *state) {
            (true, state) => state,
            // A held `unknown` decays only once the outage it belongs to is over. While the
            // judge is down, falling to `Idle` would raise the badge the outage is meant to
            // hold back, on the least evidence in this module. Once it is back, `unknown` has
            // nothing left to mean, and holding it forever would swallow a real stop entirely:
            // nothing raises on `unknown`, so the clone would go quiet permanently.
            (false, wire::MonitorState::Unknown) if degraded => wire::MonitorState::Unknown,
            (false, _) => wire::MonitorState::Idle,
        }
    }

    /// Drop clones that left the fleet, mirroring [`crate::monitor::ActivityBus::retain`].
    pub fn retain(&self, clones: &HashSet<String>) {
        self.seen
            .write()
            .unwrap()
            .retain(|id, _| clones.contains(id));
    }
}

/// The model's one boolean. Anything that is not a clear yes reads as stuck, so a malformed
/// or missing answer never invents progress that is not happening.
pub fn apply_verdict(will_progress: Option<bool>) -> wire::MonitorState {
    if will_progress == Some(true) {
        wire::MonitorState::Working
    } else {
        wire::MonitorState::Idle
    }
}

// ---------------------------------------------------------------------------------------
// Reading a clone: one interface, three agents
// ---------------------------------------------------------------------------------------

/// What one agent flavour can tell us about a clone.
///
/// Three flavours are read and no two of them publish anything alike: Claude Code keeps a live
/// session registry, Cursor keeps nothing at all and has to be rebuilt out of the hook stream,
/// Codex writes its own transcript and no registry. This is the one shape all
/// three answer in, so [`read_clone_at`] merges three readings instead of unpacking three return
/// types and remembering which gate belongs in front of which.
#[derive(Debug, Default)]
pub(crate) struct Reading {
    /// Every session this flavour found, each already tagged with whether it is alive.
    pub sessions: Vec<Session>,
    /// This flavour's evidence, in the hook vocabulary every fold below already speaks.
    /// Claude Code's probe writes these, Cursor's are translated at the door by
    /// [`read_hook_events`], and Codex's are folded out of its own rollouts.
    pub events: Vec<HookEvent>,
    /// Whether `events` is the clone's whole hook log rather than this flavour's own records.
    ///
    /// [`read_clone_at`] opens the hook log itself when no flavour already has, and it decides
    /// that on this flag, never on `events` being empty: Codex fills `events` from its
    /// rollouts without the hook log having been opened, and a clone running both agents
    /// would then lose every Claude Code event.
    pub hook_log_read: bool,
}

/// One agent flavour, read the same way as the other two.
///
/// Two functions, because reading a clone is two questions and only the first one is cheap.
pub(crate) trait AgentFlavor {
    /// Cheap check: is this agent even present in the clone? Keeps a clone that does not run
    /// this flavour from paying for its read.
    ///
    /// Load-bearing rather than an optimisation. A clone runs one agent as a rule, so two
    /// of these three gates close on nearly every clone, and what each closed gate saves is a
    /// directory walk and a full transcript parse, per clone, on a four-second tick.
    fn present(root: &Path) -> bool;

    /// Everything this flavour knows about the clone, read only once [`present`] said yes.
    ///
    /// [`present`]: AgentFlavor::present
    fn read(root: &Path) -> Reading;
}

/// One flavour's gate and read as plain values, so [`read_clone_at`] can loop over the three
/// rather than name each one.
///
/// [`AgentFlavor`] cannot be a `dyn` object: it carries an associated const and none of its
/// functions take a receiver. Turning each one into a pair of function pointers is the whole
/// of the adaptation, and it is what keeps the three readable as one list.
#[derive(Clone, Copy)]
struct Flavor {
    present: fn(&Path) -> bool,
    read: fn(&Path) -> Reading,
}

impl Flavor {
    fn of<F: AgentFlavor>() -> Self {
        Self {
            present: F::present,
            read: F::read,
        }
    }
}

/// Every flavour a clone is read through, in the order it is read.
///
/// Claude Code first, because its registry settles most of a fleet on its own. Cursor second,
/// because it is the one flavour that opens the shared hook log, and reading it here keeps
/// the log's own events ahead of the synthesized stream exactly as they have always been
/// ordered. The order is otherwise free: every fold downstream is scoped to an owner, and no
/// owner spans two flavours.
fn flavors() -> [Flavor; 3] {
    [
        Flavor::of::<ClaudeCodeFlavor>(),
        Flavor::of::<CursorFlavor>(),
        Flavor::of::<CodexFlavor>(),
    ]
}

/// One record from `~/.claude/sessions/<pid>.json`, Claude Code's own live session registry.
#[derive(Debug, Clone, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct Session {
    #[serde(default)]
    pub pid: i64,
    #[serde(default)]
    pub session_id: String,
    /// One of `busy`, `shell`, `idle`, `waiting`, or absent.
    ///
    /// Absent is common, not a corner case. The record also carries an `entrypoint`, and only
    /// `"cli"` maintains a status: `"sdk-ts"` (an Agent SDK caller) and `"claude-vscode"` (the
    /// Cursor/VS Code extension) write the record once at startup and never touch it again.
    /// Six clones on the pilot fleet ran `claude-vscode`.
    #[serde(default)]
    pub status: Option<String>,
    /// What a `waiting` session wants: `input needed`, `dialog open`, or `permission prompt`.
    #[serde(default)]
    pub waiting_for: Option<String>,
    /// Field 22 of the process's `stat`, which distinguishes this process from a later one
    /// that reused its pid.
    #[serde(default)]
    pub proc_start: String,
    /// The rest of the registry record, read only for the session list
    /// (`crate::sessions`). Nothing in this module decides on them, so each is read leniently:
    /// one of them holding a type it did not hold before reads as absent, and cannot turn the
    /// whole record unreadable (see [`read_sessions`]).
    #[serde(default, deserialize_with = "lenient")]
    pub cwd: Option<String>,
    /// The session's registry name, e.g. `rmng-d5`.
    #[serde(default, deserialize_with = "lenient")]
    pub name: Option<String>,
    /// Epoch ms.
    #[serde(default, deserialize_with = "lenient")]
    pub started_at: Option<i64>,
    /// Epoch ms.
    #[serde(default, deserialize_with = "lenient")]
    pub updated_at: Option<i64>,
    /// Epoch ms of the last `status` change.
    #[serde(default, deserialize_with = "lenient")]
    pub status_updated_at: Option<i64>,
    /// `cli`, `claude-vscode` or `sdk-ts`.
    #[serde(default, deserialize_with = "lenient")]
    pub entrypoint: Option<String>,
    /// `interactive`, `bg`, `daemon` or `daemon-worker`. Parsed with the rest of the record and
    /// read by nothing yet.
    #[serde(default, deserialize_with = "lenient")]
    #[allow(dead_code)]
    pub kind: Option<String>,
    /// `<session>:@<window>.%<pane>`, written when the session runs inside tmux.
    #[serde(default, deserialize_with = "lenient")]
    pub tmux: Option<String>,
    /// The session's inbox, a unix socket inside the clone.
    #[serde(default, deserialize_with = "lenient")]
    pub messaging_socket_path: Option<String>,
    #[serde(default, deserialize_with = "lenient")]
    pub peer_protocol: Option<i64>,
    /// Filled in by [`read_sessions`], never by serde.
    #[serde(skip)]
    pub alive: bool,
}


/// The clone's filesystem root as this process sees it, e.g. `/proc/1234/root`.
///
/// Resolved from the host pid Docker reports for the clone (`State.Pid`). The
/// control-server runs with `pid: "host"` (compose.yaml), so that path IS the clone's root
/// filesystem — its `/proc` is the container's own (what the aliveness checks need), its
/// `/tmp` holds the background-task outputs, and its `/home/rmng` is the same merged view
/// `hosts/<id>` points at. `None` when the pid is gone or its home is not (yet) visible:
/// "cannot see it", handled by [`LastSeen::blind`].
///
/// Reading the container's `/proc` matters: a session record stores the pid as the
/// CONTAINER numbers it, so checking `/proc/<pid>/stat` out here would test an unrelated
/// process that happens to hold that number.
///
/// The `metadata` check is load-bearing, not paranoia. A pid read from Docker can outlive
/// the process (a clone restarting between inspect and read), and `read_link`-style paths
/// keep resolving after their target is gone. Without this check that window reads as a
/// clone with no agent session at all, which is a confident `Stuck` for the whole clone
/// rather than "I cannot see it". The retired gen-1 link reader learned this over 15.5 hours
/// on CT 105 and CT 106, where it closed 523 sessions that were still running.
pub fn container_root(pid: i64) -> Option<PathBuf> {
    if pid <= 0 {
        return None;
    }
    let root = PathBuf::from(format!("/proc/{pid}/root"));
    std::fs::metadata(root.join("home/rmng")).ok()?;
    Some(root)
}

/// Field 22 of `<proc>/<pid>/stat`. The token after the last `)` is field 3, so field 22 is
/// token 19. `comm` can itself contain spaces and parentheses, which is why this splits on
/// the LAST `)` rather than tokenising the whole line.
fn proc_start(proc: &Path, pid: i64) -> Option<String> {
    let raw = std::fs::read_to_string(proc.join(pid.to_string()).join("stat")).ok()?;
    let tail = raw.rsplit_once(')')?.1;
    tail.split_whitespace().nth(19).map(str::to_string)
}

/// Where Claude Code keeps its live session registry, under the clone's home. Its own
/// directory, not a transcript tree — the transcripts are [`transcript::CLAUDE_PROJECTS`].
const CLAUDE_SESSIONS: &str = "home/rmng/.claude/sessions";

/// This clone's Codex transcript tree.
///
/// The tree names live in [`crate::transcript`]; what this module supplies is the base. It works
/// from the container root rather than from the home, because the background-task outputs it
/// also reads sit under `/tmp`, outside the home entirely.
fn codex_sessions(root: &Path) -> PathBuf {
    root.join(transcript::HOME).join(transcript::CODEX_SESSIONS)
}

/// Where the pi-background extension writes one file per live pi process, under the
/// clone's home: `~/.pi/agent/state/<pid>.json`.
/// `{ "pid": 4711, "procStart": "8231447", "sessionId": "...", "cwd": "...", "status": "active" }`.
/// See pi-background docs/DESIGN.md §8: `active` means the session is not quiescent
/// (pi not idle, or an awaited job running); services never count as awaited.
const PI_BACKGROUND_STATE: &str = "home/rmng/.pi/agent/state";

/// One pi-background activity file, as written by the extension. Only `pid`, `procStart`
/// and `status` decide anything; the rest is context for logs.
#[derive(Debug, Deserialize)]
struct PiBackgroundState {
    #[serde(default)]
    pid: i64,
    #[serde(rename = "procStart", default)]
    proc_start: String,
    #[serde(default)]
    status: String,
}

/// Whether any live pi session in this clone reports `active`.
///
/// One directory read plus one small JSON parse per pi process, on the monitor's
/// four-second tick, and only for clones that have the directory at all. A file counts
/// only when its `status` is exactly `active` AND its pid is still the same process:
/// `procStart` must equal field 22 of `/proc/<pid>/stat` inside the container, read
/// through the same `root.join("proc")` the session registry uses. A dead or recycled
/// pid fails the check, so a `kill -9` cannot pin a clone at `working` (the extension
/// deletes the file on clean shutdown but cannot on SIGKILL). No heartbeat, no mtime:
/// liveness is `procStart`, exactly as the extension documents.
fn pi_background_active(root: &Path) -> bool {
    let dir = root.join(PI_BACKGROUND_STATE);
    let Ok(entries) = std::fs::read_dir(&dir) else {
        return false;
    };
    let proc = root.join("proc");
    for entry in entries.flatten() {
        let path = entry.path();
        if path.extension().is_none_or(|x| x != "json") {
            continue;
        }
        let Ok(raw) = std::fs::read(&path) else {
            continue;
        };
        let Ok(state) = serde_json::from_slice::<PiBackgroundState>(&raw) else {
            continue;
        };
        if state.status != "active" {
            continue;
        }
        if state.pid <= 0 || state.proc_start.is_empty() {
            continue;
        }
        if proc_start(&proc, state.pid).is_some_and(|live| live == state.proc_start) {
            return true;
        }
    }
    false
}

/// The pi extension tool that blocks a turn on a person's answer
/// (`npm:@juicesharp/rpiv-ask-user-question`). An open call of this one tool is the
/// definition of stuck for a pi session, the way `AskUserQuestion` is for Claude Code
/// (see [`HUMAN_WAITS`]). One name, never a list: anything else a pi session is inside
/// is work, and judging that is the activity file's job, not this one's.
const PI_ASK_TOOL: &str = "ask_user_question";

/// Newest pi session files opened for the ask check in one pass. Pi keeps every session
/// it has ever run; only the newest can hold a live question, and the tail read below
/// costs one small seek per file.
const MAX_PI_ASK_FILES: usize = 16;

/// Bytes read off the end of one session file. A question call and its answer are
/// adjacent in time, so whatever is still open is at the end. Reading from the end
/// also makes the pairing exact: a call inside the window with no later answer inside
/// the same window is genuinely still open, because any answer would be newer and
/// therefore also inside the window.
const PI_ASK_TAIL: u64 = 32 * 1024;

/// One line of a pi session file, shaped only for the ask check: assistant `toolCall`
/// blocks and `toolResult` messages. Everything else is skipped without parsing.
#[derive(Debug, Deserialize)]
struct PiAskLine {
    #[serde(default)]
    message: Option<PiAskMessage>,
}

#[derive(Debug, Deserialize)]
struct PiAskMessage {
    #[serde(default)]
    role: Option<String>,
    #[serde(default)]
    content: Option<Value>,
    #[serde(rename = "toolCallId", default)]
    tool_call_id: Option<String>,
}

/// Whether any pi session in this clone is currently blocked on a person's answer.
///
/// Narrow on purpose: the newest [`MAX_PI_ASK_FILES`] session files, the last
/// [`PI_ASK_TAIL`] bytes of each, one tool name. A crashed pi can leave an open call
/// behind, but that file stops being newest as soon as anything else runs, and with no
/// live `active` file the clone reads stuck through the registry path anyway — the same
/// answer this gives. So a stale open call can only agree with the default, never
/// overturn real work: live work keeps appending to its own file, which outranks the
/// stale one by mtime.
fn pi_ask_blocked(root: &Path) -> bool {
    let mut files: Vec<(f64, PathBuf)> = Vec::new();
    let mut budget = transcript::MAX_TICK_WALK_FILES;
    transcript::walk_jsonl(
        &root.join("home/rmng/.pi/agent/sessions"),
        Walk::to_depth(2),
        &mut budget,
        &mut |e| {
            let mtime = e
                .metadata()
                .and_then(|m| m.modified())
                .ok()
                .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
                .map(|d| d.as_secs_f64())
                .unwrap_or(0.0);
            files.push((mtime, e.path()));
        },
    );
    files.sort_by(|a, b| b.0.partial_cmp(&a.0).unwrap_or(std::cmp::Ordering::Equal));
    files.truncate(MAX_PI_ASK_FILES);
    files.iter().any(|(_, path)| pi_file_asks(path))
}

/// Whether the tail of one session file holds an `ask_user_question` call with no answer
/// after it. Calls and answers pair by `id` / `toolCallId`; both arrive in order, so one
/// pass over the tail settles every call it can see.
fn pi_file_asks(path: &Path) -> bool {
    use std::io::{Read, Seek, SeekFrom};
    let mut open: HashSet<String> = HashSet::new();
    let Ok(mut file) = std::fs::File::open(path) else {
        return false;
    };
    let Ok(len) = file.metadata().map(|m| m.len()) else {
        return false;
    };
    let from = len.saturating_sub(PI_ASK_TAIL);
    if file.seek(SeekFrom::Start(from)).is_err() {
        return false;
    }
    let mut buf = Vec::new();
    if file.take(len - from).read_to_end(&mut buf).is_err() {
        return false;
    }
    let text = String::from_utf8_lossy(&buf);
    // The window can open mid-line; that leading fragment fails to parse and is skipped.
    for line in text.lines() {
        let line = line.trim();
        if line.is_empty() {
            continue;
        }
        let Ok(raw) = serde_json::from_str::<PiAskLine>(line) else {
            continue;
        };
        let Some(msg) = raw.message else { continue };
        match msg.role.as_deref() {
            Some("assistant") => {
                let Some(Value::Array(blocks)) = msg.content.as_ref() else {
                    continue;
                };
                for b in blocks {
                    let is_ask = b.get("type").and_then(Value::as_str) == Some("toolCall")
                        && b.get("name").and_then(Value::as_str) == Some(PI_ASK_TOOL);
                    if is_ask {
                        if let Some(id) = b.get("id").and_then(Value::as_str) {
                            open.insert(id.to_string());
                        }
                    }
                }
            }
            Some("toolResult") => {
                if let Some(id) = msg.tool_call_id.as_deref() {
                    open.remove(id);
                }
            }
            _ => {}
        }
    }
    !open.is_empty()
}

/// Every record in the registry, each tagged with whether its process is still alive.
pub fn read_sessions(root: &Path) -> Vec<Session> {
    let dir = root.join(CLAUDE_SESSIONS);
    let proc = root.join("proc");
    let Ok(entries) = std::fs::read_dir(&dir) else {
        return Vec::new();
    };
    let mut names: Vec<PathBuf> = entries
        .filter_map(|e| e.ok().map(|e| e.path()))
        .filter(|p| p.extension().is_some_and(|x| x == "json"))
        .collect();
    names.sort();

    let mut out = Vec::new();
    for path in names {
        // A record that vanished between listing and reading is a clone that just exited,
        // which is a real close, not an error.
        let Ok(raw) = std::fs::read(&path) else {
            continue;
        };
        match serde_json::from_slice::<Session>(&raw) {
            Ok(mut s) => {
                s.alive = proc_start(&proc, s.pid).is_some_and(|live| live == s.proc_start);
                out.push(s);
            }
            Err(_) => {
                // A record that exists but does not parse is a torn read, not an absent
                // session, and the safe reading of "I cannot tell" is that something may
                // still be running. Never actually observed: 1,614,540 reads across live
                // status changes produced zero torn reads.
                out.push(Session {
                    alive: true,
                    status: Some("__unreadable__".into()),
                    ..Default::default()
                });
            }
        }
    }
    out
}

/// Claude Code, the one flavour that publishes a registry of its own.
///
/// Nothing is folded here and no log is opened: the registry answers both questions this
/// module asks of a session, which process it is and what it is doing, and it is the reason
/// three quarters of a fleet settles without anything else being read at all.
pub(crate) struct ClaudeCodeFlavor;

impl AgentFlavor for ClaudeCodeFlavor {

    /// The registry directory. A clone that has never run Claude Code does not have one, and
    /// [`read_sessions`] already answers the same way by failing its `read_dir`; saying it
    /// here is what puts this gate where the other three are, in front of the read.
    fn present(root: &Path) -> bool {
        root.join(CLAUDE_SESSIONS).is_dir()
    }

    fn read(root: &Path) -> Reading {
        Reading {
            sessions: read_sessions(root),
            ..Default::default()
        }
    }
}

/// One session's verdict, for everything that can be settled without asking anyone.
///
/// A session, never a clone. What the OTHER sessions in the same clone are doing is not an
/// input here and must never become one: an operator who leaves one session at a dialog and
/// works in another has a working clone.
pub fn session_state(session: &Session) -> Verdict {
    match session.status.as_deref() {
        // A dialog is up, so this session needs a person however busy the rest of the clone is.
        Some("waiting") => Verdict::Stuck,
        // At its prompt with nothing pending. See the module docs for why `idle` is certain.
        Some("idle") => Verdict::Stuck,
        // `busy`, `shell`, and the statusless entrypoints all need the evidence read.
        _ => Verdict::Ask,
    }
}

/// Whether a clone needs the model at all, from its sessions' own verdicts.
///
/// This combines verdicts, never evidence. `Ask` as soon as one session needs asking, because
/// that one session could still be working. `Stuck` only when every live session is stuck.
pub fn clone_state(sessions: &[Session], container_up: bool) -> Verdict {
    if !container_up {
        return Verdict::Offline;
    }
    let mut live = sessions.iter().filter(|s| s.alive).peekable();
    if live.peek().is_none() {
        return Verdict::Stuck;
    }
    match live.any(|s| session_state(s) == Verdict::Ask) {
        true => Verdict::Ask,
        false => Verdict::Stuck,
    }
}

/// Why a file-decided session reads as stuck. An operator asking "why is this clone grey"
/// deserves an answer better than silence, and a dialog nobody noticed is the most actionable.
fn session_why(session: &Session) -> String {
    match session.status.as_deref() {
        Some("waiting") => format!(
            "waiting on {}",
            session
                .waiting_for
                .clone()
                .unwrap_or_else(|| "unknown".into())
        ),
        _ => "idle at its prompt".to_string(),
    }
}

// ---------------------------------------------------------------------------------------
// The hook log
// ---------------------------------------------------------------------------------------

/// One line of `~/.rmng/agent-events.jsonl`, written by the probe the reconciler installs.
#[derive(Debug, Clone, Deserialize, Default)]
pub struct HookEvent {
    #[serde(default)]
    pub hook_event_name: String,
    #[serde(default)]
    pub session_id: Option<String>,
    /// Set when the event belongs to a subagent rather than the session itself.
    ///
    /// Worth knowing if you ever fold these into an open-subagent set: reaching a parent's
    /// `Stop` does NOT on its own retire its agents. Background agents outlive the turn that
    /// launched them, and one parent was observed firing `Stop` immediately after spawning two
    /// and leaving both running for eight minutes. What retires them is their own
    /// `SubagentStop` (or a `StopFailure` carrying their `agent_id`), or a `Stop` whose
    /// [`HookEvent::background_tasks`] names what is still running without naming them. Do not
    /// rely on `SubagentStop` alone: 112 of about 119 subagents on one clone never fired it.
    #[serde(default)]
    pub agent_id: Option<String>,
    #[serde(default)]
    pub tool_name: Option<String>,
    #[serde(default)]
    pub tool_use_id: Option<String>,
    #[serde(default)]
    pub tool_input: Option<String>,
    #[serde(default)]
    pub last_assistant_message: Option<String>,
    /// Everything the agent still had outstanding when it stopped, as Claude Code itself
    /// reports it. `None` and `Some([])` are different answers and both matter: the probe
    /// writes this key only when the payload carried a list, so `None` is "nobody said" and
    /// `Some([])` is "nothing is running". [`in_flight_tools`] retires subagents off the
    /// difference, so collapsing the two would retire live work.
    #[serde(default)]
    pub background_tasks: Option<Vec<BackgroundTask>>,
    #[serde(default)]
    pub reason: Option<String>,
    /// How a Cursor turn ended: `completed`, `aborted`, or `error`. Claude Code splits these
    /// across `Stop` and `StopFailure`; Cursor sends one `stop` and puts the outcome here.
    #[serde(default)]
    pub status: Option<String>,
    /// The clone's own clock. Only ever differenced against another stamp from the same
    /// clone, never compared to this server's clock.
    #[serde(default)]
    pub ts: f64,
    /// Set by [`read_hook_events`] when the line arrived under a Cursor event name. Cursor
    /// conversations are rebuilt from the stream, and a Claude Code session must never be
    /// invented from one.
    #[serde(skip)]
    pub from_cursor: bool,
}

/// Cursor names the same events in its own vocabulary, so one table lets every fold below
/// stay written once. Verified against Cursor 3.11.19's `packages/hooks/src/hook-step.ts`
/// and against a live capture of all 21 native steps.
///
/// Only the events the probe subscribes to appear here. Cursor's other steps
/// (`beforeShellExecution`, `afterAgentThought`, `workspaceOpen`, ...) are left alone: they
/// pass through under their own name and no fold matches them.
fn claude_name(cursor: &str) -> Option<&'static str> {
    Some(match cursor {
        "beforeSubmitPrompt" => "UserPromptSubmit",
        "preToolUse" => "PreToolUse",
        "postToolUse" => "PostToolUse",
        "postToolUseFailure" => "PostToolUseFailure",
        "stop" => "Stop",
        "subagentStart" => "SubagentStart",
        "subagentStop" => "SubagentStop",
        "sessionEnd" => "SessionEnd",
        _ => return None,
    })
}

/// How close two copies of one event land. Cursor loads a hook file once as user config and
/// again as project config whenever the workspace root holds it, and fires both. Observed
/// spread between copies: under 20 ms.
const DUPLICATE_WINDOW_S: f64 = 1.0;

/// The owner a Cursor event gets when it arrives carrying no conversation id.
///
/// Cursor does that, and often. Measured on a live clone: 488 of 3804 events came through with
/// `session_id: ""`, every one of them a tool call (156 reads, 38 greps, 38 writes, 12 shells),
/// and every event in the ten minutes an operator watched it work was one of them. Nothing in
/// this module could see any of it, because every fold below keys on the owner, so the clone
/// read idle through the whole run and flipped to working only for the two and a half minutes
/// between the one prompt Cursor did name and its stop.
///
/// Naming them here rather than at each fold is what keeps that a one-line problem: downstream
/// they are an ordinary session with an unusual id.
const CURSOR_UNOWNED: &str = "cursor-unattributed";

#[derive(Debug, Clone, Deserialize, Default)]
pub struct BackgroundTask {
    #[serde(default)]
    pub id: String,
    #[serde(rename = "type", default)]
    pub kind: String,
    #[serde(default)]
    pub description: Option<String>,
    #[serde(default)]
    pub command: Option<String>,
    #[serde(default)]
    pub agent_type: Option<String>,
}

/// Each clone's hook log as far as it has been read, keyed by the log's path, with when it
/// was last asked for. See [`read_hook_events`].
///
/// Each log sits behind its own lock, so two readers of one clone (the monitor tick and a
/// session list) take turns on the same cursor. Taking a log out of the map for the read would
/// leave a second reader an empty one, which reads the whole file again from byte 0.
type SharedHookLog = std::sync::Arc<Mutex<HookLog>>;
static HOOK_LOGS: LazyLock<Mutex<HashMap<PathBuf, (Instant, SharedHookLog)>>> =
    LazyLock::new(Default::default);

/// A log nobody asked for in this long belongs to a container that is gone. Its path runs
/// through `/proc/<pid>/root`, so a restarted clone comes back under a new key.
const HOOK_LOG_KEEP: Duration = Duration::from_secs(600);

/// What one read step takes from the file. Bounds what the first read of a full 64 MB log
/// holds at once, since the events are compacted after every step.
const HOOK_READ_CHUNK: usize = 1 << 20;

/// How many of the newest events stay as they were, for the duplicate check alone. Copies
/// land within milliseconds of each other, far inside this.
const DUPLICATE_TAIL: usize = 256;

/// How many bytes before the read offset are kept to recognise the same file next time.
const SEAM_LEN: u64 = 64;

/// The WHOLE log, never a tail. A fold over a truncated log is not the fold: it loses
/// the `SubagentStart` of anything long-running, and it invents open sessions whose
/// `UserPromptSubmit` survived the cut while their `Stop` did not.
///
/// Whole does not mean re-read. The log is append-only and reaches 64 MB on a busy clone,
/// and re-reading it from byte 0 on every 4-second tick, on every clone at once, held a
/// production control-server at 13 GiB: glibc keeps the freed pages of each pass. So the
/// log is read once, from where the last read stopped, and nothing at all is read while
/// its size and mtime stay put. What it returns is the compacted log, which every fold
/// downstream reads exactly as it reads the whole one ([`compact_hook_events`]).
///
/// Cursor's event names are translated to Claude Code's here, and duplicate copies of one
/// event are dropped, so that every fold downstream sees one vocabulary and one copy.
pub fn read_hook_events(root: &Path) -> Vec<HookEvent> {
    let path = root.join("home/rmng/.rmng/agent-events.jsonl");
    // Only the clone's own log is locked for the read, so clones read in parallel.
    let log = {
        let mut logs = HOOK_LOGS.lock().unwrap_or_else(|e| e.into_inner());
        logs.retain(|_, (used, _)| used.elapsed() < HOOK_LOG_KEEP);
        let entry = logs
            .entry(path.clone())
            .or_insert_with(|| (Instant::now(), SharedHookLog::default()));
        entry.0 = Instant::now();
        entry.1.clone()
    };
    let mut log = log.lock().unwrap_or_else(|e| e.into_inner());
    log.advance(&path, true);
    log.events.clone()
}

/// One clone's hook log, read up to `offset`.
#[derive(Default)]
struct HookLog {
    /// The file the offset is into. Another inode is another file, read from the start.
    inode: u64,
    /// Bytes consumed so far, always just after a line break.
    offset: u64,
    /// Size and mtime at the last read. Both unchanged means nothing was written since.
    len: u64,
    mtime: Option<SystemTime>,
    /// The bytes just before `offset`. A file rewritten rather than appended to differs here.
    seam: Vec<u8>,
    /// Every event read so far that a fold can still need, in log order.
    events: Vec<HookEvent>,
    /// The newest events uncompacted, which is what the duplicate check looks back over.
    recent: VecDeque<HookEvent>,
}

impl HookLog {
    /// Take in whatever was appended since the last read. `compact` off keeps every event,
    /// which only the tests want.
    fn advance(&mut self, path: &Path, compact: bool) {
        let Ok(meta) = std::fs::metadata(path) else {
            *self = Self::default();
            return;
        };
        let (len, mtime) = (meta.len(), meta.modified().ok());
        if meta.ino() == self.inode && len == self.len && mtime == self.mtime {
            return;
        }
        let Ok(file) = std::fs::File::open(path) else {
            *self = Self::default();
            return;
        };
        if meta.ino() != self.inode || len < self.offset || !self.seam_holds(&file) {
            *self = Self {
                inode: meta.ino(),
                ..Self::default()
            };
        }
        // The size from before the read: anything appended during it is read next tick.
        self.len = len;
        self.mtime = mtime;

        let mut buf = vec![0u8; HOOK_READ_CHUNK];
        let mut have = 0;
        loop {
            if have == buf.len() {
                // One line longer than a whole step. Nothing the probe writes is, but the
                // fold must see it, so the step grows rather than dropping it.
                buf.resize(buf.len() * 2, 0);
            }
            let read = match file.read_at(&mut buf[have..], self.offset + have as u64) {
                Ok(0) | Err(_) => break,
                Ok(n) => n,
            };
            have += read;
            // A torn final line is normal: the probe appends while this reads. It stays
            // unread until its line break arrives.
            let Some(last) = buf[..have].iter().rposition(|b| *b == b'\n') else {
                continue;
            };
            self.take_lines(&buf[..=last]);
            self.offset += last as u64 + 1;
            buf.copy_within(last + 1..have, 0);
            have -= last + 1;
            if compact {
                self.events = compact_hook_events(std::mem::take(&mut self.events));
            }
        }
        let from = self.offset.saturating_sub(SEAM_LEN);
        self.seam = vec![0u8; (self.offset - from) as usize];
        if file.read_exact_at(&mut self.seam, from).is_err() {
            self.seam.clear();
        }
    }

    /// Whether the file still holds, just before `offset`, what it held at the last read.
    fn seam_holds(&self, file: &std::fs::File) -> bool {
        let mut now = vec![0u8; self.seam.len()];
        let from = self.offset - self.seam.len() as u64;
        file.read_exact_at(&mut now, from).is_ok() && now == self.seam
    }

    fn take_lines(&mut self, bytes: &[u8]) {
        for line in bytes.split(|b| *b == b'\n') {
            let Ok(line) = std::str::from_utf8(line) else {
                continue;
            };
            if line.trim().is_empty() {
                continue;
            }
            let Ok(mut e) = serde_json::from_str::<HookEvent>(line) else {
                continue;
            };
            if let Some(claude) = claude_name(&e.hook_event_name) {
                e.hook_event_name = claude.to_string();
                e.from_cursor = true;
                // Cursor sends the field empty rather than omitting it, so both shapes land
                // here. Named at the door, before any fold has a chance to skip it. See
                // [`CURSOR_UNOWNED`].
                if e.session_id.as_deref().unwrap_or_default().is_empty() {
                    e.session_id = Some(CURSOR_UNOWNED.to_string());
                }
            }
            // The duplicate always lands within milliseconds of its twin, and two genuine
            // events that agree on session, name AND `tool_use_id` cannot: a tool use id is
            // unique to one call. Scanning backwards over the tail rather than only the last
            // entry, because a clone with Cursor and Claude Code both live interleaves the
            // two streams.
            let dup = self
                .recent
                .iter()
                .rev()
                .take_while(|p| e.ts - p.ts <= DUPLICATE_WINDOW_S)
                .any(|p| {
                    p.hook_event_name == e.hook_event_name
                        && p.session_id == e.session_id
                        && p.tool_use_id == e.tool_use_id
                        && p.agent_id == e.agent_id
                });
            if !dup {
                if self.recent.len() == DUPLICATE_TAIL {
                    self.recent.pop_front();
                }
                self.recent.push_back(e.clone());
                self.events.push(e);
            }
        }
    }
}

/// The events of `events` that some fold still needs, in log order. No fold over the hook
/// log can tell the result from the whole log, and folding more events onto it gives what
/// folding them onto the whole log would.
///
/// Each fold keeps an answer that rests on few events:
///
/// - the last event of some kind per session wins in [`latest_live_stop`] (`Stop` or
///   `UserPromptSubmit`), [`current_api_errors`] (main-agent `Stop` or `StopFailure`) and
///   [`prompt_ages`] (`UserPromptSubmit`), so that one event is kept per session and fold;
/// - the newest stamp wins in [`clone_now`] and [`unowned_last_seen`], so that event is kept;
/// - [`in_flight_tools`] is every `PreToolUse` that nothing after it ended, so the open calls
///   are kept. A closed call kept by another rule keeps the event that closed it, or it would
///   read as open again;
/// - [`read_cursor_sessions`] counts only what came after the current Cursor process started,
///   which moves, so every Cursor prompt and session end is kept. There is one per prompt.
///
/// What is dropped is the bulk: finished tool calls and the events that finished them.
fn compact_hook_events(events: Vec<HookEvent>) -> Vec<HookEvent> {
    let mut keep = vec![false; events.len()];
    {
        let mut open: Vec<usize> = Vec::new();
        let mut closed_by: Vec<Option<usize>> = vec![None; events.len()];
        let mut boundary: HashMap<&str, usize> = HashMap::new();
        let mut verdict: HashMap<&str, usize> = HashMap::new();
        let mut prompt: HashMap<&str, usize> = HashMap::new();
        let mut newest: Option<usize> = None;
        let mut newest_unowned: Option<usize> = None;
        let later = |best: Option<usize>, i: usize| match best {
            Some(b) if events[b].ts >= events[i].ts => Some(b),
            _ => Some(i),
        };
        for (i, e) in events.iter().enumerate() {
            let name = e.hook_event_name.as_str();
            if name == "PreToolUse" && e.tool_use_id.is_some() {
                open.push(i);
            } else {
                open.retain(|&j| {
                    let ends = ends_tool(e, &events[j]);
                    if ends {
                        closed_by[j] = Some(i);
                    }
                    !ends
                });
            }
            newest = later(newest, i);
            if let Some(sid) = e.session_id.as_deref() {
                if sid == CURSOR_UNOWNED {
                    newest_unowned = later(newest_unowned, i);
                }
                if matches!(name, "Stop" | "UserPromptSubmit") {
                    boundary.insert(sid, i);
                }
                if matches!(name, "Stop" | "StopFailure") && e.agent_id.is_none() {
                    verdict.insert(sid, i);
                }
                if name == "UserPromptSubmit" {
                    prompt.insert(sid, i);
                }
            }
            if e.from_cursor && matches!(name, "UserPromptSubmit" | "SessionEnd") {
                keep[i] = true;
            }
        }
        let chosen = open
            .into_iter()
            .chain(boundary.into_values())
            .chain(verdict.into_values())
            .chain(prompt.into_values())
            .chain(newest)
            .chain(newest_unowned);
        for i in chosen {
            keep[i] = true;
        }
        for (i, by) in closed_by.into_iter().enumerate() {
            if let Some(by) = by.filter(|_| keep[i]) {
                keep[by] = true;
            }
        }
    }
    events
        .into_iter()
        .zip(keep)
        .filter_map(|(e, k)| k.then_some(e))
        .collect()
}

/// Cursor's main process and the wall-clock instant it claimed the profile, or `None` when
/// Cursor is not running in this clone.
///
/// `~/.config/Cursor/code.lock` holds the main process's pid and is written once at startup.
/// Its mtime is the process start in the same clock the hook timestamps use, which is what
/// makes it usable directly: no boot time, no clock-tick conversion.
///
/// The pid is checked against the container's own `/proc`, never this host's, for the same
/// reason [`read_sessions`] does it. `cmdline` stands in for a `procStart` guard: a reused
/// pid running something else fails it, and Cursor's own renderer children carry a `--type=`
/// argument the main process does not.
fn cursor_process(root: &Path) -> Option<(i64, f64)> {
    let lock = root.join("home/rmng/.config/Cursor/code.lock");
    let meta = std::fs::metadata(&lock).ok()?;
    let started = meta
        .modified()
        .ok()?
        .duration_since(std::time::UNIX_EPOCH)
        .ok()?
        .as_secs_f64();
    let pid: i64 = std::fs::read_to_string(&lock).ok()?.trim().parse().ok()?;
    let raw = std::fs::read(root.join("proc").join(pid.to_string()).join("cmdline")).ok()?;
    let mut args = raw
        .split(|b| *b == 0)
        .filter(|a| !a.is_empty())
        .map(String::from_utf8_lossy);
    if !args.next()?.ends_with("/cursor") {
        return None;
    }
    if args.any(|a| a.starts_with("--type=")) {
        return None;
    }
    Some((pid, started))
}

/// Cursor's conversations, shaped as sessions so one resolver covers both agents.
///
/// Cursor publishes no registry: there is no `~/.claude/sessions` equivalent to read, and a
/// clone worked only through Cursor has none of those files at all. The hook stream is the
/// whole signal, so a conversation is reconstructed from it:
///
/// - Only a conversation that has received a `UserPromptSubmit` counts. A Cursor subagent
///   runs under its own conversation id and never gets one, and it never fires its own
///   `Stop` either (it ends with a `SubagentStop` on the parent), so counting it would leave
///   a session that reads as mid-turn forever.
/// - A turn that has ended maps to `idle`, the same status Claude Code publishes for it.
///   `aborted` and `error` are ends too: all three want a human before anything else happens.
/// - A turn in flight maps to `busy`, which carries the same two states it does for Claude
///   Code: generating, or blocked inside a tool call. [`build_view`] already separates those
///   two with the in-flight tool set, and that is the right split for Cursor as well.
///
/// Mapping an open turn to no status instead would look more cautious and measures worse.
/// The statusless fallback is transcript mtime, and Cursor writes a conversation's transcript
/// only when the turn ends: through a 25-second generation the file was observed not to move
/// once. A clone was called idle 17 seconds before its turn actually finished because of it.
///
/// Events older than the current Cursor process belong to a previous one. Without that cut a
/// Cursor killed mid-turn leaves a conversation that never sees its `Stop` and reads as
/// working for as long as the log survives.
///
/// The work Cursor does not name gets one session of its own, [`CURSOR_UNOWNED`], and that one
/// is bounded by time rather than by a `Stop`, because nothing ever sends a `Stop` for a
/// conversation that was never named. It exists only while its events keep arriving, so it
/// cannot read busy forever the way an unbounded one would. `MOVING_WINDOW_S` is the bound and
/// it is comfortable: across 3.3 hours of one clone's unowned stream, 2 of 487 gaps between
/// consecutive events exceeded it, and both were real pauses between stretches of work.
pub fn read_cursor_sessions(root: &Path, events: &[HookEvent], now: f64) -> Vec<Session> {
    let Some((pid, started)) = cursor_process(root) else {
        return Vec::new();
    };
    let stops = latest_live_stop(events);
    let mut order: Vec<&str> = Vec::new();
    let mut ended: HashSet<&str> = HashSet::new();
    for e in events.iter().filter(|e| e.from_cursor && e.ts >= started) {
        let Some(sid) = e.session_id.as_deref() else {
            continue;
        };
        match e.hook_event_name.as_str() {
            "UserPromptSubmit" => {
                if !order.contains(&sid) {
                    order.push(sid);
                }
                ended.remove(sid);
            }
            "SessionEnd" => {
                ended.insert(sid);
            }
            _ => {}
        }
    }
    // Fresh enough to still be work. Same `stops` rule as a named conversation, so a `Stop`
    // that ever does arrive unowned ends this one too.
    let unowned = unowned_last_seen(events, started)
        .filter(|at| now - at <= MOVING_WINDOW_S)
        .map(|_| CURSOR_UNOWNED);

    order
        .into_iter()
        .filter(|sid| !ended.contains(sid))
        .chain(unowned)
        .map(|sid| Session {
            pid,
            session_id: sid.to_string(),
            status: Some(
                if stops.contains_key(sid) {
                    "idle"
                } else {
                    "busy"
                }
                .to_string(),
            ),
            alive: true,
            ..Default::default()
        })
        .collect()
}

/// Cursor, the flavour whose sessions are rebuilt out of the shared hook log.
///
/// Cursor's conversations come out of that log, so a clone running Cursor has to read it
/// before the verdict rather than after.
///
/// **The ordering problem, and how it is settled.** [`read_cursor_sessions`] is the one
/// reader that needs evidence it does not produce: the hook log, and the clone clock taken
/// from it. Three ways to fit that behind an interface every flavour satisfies were open:
///
/// - An ordering rule on the interface, "read Cursor after whoever opens the hook log". That
///   is exactly the coupling this interface exists to remove. It cannot be said in a
///   signature, so nothing enforces it, and the next flavour that needs the log revives it.
/// - A two-phase read, handing every flavour the merged evidence in a second pass. Three of
///   the four have nothing to do in a second phase, and it makes the shared interface pay for
///   one flavour's need.
/// - Cursor opens the hook log itself, which is what this does.
///
/// It costs nothing, because the log was already being read eagerly on exactly this gate, and
/// the events come back on the [`Reading`] so that nobody reads the file twice (see
/// [`Reading::hook_log_read`]). It is also the only one of the three that keeps the fold
/// honest: what Cursor folds over must be the hook log ALONE. Codex's and Pi's events are
/// synthesized from their own transcripts, and letting them in would raise [`clone_now`]
/// above the newest hook stamp and move the freshness cut that bounds the work Cursor never
/// named.
pub(crate) struct CursorFlavor;

impl AgentFlavor for CursorFlavor {

    /// Cursor actually running, which is two small file reads, so a clone without it never
    /// opens the hook log at all and leaves the registry fast path untouched.
    fn present(root: &Path) -> bool {
        cursor_process(root).is_some()
    }

    fn read(root: &Path) -> Reading {
        let events = read_hook_events(root);
        // Stamped AFTER the log is read, never before, for the reason [`clone_now`] gives.
        let now = clone_now(&events);
        Reading {
            sessions: read_cursor_sessions(root, &events, now),
            events,
            hook_log_read: true,
        }
    }
}

// ---------------------------------------------------------------------------------------
// Codex
// ---------------------------------------------------------------------------------------

/// Every rollout a running `codex` has open, as `(pid, path)`.
///
/// **Why the file descriptor.** Codex publishes no registry: there is no `~/.claude/sessions`
/// equivalent and no lock file naming the running process. What it does do is hold its own
/// rollout open for append for as long as the session lives, so `/proc/<pid>/fd` is an exact
/// map from process to session. It is better evidence than the two heuristics available
/// otherwise: a rollout's mtime cannot tell a finished session from a killed one, and matching
/// on `cwd` cannot separate two sessions started in the same directory.
///
/// A rollout no live process holds is over, whatever its last record says. That is what keeps
/// a Codex killed mid-turn from reading as working until the file is deleted.
///
/// The container's own `/proc` is read, never this host's, for the reason [`read_sessions`]
/// gives. `argv[0]`'s basename is matched whole: a clone named `w-s4-codex-rev` runs an
/// `avahi-daemon [w-s4-codex-rev.local]` that any substring match reads as a live agent.
fn codex_rollouts(root: &Path) -> Vec<(i64, PathBuf)> {
    let proc = root.join("proc");
    let Ok(entries) = std::fs::read_dir(&proc) else {
        return Vec::new();
    };
    let mut out: Vec<(i64, PathBuf)> = Vec::new();
    for entry in entries.flatten() {
        let Some(pid) = entry
            .file_name()
            .to_str()
            .and_then(|n| n.parse::<i64>().ok())
        else {
            continue;
        };
        let Ok(raw) = std::fs::read(entry.path().join("cmdline")) else {
            continue;
        };
        let argv0 = raw.split(|b| *b == 0).next().unwrap_or_default();
        let argv0 = String::from_utf8_lossy(argv0);
        if Path::new(argv0.as_ref())
            .file_name()
            .is_none_or(|n| n != "codex")
        {
            continue;
        }
        // A process that exits mid-walk takes its whole fd directory with it, which is an
        // ordinary close rather than an error.
        let Ok(fds) = std::fs::read_dir(entry.path().join("fd")) else {
            continue;
        };
        for fd in fds.flatten() {
            let Ok(target) = std::fs::read_link(fd.path()) else {
                continue;
            };
            let named = target
                .file_name()
                .and_then(|n| n.to_str())
                .is_some_and(|n| n.starts_with("rollout-") && n.ends_with(".jsonl"));
            if named {
                // The link is the path INSIDE the container. Re-root it to reach the file.
                let rooted = root.join(target.strip_prefix("/").unwrap_or(&target));
                out.push((pid, rooted));
            }
        }
    }
    out.sort();
    out.dedup();
    out
}

/// The tool-call payload names, and the output that closes each one.
///
/// Codex calls a tool three ways depending on how the model addressed it, and the pairing is
/// `call_id` in every case. Anything here that is not the whole set degrades the same way a
/// missing `PostToolUse` does: the call reads as in flight forever.
const CODEX_TOOL_CALLS: [&str; 4] = [
    "custom_tool_call",
    "function_call",
    "local_shell_call",
    "web_search_call",
];

/// Whether this payload type closes a tool call.
fn codex_tool_output(kind: &str) -> bool {
    kind.ends_with("_call_output")
}

/// One rollout, folded into the same events the hook probe writes for Claude Code.
///
/// The mapping is exact rather than approximate, which is why one set of folds serves both
/// agents. Measured against Codex CLI 0.144.4 on 2026-08-08:
///
/// | Claude Code hook | Codex rollout record |
/// |---|---|
/// | `UserPromptSubmit` | `event_msg` / `user_message` |
/// | `PreToolUse` | `response_item` / `custom_tool_call`, `function_call`, `local_shell_call` |
/// | `PostToolUse` | the matching `…_call_output`, paired on `call_id` |
/// | `Stop` + `last_assistant_message` | `event_msg` / `task_complete` + `last_agent_message` |
///
/// A call still open is the whole reason this is read at all: a Codex sitting on its "Would
/// you like to run the following command?" prompt writes the call and no output, which is the
/// same shape as a `PreToolUse` nobody posted, and [`in_flight_tools`] already knows what that
/// means.
///
/// The stamps are the clone's own, taken from each line rather than from the file, so they
/// difference against each other exactly as hook stamps do.
fn codex_events(path: &Path, session: &str) -> Vec<HookEvent> {
    let Ok(body) = std::fs::read_to_string(path) else {
        return Vec::new();
    };
    let mut out: Vec<HookEvent> = Vec::new();
    for line in body.lines() {
        let Some(raw) = CodexRecord::parse(line) else {
            continue;
        };
        let Some(kind) = raw.payload_kind() else {
            continue;
        };
        let ts = raw
            .timestamp
            .as_deref()
            .and_then(transcript::ts_secs)
            .unwrap_or(0.0);
        let str_at = |key: &str| raw.str_at(key);
        let base = HookEvent {
            session_id: Some(session.to_string()),
            ts,
            ..Default::default()
        };
        let named = match (raw.kind.as_deref(), kind) {
            (Some("event_msg"), "user_message") => HookEvent {
                hook_event_name: "UserPromptSubmit".into(),
                ..base
            },
            (Some("event_msg"), "task_complete") => HookEvent {
                hook_event_name: "Stop".into(),
                last_assistant_message: str_at("last_agent_message"),
                ..base
            },
            (Some("response_item"), call) if CODEX_TOOL_CALLS.contains(&call) => HookEvent {
                hook_event_name: "PreToolUse".into(),
                tool_name: str_at("name"),
                tool_use_id: str_at("call_id"),
                // `input` on a custom tool call, `arguments` on a function call. Both are the
                // whole of what the tool was asked to do.
                tool_input: str_at("input").or_else(|| str_at("arguments")),
                ..base
            },
            (Some("response_item"), out_kind) if codex_tool_output(out_kind) => HookEvent {
                hook_event_name: "PostToolUse".into(),
                tool_use_id: str_at("call_id"),
                ..base
            },
            _ => continue,
        };
        out.push(named);
    }
    out
}

/// Codex, whose sessions are the rollouts its own live processes hold open.
///
/// Codex brings its own evidence rather than the hook log's: it fires no hooks, and its
/// rollout carries the same four records the probe would have written.
pub(crate) struct CodexFlavor;

impl AgentFlavor for CodexFlavor {

    /// The sessions directory existing, which is one `stat`, so a clone that has never run
    /// Codex reads nothing further.
    ///
    /// Deliberately NOT `!codex_rollouts(root).is_empty()`, which is the question the gate
    /// would rather ask: [`codex_rollouts`] runs again inside [`CodexFlavor::read`], so
    /// asking it here makes a clone that IS running Codex walk `/proc` twice on every
    /// four-second tick. A clone with a stale sessions directory and no live Codex passes
    /// this gate and pays for one walk, which is exactly what it paid before adapters
    /// existed; a clone that never ran Codex now pays nothing at all.
    fn present(root: &Path) -> bool {
        codex_sessions(root).is_dir()
    }

    /// Codex's sessions, shaped so one resolver covers every agent.
    ///
    /// Like Cursor, Codex publishes no status of its own, so the turn state is read off the
    /// stream instead: a session whose newest turn has a `task_complete` is `idle`, and one whose
    /// newest turn has not is `busy`. `busy` carries the same two states it does everywhere else,
    /// generating or blocked inside a tool call, and [`build_session_view`] separates them with
    /// the in-flight tool set.
    ///
    /// Liveness comes from [`codex_rollouts`] rather than from the file, so a session is listed
    /// only while a process actually holds it open.
    fn read(root: &Path) -> Reading {
        let mut sessions = Vec::new();
        let mut events = Vec::new();
        for (pid, path) in codex_rollouts(root) {
            let Some(id) = path
                .file_stem()
                .and_then(|s| s.to_str())
                .and_then(codex_session_id)
            else {
                continue;
            };
            let mine = codex_events(&path, id);
            // Whether the newest turn is still open, decided by which boundary came last in the
            // file rather than by which carries the later stamp. A rollout is appended to in
            // order, so its order is the fact; a stamp comparison would additionally be betting
            // on the clock never stepping back. A rollout with no prompt in it at all is a
            // session sitting at its first prompt, which is idle.
            let open = mine
                .iter()
                .fold(false, |open, e| match e.hook_event_name.as_str() {
                    "UserPromptSubmit" => true,
                    "Stop" => false,
                    _ => open,
                });
            sessions.push(Session {
                pid,
                session_id: id.to_string(),
                status: Some(if open { "busy" } else { "idle" }.to_string()),
                alive: true,
                ..Default::default()
            });
            events.extend(mine);
        }
        Reading {
            sessions,
            events,
            ..Default::default()
        }
    }
}


/// The clone's clock for this pass: this server's, raised to the newest hook stamp.
///
/// Stamped AFTER the log is read, never before. A hook that fires during the read would
/// otherwise carry a timestamp later than `now`, and the tool-call age computed from the pair
/// came out negative. The model noticed before I did, calling a `running_for_seconds` of -1
/// "invalid" and reading the clone as hung because of it.
fn clone_now(events: &[HookEvent]) -> f64 {
    let now = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0.0, |d| d.as_secs_f64());
    events.iter().map(|e| e.ts).fold(now, f64::max)
}

/// When the Cursor work nobody named was last seen, counting only this Cursor process's own.
pub fn unowned_last_seen(events: &[HookEvent], started: f64) -> Option<f64> {
    events
        .iter()
        .filter(|e| e.ts >= started && e.session_id.as_deref() == Some(CURSOR_UNOWNED))
        .map(|e| e.ts)
        .fold(None, |best: Option<f64>, ts| {
            Some(best.map_or(ts, |b| b.max(ts)))
        })
}

/// The subagents a `Stop` reports as still running, or `None` when it reported nothing at all.
///
/// This is Claude Code's own answer to "what is still going", and it is the only reliable one
/// for a subagent. `SubagentStop` is not: on `haoran-dev-329` over two days, 112 of about 119
/// subagents ended without ever firing it. Measured against that log, the report separates the
/// two cases perfectly. Every subagent a `Stop` named went on to fire again, all 112 of them,
/// and every subagent it left out never fired again, also all 112.
///
/// `None` and an empty list are different answers, which is why [`HookEvent::background_tasks`]
/// keeps them apart. An empty list says nothing is running and retires the lot. `None` says the
/// payload carried no list, so it settles nothing and retires nobody.
fn still_running(stop: &HookEvent) -> Option<HashSet<&str>> {
    Some(
        stop.background_tasks
            .as_ref()?
            .iter()
            .filter(|t| t.kind == "subagent")
            .map(|t| t.id.as_str())
            .collect(),
    )
}

/// `PreToolUse` minus everything that ends it: the tool call each owner is sitting inside.
///
/// This is the whole signal on the statusless entrypoints, which publish no `status` at all.
/// It is also what keeps a busy session from reading as finished: without it the judge sees no
/// in-flight work and no background task and concludes "idle at its prompt". Measured on the
/// 323 pilot views that carry one: 8 false alarms with this evidence, 41 without.
///
/// A matching `PostToolUse` is not the only thing that ends a call, and believing it was cost
/// three hours of one clone reading as hung. **Interrupting a tool call fires no
/// `PostToolUse`**: the operator presses escape, types something else, and the call is over
/// with nothing to say so. The turn boundary that follows says it, which is why the retirement
/// rule is stated in terms of owners rather than pairs.
///
/// An operator who presses escape and then types nothing reaches no boundary at all, and this
/// fold holds those calls open forever. [`drop_interrupted`] closes that gap from the
/// transcript, which is where the interrupt is actually written down.
pub fn in_flight_tools(events: &[HookEvent]) -> Vec<&HookEvent> {
    let mut live: Vec<&HookEvent> = Vec::new();
    for e in events {
        if e.hook_event_name == "PreToolUse" && e.tool_use_id.is_some() {
            live.push(e);
        } else {
            live.retain(|x| !ends_tool(e, x));
        }
    }
    live
}

/// Whether `e` ends the tool call `call` that came before it: the one rule
/// [`in_flight_tools`] folds with, and [`compact_hook_events`] keeps evidence by.
fn ends_tool(e: &HookEvent, call: &HookEvent) -> bool {
    match e.hook_event_name.as_str() {
        "PostToolUse" | "PostToolUseFailure" => {
            e.tool_use_id.is_some() && call.tool_use_id == e.tool_use_id
        }
        // A turn boundary ends that session's MAIN-AGENT calls: the agent cannot be inside a
        // tool call and have finished its turn. A subagent is not retired by the boundary
        // itself, because a background agent outlives the turn that launched it.
        "Stop" | "UserPromptSubmit" | "SessionEnd" if e.agent_id.is_none() => {
            call.session_id == e.session_id
                && match call.agent_id.as_deref() {
                    None => true,
                    // A `Stop` also carries what the agent still has running, and that list
                    // is the only thing that ever reports a subagent which died without firing
                    // `SubagentStop`. Anything of this session's that it does not name is over.
                    Some(aid) => still_running(e).is_some_and(|running| !running.contains(aid)),
                }
        }
        // A subagent's own close ends whatever it was sitting inside.
        "SubagentStop" | "StopFailure" => e.agent_id.is_some() && call.agent_id == e.agent_id,
        _ => false,
    }
}

/// The newest `Stop` per session, dropped once a later `UserPromptSubmit` supersedes it.
///
/// Its `last_assistant_message` goes stale the moment the next turn opens: left in, it
/// described a clone hung inside `curl` as waiting on named pipes, which is what the
/// previous turn had been about.
fn latest_live_stop(events: &[HookEvent]) -> HashMap<&str, &HookEvent> {
    let mut out: HashMap<&str, &HookEvent> = HashMap::new();
    for e in events {
        let Some(sid) = e.session_id.as_deref() else {
            continue;
        };
        match e.hook_event_name.as_str() {
            "Stop" => {
                out.insert(sid, e);
            }
            "UserPromptSubmit" => {
                out.remove(sid);
            }
            _ => {}
        }
    }
    out
}

/// Seconds since each session's newest `UserPromptSubmit`, on the clone's own clock.
///
/// Nothing in the verdict uses this. It exists for [`crate::stucklog`], and it is the one number
/// that separates "the agent carried on by itself" from "somebody typed something": a session
/// that comes back to life carrying a prompt age older than the stretch it spent reported idle
/// was never prompted, so whatever called it idle was wrong. Reconstructing that from the
/// transcript alone is not possible after the clone is gone, and the hook log dies with it.
///
/// Both stamps are the clone's, so the difference is sound. Clamped at zero for the same reason
/// [`build_session_view`] clamps its tool ages: a hook that fires during the read lands ahead of
/// `now`, and a negative age is not a fact about anything.
fn prompt_ages(events: &[HookEvent], now: f64) -> HashMap<&str, f64> {
    let mut out = HashMap::new();
    for e in events
        .iter()
        .filter(|e| e.hook_event_name == "UserPromptSubmit")
    {
        if let Some(sid) = e.session_id.as_deref() {
            out.insert(sid, (now - e.ts).max(0.0));
        }
    }
    out
}

/// A `StopFailure` matters only while it is the session's last word. Once a normal `Stop`
/// follows it the agent recovered, and showing the error anyway produced confident false
/// alarms off errors twenty minutes stale.
fn current_api_errors(events: &[HookEvent]) -> HashMap<&str, &HookEvent> {
    let mut out: HashMap<&str, &HookEvent> = HashMap::new();
    for e in events {
        let Some(sid) = e.session_id.as_deref() else {
            continue;
        };
        match e.hook_event_name.as_str() {
            "StopFailure" if e.agent_id.is_none() => {
                out.insert(sid, e);
            }
            "Stop" if e.agent_id.is_none() => {
                out.remove(sid);
            }
            _ => {}
        }
    }
    out
}

// ---------------------------------------------------------------------------------------
// The view handed to the model
// ---------------------------------------------------------------------------------------

/// One owner's transcript: how long it has been untouched, and where it is.
///
/// The age is what nearly every reader wants. The path is here for the one question mtime
/// cannot answer, which is whether the turn was interrupted (see [`ends_interrupted`]).
struct Transcript {
    /// Seconds since the file was last written.
    quiet: f64,
    /// `None` on the synthetic entry standing in for work Cursor never named, which has no
    /// file behind it.
    path: Option<PathBuf>,
}

/// Every transcript under `root`, keyed by the session or conversation id it belongs to.
///
/// All three agents' trees are read the same way, because the file stem is the id in all three
/// (see [`transcript::CURSOR_PROJECTS`] for the one that is least obviously so). Contents are
/// read for one line and no more: everything else the judge used to get by parsing JSONL now
/// arrives on a hook payload instead.
///
/// One budget across all three trees, threaded rather than reset per tree: this bounds what one
/// four-second tick may touch, and a clone keeps every project it has ever opened.
fn transcript_silence(root: &Path, now: f64) -> HashMap<String, Transcript> {
    let mut out: HashMap<String, Transcript> = HashMap::new();
    let home = root.join(transcript::HOME);
    let walk = Walk::all().skipping(&["subagent-artifacts"]);
    let mut budget = transcript::MAX_TICK_WALK_FILES;
    for tree in [
        transcript::CLAUDE_PROJECTS,
        transcript::CURSOR_PROJECTS,
        transcript::CODEX_SESSIONS,
    ] {
        transcript::walk_jsonl(&home.join(tree), walk, &mut budget, &mut |entry| {
            let Ok(meta) = entry.metadata() else { return };
            let Ok(mtime) = meta.modified() else { return };
            let path = entry.path();
            let age = now
                - mtime
                    .duration_since(std::time::UNIX_EPOCH)
                    .map_or(now, |d| d.as_secs_f64());
            let stem = path
                .file_stem()
                .and_then(|s| s.to_str())
                .unwrap_or_default();
            // A subagent transcript is named `agent-<id>.jsonl` under a `subagents/` dir, and
            // a Codex rollout carries its start time before its id.
            let id = codex_session_id(stem)
                .unwrap_or_else(|| stem.strip_prefix("agent-").unwrap_or(stem))
                .to_string();
            // Newest wins on both fields together: one id can appear under two projects, and a
            // path taken from the older copy would answer for a transcript nobody is writing.
            match out.get(&id) {
                Some(prev) if prev.quiet <= age => {}
                _ => {
                    out.insert(
                        id,
                        Transcript {
                            quiet: age,
                            path: Some(path),
                        },
                    );
                }
            }
        });
    }
    out
}

/// The text Claude Code writes into a transcript when a person stops the agent mid-turn.
///
/// Two forms, `[Request interrupted by user]` and `[Request interrupted by user for tool use]`,
/// so the prefix is what matches.
const INTERRUPT_MARKER: &str = "[Request interrupted by user";

/// Whether this transcript's last record is an interrupt.
///
/// **Why a file is read at all here.** An interrupt is the one turn ending that fires no hook.
/// The operator presses escape, every tool call the agent and its subagents were inside is
/// cancelled, and the event log gets nothing: no `PostToolUse`, no `SubagentStop`, no `Stop`.
/// [`in_flight_tools`] can then only retire those calls at the next turn boundary, and if
/// nobody types again there is no next boundary. Measured on clone `pega-dev-351` on
/// 2026-08-07: two `Agent` calls interrupted at 08:52:40 still read as in flight 24 minutes
/// later, and the judge answered `working` on every four-second tick because two subagents
/// appeared to be running. The transcript is the only place that interrupt is written down.
///
/// Only the transcript's last record is read, from the end, so a 200 MB transcript costs the
/// same as a small one ([`transcript::last_record`]). A record too large for that window, or one
/// that will not parse, reads as no interrupt: the failure has to fall on the side of leaving a
/// live call alone.
fn ends_interrupted(path: &Path) -> bool {
    let Some(last) = transcript::last_record(path) else {
        return false;
    };
    let Some(raw) = ClaudeRecord::parse(&last) else {
        return false;
    };
    // A user-role record, so an assistant merely quoting the marker is not mistaken for one.
    if raw.speaker() != Some("user") {
        return false;
    }
    raw.said().trim_start().starts_with(INTERRUPT_MARKER)
}

/// Drop every call whose owner's transcript ends on an interrupt.
///
/// Owner is the subagent when there is one and the session's main agent otherwise, which is
/// exactly how transcripts are filed, so one owner is one file. At most one file is read per
/// owner holding a live call, which on a healthy clone is nothing at all.
fn drop_interrupted<'a>(
    tools: Vec<&'a HookEvent>,
    transcripts: &HashMap<String, Transcript>,
) -> Vec<&'a HookEvent> {
    let mut seen: HashMap<&str, bool> = HashMap::new();
    let mut kept: Vec<&'a HookEvent> = Vec::new();
    for t in tools {
        let owner = t
            .agent_id
            .as_deref()
            .or(t.session_id.as_deref())
            .unwrap_or_default();
        let interrupted = match seen.get(owner) {
            Some(known) => *known,
            None => {
                let verdict = transcripts
                    .get(owner)
                    .and_then(|t| t.path.as_deref())
                    .is_some_and(ends_interrupted);
                seen.insert(owner, verdict);
                verdict
            }
        };
        if !interrupted {
            kept.push(t);
        }
    }
    kept
}

/// Size and staleness of each background task's output file. These live under `/tmp`, not
/// under the home, which is why the whole module works from the container root.
fn background_outputs(root: &Path, now: f64) -> HashMap<String, (u64, f64)> {
    let mut out = HashMap::new();
    let Ok(tmp) = std::fs::read_dir(root.join("tmp")) else {
        return out;
    };
    for claude_dir in tmp.flatten() {
        if !claude_dir
            .file_name()
            .to_string_lossy()
            .starts_with("claude-")
        {
            continue;
        }
        // /tmp/claude-*/<slug>/<session>/tasks/*.output
        let Ok(slugs) = std::fs::read_dir(claude_dir.path()) else {
            continue;
        };
        for slug in slugs.flatten() {
            let Ok(sessions) = std::fs::read_dir(slug.path()) else {
                continue;
            };
            for session in sessions.flatten() {
                let Ok(tasks) = std::fs::read_dir(session.path().join("tasks")) else {
                    continue;
                };
                for task in tasks.flatten() {
                    let path = task.path();
                    if path.extension().is_none_or(|x| x != "output") {
                        continue;
                    }
                    let Ok(meta) = task.metadata() else { continue };
                    let Ok(mtime) = meta.modified() else { continue };
                    let age = now
                        - mtime
                            .duration_since(std::time::UNIX_EPOCH)
                            .map_or(now, |d| d.as_secs_f64());
                    let id = path
                        .file_stem()
                        .and_then(|s| s.to_str())
                        .unwrap_or_default();
                    out.insert(id.to_string(), (meta.len(), age));
                }
            }
        }
    }
    out
}

/// Everything read or folded once per clone, whatever number of sessions then read from it.
///
/// The folds are clone-wide because the event log is: one file holds every session's stream.
/// Scoping happens where the view is built, by owner, never here.
pub struct CloneFacts<'a> {
    /// Each owner's transcript, keyed by session or conversation id.
    silence: HashMap<String, Transcript>,
    /// Size and staleness of each background task's output file, keyed by task id.
    outputs: HashMap<String, (u64, f64)>,
    /// Every tool call still open, each carrying the owner that will close it.
    tools: Vec<&'a HookEvent>,
    /// The newest live `Stop` per session.
    stops: HashMap<&'a str, &'a HookEvent>,
    /// The `StopFailure` each session is still sitting on, if any.
    errors: HashMap<&'a str, &'a HookEvent>,
}

impl<'a> CloneFacts<'a> {
    pub fn read(root: &Path, events: &'a [HookEvent], now: f64) -> Self {
        let mut silence = transcript_silence(root, now);
        // The work Cursor never named has no transcript to be silent for, and no entry here
        // reads as `quiet_for_seconds: 1000000000`, which the judge is right to call a dead
        // agent. How long since it last fired is the same quantity, so that is what it gets.
        if let Some(at) = unowned_last_seen(events, f64::NEG_INFINITY) {
            silence.insert(
                CURSOR_UNOWNED.to_string(),
                Transcript {
                    quiet: (now - at).max(0.0),
                    path: None,
                },
            );
        }
        // The hook fold first, then the one ending it cannot see. An interrupt fires nothing,
        // so a call it cancelled stays open in the fold until the next turn boundary, and a
        // session nobody types into again never reaches one.
        let tools = drop_interrupted(in_flight_tools(events), &silence);
        Self {
            silence,
            outputs: background_outputs(root, now),
            tools,
            stops: latest_live_stop(events),
            errors: current_api_errors(events),
        }
    }
}

impl<'a> CloneFacts<'a> {
    /// [`CloneFacts::read`] for a clone whose transcripts are already known, read without the
    /// walk of every transcript tree: `transcripts` (session id and path) stand in for it, and
    /// the background task outputs, which only a running turn is judged by, are left out.
    ///
    /// For a clone whose every session is idle, which the judge also settles without either
    /// read (see [`read_clone_at`]).
    pub(crate) fn of_transcripts(
        events: &'a [HookEvent],
        now: f64,
        transcripts: Vec<(String, PathBuf)>,
    ) -> Self {
        let silence: HashMap<String, Transcript> = transcripts
            .into_iter()
            .filter_map(|(id, path)| {
                let mtime = std::fs::metadata(&path).ok()?.modified().ok()?;
                let age = now
                    - mtime
                        .duration_since(std::time::UNIX_EPOCH)
                        .map_or(now, |d| d.as_secs_f64());
                Some((
                    id,
                    Transcript {
                        quiet: age,
                        path: Some(path),
                    },
                ))
            })
            .collect();
        let tools = drop_interrupted(in_flight_tools(events), &silence);
        Self {
            silence,
            outputs: HashMap::new(),
            tools,
            stops: latest_live_stop(events),
            errors: current_api_errors(events),
        }
    }
}

impl CloneFacts<'_> {
    /// The transcript filed under this session or conversation id, the newest one when two
    /// projects hold the id.
    pub(crate) fn transcript_path(&self, id: &str) -> Option<&Path> {
        self.silence.get(id).and_then(|t| t.path.as_deref())
    }

    /// The tool use id of session `sid`'s newest open main-agent call: the call that
    /// [`build_session_view`] lists last with `by: "main agent"`.
    pub(crate) fn main_call_id(&self, sid: &str) -> Option<&str> {
        self.tools
            .iter()
            .filter(|t| t.session_id.as_deref() == Some(sid))
            .rfind(|t| t.agent_id.is_none())
            .and_then(|t| t.tool_use_id.as_deref())
    }
}

/// Every live session in one clone, each with the agent it belongs to, plus the hook log and
/// the clone clock folded from it. The session list's read (`crate::sessions`), on the same
/// flavours and gates as [`read_clone_at`], with the hook log always read.
pub(crate) fn read_live(root: &Path) -> (Vec<(wire::session::AgentKind, Session)>, Vec<HookEvent>, f64) {
    use wire::session::AgentKind;
    let mut sessions: Vec<(AgentKind, Session)> = Vec::new();
    let mut events: Vec<HookEvent> = Vec::new();
    let mut hooks_read = false;
    let readers: [(AgentKind, Flavor); 3] = [
        (AgentKind::Claude, Flavor::of::<ClaudeCodeFlavor>()),
        (AgentKind::Cursor, Flavor::of::<CursorFlavor>()),
        (AgentKind::Codex, Flavor::of::<CodexFlavor>()),
    ];
    for (agent, f) in readers {
        if !(f.present)(root) {
            continue;
        }
        let got = (f.read)(root);
        hooks_read |= got.hook_log_read;
        // A registry record that does not parse reads as the judge's "may still be running"
        // sentinel, which has no id. The list could neither name nor address it.
        sessions.extend(
            got.sessions
                .into_iter()
                .filter(|s| s.alive && !s.session_id.is_empty())
                .map(|s| (agent, s)),
        );
        events.extend(got.events);
    }
    if !hooks_read {
        events.extend(read_hook_events(root));
    }
    let now = clone_now(&events);
    (sessions, events, now)
}

/// Everything the model is told about ONE session.
///
/// Scoping is the whole design. A clone keeps every transcript it has ever written and every
/// event it has ever fired, and it runs several independent agents at once, so a view that
/// pools them hands the judge evidence belonging to nobody. Asked one question over that pool,
/// the model has no way to say "this session is working and that one is wedged", and any one
/// stale item vetoes every live one. Only this session's own evidence gets in.
///
/// A subagent's work counts as its parent's, because the parent is what it reports back to.
pub fn build_session_view(session: &Session, facts: &CloneFacts, now: f64) -> Value {
    let sid = session.session_id.as_str();
    let tools: Vec<&&HookEvent> = facts
        .tools
        .iter()
        .filter(|t| t.session_id.as_deref() == Some(sid))
        .collect();
    // Sitting inside a tool call is blocked in it, not generating. Both states publish `busy`,
    // so the registry cannot tell them apart and this is what does. A subagent's call does not
    // block its parent: the parent is inside its own `Task` call, which is counted here.
    let blocked = tools.iter().any(|t| t.agent_id.is_none());

    let quiet = facts.silence.get(sid).map_or(f64::MAX, |t| t.quiet);
    let stop = facts.stops.get(sid).copied();

    // A cli session publishes `status`, and `busy` minus "sitting in a tool call" is
    // generation. A statusless entrypoint falls back to transcript mtime. Reading that
    // fallback from the hook fold instead looks more principled and measured worse: over
    // a Cursor-heavy run it changed four verdicts and was wrong on all four.
    let generating = match session.status.as_deref() {
        Some(status) => status == "busy" && !blocked,
        None => quiet <= MOVING_WINDOW_S,
    };

    let out_tasks: Vec<Value> = stop
        .iter()
        .flat_map(|e| e.background_tasks.iter().flatten())
        .map(|task| {
            let got = facts.outputs.get(&task.id);
            json!({
                "kind": task.kind,
                "what": task.command.clone().or_else(|| task.agent_type.clone()),
                "description": task.description,
                "output_bytes": got.map(|(b, _)| *b),
                "producing_output": got.is_some_and(|(_, age)| *age <= MOVING_WINDOW_S),
                // Null, never zero, when there is no output file to age. Zero reads as
                // "it wrote something a moment ago", which is the opposite of what an
                // absent file means, and it reads that way in the direction of `working`.
                "output_still_for_seconds": got.map(|(_, age)| age.round()),
            })
        })
        .collect();

    let out_tools: Vec<Value> = tools
        .iter()
        .map(|t| {
            json!({
                "tool": t.tool_name,
                "input": t.tool_input,
                "by": if t.agent_id.is_some() { "subagent" } else { "main agent" },
                // Both stamps come from the clone's own clock, so the difference is sound.
                // Clamped: a duration below zero is not a fact about the world, and shown one
                // the model treated the whole view as untrustworthy and called the clone hung.
                "running_for_seconds": (now - t.ts).max(0.0).round(),
            })
        })
        .collect();

    let out_errors: Vec<Value> = facts
        .errors
        .get(sid)
        .map(|err| json!({"detail": err.reason}))
        .into_iter()
        .collect();

    // No session id anywhere in here. It identifies nothing the judge can use, and it made
    // every view unique, so two sessions in the same state never shared a cached answer.
    json!({
        "session": {
            "status": session.status,
            "generating": generating,
            "quiet_for_seconds": quiet.min(1.0e9).round(),
            "agent_last_said": stop.and_then(|e| e.last_assistant_message.clone()),
            // Cursor reports how the turn ended on the stop itself. `aborted` means a person
            // pressed stop and `error` means the turn died, and both are worth the model
            // seeing: neither resumes on its own.
            "turn_ended_with": stop.and_then(|e| e.status.clone()),
            // How long the agent has been parked on whatever the turn left outstanding, from
            // the `Stop` itself rather than from a file. `quiet_for_seconds` is transcript
            // mtime and answers a different question badly here: a clone parked on three dead
            // wait loops for 2h23m reported 303 seconds of quiet, because something else in
            // the tree was still being touched. Named to end in `_seconds` so [`cache_key`]
            // buckets it; an unbucketed duration would miss the cache on every four-second
            // tick and ask the model ~900 times an hour per session.
            "turn_over_for_seconds": stop.map(|e| (now - e.ts).max(0.0).round()),
        },
        "background_tasks": out_tasks,
        "in_flight_tool_calls": out_tools,
        "api_errors": out_errors,
    })
}

// ---------------------------------------------------------------------------------------
// Asking the model
// ---------------------------------------------------------------------------------------

/// The question, arrived at over two fleet pilots. 1,538 tokens, which is most of what each call
/// sends: a view is 375 at the median. Nearly all of it earns its place, and the way to find out
/// is to ask both versions the same real views rather than to read it and guess. The last such
/// pass took out 104 tokens, two passages superseded by later wording and never deleted, and
/// scored 66/67 against 65/67 over 49 labelled views from the decision logs plus 36 repeats of
/// the one shape they disagreed on. That difference is one sample and the repeat put both arms
/// level, so it is noise. `scratchpad/ab.ts` in the session that did it is the harness.
///
/// Six passages in here are load-bearing and were each added to fix a measured failure, so read
/// the git history before trimming:
///
/// - "read the WHOLE command" fixes calling `tail -c 120 file` non-terminating because the
///   examples mentioned `tail -f`.
/// - "take it at its word about the writer" is what separates a pipe a nightly job feeds
///   from one the operator must write by hand.
/// - "a background task that finishes wakes the agent" stops a clone with a live task from
///   reading as finished-and-idle.
/// - "not inside its first minute" stops GPT declaring a 3-second `ssh` and a 7-second
///   `grep` hung. It was doing that on 24 of its 43 false alarms.
/// - "that writer has to show up in the rest of the view" stops the opposite failure, where
///   an agent says it dispatched a worker, nothing in the view corresponds to it, and the
///   clone sits there. One such stall accounted for 33 missed views.
/// - "a polling wait finishes only if the thing it waits for actually happens" is the newest,
///   and unlike the five above it comes from one logged failure rather than a corpus. See
///   below.
///
/// The fourth and fifth are what took `gpt-5.6-luna` at medium effort from 89.6% to 94.5% over
/// the 1167 recorded pooled views (misses 78 to 43, false alarms 43 to 21). Measured, not
/// guessed: a dev/holdout split by situation, then confirmed on the whole set. Higher reasoning
/// effort was tried instead and bought 0.4 points, so the wording is what matters here, not
/// thinking time.
///
/// The polling passage has no such backing, because the corpus predates it and holds no case of
/// the kind. What it has instead is one fully recorded failure, from [`crate::stucklog`] on
/// CT 105 on 2026-08-05. Clone `pega-rmng-development-3` sat on three shells of the form
/// `until ! pgrep -f "publish-server.sh"; do sleep 20; done`, each of which matched its own
/// command line through `pgrep -f` and so was waiting for itself to exit. All three had
/// produced zero bytes, for between 3.9 and 5.1 hours. The model did not miss the evidence: on
/// the same view minutes apart it answered "only self-matching pgrep wait loops remain, so they
/// will not finish" and then "background watcher tasks are still running and will wake the
/// agent". It was a coin flip, and the answer cache pinned whichever came up. The passage
/// exists to settle that flip, and `turn_over_for_seconds` was added to the view with it,
/// because nothing in the view had said how long the agent had actually been parked.
///
/// Both arms were then counted on their own decision logs, over every decision taken while a
/// dead loop was outstanding:
///
/// | | decisions | said working |
/// |---|---|---|
/// | before, CT 105, one session over 2h23m | 21 | 3 |
/// | after, CT 120, one session over 10m | 7 | 0 |
///
/// The second arm is a deliberate reproduction rather than a found case: a real interactive
/// `claude` in a tmux pane, told to leave `until ! pgrep -f rmng-judge-probe; do sleep 20; done`
/// running and then stop. Driving it through the Agent SDK instead would have proved
/// nothing, because that entrypoint publishes no `status` and never reaches the `shell` state
/// this failure lives in. Seven samples is small and says so.
///
/// The "you are shown one clone and nothing else" passage is the newest, and it took two tries.
/// A clone read idle while its operator worked without pause, every time inside a foreground
/// poll waiting on something the view cannot see: a build on another machine, a file another
/// process writes. The model kept answering "no process shown that will create it", which is the
/// writer check leaking off `agent_last_said` and onto a command the agent is sitting inside.
///
/// The first attempt said the writer check covers `agent_last_said` and nothing else. Reproduced
/// on CT 120 against a real interactive `claude` blocked in `until [ -f /tmp/rmng-marker ]; do
/// sleep 2; done`, it changed nothing: still `idle` at 61s and at 120s. What worked was naming
/// the blind spot instead of the rule, telling the judge it can see one clone and that "I cannot
/// see what would satisfy this" is never a reason to answer false for a command in flight. The
/// same reproduction then read `working` at 4s, 30s, 63s and 122s, and its reasoning changed
/// from "no process shown that will create it" to "will return when the machine-created marker
/// appears". Two runs of one shape, so it is evidence, not a corpus.
///
/// The "read producing_output only for a task that is going to end" passage comes from the same
/// log, a day later, and settles a contradiction this prompt carried from the start. It said a
/// dev server wakes nobody, and it also said `producing_output` being true means true. A dev
/// server emits request logs forever, so both applied and the model picked one at random: over
/// 4,877 views whose only live thing was an emitting background task, it answered `working`
/// 3,457 times and `idle` 1,420, and 3,295 of its reasons named BOTH rules in one sentence. One
/// clone, one session and one unchanged pair of `yarn dev` servers accounted for 3,294 working
/// against 1,258 idle, flipping every 20 to 40 seconds while its agent sat at a finished prompt.
/// Two thirds of every state change in that day reversed inside 30 seconds.
///
/// One thing deliberately absent: any elapsed-time rule for background tasks. It was tested
/// against all 1167 recorded views and rejected. Misses stayed at exactly 44 while false
/// alarms rose from 35 to 47.
const SYSTEM: &str = r#"You watch coding agents running unattended in containers. Answer one question
about one agent session. Other sessions may be running beside it in the same container.
Everything below belongs to this one and is all of what it has.

Will this agent make any further progress WITHOUT a human giving it more input?

Say true only when some machine-driven thing is going to move it along: it is generating
right now, a command it is inside will return, a background task will finish and wake it,
or a subagent will report back.

Say false when nothing will. The common shapes:
  - the agent finished and is sitting at its prompt. Finished still means it needs the
    next instruction from a person, so this is false.
  - it asked a question and stopped.
  - the only thing still running never terminates: a dev server, a file watcher, a REPL.
    The agent left it running on purpose and it will never wake anyone.
  - the only thing still running polls for a condition that is not coming. See below.
  - the only thing still running can only be completed by the operator themselves, such
    as reading a pipe that the person is expected to write into by hand.
  - something it was waiting on already finished and it was never woken.
  - a command that should have returned by now has hung. See below.

in_flight_tool_calls is what the agent is sitting inside right now, with the command and
how long it has been running. The agent can do nothing at all until it returns, so the
whole answer for that session is whether the command itself will return.

You are shown one clone and nothing else. A command it is inside can be waiting on a build,
a job, a queue, a download, or another machine entirely, and not one of those ever appears
in this view. So for a command in in_flight_tool_calls, "I cannot see what would satisfy
this" is never a reason to answer false. That is the commonest way this question gets
answered wrongly. Decide it on the command itself: a wait for something a machine produces
is true until the command has plainly hung, and only a wait for something a person has to
do by hand is false.

A command hangs. That is the case you must not wave through. Ask how long this command
takes when it works, then compare it to running_for_seconds. A command that normally
answers in seconds, still running long after that, is not slow, it is hung, and nothing
is coming: false. Judge against the specific command, never against a fixed number. A
release build or a large dependency install legitimately runs a long time, so a big
running_for_seconds on one of those is still true.

Do not call anything hung inside its first minute. Under a minute you cannot tell a hung
command from a slow one, and the cost of guessing wrong is a person being told to look at
a clone that was fine. Work that leaves the machine is slower still: ssh, git fetch,
docker, a remote exec, or anything pulling over the network routinely takes tens of
seconds, and several of them in one command line add up.

agent_last_said is usually where the agent names what it is waiting on and what will
deliver it. Take it at its word about the writer: if it names a machine, a job, a build,
or another process, that counts as something that will wake it, and no elapsed time on
its own overturns that. If it names the operator, or names nobody, nothing will.

If the agent said how long it expected something to take, and far more time than that has
passed, then whatever was going to wake it is not coming: false. That is the one thing
that does overturn a named writer. quiet_for_seconds is how long the agent has done
nothing, and each task carries how long its output has been still. Do not use those
numbers on their own, only against what the agent itself expected or against what the
task plainly is.

Judge each outstanding item by what it plainly is, and read the WHOLE command before you
decide. The flags decide it far more often than the program name: `tail -c 120 file`
prints and exits, `tail -f file` never does. Same program, opposite answers. `cargo build`
returns. `npm run dev` does not. A pipe read returns if a scheduled job or another process
feeds it, not if a person has to. If a command would return on its own, say true even if
it is slow.

A BACKGROUND task that polls finishes only if the thing it waits for actually happens.
`until <test>; do sleep N; done`, `while ! <test>; do sleep N; done`, and any loop around a
pgrep, a lock file, a pid, or an HTTP probe all have this shape, and every one of them
prints nothing until it exits. So output_bytes of 0 is what a healthy one looks like too,
and that number settles nothing on its own. turn_over_for_seconds is what settles it: that
is how long the agent has been parked waiting for exactly these. A polling task still
outstanding hours after the turn ended is waiting on something that already happened or
that never will, and nothing is coming: false. None of this applies to a poll in
in_flight_tool_calls: the agent is blocked in that one, not parked beside it.

One trap in particular, because it has cost hours of a clone reading as working. `pgrep -f`
matches the full command line of every process, the shell running the loop included, so
`until ! pgrep -f "deploy.sh"; do sleep 20; done` matches itself and waits forever. If a
pgrep pattern appears in the loop's own command, that loop can never end: false.

generating tells you whether the agent itself is writing tokens, which is false while it
waits inside a tool call. If generating is true, that alone means true.

producing_output tells you whether a task wrote something recently. It says the task is
alive. It never says the task is going to finish, and only finishing wakes anybody. A dev
server, a file watcher, and a mock server all emit steadily and forever, so a task you have
already decided is non-terminating stays false however much output it is producing. Read
producing_output only for a task that is going to end, and there it tells you the
difference between one still working and one that died without waking the agent.

A background task that finishes wakes the agent by itself and it takes its next turn. So
a background task that is going to finish is true, even though the agent is doing nothing
while it waits. The agent being at its prompt with a task still running is not the same
as the agent being done.

One check on what agent_last_said claims, and on nothing else. A writer it names has to show
up in the rest of the view, as a background task, an in-flight tool call, or a subagent. If
the agent says it dispatched something and nothing here corresponds to it, then whatever it
started is already over and it was not woken: false.

Reply with only a JSON object:
{"will_progress": true, "reason": "one short sentence"}"#;

/// Edges of the elapsed-time buckets the cache key rounds to, in seconds.
const BUCKETS: [f64; 9] = [
    30.0, 60.0, 120.0, 300.0, 600.0, 1200.0, 2400.0, 4800.0, 9600.0,
];

/// Remembers what the model said, so a clone sitting in one state is asked once rather than
/// once per tick.
///
/// The monitor ticks every 4s and a view carries elapsed seconds, so a naive cache would
/// miss on every tick and ask ~900 times an hour per session. Rounding every `*_seconds`
/// field to a bucket means a session is re-asked only when it crosses one or when something
/// real changes. On the pilot fleet this held 32 clones to 381 calls over six hours.
///
/// Asking per session shares better rather than worse, because a view identifies no session:
/// over the rebuilt corpus the same samples came to 467 distinct questions where the pooled
/// design needed 517.
///
/// Rounding has to cover every field that moves on its own, which byte counts do. A day of
/// CT 105's decision log put 7,199 questions to the model and produced 6,373 distinct keys, so
/// the cache could serve 11% of them; one clone running two dev servers accounted for 5,290 of
/// those calls by itself. Collapsing `*_bytes` alongside `*_seconds` takes the same day to
/// 1,489 keys.
///
/// Keyed on the view alone, never on who answered. Changing provider therefore keeps the
/// answers already given until each clone's view moves, which is right: the question is about
/// the clone, and the two providers are answering the same one. A failed call is not cached
/// at all, so a provider that comes back is asked again on the next tick.
#[derive(Default)]
pub struct Judge {
    answers: StdRwLock<HashMap<String, (bool, String)>>,
    /// The last "nothing can answer" line logged. A judge nobody configured is a standing
    /// condition, and the fleet pass runs every few seconds, so it is said once and again
    /// only when it changes.
    last_gap: StdRwLock<String>,
    health: StdRwLock<JudgeHealth>,
}

/// How many consecutive failed ASKS it takes to call the judge down.
///
/// Asks, not ticks: clones resolve concurrently, so a fleet with three or more asking sessions
/// trips this inside one pass. That is deliberate rather than merely tolerated — what the
/// threshold protects against is a single dropped connection, and it still does, because any
/// answer at all calls [`JudgeHealth::recovered`] and zeroes the count. Isolated drops cannot
/// accumulate; only a judge that is failing everything gets here. A quota rejection does not
/// wait for it at all: see [`JudgeHealth::failed`].
const DEGRADE_AFTER: u32 = 3;

/// How often a degraded judge is probed to see whether it is back.
///
/// While degraded the fleet pass stops asking per session, which is the point: a failed ask is
/// never cached, and the per-clone walk only short-circuits on a `Working` answer, so an outage
/// today makes every Ask session re-POST its whole body every tick for as long as it lasts. One
/// probe a minute recovers inside a minute and costs the provider nothing worth counting.
const PROBE_EVERY: Duration = Duration::from_secs(60);

/// Whether the judge is reachable, and if not, since when.
///
/// This is the one piece of state the module keeps between ticks besides the answer cache, and
/// it exists because nothing else could tell an outage from a healthy fleet: [`backend`] SUCCEEDS
/// on a quota rejection (the token refreshes fine and only the ask 429s), so the standing-gap
/// warning never fired and no clone knew why it had gone grey.
#[derive(Default)]
pub struct JudgeHealth {
    /// Consecutive ask failures of a kind that carries no promise about the future.
    consecutive: u32,
    /// Set once the judge is considered down. Cleared by any successful ask.
    degraded: bool,
    /// Unix seconds the exhausted window reopens, when the provider told us. Reported to the
    /// operator; never trusted as a schedule, because [`PROBE_EVERY`] finds out for itself.
    quota_resets_at: Option<i64>,
    /// When the last probe went out, so a degraded fleet asks once a minute rather than once
    /// per session per tick.
    last_probe: Option<Instant>,
}

impl JudgeHealth {
    /// Record a failed ask. `quota_resets_at` is `Some` only for a rejection that says the
    /// allowance is spent, which is the one failure that promises to still be true in an hour —
    /// so it degrades on the first sighting rather than waiting for [`DEGRADE_AFTER`].
    fn failed(&mut self, quota_resets_at: Option<Option<i64>>) {
        self.consecutive = self.consecutive.saturating_add(1);
        if let Some(resets_at) = quota_resets_at {
            self.quota_resets_at = resets_at;
            self.degraded = true;
        } else if self.consecutive >= DEGRADE_AFTER {
            self.degraded = true;
        }
    }

    /// Record an ask that came back. One answer is enough: whatever was wrong is over.
    fn recovered(&mut self) {
        *self = Self::default();
    }

    fn degraded(&self) -> bool {
        self.degraded
    }

    /// Whether this pass may spend one call finding out if the judge is back. Only ever true
    /// while degraded; a healthy judge is asked per session as before.
    fn may_probe(&mut self, now: Instant) -> bool {
        if !self.degraded {
            return false;
        }
        match self.last_probe {
            Some(at) if now.duration_since(at) < PROBE_EVERY => false,
            _ => {
                self.last_probe = Some(now);
                true
            }
        }
    }
}

fn bucket(seconds: f64) -> usize {
    BUCKETS
        .iter()
        .position(|edge| seconds < *edge)
        .unwrap_or(BUCKETS.len())
}

/// The view with every duration replaced by its bucket, rendered canonically. Two views with
/// the same key would get the same answer, so the second one need not be asked.
fn cache_key(view: &Value) -> String {
    fn walk(node: &Value) -> Value {
        match node {
            Value::Object(map) => Value::Object(
                map.iter()
                    .map(|(k, v)| {
                        let v = match v.as_f64() {
                            Some(n) if k.ends_with("_seconds") => json!(bucket(n)),
                            // A byte count is a running total, so any task that emits at
                            // all moves it every tick and mints a key nothing can ever
                            // match. Over one day on CT 105 that held the cache to 11% of
                            // 7,199 questions; collapsing the count to "has it written
                            // anything" takes the same day to 1,489 distinct questions.
                            // The answer never turned on the exact number: whether it is
                            // emitting NOW is `producing_output`, and whether it has ever
                            // emitted is all this is asked for.
                            Some(n) if k.ends_with("_bytes") => json!(n > 0.0),
                            _ => walk(v),
                        };
                        (k.clone(), v)
                    })
                    // serde_json::Map preserves insertion order unless `preserve_order` is
                    // off; collecting into a BTreeMap-backed value would be nicer, but the
                    // view is built with fixed key order so this is already canonical.
                    .collect(),
            ),
            Value::Array(items) => Value::Array(items.iter().map(walk).collect()),
            other => other.clone(),
        }
    }
    walk(view).to_string()
}

#[derive(Debug, Deserialize)]
struct Answer {
    #[serde(default)]
    will_progress: Option<bool>,
    #[serde(default)]
    reason: Option<String>,
}

/// What answers [`Verdict::Ask`].
///
/// No `Debug`: the Codex arm holds a live access token, and a derived one would print it
/// the first time anything logged a backend.
#[derive(Clone)]
pub enum Backend {
    Codex { token: String, account_id: String },
    Gemini { key: String },
}

/// The account the Codex judge will bill, with its token refreshed if it was due.
///
/// Always the best imported Codex account by the same rotation scoring clones use.
/// Called at most once per fleet pass, and only when some clone actually needs asking.
/// A rig with no Codex account gets `None` plus a line saying so, which the caller logs
/// once rather than once per clone per tick, and every undecided clone reads idle.
pub async fn backend(app: &crate::app::App) -> (Option<Backend>, NoBackend, String) {
    let cfg = app.config();
    match cfg.judge.provider {
        wire::JudgeProvider::Gemini => {
            let key = cfg.judge.gemini_key.trim().to_string();
            if key.is_empty() {
                return (
                    None,
                    NoBackend::Absent,
                    "no Gemini API key is set".to_string(),
                );
            }
            (
                Some(Backend::Gemini { key }),
                NoBackend::None,
                String::new(),
            )
        }
        wire::JudgeProvider::Codex => {
            let Some(email) = crate::pool::best_codex_email(app) else {
                return (
                    None,
                    NoBackend::Absent,
                    "no Codex account is imported".to_string(),
                );
            };
            match crate::codex::fresh_access_token(app, &email).await {
                Ok((acct, _)) => (
                    Some(Backend::Codex {
                        token: acct.access_token,
                        account_id: acct.account_id,
                    }),
                    NoBackend::None,
                    String::new(),
                ),
                Err(e) => (None, NoBackend::Broken, format!("{email}: {e:#}")),
            }
        }
    }
}

/// Why there is no backend, when there is none.
///
/// The distinction is the whole of the degraded-mode scope. A rig nobody configured a judge for
/// is not having an outage — it is working exactly as designed, reporting nothing as working —
/// and must keep behaving as it always has. A configured account whose token will not refresh
/// IS an outage, and reads the same to an operator as a provider that is down.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum NoBackend {
    /// A backend was built.
    None,
    /// No backend is set up, or its credential will not refresh.
    Absent,
    /// An account is configured and its token could not be refreshed.
    Broken,
}

impl Judge {
    pub fn new() -> Self {
        Self::default()
    }

    /// `(state, reason, asked, usage)`. `asked` is false when the cache answered.
    ///
    /// `usage` is what the call cost, and only a live call can carry one: a cache hit returns
    /// `None` because it spent nothing, which is the same thing `asked: false` says. The answer
    /// cache deliberately does not keep it — a stored cost replayed on every hit would count
    /// one call as many.
    pub async fn resolve(
        &self,
        http: &reqwest::Client,
        backend: &Backend,
        view: &Value,
    ) -> Result<(
        wire::MonitorState,
        String,
        bool,
        Option<crate::stucklog::CallUsage>,
    )> {
        let key = cache_key(view);
        if let Some((progress, reason)) = self.answers.read().unwrap().get(&key).cloned() {
            return Ok((apply_verdict(Some(progress)), reason, false, None));
        }
        let (answer, usage) = ask(http, backend, view).await?;
        let progress = answer.will_progress == Some(true);
        let reason = answer.reason.unwrap_or_default();
        self.answers
            .write()
            .unwrap()
            .insert(key, (progress, reason.clone()));
        Ok((apply_verdict(Some(progress)), reason, true, usage))
    }

    /// Whether `why` is worth logging: true the first time it is seen and again whenever it
    /// changes. Pass an empty string once the judge answers again, so a fault that comes back
    /// is reported again.
    pub fn note_gap(&self, why: &str) -> bool {
        let mut last = self.last_gap.write().unwrap();
        if *last == why {
            return false;
        }
        *last = why.to_string();
        !why.is_empty()
    }

    /// Whether the judge is currently considered unreachable, and when its window reopens.
    pub fn degraded(&self) -> Option<Option<i64>> {
        let h = self.health.read().unwrap();
        h.degraded().then(|| h.quota_resets_at)
    }

    /// Record a failed ask, degrading at once on a spent allowance and after
    /// [`DEGRADE_AFTER`] on anything else. Returns true when this failure is what tipped it.
    pub fn note_ask_failure(&self, error: &anyhow::Error) -> bool {
        let quota = error.downcast_ref::<QuotaExhausted>().map(|q| q.resets_at);
        let mut h = self.health.write().unwrap();
        let was = h.degraded();
        h.failed(quota);
        h.degraded() && !was
    }

    /// Record an ask that came back. Returns true when this is what ended an outage.
    pub fn note_ask_success(&self) -> bool {
        let mut h = self.health.write().unwrap();
        let was = h.degraded();
        h.recovered();
        was
    }

    /// Whether this pass may spend one call checking whether a degraded judge is back.
    pub fn may_probe(&self) -> bool {
        self.health.write().unwrap().may_probe(Instant::now())
    }

    /// Drop cached answers once the fleet has moved on, mirroring `ActivityBus::retain`.
    pub fn prune(&self, max_entries: usize) {
        let mut answers = self.answers.write().unwrap();
        if answers.len() > max_entries {
            answers.clear();
        }
    }
}

async fn ask(
    http: &reqwest::Client,
    backend: &Backend,
    view: &Value,
) -> Result<(Answer, Option<crate::stucklog::CallUsage>)> {
    match backend {
        Backend::Codex { token, account_id } => {
            ask_codex(http, token, account_id, CODEX_MODEL, view).await
        }
        Backend::Gemini { key } => ask_gemini(http, key, view).await,
    }
}

/// Ask GPT over the Codex CLI's own endpoint, on an imported account's ChatGPT plan.
///
/// Three things about this endpoint, all measured against it rather than assumed:
/// `stream: false` is refused with `400 Stream must be set to true`, `store` must be false,
/// and the `response.completed` event carries an EMPTY `output` array, so the answer has to
/// be picked out of the item events instead ([`codex_answer_text`]). The whole stream is
/// ~14KB, so it is read as one body rather than consumed incrementally.
async fn ask_codex(
    http: &reqwest::Client,
    token: &str,
    account_id: &str,
    model: &str,
    view: &Value,
) -> Result<(Answer, Option<crate::stucklog::CallUsage>)> {
    let input = serde_json::to_string_pretty(view)?;
    let (text, usage) =
        codex_text(http, token, account_id, model, SYSTEM, &input, CODEX_EFFORT).await?;
    Ok((parse_answer(&text), usage))
}

/// A plain-text answer from the judge's backend to a caller's own `system` prompt and `input`:
/// the watch alert summary ([`crate::brief`]). The same endpoints and models as the judge, with
/// the least reasoning each takes, since the summary is a short rewrite, not a judgment.
pub(crate) async fn complete_text(
    http: &reqwest::Client,
    backend: &Backend,
    system: &str,
    input: &str,
) -> Result<String> {
    let (text, _) = match backend {
        Backend::Codex { token, account_id } => {
            codex_text(
                http,
                token,
                account_id,
                CODEX_MODEL,
                system,
                input,
                BRIEF_EFFORT,
            )
            .await?
        }
        Backend::Gemini { key } => gemini_text(http, key, system, input, false).await?,
    };
    Ok(text)
}

/// The Codex request body: `system` as the instructions and `input` as the one user message.
fn codex_body(model: &str, system: &str, input: &str, effort: &str) -> Value {
    json!({
        "model": model,
        "instructions": system,
        "input": [{
            "type": "message",
            "role": "user",
            "content": [{"type": "input_text", "text": input}],
        }],
        "reasoning": {"effort": effort},
        "store": false,
        "stream": true,
    })
}

/// One call to the Codex endpoint, as [`ask_codex`] describes it: the answer's text and usage.
async fn codex_text(
    http: &reqwest::Client,
    token: &str,
    account_id: &str,
    model: &str,
    system: &str,
    input: &str,
    effort: &str,
) -> Result<(String, Option<crate::stucklog::CallUsage>)> {
    let body = codex_body(model, system, input, effort);
    let resp = http
        .post(CODEX_RESPONSES)
        .timeout(ASK_TIMEOUT)
        .header("Authorization", format!("Bearer {token}"))
        .header("chatgpt-account-id", account_id)
        .header("OpenAI-Beta", "responses=experimental")
        .header("originator", "codex_cli_rs")
        .header("Accept", "text/event-stream")
        .json(&body)
        .send()
        .await?;
    let status = resp.status();
    let text = resp.text().await.unwrap_or_default();
    if !status.is_success() {
        let line = error_line(status.as_u16(), &text);
        return Err(match quota_exhausted(&text) {
            Some(spent) => anyhow::Error::new(spent).context(line),
            None => anyhow::anyhow!("{line}"),
        });
    }
    codex_answer_text(&text)
}

/// Ask Gemini with the stored API key.
async fn ask_gemini(
    http: &reqwest::Client,
    key: &str,
    view: &Value,
) -> Result<(Answer, Option<crate::stucklog::CallUsage>)> {
    let input = serde_json::to_string_pretty(view)?;
    let (text, usage) = gemini_text(http, key, SYSTEM, &input, true).await?;
    Ok((parse_answer(&text), usage))
}

/// The Gemini request body. `json` asks for a JSON answer, as the judge's verdict is.
fn gemini_body(system: &str, input: &str, json: bool) -> Value {
    let mut generation = json!({
        "thinkingConfig": { "thinkingLevel": GEMINI_THINKING },
        "temperature": 0,
    });
    if json {
        generation["responseMimeType"] = json!("application/json");
    }
    json!({
        "systemInstruction": { "parts": [{ "text": system }] },
        "contents": [{ "parts": [{ "text": input }] }],
        "generationConfig": generation,
    })
}

/// One call to Gemini: the answer's text and usage.
async fn gemini_text(
    http: &reqwest::Client,
    key: &str,
    system: &str,
    input: &str,
    json: bool,
) -> Result<(String, Option<crate::stucklog::CallUsage>)> {
    let url = format!(
        "https://generativelanguage.googleapis.com/v1beta/models/{GEMINI_MODEL}:generateContent"
    );
    let body = gemini_body(system, input, json);
    let resp = http
        .post(url)
        .timeout(ASK_TIMEOUT)
        .header("x-goog-api-key", key)
        .header("Content-Type", "application/json")
        .json(&body)
        .send()
        .await?;
    let status = resp.status();
    let text = resp.text().await.unwrap_or_default();
    if !status.is_success() {
        return Err(anyhow::anyhow!(
            "gemini {}: {}",
            status.as_u16(),
            snippet(&text)
        ));
    }
    let v: Value = serde_json::from_str(&text)?;
    let answer_text = v
        .pointer("/candidates/0/content/parts")
        .and_then(|p| p.as_array())
        .map(|parts| {
            parts
                .iter()
                .filter_map(|p| p.get("text").and_then(|t| t.as_str()))
                .collect::<Vec<_>>()
                .join("")
        })
        .unwrap_or_default();
    let usage = v.get("usageMetadata").map(|u| crate::stucklog::CallUsage {
        input_tokens: u
            .get("promptTokenCount")
            .and_then(|n| n.as_u64())
            .unwrap_or(0),
        output_tokens: u
            .get("candidatesTokenCount")
            .and_then(|n| n.as_u64())
            .unwrap_or(0),
        cached_input_tokens: u.get("cachedContentTokenCount").and_then(|n| n.as_u64()),
        reasoning_output_tokens: u.get("thoughtsTokenCount").and_then(|n| n.as_u64()),
    });
    Ok((answer_text, usage))
}

/// One line describing a failed call, reading the body rather than only its status.
///
/// A quota rejection carries the plan it belongs to and the instant the window reopens, and
/// that instant is the same one the usage poller pays a separate request every ten minutes to
/// learn. Stringifying the raw body through [`snippet`] threw both away and left an operator
/// with a truncated blob of JSON in a warning.
///
/// Anything that is not this shape falls back to exactly what was reported before, because an
/// unexpected failure must never be made less legible than it already was.
fn error_line(status: u16, body: &str) -> String {
    let raw = || format!("codex {status}: {}", snippet(body));
    let Ok(parsed) = serde_json::from_str::<ApiError>(body) else {
        return raw();
    };
    // An empty string is not a name, and `.or()` would let one shadow a message that has
    // something to say.
    let named = |s: Option<String>| s.filter(|s| !s.trim().is_empty());
    let what = match (named(parsed.error.kind), named(parsed.error.message)) {
        // Both halves, because they answer different questions: the type is the stable handle
        // to match on later, the prose is what a person reads.
        (Some(kind), Some(message)) => format!("{kind}: {message}"),
        (Some(only), None) | (None, Some(only)) => only,
        (None, None) => return raw(),
    };
    // The raw path has always been bounded by `snippet`, and parsing a body is no reason to
    // stop bounding it: this string reaches a per-tick warning and the decision log.
    let what = snippet(&what);
    let plan = parsed
        .error
        .plan_type
        .map_or(String::new(), |p| format!(" on the {p} plan"));
    let resets = parsed.error.resets_at.map_or(String::new(), |at| {
        format!(", resets {}", crate::docker::epoch_to_rfc3339(at))
    });
    format!("codex {status}: {what}{plan}{resets}")
}

/// A rejection that says the account's allowance is spent.
///
/// Carried as a downcastable cause rather than a signature change, so every frame between
/// [`ask_codex`] and the fleet pass keeps returning plain `anyhow`. It is the one failure that
/// promises to still be true in an hour, which is why [`JudgeHealth`] degrades on the first
/// sighting of it and waits for [`DEGRADE_AFTER`] on everything else.
#[derive(Debug)]
pub struct QuotaExhausted {
    /// Unix seconds the window reopens, when the provider said. `None` is a spent allowance
    /// with no stated end, which is still a spent allowance.
    pub resets_at: Option<i64>,
}

impl std::fmt::Display for QuotaExhausted {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "the judge account's allowance is spent")
    }
}

impl std::error::Error for QuotaExhausted {}

/// The spent-allowance rejection this endpoint sends, if that is what `body` is.
///
/// Matched on `type` rather than on the prose, which is the half that changes. A body that is
/// not the error envelope at all — the flat `{"detail": …}` this endpoint also sends — is not
/// a quota rejection as far as anything here can tell, and degrades on the ordinary threshold.
fn quota_exhausted(body: &str) -> Option<QuotaExhausted> {
    let parsed = serde_json::from_str::<ApiError>(body).ok()?;
    match parsed.error.kind.as_deref() {
        Some("usage_limit_reached") => Some(QuotaExhausted {
            resets_at: parsed.error.resets_at,
        }),
        _ => None,
    }
}

/// A failure response from the Responses endpoint. Every field is optional: a gateway, an
/// outage, or a later version of the backend can all answer with something that is not this,
/// and [`error_line`] falls back to the raw body whenever they do.
#[derive(Debug, Default, Deserialize)]
struct ApiError {
    #[serde(default)]
    error: ApiErrorBody,
}

#[derive(Debug, Default, Deserialize)]
struct ApiErrorBody {
    /// `usage_limit_reached` and friends. Preferred over `message` because it is the stable
    /// half: the prose changes, this does not.
    #[serde(default, rename = "type")]
    kind: Option<String>,
    #[serde(default)]
    message: Option<String>,
    /// Which plan's allowance was spent, e.g. `pro`.
    #[serde(default)]
    plan_type: Option<String>,
    /// Unix seconds at which the exhausted window reopens.
    #[serde(default)]
    resets_at: Option<i64>,
}

/// The assistant's text and what the call cost, out of a Responses SSE body.
///
/// Read in the order the events are trustworthy: the finished message item carries the whole
/// text, `response.output_text.done` repeats it, and the deltas are the last resort if the
/// backend ever stops sending either. A stream that failed part way names its error rather
/// than reading as an empty answer, which would be indistinguishable from "no".
///
/// `response.completed` carries a `usage` record, which is the only exact statement of what a
/// judge call cost that exists anywhere: the account's own usage API answers per ACCOUNT, and
/// every clone in the fleet bills the same account, so nothing downstream of here can separate
/// the judge's spend from theirs. It is read in the same pass rather than by a second scan of
/// the ~14KB body, and its absence is never an error — this is transport metadata, and a
/// backend that stops sending it must not turn a good verdict into a failed call.
fn codex_answer_text(body: &str) -> Result<(String, Option<crate::stucklog::CallUsage>)> {
    let mut message = String::new();
    let mut done = String::new();
    let mut delta = String::new();
    let mut usage = None;
    for line in body.lines() {
        let Some(data) = line.strip_prefix("data: ") else {
            continue;
        };
        let Ok(event) = serde_json::from_str::<Value>(data) else {
            continue;
        };
        match event["type"].as_str().unwrap_or_default() {
            "response.output_item.done" if event["item"]["type"] == "message" => {
                message = event["item"]["content"]
                    .as_array()
                    .map(|parts| {
                        parts
                            .iter()
                            .filter_map(|p| p["text"].as_str())
                            .collect::<String>()
                    })
                    .unwrap_or_default();
            }
            "response.output_text.done" => done = event["text"].as_str().unwrap_or_default().into(),
            "response.output_text.delta" => {
                delta.push_str(event["delta"].as_str().unwrap_or_default())
            }
            "response.failed" | "error" => {
                let why = event["response"]["error"]["message"]
                    .as_str()
                    .or_else(|| event["error"]["message"].as_str())
                    .or_else(|| event["message"].as_str())
                    .unwrap_or("no message");
                bail!("codex stream failed: {}", snippet(why));
            }
            // The two totals are the only fields this endpoint has been seen to send. The
            // detail sub-objects are the public API's shape, read here so that a backend which
            // starts sending them is recorded rather than silently rounded away.
            "response.completed" if event["response"]["usage"].is_object() => {
                let u = &event["response"]["usage"];
                let (input, output) = (u["input_tokens"].as_u64(), u["output_tokens"].as_u64());
                // Neither total readable means the record told us nothing, which is `None`
                // rather than a call that cost zero. A real call always has input tokens, so
                // there is no legitimate reading this discards.
                if input.is_some() || output.is_some() {
                    usage = Some(crate::stucklog::CallUsage {
                        input_tokens: input.unwrap_or(0),
                        output_tokens: output.unwrap_or(0),
                        cached_input_tokens: u["input_tokens_details"]["cached_tokens"].as_u64(),
                        reasoning_output_tokens: u["output_tokens_details"]["reasoning_tokens"]
                            .as_u64(),
                    });
                }
            }
            _ => {}
        }
    }
    let text = [message, done, delta]
        .into_iter()
        .find(|t| !t.is_empty())
        .unwrap_or_default();
    Ok((text, usage))
}

/// Pull the JSON object out of the reply. Models fence it, prefix it, or return it bare, and
/// a reply that yields nothing usable must read as "no" rather than as an error.
fn parse_answer(content: &str) -> Answer {
    let (Some(start), Some(end)) = (content.find('{'), content.rfind('}')) else {
        return Answer {
            will_progress: None,
            reason: None,
        };
    };
    serde_json::from_str(&content[start..=end]).unwrap_or(Answer {
        will_progress: None,
        reason: None,
    })
}

fn snippet(s: &str) -> String {
    s.chars().take(200).collect()
}

/// The age of the youngest machine-answered tool call the MAIN agent is sitting inside, when
/// that call is too young for anyone to call it hung.
///
/// A subagent's call is not counted: the parent is inside its own `Task` call whenever a
/// subagent is really blocking it, and that call is counted here.
fn inside_a_fresh_call(view: &Value) -> Option<f64> {
    view["in_flight_tool_calls"]
        .as_array()?
        .iter()
        .filter(|t| t["by"] == "main agent")
        .filter(|t| !HUMAN_WAITS.contains(&t["tool"].as_str().unwrap_or_default()))
        .filter_map(|t| t["running_for_seconds"].as_f64())
        .filter(|age| *age < HANG_GRACE_S)
        .fold(None, |best: Option<f64>, age| {
            Some(best.map_or(age, |b| b.min(age)))
        })
}

/// The model's answer, with the one rule it is not allowed to break applied over the top.
///
/// Everything else in this module asks rather than decides, and this is the exception, because
/// "a command that started four seconds ago has hung" is not a judgement call that went the
/// wrong way. It is a claim about the world with nothing behind it. The prompt has forbidden it
/// since the first pilot and the model does it anyway, so it is taken away here.
///
/// Only ever turns `Idle` into `Working`, and only on the model path, so a rig with no judge
/// still reports nothing as working.
fn overruled(state: wire::MonitorState, view: &Value) -> Option<(wire::MonitorState, String)> {
    if state != wire::MonitorState::Idle {
        return None;
    }
    let age = inside_a_fresh_call(view)?;
    Some((
        wire::MonitorState::Working,
        format!("a tool call {age:.0}s old cannot be called hung yet"),
    ))
}

/// One call that asks only "are you answering yet".
///
/// Deliberately the same fixed question every time, so it costs one cache-missable request a
/// minute and never depends on which clone happens to be first. The answer is discarded: a
/// judge that replies at all is a judge the fleet can go back to using per session.
async fn probe_once(http: &reqwest::Client, backend: &Backend) -> Result<()> {
    let view = json!({"sessions": [{"status": "shell", "quiet_for_seconds": 40}]});
    ask(http, backend, &view).await.map(|_| ())
}

/// What a session reads as when the judge cannot be reached at all.
///
/// Two rules, and neither is new. Both are assertions this module already makes on every tick;
/// the only change is that they are allowed to speak when nothing answered.
///
/// * `generating` is the session writing tokens right now — `busy`, and not parked inside a
///   tool call. The prompt has always told the model this settles the question on its own
///   ("If generating is true, that alone means true"), so believing it here invents nothing.
/// * [`overruled`] is the tool-age floor: a machine-answered call younger than [`HANG_GRACE_S`]
///   has not hung, whatever anyone says. It is enforced rather than asked precisely because it
///   is not a judgement call.
///
/// Everything else is [`wire::MonitorState::Unknown`], which is the honest answer and the whole
/// point: most of a working agent's wall clock is spent inside a build or a test run older than
/// a minute, and this cannot see any of it. It reports what it can prove and admits the rest,
/// rather than asserting an `Idle` that reads as "this agent stopped".
///
/// Both rules only ever lift. Neither can produce `Idle`, so a degraded fleet cannot invent a
/// clone that stopped — only one that is working.
fn degraded_state(view: &Value) -> (wire::MonitorState, String) {
    // Only for an entrypoint that publishes a status. `generating` means "busy and not parked
    // in a tool call" for a cli session, which is the claim worth believing — but for a
    // statusless one (`sdk-ts`, `claude-vscode`) it degrades to transcript mtime with no
    // blocked gate at all, so a session sitting in `AskUserQuestion` would read as working for
    // a whole MOVING_WINDOW_S. Believing a file that moved is exactly the weak signal the
    // measured token-idle baseline over-reported on.
    let publishes_status = view["session"]["status"].is_string();
    if publishes_status && view["session"]["generating"].as_bool() == Some(true) {
        return (
            wire::MonitorState::Working,
            "the agent is writing tokens".to_string(),
        );
    }
    match overruled(wire::MonitorState::Idle, view) {
        Some((state, why)) => (state, why),
        None => (
            wire::MonitorState::Unknown,
            "the judge is unreachable and the files cannot settle this session".to_string(),
        ),
    }
}

/// Does the GPT path work end to end? Used by `POST /api/config/test`.
///
/// Asks the real question against a fixture view rather than pinging something cheaper, which
/// is the point: one call exercises the account lookup, the token refresh, the endpoint and
/// the model name together, and those are the four things that break.
/// Does the judge path work end to end? Used by `POST /api/config/test`.
///
/// Asks the real question against a fixture view. `provider_override` and `key_override`
/// carry unsaved draft values so "paste key, press Test" tests what is on screen.
/// Empty means "use what is stored".
pub async fn probe_judge(
    app: &crate::app::App,
    provider_override: &str,
    key_override: &str,
) -> (bool, String) {
    let stored = app.config().judge;
    let provider = if provider_override.is_empty() {
        stored.provider
    } else if provider_override.eq_ignore_ascii_case("gemini") {
        wire::JudgeProvider::Gemini
    } else {
        wire::JudgeProvider::Codex
    };
    let key = if key_override.is_empty() {
        stored.gemini_key
    } else {
        key_override.to_string()
    };
    let backend = match provider {
        wire::JudgeProvider::Gemini => {
            if key.trim().is_empty() {
                return (false, "no Gemini API key is set".to_string());
            }
            Backend::Gemini { key }
        }
        wire::JudgeProvider::Codex => {
            let Some(email) = crate::pool::best_codex_email(app) else {
                return (false, "no Codex account is imported".to_string());
            };
            let acct = match crate::codex::fresh_access_token(app, &email).await {
                Ok((acct, _)) => acct,
                Err(e) => return (false, format!("{email}: {e:#}")),
            };
            Backend::Codex {
                token: acct.access_token,
                account_id: acct.account_id,
            }
        }
    };
    let label = match &backend {
        Backend::Codex { .. } => CODEX_MODEL.to_string(),
        Backend::Gemini { .. } => GEMINI_MODEL.to_string(),
    };
    let who = match &backend {
        Backend::Codex { .. } => crate::pool::best_codex_email(app).unwrap_or_default(),
        Backend::Gemini { .. } => "gemini key".to_string(),
    };
    let view = json!({
        "sessions": [{"status": "shell", "quiet_for_seconds": 40}],
        "background_tasks": [{"command": "cargo build --release", "running_for_seconds": 90}],
    });
    // This call is billed like any other, but it belongs to no session and so has no decision
    // line to ride. Its cost is reported to the operator who pressed the button instead.
    match ask(&app.http, &backend, &view).await {
        Err(e) => (false, format!("{label} on {who}: {e:#}")),
        Ok((a, usage)) => match a.will_progress {
            // The fixture describes a release build still running, so a judge that is working
            // says true. Anything else means the model answered but not the question.
            Some(true) => {
                let cost = usage.map_or(String::new(), |u| {
                    format!(" ({} in / {} out)", u.input_tokens, u.output_tokens)
                });
                (true, format!("{label} answers on {who}{cost}"))
            }
            _ => (
                false,
                format!(
                    "{label} on {who} gave an unusable answer: {}",
                    a.reason.unwrap_or_default()
                ),
            ),
        },
    }
}

// ---------------------------------------------------------------------------------------
// The fleet pass
// ---------------------------------------------------------------------------------------

/// Decide working-vs-stuck for every running clone, in one concurrent pass.
///
/// Each clone is the OR of its live sessions: working when any one of them is working, idle
/// only when every one of them is. Sessions inside a clone are walked in order and the walk
/// stops at the first working answer, so the common one-busy-session clone still costs one
/// call. Clones run concurrently.
///
/// Reading a clone is blocking file IO (a directory of session records, the hook log, and two
/// shallow walks), so each clone's read happens on the blocking pool. The model calls that
/// follow are ordinary futures.
///
/// With no judge configured this still runs, and every session that the files cannot settle
/// comes back idle. That is the whole unconfigured behaviour: no guess, no model, and no
/// clone ever reported as working. Per-clone token accounting is elsewhere and unaffected.
pub async fn resolve_fleet(
    app: &crate::app::App,
    ids: Vec<String>,
) -> HashMap<String, wire::MonitorState> {
    let data_dir = app.data_dir();

    let reads = ids.into_iter().map(|id| {
        let docker = app.docker.clone();
        async move {
            // Gen-2 homes link `hosts/<id>` at the merged home view, which carries no
            // pid, so the container root comes from Docker's host pid instead.
            // `inspect_runtime` 404s (stopped/gone) to `pid: None`, which correctly
            // stays unreadable — the monitor marks stopped clones `offline` without
            // asking here.
            let root = docker
                .inspect_runtime(&id)
                .await
                .ok()
                .and_then(|rt| rt.pid)
                .and_then(container_root);
            let Some(root) = root else {
                return (id, None);
            };
            let read = tokio::task::spawn_blocking(move || read_clone_at(&root))
                .await
                .ok()
                .flatten();
            (id, read)
        }
    });
    let read = futures::future::join_all(reads).await;

    // Only now, and only if some clone actually needs asking: the Codex path refreshes an
    // access token to build this, which a fleet that settled from files alone should not pay
    // for every four seconds.
    let asking = read
        .iter()
        .flat_map(|(_, cases)| cases.iter().flatten())
        .any(|c| c.verdict == Verdict::Ask);
    // While the judge is down the fleet stops asking per session and probes once a minute
    // instead. Without this an outage COSTS MORE than a healthy fleet: a failed ask is never
    // cached, and the per-session walk only short-circuits on a `Working` answer, so every Ask
    // session re-POSTs its whole body on every 4-second tick for as long as the outage lasts.
    let was_degraded = app.stuck.degraded().is_some();
    let (backend, absent) = match asking {
        false => (None, false),
        true => {
            let (backend, why_none, why) = backend(app).await;
            if app.stuck.note_gap(&why) {
                tracing::warn!(target: "stuck", "no clone can read as working: {why}");
            }
            // A token that will not refresh is an outage like any other; an account nobody
            // imported is not. Only the first may degrade a fleet.
            if why_none == NoBackend::Broken {
                app.stuck.note_ask_failure(&anyhow::anyhow!("{why}"));
            }
            (backend, why_none == NoBackend::Absent)
        }
    };
    // A degraded judge is checked with ONE call, here, rather than by letting the whole fleet
    // discover it again per session. Clones run concurrently below, so a failure found down
    // there cannot stop the calls already in flight beside it — which is exactly how an outage
    // came to cost more than a healthy fleet.
    let backend = match (backend, was_degraded) {
        (Some(backend), true) => match app.stuck.may_probe() {
            false => None,
            true => match probe_once(&app.http, &backend).await {
                Ok(()) => {
                    if app.stuck.note_ask_success() {
                        tracing::info!(
                            target: "stuck",
                            "the judge answered again; the fleet is back on it"
                        );
                    }
                    Some(backend)
                }
                Err(e) => {
                    app.stuck.note_ask_failure(&e);
                    tracing::debug!(target: "stuck", "the judge is still unreachable: {e:#}");
                    None
                }
            },
        },
        (backend, _) => backend,
    };
    // Degraded is what [`JudgeHealth`] says it is, never merely "we have no backend right now".
    // A token refresh that failed once is a blip and takes the same threshold as any other
    // non-quota failure; reading `backend.is_none()` here would have degraded the whole fleet
    // on the first one, undebounced, which is the opposite of what the threshold is for.
    // Two different questions. `latched` is "is the judge down", which is true whether or not
    // this particular tick has anything to ask — and it is what [`LastSeen::blind`] needs, or a
    // held `unknown` decays on a quiet tick and raises the badge the outage is meant to hold.
    // `degraded` additionally requires a session that actually needs deciding.
    let latched = !absent && app.stuck.degraded().is_some();
    let degraded = asking && latched;

    let decided = read.into_iter().map(|(id, snapshot)| {
        let backend = backend.clone();
        let log = app.stucklog.clone();
        let last = app.last_seen.clone();
        async move {
            // A clone whose home is not readable right now (restarting, or `homes` has not
            // repointed its symlink yet) tells us nothing. Leaving it Idle is the honest
            // reading: we cannot see anything that would wake it.
            let Some(cases) = snapshot else {
                // Nothing is readable under this clone's root right now, which says nothing
                // about what it is doing. Asserting idle here is a false alarm on a working
                // clone, so its last real answer stands for a few ticks. See [`LastSeen`].
                let held = last.blind(&id, latched);
                return (id, held);
            };
            // Only for a clone that was actually read: an unreachable home has no live set, and
            // treating that as an empty one would close out every session the clone still has.
            let live: Vec<String> = cases.iter().map(|c| c.session.clone()).collect();
            log.retire(&id, &live);
            if cases.is_empty() {
                tracing::debug!(target: "stuck", "clone {id}: idle — no live agent session");
                last.settled(&id, wire::MonitorState::Idle);
                return (id, wire::MonitorState::Idle);
            }
            // The clone is working when ANY of its sessions is. Walked in order and stopped at
            // the first one that answers working, because no later answer could change the
            // clone's, and each one costs a model call. Sessions after that one go unevaluated,
            // so they get no decision line either, and their last one stands.
            // A clone is the OR of its sessions, and `unknown` sits between the two answers it
            // used to be: a clone whose sessions we could not read is not a clone we know to be
            // idle. Working still wins outright and still stops the walk; `unknown` only wins
            // over `idle`, so one readable idle session never masks another we are blind to.
            let mut settled_as = wire::MonitorState::Idle;
            for case in &cases {
                let sid = short(&case.session);
                match case.verdict {
                    Verdict::Offline | Verdict::Stuck => {
                        tracing::debug!(target: "stuck", "clone {id} {sid}: idle — {}", case.why);
                        let why = case.why.clone();
                        log.record(
                            case.decision(&id, wire::MonitorState::Idle, "files", why),
                            false,
                        );
                    }
                    Verdict::Working => {
                        tracing::debug!(target: "stuck", "clone {id} {sid}: working — {}", case.why);
                        let why = case.why.clone();
                        log.record(
                            case.decision(&id, wire::MonitorState::Working, "pi-background", why),
                            false,
                        );
                        last.settled(&id, wire::MonitorState::Working);
                        return (id, wire::MonitorState::Working);
                    }
                    Verdict::Ask => {
                        let Some(backend) = backend.as_ref() else {
                            // Two different situations reach here and they are not the same
                            // answer. A rig nobody gave a judge is working as designed and
                            // still reports nothing as working. A judge that is DOWN cannot
                            // settle this session either way, and saying `idle` there is the
                            // lie that reads as "every agent stopped".
                            let (state, why, by) = match degraded {
                                true => {
                                    let (state, why) = degraded_state(&case.view);
                                    (state, why, "degraded")
                                }
                                false => (
                                    wire::MonitorState::Idle,
                                    "nothing is configured to answer, so no clone reads as \
                                     working"
                                        .to_string(),
                                    "no-judge",
                                ),
                            };
                            log.record(case.decision(&id, state, by, why), false);
                            if state == wire::MonitorState::Working {
                                last.settled(&id, wire::MonitorState::Working);
                                return (id, wire::MonitorState::Working);
                            }
                            if state == wire::MonitorState::Unknown {
                                settled_as = wire::MonitorState::Unknown;
                            }
                            continue;
                        };
                        match app.stuck.resolve(&app.http, backend, &case.view).await {
                            Ok((state, reason, asked, usage)) => {
                                // Recovery is announced by the probe above, once, rather than
                                // by whichever session happened to get its answer first.
                                if asked {
                                    app.stuck.note_ask_success();
                                }
                                if asked {
                                    tracing::debug!(
                                        target: "stuck",
                                        "clone {id} {sid}: {state:?} — {reason}"
                                    );
                                }
                                // Forced on a live call even when the state held: that line is
                                // the only record of a question the cache had not answered
                                // already, and the prompt is tuned against exactly those.
                                let by = if asked { "model" } else { "cache" };
                                let (state, by, reason) = match overruled(state, &case.view) {
                                    Some((state, floor)) => {
                                        tracing::debug!(
                                            target: "stuck",
                                            "clone {id} {sid}: overruling idle — {floor}"
                                        );
                                        (
                                            state,
                                            "floor",
                                            format!("{floor} (the model said: {reason})"),
                                        )
                                    }
                                    None => (state, by, reason),
                                };
                                let mut decision = case.decision(&id, state, by, reason);
                                decision.usage = usage;
                                log.record(decision, asked);
                                if state == wire::MonitorState::Working {
                                    last.settled(&id, wire::MonitorState::Working);
                                    return (id, wire::MonitorState::Working);
                                }
                            }
                            Err(e) => {
                                // An outage at the provider still must not flip the fleet to
                                // working on a guess. What changed is that it no longer flips
                                // it to `idle` either: [`degraded_state`] reports only what the
                                // session's own files prove, and says `unknown` for the rest.
                                // Read BEFORE recording: otherwise the very failure that tips
                                // the latch consults the latch it just set, and a five-second
                                // provider blip across a fleet — DEGRADE_AFTER counts asks, not
                                // ticks — paints healthy clones `unknown` mid-pass. That slides
                                // past the debounce and the next tick's flapping verdict fires
                                // the "stopped working" the debounce exists to swallow. This
                                // exempts the session that TIPS the latch, not the whole pass:
                                // clones resolve concurrently, so sessions polled after it in
                                // the same pass do read degraded. That is the point — the
                                // tipping failure can no longer convict on its own evidence.
                                let was_down = app.stuck.degraded().is_some();
                                if app.stuck.note_ask_failure(&e) {
                                    tracing::warn!(
                                        target: "stuck",
                                        "the judge is unreachable; the fleet reads from files \
                                         until it answers again: {e:#}"
                                    );
                                }
                                // Once latched the fleet stops asking per session, so this is
                                // at most DEGRADE_AFTER-1 lines per outage rather than a flood
                                // — and an intermittent fault that never reaches the threshold
                                // is otherwise invisible at the default `info` filter.
                                tracing::warn!(
                                    target: "stuck",
                                    "clone {id} {sid}: asking failed: {e:#}"
                                );
                                // Reachable almost only while the judge is HEALTHY: once the
                                // latch is set there is no backend, and the branch above
                                // handles the session instead. So a single timed-out ask must
                                // NOT paint this clone `unknown` — that slides past the
                                // debounce (which holds only working→idle) and lets the next
                                // tick's flapping verdict fire a "stopped working" that the
                                // debounce existed to swallow.
                                let (state, by, why) = match was_down {
                                    true => {
                                        let (state, why) = degraded_state(&case.view);
                                        (state, "degraded", format!("{why} (asking failed: {e:#})"))
                                    }
                                    false => (
                                        wire::MonitorState::Idle,
                                        "ask-failed",
                                        format!("asking failed: {e:#}"),
                                    ),
                                };
                                log.record(case.decision(&id, state, by, why), false);
                                if state == wire::MonitorState::Working {
                                    last.settled(&id, wire::MonitorState::Working);
                                    return (id, wire::MonitorState::Working);
                                }
                                if state == wire::MonitorState::Unknown {
                                    settled_as = wire::MonitorState::Unknown;
                                }
                            }
                        }
                    }
                }
            }
            last.settled(&id, settled_as);
            (id, settled_as)
        }
    });
    let out: HashMap<String, wire::MonitorState> = futures::future::join_all(decided)
        .await
        .into_iter()
        .collect();

    // The cache is keyed by view content, not by clone, so it cannot be pruned per clone.
    // Clearing it wholesale once it outgrows the fleet costs one round of re-asking.
    app.stuck.prune(out.len().saturating_mul(16).max(256));

    // One append for the whole pass, awaited rather than detached so two passes cannot be
    // writing the same file at once. A pass that decided nothing new writes nothing at all.
    let log = app.stucklog.clone();
    let live: HashSet<String> = out.keys().cloned().collect();
    log.retain(&live);
    app.last_seen.retain(&live);
    let _ = tokio::task::spawn_blocking(move || log.flush(&data_dir)).await;
    out
}

/// One live session, decided as far as its files can decide it.
struct SessionCase {
    /// The session's own id, in full. Abbreviated only where it is logged.
    session: String,
    verdict: Verdict,
    /// The judge's question, built only for [`Verdict::Ask`].
    view: Value,
    /// Why a file-decided session reads as stuck.
    why: String,
    /// The registry status this was read from, for the decision log. A file-settled session has
    /// no view, so this and `waiting_for` are the whole of what decided it.
    status: Option<String>,
    waiting_for: Option<String>,
    /// Seconds since this session's newest `UserPromptSubmit`, on the CLONE's clock. `None`
    /// whenever the hook log was not read, which is every session the registry settled.
    prompt_age: Option<f64>,
}

/// First eight characters, which is how a session appears in a `stuck` tracing line. The whole
/// id goes to the decision log, so the two can be matched up.
fn short(id: &str) -> String {
    id.chars().take(8).collect()
}

impl SessionCase {
    /// This case as a decision-log line. `ts` and `was` are filled in by the recorder.
    ///
    /// The view is attached only when there was one. A file-settled session gets `status` and
    /// `waiting_for` instead, and those really are everything [`session_state`] looked at.
    fn decision(
        &self,
        clone: &str,
        state: wire::MonitorState,
        decided_by: &str,
        why: String,
    ) -> crate::stucklog::Decision {
        crate::stucklog::Decision {
            clone: clone.to_string(),
            session: self.session.clone(),
            state: match state {
                wire::MonitorState::Working => "working",
                wire::MonitorState::Idle => "idle",
                wire::MonitorState::Offline => "offline",
                wire::MonitorState::Unknown => "unknown",
            }
            .to_string(),
            decided_by: decided_by.to_string(),
            why,
            status: self.status.clone(),
            waiting_for: self.waiting_for.clone(),
            prompt_age_seconds: self.prompt_age.map(f64::round),
            view: (!self.view.is_null()).then(|| self.view.clone()),
            ..Default::default()
        }
    }
}

/// Every live session in one clone, read on the blocking pool from an already-resolved
/// container root (see [`container_root`]).
fn read_clone_at(root: &Path) -> Option<Vec<SessionCase>> {
    // A pi session waiting on the operator's answer decides first of all: the turn is
    // parked on a person, so the clone is stuck even while its activity file says active.
    if pi_ask_blocked(root) {
        return Some(vec![SessionCase {
            session: "pi-ask-user-question".to_string(),
            verdict: Verdict::Stuck,
            view: Value::Null,
            why: "a pi session is waiting on your answer to ask_user_question".to_string(),
            status: Some("waiting".to_string()),
            waiting_for: Some("operator answer".to_string()),
            prompt_age: None,
        }]);
    }
    // The pi-background activity file decides next and alone: a live `active` file
    // means a pi session is working right now, whatever the registries say. No model
    // call, no transcript parse. A clone with no pi running lands here as false and
    // reads on through the registry path below.
    if pi_background_active(root) {
        return Some(vec![SessionCase {
            session: "pi-background".to_string(),
            verdict: Verdict::Working,
            view: Value::Null,
            why: "pi-background activity file reports active".to_string(),
            status: Some("active".to_string()),
            waiting_for: None,
            prompt_age: None,
        }]);
    }
    let mut sessions: Vec<Session> = Vec::new();
    let mut events: Vec<HookEvent> = Vec::new();
    let mut hooks_read = false;
    for f in flavors() {
        // The gate is the whole of what a clone not running this agent pays.
        if !(f.present)(root) {
            continue;
        }
        let got = (f.read)(root);
        hooks_read |= got.hook_log_read;
        sessions.extend(got.sessions);
        events.extend(got.events);
    }
    let live: Vec<Session> = sessions.into_iter().filter(|s| s.alive).collect();

    let settled = |s: &Session| SessionCase {
        session: s.session_id.clone(),
        verdict: session_state(s),
        view: Value::Null,
        why: session_why(s),
        status: s.status.clone(),
        waiting_for: s.waiting_for.clone(),
        prompt_age: None,
    };
    // Nothing else is read when every session settles from its own status: three quarters of
    // a fleet stops here, and the cheapest request is the one not made. An empty clone lands
    // here too, as an empty vec.
    if clone_state(&live, true) != Verdict::Ask {
        return Some(live.iter().map(settled).collect());
    }

    // The hook log, unless a flavour already opened it. On the flag, never on `events` being
    // empty: see [`Reading::hook_log_read`].
    if !hooks_read {
        events.extend(read_hook_events(root));
    }
    let now = clone_now(&events);
    // Read and folded once for the whole clone, however many sessions read from it.
    let facts = CloneFacts::read(root, &events, now);
    let ages = prompt_ages(&events, now);
    Some(
        live.iter()
            .map(|s| match session_state(s) {
                Verdict::Ask => SessionCase {
                    session: s.session_id.clone(),
                    verdict: Verdict::Ask,
                    view: build_session_view(s, &facts, now),
                    why: String::new(),
                    status: s.status.clone(),
                    waiting_for: s.waiting_for.clone(),
                    prompt_age: ages.get(s.session_id.as_str()).copied(),
                },
                // `Working` never comes out of `session_state` (it has no file signal
                // for it); the arm exists so the match stays exhaustive if one is added.
                Verdict::Working => SessionCase {
                    session: s.session_id.clone(),
                    verdict: Verdict::Working,
                    view: Value::Null,
                    why: session_why(s),
                    status: s.status.clone(),
                    waiting_for: s.waiting_for.clone(),
                    prompt_age: ages.get(s.session_id.as_str()).copied(),
                },
                _ => settled(s),
            })
            .collect(),
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    fn session(status: Option<&str>, alive: bool) -> Session {
        Session {
            session_id: format!("sid-{}", status.unwrap_or("none")),
            status: status.map(str::to_string),
            alive,
            ..Default::default()
        }
    }

    /// One session's view, with the clone-wide reads and folds done for it.
    fn view_of(root: &Path, s: &Session, events: &[HookEvent], now: f64) -> Value {
        build_session_view(s, &CloneFacts::read(root, events, now), now)
    }

    #[test]
    fn a_stopped_container_is_offline_whatever_its_sessions_say() {
        assert_eq!(
            clone_state(&[session(Some("busy"), true)], false),
            Verdict::Offline
        );
        assert_eq!(clone_state(&[], false), Verdict::Offline);
    }

    #[test]
    fn nothing_running_needs_a_person() {
        // No session at all, and a session whose process is gone, are the same thing: there
        // is nothing left that could wake this clone.
        assert_eq!(clone_state(&[], true), Verdict::Stuck);
        assert_eq!(
            clone_state(&[session(Some("busy"), false)], true),
            Verdict::Stuck
        );
    }

    #[test]
    fn a_dialog_stops_its_own_session_and_nobody_elses() {
        // The regression this pins: one abandoned dialog used to mark the whole clone stuck,
        // however busy the session next to it was. An operator working in one session with a
        // permission prompt left up in another has a working clone.
        let waiting = session(Some("waiting"), true);
        let busy = session(Some("busy"), true);
        assert_eq!(session_state(&waiting), Verdict::Stuck);
        assert_eq!(session_state(&busy), Verdict::Ask);
        assert_eq!(clone_state(&[busy, waiting], true), Verdict::Ask);
    }

    #[test]
    fn a_clone_is_stuck_only_when_every_session_is() {
        let idle = || session(Some("idle"), true);
        let waiting = || session(Some("waiting"), true);
        assert_eq!(clone_state(&[idle(), waiting()], true), Verdict::Stuck);
        assert_eq!(
            clone_state(&[idle(), waiting(), session(None, true)], true),
            Verdict::Ask
        );
    }

    #[test]
    fn every_session_idle_is_decided_without_the_model() {
        // The commonest state in a fleet, and it costs nothing.
        assert_eq!(
            clone_state(&[session(Some("idle"), true)], true),
            Verdict::Stuck
        );
        let two = [session(Some("idle"), true), session(Some("idle"), true)];
        assert_eq!(clone_state(&two, true), Verdict::Stuck);
    }

    fn pi_state_root(tag: &str) -> PathBuf {
        let root =
            std::env::temp_dir().join(format!("rmng-pi-bg-{}-{}", std::process::id(), tag));
        let _ = std::fs::remove_dir_all(&root);
        std::fs::create_dir_all(root.join("home/rmng/.pi/agent/state")).unwrap();
        std::fs::create_dir_all(root.join("proc")).unwrap();
        root
    }

    fn write_proc_stat(root: &Path, pid: i64, start: &str) {
        let dir = root.join(format!("proc/{pid}"));
        std::fs::create_dir_all(&dir).unwrap();
        // After the last `)`, token 0 is the state (field 3) and token 19 is field 22.
        let mut tokens = vec!["R".to_string()];
        tokens.extend(std::iter::repeat_n("0".to_string(), 18));
        tokens.push(start.to_string());
        std::fs::write(dir.join("stat"), format!("(x) {}\n", tokens.join(" "))).unwrap();
    }

    fn write_pi_state(root: &Path, name: &str, pid: i64, proc_start: &str, status: &str) {
        std::fs::write(
            root.join("home/rmng/.pi/agent/state").join(name),
            format!(
                r#"{{"pid":{pid},"procStart":"{proc_start}","sessionId":"s","cwd":"/home/rmng","status":"{status}"}}"#
            ),
        )
        .unwrap();
    }

    #[test]
    fn pi_background_active_needs_a_live_active_file() {
        let root = pi_state_root("active");
        assert!(!pi_background_active(&root), "no files means idle");
        write_proc_stat(&root, 4711, "8231447");
        write_pi_state(&root, "4711.json", 4711, "8231447", "idle");
        assert!(!pi_background_active(&root), "an idle file is not work");
        write_pi_state(&root, "4711.json", 4711, "8231447", "active");
        assert!(pi_background_active(&root), "a live active file is work");
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn pi_background_ignores_dead_or_recycled_pids() {
        let root = pi_state_root("stale");
        // No /proc entry at all: the pi died without deleting its file.
        write_pi_state(&root, "4711.json", 4711, "8231447", "active");
        assert!(!pi_background_active(&root));
        // A recycled pid has a different start time.
        write_proc_stat(&root, 4711, "9999999");
        assert!(!pi_background_active(&root));
        // Malformed files never count.
        std::fs::write(
            root.join("home/rmng/.pi/agent/state/bad.json"),
            "not json",
        )
        .unwrap();
        assert!(!pi_background_active(&root));
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn read_clone_at_reports_pi_background_as_working() {
        let root = pi_state_root("clone");
        write_proc_stat(&root, 4711, "8231447");
        write_pi_state(&root, "4711.json", 4711, "8231447", "active");
        let cases = read_clone_at(&root).expect("a readable root always reads");
        assert_eq!(cases.len(), 1);
        assert_eq!(cases[0].verdict, Verdict::Working);
        let _ = std::fs::remove_dir_all(&root);
    }

    fn write_pi_ask_session(root: &Path, body: &str) {
        let dir = root.join("home/rmng/.pi/agent/sessions/--home-rmng-api--");
        std::fs::create_dir_all(&dir).unwrap();
        std::fs::write(
            dir.join("2026-09-08T04-08-03-092Z_01a07f33-9913-7397-ba86-9003a65261d2.jsonl"),
            body,
        )
        .unwrap();
    }

    const PI_ASK_OPEN: &str = concat!(
        "{\"type\":\"session\",\"id\":\"s\",\"cwd\":\"/home/rmng/api\"}\n",
        "{\"type\":\"message\",\"message\":{\"role\":\"user\",\"content\":[{\"type\":\"text\"}],\"timestamp\":1000000}}\n",
        "{\"type\":\"message\",\"message\":{\"role\":\"assistant\",\"content\":[{\"type\":\"toolCall\",\"id\":\"q1\",\"name\":\"ask_user_question\",\"arguments\":{}}],\"timestamp\":1001000}}\n",
    );

    const PI_ASK_ANSWERED: &str = concat!(
        "{\"type\":\"session\",\"id\":\"s\",\"cwd\":\"/home/rmng/api\"}\n",
        "{\"type\":\"message\",\"message\":{\"role\":\"user\",\"content\":[{\"type\":\"text\"}],\"timestamp\":1000000}}\n",
        "{\"type\":\"message\",\"message\":{\"role\":\"assistant\",\"content\":[{\"type\":\"toolCall\",\"id\":\"q1\",\"name\":\"ask_user_question\",\"arguments\":{}}],\"timestamp\":1001000}}\n",
        "{\"type\":\"message\",\"message\":{\"role\":\"toolResult\",\"toolCallId\":\"q1\",\"toolName\":\"ask_user_question\",\"timestamp\":1002000}}\n",
    );

    #[test]
    fn an_open_pi_question_is_stuck_and_a_answered_one_is_not() {
        let root = pi_state_root("ask");
        assert!(!pi_ask_blocked(&root), "no sessions means nothing waiting");
        write_pi_ask_session(&root, PI_ASK_OPEN);
        assert!(pi_ask_blocked(&root), "an unanswered question is waiting");
        write_pi_ask_session(&root, PI_ASK_ANSWERED);
        assert!(!pi_ask_blocked(&root), "an answered question is work again");
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn other_pi_tool_calls_are_not_questions() {
        let root = pi_state_root("ask-other");
        write_pi_ask_session(
            &root,
            "{\"type\":\"message\",\"message\":{\"role\":\"assistant\",\"content\":[{\"type\":\"toolCall\",\"id\":\"c1\",\"name\":\"bash\",\"arguments\":{}}],\"timestamp\":1001000}}\n",
        );
        assert!(!pi_ask_blocked(&root), "a bash call is work, not waiting");
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn a_pi_question_overrides_a_live_active_file() {
        let root = pi_state_root("ask-wins");
        write_proc_stat(&root, 4711, "8231447");
        write_pi_state(&root, "4711.json", 4711, "8231447", "active");
        write_pi_ask_session(&root, PI_ASK_OPEN);
        let cases = read_clone_at(&root).expect("a readable root always reads");
        assert_eq!(cases.len(), 1);
        assert_eq!(cases[0].verdict, Verdict::Stuck);
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn a_dead_session_does_not_hold_a_clone_out_of_the_idle_shortcut() {
        let sessions = [session(Some("idle"), true), session(Some("busy"), false)];
        assert_eq!(clone_state(&sessions, true), Verdict::Stuck);
    }

    #[test]
    fn one_statusless_session_beside_an_idle_one_still_asks() {
        // A statusless session is a Cursor or wrapper session that may well be mid-turn. The
        // idle one beside it settles for free and says nothing about it.
        let sessions = [session(Some("idle"), true), session(None, true)];
        assert_eq!(clone_state(&sessions, true), Verdict::Ask);
    }

    #[test]
    fn busy_and_shell_and_statusless_all_reach_the_model() {
        for status in [Some("busy"), Some("shell"), None] {
            assert_eq!(
                clone_state(&[session(status, true)], true),
                Verdict::Ask,
                "status {status:?} must be asked, not guessed"
            );
        }
    }

    #[test]
    fn an_unreadable_record_is_a_torn_read_not_an_absent_session() {
        let torn = Session {
            alive: true,
            status: Some("__unreadable__".into()),
            ..Default::default()
        };
        assert_eq!(clone_state(&[torn], true), Verdict::Ask);
    }

    #[test]
    fn only_a_clear_yes_reads_as_working() {
        assert_eq!(apply_verdict(Some(true)), wire::MonitorState::Working);
        assert_eq!(apply_verdict(Some(false)), wire::MonitorState::Idle);
        // A malformed or missing answer must never invent progress.
        assert_eq!(apply_verdict(None), wire::MonitorState::Idle);
    }

    #[test]
    fn a_dialog_says_what_it_wants() {
        let mut s = session(Some("waiting"), true);
        s.waiting_for = Some("permission prompt".into());
        assert_eq!(session_why(&s), "waiting on permission prompt");
        s.waiting_for = None;
        assert_eq!(session_why(&s), "waiting on unknown");
        assert_eq!(
            session_why(&session(Some("idle"), true)),
            "idle at its prompt"
        );
    }

    // -- the hook fold ------------------------------------------------------------------

    fn event(name: &str, sid: &str, aid: Option<&str>) -> HookEvent {
        HookEvent {
            hook_event_name: name.into(),
            session_id: Some(sid.into()),
            agent_id: aid.map(str::to_string),
            ..Default::default()
        }
    }

    fn prompt(sid: &str, ts: f64) -> HookEvent {
        HookEvent {
            ts,
            ..event("UserPromptSubmit", sid, None)
        }
    }

    #[test]
    fn the_prompt_age_is_the_newest_prompt_per_session() {
        // This is what a decision line carries so a later reader can tell an agent that carried
        // on by itself from one somebody typed at. An older prompt must never win.
        let events = [
            prompt("s1", 100.0),
            prompt("s2", 150.0),
            prompt("s1", 200.0),
            HookEvent {
                ts: 210.0,
                ..event("Stop", "s1", None)
            },
        ];
        let ages = prompt_ages(&events, 500.0);
        assert_eq!(ages.get("s1").copied(), Some(300.0));
        assert_eq!(ages.get("s2").copied(), Some(350.0));
        assert_eq!(ages.get("s3"), None, "a session nobody prompted has no age");
    }

    #[test]
    fn a_prompt_that_lands_during_the_read_ages_zero_rather_than_negative() {
        // Same clamp `build_session_view` applies to tool ages, for the same reason: a hook
        // fired while the log was being read sits ahead of `now`.
        assert_eq!(
            prompt_ages(&[prompt("s1", 501.0)], 500.0)
                .get("s1")
                .copied(),
            Some(0.0)
        );
    }

    #[test]
    fn an_interrupted_tool_call_is_over_at_the_next_turn_boundary() {
        // Measured on a live clone: escape during a tool call fires no `PostToolUse`, and the
        // prompt the operator types next is the only thing that says the call ended. Waiting
        // for a matching post let one `ssh` age for 3.4 hours, and the judge read the session
        // as hung for every one of them.
        let mut pre = event("PreToolUse", "s", None);
        pre.tool_use_id = Some("t1".into());
        pre.ts = 100.0;
        assert_eq!(in_flight_tools(std::slice::from_ref(&pre)).len(), 1);
        for closer in ["UserPromptSubmit", "Stop", "SessionEnd"] {
            let mut end = event(closer, "s", None);
            end.ts = 114.0;
            assert!(
                in_flight_tools(&[pre.clone(), end]).is_empty(),
                "{closer} ends the call the session was sitting inside"
            );
        }
        // Another session's boundary says nothing about this call.
        let mut elsewhere = event("Stop", "other", None);
        elsewhere.ts = 114.0;
        assert_eq!(in_flight_tools(&[pre, elsewhere]).len(), 1);
    }

    /// A transcript at `<root>/home/rmng/.claude/projects/p/<name>.jsonl`, holding `lines`.
    fn write_transcript(root: &Path, name: &str, lines: &[&str]) {
        let dir = root.join("home/rmng/.claude/projects/p");
        std::fs::create_dir_all(&dir).unwrap();
        let mut body = String::new();
        for l in lines {
            body.push_str(l);
            body.push('\n');
        }
        std::fs::write(dir.join(format!("{name}.jsonl")), body).unwrap();
    }

    /// The record Claude Code writes when a person stops the agent, verbatim from clone
    /// `pega-dev-351` on 2026-08-07, minus the fields this module never reads.
    fn interrupt_line(said: &str) -> String {
        format!(
            r#"{{"type":"user","message":{{"role":"user","content":[{{"type":"text","text":"{said}"}}]}},"timestamp":"2026-08-07T08:52:40.967Z","sessionId":"s"}}"#
        )
    }

    #[test]
    fn an_interrupt_with_no_turn_after_it_still_ends_the_call() {
        // Measured on clone `pega-dev-351`, 2026-08-07. Escape during two `Agent` calls fired
        // no hook of any kind: 2 `SubagentStart` and 0 `SubagentStop`, 99 `PreToolUse` against
        // 95 `PostToolUse`, and nothing at all after 08:52:38. Nobody typed again, so no turn
        // boundary ever came, and 24 minutes later the judge still read two subagents as
        // running and answered `working` on every four-second tick.
        let root = fake_clone("interrupt");
        write_transcript(
            &root,
            "s",
            &[&interrupt_line(
                "[Request interrupted by user for tool use]",
            )],
        );
        write_transcript(
            &root,
            "agent-a1",
            &[&interrupt_line("[Request interrupted by user]")],
        );
        write_transcript(
            &root,
            "agent-a2",
            &[r#"{"type":"assistant","message":{"content":[]}}"#],
        );

        let mut main = event("PreToolUse", "s", None);
        main.tool_use_id = Some("t1".into());
        let mut stopped = event("PreToolUse", "s", Some("a1"));
        stopped.tool_use_id = Some("t2".into());
        let mut alive = event("PreToolUse", "s", Some("a2"));
        alive.tool_use_id = Some("t3".into());
        let events = [main, stopped, alive];
        assert_eq!(
            in_flight_tools(&events).len(),
            3,
            "the hook fold alone sees all three"
        );

        let facts = CloneFacts::read(&root, &events, 2000.0);
        let owners: Vec<Option<&str>> = facts.tools.iter().map(|t| t.agent_id.as_deref()).collect();
        assert_eq!(
            owners,
            vec![Some("a2")],
            "only the agent that was not interrupted is left"
        );

        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn a_quoted_interrupt_marker_does_not_retire_a_live_call() {
        // The marker is ordinary text, and an agent discussing one of its own interrupts must
        // not read as being interrupted. Only a user record that starts with it counts.
        let root = fake_clone("quoted");
        write_transcript(
            &root,
            "s",
            &[
                r#"{"type":"assistant","message":{"content":[{"type":"text","text":"[Request interrupted by user] is what I saw"}]}}"#,
            ],
        );
        let mut pre = event("PreToolUse", "s", None);
        pre.tool_use_id = Some("t1".into());
        let events = [pre];
        assert_eq!(
            CloneFacts::read(&root, &events, 2000.0)
                .tools
                .len(),
            1
        );

        // A transcript that stops mid-turn is not an interrupt either.
        write_transcript(
            &root,
            "s",
            &[r#"{"type":"user","message":{"content":"do the thing"}}"#],
        );
        assert_eq!(
            CloneFacts::read(&root, &events, 2000.0)
                .tools
                .len(),
            1
        );

        // Nor is a session with no transcript at all, which is a Cursor conversation the
        // extension has not named yet.
        let bare = fake_clone("quoted-bare");
        assert_eq!(
            CloneFacts::read(&bare, &events, 2000.0)
                .tools
                .len(),
            1
        );
        let _ = std::fs::remove_dir_all(&bare);
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn an_interrupt_the_session_resumed_from_leaves_the_next_call_alone() {
        // The marker only counts as the last record. Anything after it means the session came
        // back to life, and a call opened since is genuinely in flight.
        let root = fake_clone("resumed");
        write_transcript(
            &root,
            "s",
            &[
                &interrupt_line("[Request interrupted by user]"),
                r#"{"type":"user","message":{"content":"carry on"}}"#,
            ],
        );
        let mut pre = event("PreToolUse", "s", None);
        pre.tool_use_id = Some("t1".into());
        assert_eq!(
            CloneFacts::read(&root, &[pre], 2000.0)
                .tools
                .len(),
            1
        );
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn the_last_record_is_found_without_reading_the_whole_transcript() {
        // Transcripts reach hundreds of megabytes, and this runs per tick per clone.
        let root = fake_clone("bigtail");
        let filler = format!(
            r#"{{"type":"assistant","message":{{"content":[{{"type":"text","text":"{}"}}]}}}}"#,
            "x".repeat(200_000)
        );
        write_transcript(
            &root,
            "s",
            &[
                &filler,
                &filler,
                &interrupt_line("[Request interrupted by user]"),
            ],
        );
        let path = root.join("home/rmng/.claude/projects/p/s.jsonl");
        assert!(std::fs::metadata(&path).unwrap().len() > 400_000);
        assert!(ends_interrupted(&path));

        // A final record larger than the read window reads as no interrupt, which is the safe
        // direction: it leaves a live call alone rather than calling a busy session finished.
        write_transcript(&root, "s", &[&filler]);
        assert!(!ends_interrupted(&path));
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn a_subagents_call_outlives_the_parent_turn_and_ends_on_its_own_close() {
        // A parent that launches background agents fires `Stop` at once and leaves them
        // running. Sweeping them out with the parent would call a busy clone finished.
        let mut sub = event("PreToolUse", "s", Some("a1"));
        sub.tool_use_id = Some("t1".into());
        sub.ts = 100.0;
        let mut stop = event("Stop", "s", None);
        stop.ts = 101.0;
        assert_eq!(in_flight_tools(&[sub.clone(), stop.clone()]).len(), 1);
        for closer in ["SubagentStop", "StopFailure"] {
            let mut end = event(closer, "s", Some("a1"));
            end.ts = 200.0;
            assert!(
                in_flight_tools(&[sub.clone(), stop.clone(), end]).is_empty(),
                "{closer}"
            );
        }
    }

    /// A parent `Stop` reporting exactly `agents` as its still-running subagents.
    fn stop_reporting(session: &str, agents: &[&str], at: f64) -> HookEvent {
        HookEvent {
            ts: at,
            background_tasks: Some(
                agents
                    .iter()
                    .map(|id| BackgroundTask {
                        id: (*id).to_string(),
                        kind: "subagent".into(),
                        ..Default::default()
                    })
                    .collect(),
            ),
            ..event("Stop", session, None)
        }
    }

    /// One subagent of session `s` sitting inside a tool call.
    fn subagent_call(agent: &str, tool_use_id: &str, at: f64) -> HookEvent {
        HookEvent {
            ts: at,
            tool_use_id: Some(tool_use_id.to_string()),
            ..event("PreToolUse", "s", Some(agent))
        }
    }

    #[test]
    fn a_subagent_that_died_without_saying_so_is_retired_by_the_parents_own_report() {
        // The regression this pins. On `haoran-dev-329`, 112 of about 119 subagents ended
        // without ever firing `SubagentStop`, and two of them died mid-call. Nothing could
        // retire those calls, so one read as a Bash running for 40 hours and the judge
        // called the whole session hung while its other subagents were working.
        let call = subagent_call("a1", "t1", 100.0);
        let alive = stop_reporting("s", &["a1"], 101.0);
        assert_eq!(
            in_flight_tools(&[call.clone(), alive.clone()]).len(),
            1,
            "a subagent the parent still reports is still working"
        );
        let gone = stop_reporting("s", &[], 200.0);
        assert!(
            in_flight_tools(&[call, alive, gone]).is_empty(),
            "the parent stopped reporting it, so its call is over"
        );
    }

    #[test]
    fn a_stop_that_reports_nothing_at_all_retires_no_subagent() {
        // `None` is "nobody said", not "nothing is running". An older CLI that sends no list
        // must not sweep out live work.
        let call = subagent_call("a1", "t1", 100.0);
        let mut silent = event("Stop", "s", None);
        silent.ts = 300.0;
        assert!(silent.background_tasks.is_none());
        assert_eq!(in_flight_tools(&[call, silent]).len(), 1);
    }

    #[test]
    fn a_parents_report_only_speaks_for_its_own_session() {
        // Two sessions in one clone run independent agents, and one finishing says nothing
        // about the other's.
        let mine = subagent_call("a1", "t1", 100.0);
        let mut theirs = subagent_call("a2", "t2", 100.0);
        theirs.session_id = Some("other".into());
        let elsewhere = stop_reporting("other", &[], 200.0);
        let events = [mine, theirs, elsewhere];
        let live = in_flight_tools(&events);
        assert_eq!(live.len(), 1);
        assert_eq!(live[0].agent_id.as_deref(), Some("a1"));
    }

    #[test]
    fn the_report_retires_only_the_subagents_it_leaves_out() {
        let one = subagent_call("a1", "t1", 100.0);
        let two = subagent_call("a2", "t2", 100.0);
        let mut mine = event("PreToolUse", "s", None);
        mine.tool_use_id = Some("t3".into());
        mine.ts = 100.0;
        // The parent's own call ends at the boundary; of its two subagents only `a2` is still
        // reported, so only `a1` goes with it.
        let events = [mine, one, two, stop_reporting("s", &["a2"], 200.0)];
        let live = in_flight_tools(&events);
        assert_eq!(live.len(), 1);
        assert_eq!(live[0].agent_id.as_deref(), Some("a2"));
    }

    /// The id of the call the view lists last as the main agent's, never a subagent's or
    /// another session's.
    #[test]
    fn the_main_call_id_is_the_newest_open_main_agent_call() {
        let root = fake_clone("maincall");
        let mut first = event("PreToolUse", "s", None);
        first.tool_use_id = Some("t1".into());
        first.ts = 100.0;
        let mut second = first.clone();
        second.tool_use_id = Some("t2".into());
        second.ts = 101.0;
        let sub = subagent_call("a1", "t3", 102.0);
        let mut theirs = first.clone();
        theirs.session_id = Some("other".into());
        theirs.tool_use_id = Some("t4".into());
        let events = [first, second, sub, theirs];
        let facts = CloneFacts::read(&root, &events, 200.0);
        assert_eq!(facts.main_call_id("s"), Some("t2"));
        assert_eq!(facts.main_call_id("other"), Some("t4"));
        assert_eq!(facts.main_call_id("none"), None);
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn one_sessions_work_never_appears_in_anothers_view() {
        let root = fake_clone("perview");
        let mut mine = session(Some("busy"), true);
        mine.session_id = "a".into();
        let mut theirs = event("PreToolUse", "b", None);
        theirs.tool_use_id = Some("t1".into());
        theirs.tool_name = Some("Bash".into());
        theirs.ts = 100.0;

        let view = view_of(&root, &mine, &[theirs], 12_000.0);
        // The regression this pins: a stale call belonging to the session next door used to
        // land in this one's evidence, and 3.3 hours of it read as a hung command.
        assert_eq!(view["in_flight_tool_calls"], json!([]));
        assert_eq!(view["session"]["generating"], json!(true));
        // No session id anywhere, so two sessions in one state share a cached answer.
        assert!(!view.to_string().contains("\"id\""), "{view}");
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn in_flight_is_pre_minus_post() {
        let mut pre_a = event("PreToolUse", "s", None);
        pre_a.tool_use_id = Some("t1".into());
        pre_a.tool_name = Some("Bash".into());
        let mut pre_b = event("PreToolUse", "s", None);
        pre_b.tool_use_id = Some("t2".into());
        let mut post_a = event("PostToolUse", "s", None);
        post_a.tool_use_id = Some("t1".into());

        let events = [pre_a, pre_b, post_a];
        let live = in_flight_tools(&events);
        assert_eq!(live.len(), 1);
        assert_eq!(live[0].tool_use_id.as_deref(), Some("t2"));
    }

    #[test]
    fn a_failed_tool_call_is_not_left_in_flight() {
        let mut pre = event("PreToolUse", "s", None);
        pre.tool_use_id = Some("t1".into());
        let mut fail = event("PostToolUseFailure", "s", None);
        fail.tool_use_id = Some("t1".into());
        assert!(in_flight_tools(&[pre, fail]).is_empty());
    }

    #[test]
    fn the_previous_turns_closing_words_are_dropped_once_a_new_turn_opens() {
        // Left in, this described a clone hung inside `curl` as waiting on named pipes.
        let mut stop = event("Stop", "s", None);
        stop.last_assistant_message = Some("both FIFOs are still empty".into());
        let events = [stop, event("UserPromptSubmit", "s", None)];
        assert!(latest_live_stop(&events).is_empty());
    }

    #[test]
    fn an_api_error_the_session_recovered_from_is_not_reported() {
        let events = [
            event("StopFailure", "s", None),
            event("UserPromptSubmit", "s", None),
            event("Stop", "s", None),
        ];
        assert!(
            current_api_errors(&events).is_empty(),
            "a later Stop means it recovered"
        );

        let still_broken = [event("Stop", "s", None), event("StopFailure", "s", None)];
        assert_eq!(current_api_errors(&still_broken).len(), 1);
    }

    // -- the answer cache ---------------------------------------------------------------

    #[test]
    fn the_cache_key_ignores_a_clock_tick_but_not_a_bucket_crossing() {
        let at = |secs: f64| json!({"sessions": [{"quiet_for_seconds": secs, "status": "busy"}]});
        // Same bucket: a tick of the clock must not cost a model call.
        assert_eq!(cache_key(&at(61.0)), cache_key(&at(119.0)));
        // Crossing one must.
        assert_ne!(cache_key(&at(119.0)), cache_key(&at(121.0)));
        // A real change must, at the same elapsed time.
        let other = json!({"sessions": [{"quiet_for_seconds": 61.0, "status": "shell"}]});
        assert_ne!(cache_key(&at(61.0)), cache_key(&other));
    }

    #[test]
    fn buckets_are_ordered_and_saturate() {
        assert_eq!(bucket(0.0), 0);
        assert_eq!(bucket(29.9), 0);
        assert_eq!(bucket(30.0), 1);
        assert_eq!(bucket(1.0e9), BUCKETS.len());
    }

    #[test]
    fn a_growing_byte_count_does_not_mint_a_fresh_question() {
        // The regression this pins: a `yarn dev` writing request logs moved `output_bytes`
        // on every four-second tick, so the key never repeated and one clone alone put 5,290
        // questions to the model in fifteen hours.
        let at = |bytes: u64| {
            json!({"background_tasks": [{"what": "yarn dev", "output_bytes": bytes,
                                         "producing_output": true, "output_still_for_seconds": 2}]})
        };
        assert_eq!(cache_key(&at(10_450)), cache_key(&at(2_000_000)));
    }

    #[test]
    fn a_task_that_has_written_nothing_is_still_its_own_question() {
        // The three states that matter stay apart: no output file, an empty one, a used one.
        let at = |bytes: Value| json!({"background_tasks": [{"output_bytes": bytes}]});
        let none = cache_key(&at(json!(null)));
        let empty = cache_key(&at(json!(0)));
        let some = cache_key(&at(json!(1)));
        assert_ne!(none, empty);
        assert_ne!(empty, some);
        assert_ne!(none, some);
    }

    // -- parsing the reply --------------------------------------------------------------

    #[test]
    fn the_answer_survives_fencing_and_prose() {
        assert_eq!(
            parse_answer(r#"{"will_progress": true, "reason": "x"}"#).will_progress,
            Some(true)
        );
        let fenced = "```json\n{\"will_progress\": false, \"reason\": \"hung\"}\n```";
        assert_eq!(parse_answer(fenced).will_progress, Some(false));
        let chatty = "Sure! {\"will_progress\": true, \"reason\": \"building\"} hope that helps";
        assert_eq!(parse_answer(chatty).will_progress, Some(true));
    }

    #[test]
    fn an_unusable_reply_reads_as_no_rather_than_as_yes() {
        for reply in [
            "",
            "I cannot determine that.",
            "{oops",
            "{\"will_progress\": \"yes\"}",
        ] {
            assert_eq!(
                apply_verdict(parse_answer(reply).will_progress),
                wire::MonitorState::Idle,
                "reply {reply:?} must not read as working"
            );
        }
    }

    // -- reading a clone off disk -------------------------------------------------------

    /// A fake clone root: `<root>/home/rmng/.claude/sessions/<pid>.json` plus a `<root>/proc`
    /// carrying the one thing the liveness check reads.
    fn fake_clone(tag: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!("rmng-stuck-{tag}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(dir.join("home/rmng/.claude/sessions")).unwrap();
        dir
    }

    /// `/proc/<pid>/stat` as the kernel writes it: pid, `(comm)`, then the numbered fields.
    /// `starttime` is field 22, which is token 19 after the last `)`.
    fn write_proc(root: &Path, pid: i64, starttime: &str) {
        let dir = root.join("proc").join(pid.to_string());
        std::fs::create_dir_all(&dir).unwrap();
        let mut fields = vec!["S".to_string()];
        fields.extend(std::iter::repeat_n("0".to_string(), 18));
        fields.push(starttime.to_string());
        // A comm containing a space and a paren is why the parser splits on the LAST ')'.
        std::fs::write(
            dir.join("stat"),
            format!("{pid} (claude (main)) {}\n", fields.join(" ")),
        )
        .unwrap();
    }

    fn write_session(root: &Path, pid: i64, proc_start: &str, status: Option<&str>) {
        let body = json!({
            "pid": pid,
            "sessionId": format!("session-{pid}"),
            "entrypoint": "cli",
            "procStart": proc_start,
            "status": status,
        });
        std::fs::write(
            root.join("home/rmng/.claude/sessions")
                .join(format!("{pid}.json")),
            serde_json::to_vec(&body).unwrap(),
        )
        .unwrap();
    }

    #[test]
    fn liveness_matches_on_proc_start_not_just_on_the_pid() {
        let root = fake_clone("liveness");
        write_session(&root, 9960, "79868452", Some("idle"));
        write_proc(&root, 9960, "79868452");
        let live = read_sessions(&root);
        assert_eq!(live.len(), 1);
        assert!(live[0].alive, "matching procStart is alive");
        assert_eq!(live[0].status.as_deref(), Some("idle"));

        // Same pid, different start time: a DIFFERENT process reused the number.
        write_proc(&root, 9960, "99999999");
        assert!(
            !read_sessions(&root)[0].alive,
            "a reused pid must not read as alive"
        );

        // No such process at all.
        std::fs::remove_dir_all(root.join("proc")).unwrap();
        assert!(!read_sessions(&root)[0].alive);
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn a_statusless_record_parses_with_no_status_rather_than_failing() {
        let root = fake_clone("statusless");
        // What the Cursor extension and an Agent SDK caller actually write: no `status` key.
        std::fs::write(
            root.join("home/rmng/.claude/sessions/873548.json"),
            br#"{"pid":873548,"sessionId":"864e6977-x","entrypoint":"claude-vscode","procStart":"104543106"}"#,
        )
        .unwrap();
        write_proc(&root, 873548, "104543106");
        let live = read_sessions(&root);
        assert_eq!(live.len(), 1);
        assert!(live[0].alive);
        assert_eq!(live[0].status, None, "no status key at all, not a null one");
        assert_eq!(clone_state(&live, true), Verdict::Ask);
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn a_torn_record_reads_as_maybe_running_rather_than_as_gone() {
        let root = fake_clone("torn");
        std::fs::write(
            root.join("home/rmng/.claude/sessions/1.json"),
            b"{\"pid\": 1, \"proc",
        )
        .unwrap();
        let live = read_sessions(&root);
        assert_eq!(live.len(), 1);
        assert!(live[0].alive);
        assert_eq!(clone_state(&live, true), Verdict::Ask);
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn a_blind_tick_holds_the_last_answer_rather_than_asserting_idle() {
        let seen = LastSeen::new();
        seen.settled("c1", wire::MonitorState::Working);
        for tick in 1..=BLIND_TICKS {
            assert_eq!(
                seen.blind("c1", false),
                wire::MonitorState::Working,
                "tick {tick}"
            );
        }
        // Holding a stale `working` is the one thing this must never do for long.
        assert_eq!(seen.blind("c1", false), wire::MonitorState::Idle);
        assert_eq!(seen.blind("c1", false), wire::MonitorState::Idle);
    }

    #[test]
    fn reading_the_home_again_clears_the_blind_streak() {
        // The repoint lands, one real answer arrives, and the whole budget is available again
        // for the next gap.
        let seen = LastSeen::new();
        seen.settled("c1", wire::MonitorState::Working);
        for _ in 0..BLIND_TICKS {
            seen.blind("c1", false);
        }
        seen.settled("c1", wire::MonitorState::Working);
        assert_eq!(seen.blind("c1", false), wire::MonitorState::Working);
    }

    #[test]
    fn a_clone_nobody_has_settled_has_nothing_to_hold() {
        assert_eq!(
            LastSeen::new().blind("never-seen", false),
            wire::MonitorState::Idle
        );
    }

    #[test]
    fn holding_never_invents_working_out_of_idle() {
        let seen = LastSeen::new();
        seen.settled("c1", wire::MonitorState::Idle);
        assert_eq!(seen.blind("c1", false), wire::MonitorState::Idle);
    }

    #[test]
    fn a_clone_that_left_the_fleet_is_forgotten() {
        let seen = LastSeen::new();
        seen.settled("gone", wire::MonitorState::Working);
        seen.retain(&["kept".to_string()].into_iter().collect());
        assert_eq!(seen.blind("gone", false), wire::MonitorState::Idle);
    }

    #[test]
    fn container_root_rejects_a_dead_pid() {
        assert_eq!(container_root(0), None);
        assert_eq!(container_root(-1), None);
        // A pid that cannot exist: the home check must fail rather than panic.
        assert_eq!(container_root(1_000_000_007), None);
    }

    #[test]
    fn read_clone_at_reads_a_container_root_directly() {
        // The gen-2 live path: no `hosts` symlink involved, the root comes from the
        // Docker pid. An empty registry is a decided idle clone, never unreadable.
        let root = fake_clone("direct");
        let cases = read_clone_at(&root).expect("a reachable root always reads");
        assert!(cases.is_empty(), "no sessions means idle, not blind");
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn a_clone_with_no_registry_at_all_is_stuck_not_a_crash() {
        let dir = std::env::temp_dir().join(format!("rmng-stuck-empty-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        assert!(read_sessions(&dir).is_empty());
        assert_eq!(clone_state(&read_sessions(&dir), true), Verdict::Stuck);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn the_hook_log_survives_a_torn_final_line() {
        let root = fake_clone("hooklog");
        std::fs::create_dir_all(root.join("home/rmng/.rmng")).unwrap();
        std::fs::write(
            root.join("home/rmng/.rmng/agent-events.jsonl"),
            "{\"hook_event_name\":\"UserPromptSubmit\",\"session_id\":\"s\",\"ts\":1.0}\n\
             \n\
             {\"hook_event_name\":\"PreToolUse\",\"session_id\":\"s\",\"tool_use",
        )
        .unwrap();
        let events = read_hook_events(&root);
        assert_eq!(
            events.len(),
            1,
            "the half-written line is skipped, not fatal"
        );
        assert_eq!(events[0].hook_event_name, "UserPromptSubmit");
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn the_view_reports_a_blocked_session_as_not_generating() {
        let root = fake_clone("view");
        let mut mine = session(Some("busy"), true);
        mine.session_id = "s".into();
        let mut pre = event("PreToolUse", "s", None);
        pre.tool_use_id = Some("t1".into());
        pre.tool_name = Some("Bash".into());
        pre.tool_input = Some(r#"{"command":"curl -sS http://127.0.0.1:9099/health"}"#.into());
        pre.ts = 100.0;

        let view = view_of(&root, &mine, &[pre], 609.0);
        // `busy` covers both writing tokens and sitting in a tool call. Reading it as
        // generating is what let a hung clone read as alive for as long as it hung.
        assert_eq!(view["session"]["generating"], json!(false));
        assert_eq!(
            view["in_flight_tool_calls"][0]["running_for_seconds"],
            json!(509.0)
        );
        assert_eq!(view["in_flight_tool_calls"][0]["by"], json!("main agent"));
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn a_tool_call_stamped_after_collection_never_reports_a_negative_age() {
        let root = fake_clone("clockrace");
        let mut mine = session(Some("busy"), true);
        mine.session_id = "s".into();
        let mut pre = event("PreToolUse", "s", None);
        pre.tool_use_id = Some("t1".into());
        pre.ts = 500.0;
        // The hook fired while the log was being read, so its stamp is ahead of `now`.
        let view = view_of(&root, &mine, &[pre], 499.0);
        assert_eq!(
            view["in_flight_tool_calls"][0]["running_for_seconds"],
            json!(0.0)
        );
        let _ = std::fs::remove_dir_all(&root);
    }

    /// A `Stop` carrying one background task, with no output file written for it.
    fn stop_with_task(command: &str, at: f64) -> HookEvent {
        HookEvent {
            ts: at,
            background_tasks: Some(vec![BackgroundTask {
                id: "task-1".into(),
                kind: "shell".into(),
                command: Some(command.into()),
                ..Default::default()
            }]),
            ..event("Stop", "s", None)
        }
    }

    /// A view of a session sitting inside one main-agent tool call.
    fn inside(tool: &str, age: f64) -> Value {
        json!({"in_flight_tool_calls": [
            {"tool": tool, "by": "main agent", "running_for_seconds": age}]})
    }

    #[test]
    fn a_command_inside_its_first_minute_is_never_hung() {
        // The model called a four-second `Bash` hung 13 times over the logs read so far, which
        // the prompt has forbidden since the first pilot. Under a minute there is nothing that
        // separates a slow command from a stuck one.
        let (state, why) = overruled(wire::MonitorState::Idle, &inside("Bash", 4.0)).unwrap();
        assert_eq!(state, wire::MonitorState::Working);
        assert!(why.contains("4s"), "{why}");
        assert!(overruled(wire::MonitorState::Idle, &inside("Bash", 59.9)).is_some());
        assert!(overruled(wire::MonitorState::Idle, &inside("Bash", 60.0)).is_none());
    }

    #[test]
    fn asking_a_person_is_the_definition_of_stuck_not_an_exception_to_it() {
        // 29 of the 42 idle verdicts inside the grace window sat in `AskUserQuestion`, every
        // one of them right. A floor that covered these would bury exactly the case the whole
        // module exists to catch.
        for tool in HUMAN_WAITS {
            assert!(
                overruled(wire::MonitorState::Idle, &inside(tool, 4.0)).is_none(),
                "{tool}"
            );
        }
    }

    #[test]
    fn the_floor_only_ever_lifts_idle_and_only_for_the_main_agent() {
        // Never touches a working answer, so it cannot mask a stall.
        assert!(overruled(wire::MonitorState::Working, &inside("Bash", 4.0)).is_none());
        // A subagent's own call does not lift the parent: whenever a subagent really blocks it,
        // the parent is inside its own `Task` call and that one counts.
        let theirs = json!({"in_flight_tool_calls": [
            {"tool": "Bash", "by": "subagent", "running_for_seconds": 4.0}]});
        assert!(overruled(wire::MonitorState::Idle, &theirs).is_none());
        // Nothing in flight at all is the ordinary idle case and must stay idle.
        assert!(
            overruled(
                wire::MonitorState::Idle,
                &json!({"in_flight_tool_calls": []})
            )
            .is_none()
        );
    }

    #[test]
    fn the_youngest_call_is_the_one_that_decides() {
        // An agent issuing calls in parallel is working if any of them is still fresh.
        let mixed = json!({"in_flight_tool_calls": [
            {"tool": "Bash", "by": "main agent", "running_for_seconds": 4000.0},
            {"tool": "Bash", "by": "main agent", "running_for_seconds": 5.0}]});
        assert_eq!(inside_a_fresh_call(&mixed), Some(5.0));
    }

    #[test]
    fn a_task_with_no_output_file_reports_an_unknown_age_not_a_fresh_one() {
        // Zero read as "it wrote something a moment ago", which is the opposite of what a
        // missing file means, and it read that way in the direction of `working`.
        let root = fake_clone("nooutputfile");
        let mut mine = session(Some("shell"), true);
        mine.session_id = "s".into();
        let view = view_of(&root, &mine, &[stop_with_task("sleep 30", 100.0)], 200.0);
        let task = &view["background_tasks"][0];
        assert_eq!(task["output_bytes"], json!(null));
        assert_eq!(task["output_still_for_seconds"], json!(null));
        assert_eq!(task["producing_output"], json!(false));
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn the_view_says_how_long_the_turn_has_been_over() {
        // The number that settles a polling wait. Transcript mtime answers a different
        // question and answered it badly: a clone parked on three dead wait loops for 2h23m
        // reported 303 seconds of quiet, because something else in the tree was still moving.
        let root = fake_clone("turnover");
        let mut mine = session(Some("shell"), true);
        mine.session_id = "s".into();
        let view = view_of(
            &root,
            &mine,
            &[stop_with_task(
                "until ! pgrep -f x; do sleep 20; done",
                100.0,
            )],
            8680.0,
        );
        assert_eq!(view["session"]["turn_over_for_seconds"], json!(8580.0));
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn a_session_that_never_stopped_has_no_turn_over_age() {
        let root = fake_clone("turnovernone");
        let mut mine = session(Some("busy"), true);
        mine.session_id = "s".into();
        let view = view_of(&root, &mine, &[], 200.0);
        assert_eq!(view["session"]["turn_over_for_seconds"], json!(null));
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn the_turn_over_age_is_bucketed_by_the_cache_key() {
        // It has to end in `_seconds` or every four-second tick mints a fresh question, which
        // is ~900 model calls an hour per session.
        let root = fake_clone("turnoverbucket");
        let mut mine = session(Some("shell"), true);
        mine.session_id = "s".into();
        let stop = stop_with_task("until ! pgrep -f x; do sleep 20; done", 100.0);
        let a = view_of(&root, &mine, std::slice::from_ref(&stop), 5000.0);
        let b = view_of(&root, &mine, &[stop], 5004.0);
        assert_ne!(
            a, b,
            "the raw views differ by the four seconds between ticks"
        );
        assert_eq!(cache_key(&a), cache_key(&b), "one bucket, so one question");
        let _ = std::fs::remove_dir_all(&root);
    }

    // -----------------------------------------------------------------------------------
    // Cursor
    // -----------------------------------------------------------------------------------

    /// Cursor running in a fake clone: the lock file naming its pid, and a `/proc` entry
    /// whose `cmdline` is the main process rather than a renderer child.
    fn write_cursor(root: &Path, pid: i64, args: &[&str]) {
        let cfg = root.join("home/rmng/.config/Cursor");
        std::fs::create_dir_all(&cfg).unwrap();
        std::fs::write(cfg.join("code.lock"), format!("{pid}\n")).unwrap();
        let dir = root.join("proc").join(pid.to_string());
        std::fs::create_dir_all(&dir).unwrap();
        let mut raw = Vec::new();
        for arg in args {
            raw.extend_from_slice(arg.as_bytes());
            raw.push(0);
        }
        std::fs::write(dir.join("cmdline"), raw).unwrap();
    }

    fn write_log(root: &Path, lines: &[Value]) {
        let dir = root.join("home/rmng/.rmng");
        std::fs::create_dir_all(&dir).unwrap();
        let body: String = lines
            .iter()
            .map(|l| format!("{l}\n"))
            .collect::<Vec<_>>()
            .concat();
        std::fs::write(dir.join("agent-events.jsonl"), body).unwrap();
    }

    /// The hook log with nothing compacted away, for tests about what each line reads as.
    fn every_hook_event(root: &Path) -> Vec<HookEvent> {
        let mut log = HookLog::default();
        log.advance(&root.join("home/rmng/.rmng/agent-events.jsonl"), false);
        log.events
    }

    /// Comfortably after the lock file this test just wrote, whose mtime is now.
    fn soon() -> f64 {
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_secs_f64()
            + 30.0
    }

    #[test]
    fn cursor_event_names_arrive_as_claude_ones() {
        let root = fake_clone("cursorname");
        write_log(
            &root,
            &[
                json!({"hook_event_name": "beforeSubmitPrompt", "session_id": "c1", "ts": 1.0}),
                json!({"hook_event_name": "preToolUse", "session_id": "c1",
                       "tool_use_id": "t1", "ts": 2.0}),
                json!({"hook_event_name": "postToolUseFailure", "session_id": "c1",
                       "tool_use_id": "t1", "ts": 3.0}),
                json!({"hook_event_name": "stop", "session_id": "c1", "status": "aborted",
                       "ts": 4.0}),
            ],
        );
        let events = every_hook_event(&root);
        let names: Vec<&str> = events.iter().map(|e| e.hook_event_name.as_str()).collect();
        assert_eq!(
            names,
            [
                "UserPromptSubmit",
                "PreToolUse",
                "PostToolUseFailure",
                "Stop"
            ]
        );
        assert!(events.iter().all(|e| e.from_cursor));
        assert_eq!(events[3].status.as_deref(), Some("aborted"));
        // The point of the translation: the existing folds work on Cursor unchanged.
        assert!(in_flight_tools(&events).is_empty());
        assert!(latest_live_stop(&events).contains_key("c1"));
        let _ = std::fs::remove_dir_all(&root);
    }

    /// A long log of many owners doing everything the folds look at, in a fixed pseudo-random
    /// order: tool calls opened and closed, subagents, turn boundaries with and without a
    /// running list, API errors, Cursor's own names, and the work Cursor leaves unnamed.
    fn busy_log(base: f64, n: usize) -> Vec<Value> {
        let mut seed: u64 = 0x9e37_79b9_7f4a_7c15;
        let mut next = |m: u64| {
            seed = seed
                .wrapping_mul(6_364_136_223_846_793_005)
                .wrapping_add(1_442_695_040_888_963_407);
            (seed >> 33) % m
        };
        let mut out = Vec::new();
        for i in 0..n {
            let ts = base + i as f64 * 0.7;
            let s = format!("s{}", next(6));
            let agent = (next(3) == 0).then(|| format!("a{}", next(4)));
            let tool = format!("t{}", next(40));
            // Every 500 lines, an unnamed call that a named event closes, then an event no
            // rule keeps but the newest stamp. The newest unnamed event is then a closed call:
            // kept for its stamp, and closed all the same.
            match i % 500 {
                497 => {
                    out.push(json!({"hook_event_name": "preToolUse", "session_id": "",
                                    "tool_use_id": format!("z{i}"), "ts": ts}));
                    continue;
                }
                498 => {
                    out.push(json!({"hook_event_name": "postToolUse", "session_id": "c1",
                                    "tool_use_id": format!("z{}", i - 1), "ts": ts}));
                    continue;
                }
                499 => {
                    out.push(json!({"hook_event_name": "PostToolUse", "session_id": s,
                                    "tool_use_id": "nothing-open", "ts": ts}));
                    continue;
                }
                _ => {}
            }
            out.push(match next(12) {
                0..=3 => json!({"hook_event_name": "PreToolUse", "session_id": s,
                                "agent_id": agent, "tool_use_id": tool, "ts": ts}),
                4..=6 => {
                    let name = if next(4) == 0 {
                        "PostToolUseFailure"
                    } else {
                        "PostToolUse"
                    };
                    json!({"hook_event_name": name, "session_id": s, "agent_id": agent,
                           "tool_use_id": tool, "ts": ts})
                }
                7 => json!({"hook_event_name": "UserPromptSubmit", "session_id": s, "ts": ts}),
                8 if next(2) == 0 => {
                    let running: Vec<Value> = (0..next(3))
                        .map(|_| json!({"id": format!("a{}", next(4)), "type": "subagent"}))
                        .collect();
                    json!({"hook_event_name": "Stop", "session_id": s,
                           "background_tasks": running, "ts": ts})
                }
                8 => json!({"hook_event_name": "Stop", "session_id": s, "agent_id": agent,
                            "ts": ts}),
                9 => {
                    let name = ["SubagentStop", "StopFailure", "SessionEnd"][next(3) as usize];
                    json!({"hook_event_name": name, "session_id": s, "agent_id": agent,
                           "ts": ts})
                }
                10 => {
                    let names = [
                        "beforeSubmitPrompt",
                        "preToolUse",
                        "postToolUse",
                        "stop",
                        "sessionEnd",
                    ];
                    let name = names[next(5) as usize];
                    let c = if next(3) == 0 {
                        String::new()
                    } else {
                        format!("c{}", next(3))
                    };
                    json!({"hook_event_name": name, "session_id": c, "tool_use_id": tool,
                           "ts": ts})
                }
                _ => {
                    let name = if next(2) == 0 {
                        "preToolUse"
                    } else {
                        "postToolUse"
                    };
                    json!({"hook_event_name": name, "session_id": "", "tool_use_id": tool,
                           "ts": ts})
                }
            });
        }
        out
    }

    /// Every fold over the hook log, written out so two logs can be compared by what they say.
    fn folds(root: &Path, events: &[HookEvent], now: f64, started: f64) -> Vec<String> {
        let keyed = |m: HashMap<&str, &HookEvent>| {
            let mut v: Vec<String> = m.iter().map(|(k, e)| format!("{k}@{}", e.ts)).collect();
            v.sort();
            v.join(" ")
        };
        let mut ages: Vec<String> = prompt_ages(events, now)
            .iter()
            .map(|(k, a)| format!("{k}:{a}"))
            .collect();
        ages.sort();
        let tools: Vec<String> = in_flight_tools(events)
            .iter()
            .map(|e| format!("{:?}/{:?}@{}", e.session_id, e.tool_use_id, e.ts))
            .collect();
        vec![
            tools.join(" "),
            keyed(latest_live_stop(events)),
            keyed(current_api_errors(events)),
            ages.join(" "),
            format!("{:?}", read_cursor_sessions(root, events, now)),
            format!("{:?}", unowned_last_seen(events, started)),
            format!("{:?}", unowned_last_seen(events, f64::NEG_INFINITY)),
            format!(
                "{}",
                events
                    .iter()
                    .map(|e| e.ts)
                    .fold(f64::NEG_INFINITY, f64::max)
            ),
        ]
    }

    #[test]
    fn the_compacted_log_folds_like_the_whole_one() {
        let root = fake_clone("compact");
        write_cursor(&root, 900, &["/usr/share/cursor/cursor"]);
        let started = cursor_process(&root).unwrap().1;
        // Half of it from before this Cursor process started, so its cut is exercised too.
        let lines = busy_log(started - 2000.0, 6000);
        // Grown over three reads, so kept events are folded onto, not only cut from.
        for upto in [1500, 4000, 6000] {
            write_log(&root, &lines[..upto]);
            let kept = read_hook_events(&root);
            let whole = every_hook_event(&root);
            let now = whole.last().unwrap().ts + 1.0;
            assert_eq!(
                folds(&root, &kept, now, started),
                folds(&root, &whole, now, started),
                "after {upto} lines"
            );
            assert!(!in_flight_tools(&whole).is_empty());
            assert!(
                kept.len() * 4 < whole.len(),
                "{} of {}",
                kept.len(),
                whole.len()
            );
        }
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn the_hook_log_is_read_from_where_the_last_read_stopped() {
        let root = fake_clone("hookappend");
        let path = root.join("home/rmng/.rmng/agent-events.jsonl");
        std::fs::create_dir_all(path.parent().unwrap()).unwrap();
        let prompt = "{\"hook_event_name\":\"UserPromptSubmit\",\"session_id\":\"s\",\"ts\":1.0}\n";
        let call = "{\"hook_event_name\":\"PreToolUse\",\"session_id\":\"s\",\"tool_use_id\":\"t\",\"ts\":2.0}\n";
        let (head, tail) = call.split_at(30);
        std::fs::write(&path, format!("{prompt}{head}")).unwrap();
        assert_eq!(read_hook_events(&root).len(), 1, "the torn line waits");
        let mut f = std::fs::OpenOptions::new()
            .append(true)
            .open(&path)
            .unwrap();
        std::io::Write::write_all(&mut f, tail.as_bytes()).unwrap();
        drop(f);
        assert_eq!(
            in_flight_tools(&read_hook_events(&root)).len(),
            1,
            "and is read whole"
        );

        // Nothing is read while size and mtime stay put: same-size bytes written in place
        // with the old mtime put back are not seen.
        let mtime = std::fs::metadata(&path).unwrap().modified().unwrap();
        let blank = " ".repeat(prompt.len() + call.len() - 1) + "\n";
        std::fs::write(&path, &blank).unwrap();
        std::fs::File::options()
            .write(true)
            .open(&path)
            .unwrap()
            .set_modified(mtime)
            .unwrap();
        assert_eq!(read_hook_events(&root).len(), 2);

        // A rewrite rather than an append is read again from the start.
        std::fs::write(&path, format!("{blank}{prompt}")).unwrap();
        let events = read_hook_events(&root);
        assert_eq!(events.len(), 1);
        assert!(in_flight_tools(&events).is_empty());
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn one_event_registered_twice_is_read_once() {
        let root = fake_clone("cursordupe");
        // Cursor loads a hook file as user config and again as project config when the
        // workspace root holds it, then fires both copies milliseconds apart.
        write_log(
            &root,
            &[
                json!({"hook_event_name": "preToolUse", "session_id": "c1",
                       "tool_use_id": "t1", "ts": 100.000}),
                json!({"hook_event_name": "preToolUse", "session_id": "c1",
                       "tool_use_id": "t1", "ts": 100.011}),
                // A different call, however close, is a different call.
                json!({"hook_event_name": "preToolUse", "session_id": "c1",
                       "tool_use_id": "t2", "ts": 100.020}),
            ],
        );
        let events = read_hook_events(&root);
        assert_eq!(events.len(), 2);
        assert_eq!(in_flight_tools(&events).len(), 2);
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn cursor_work_with_no_conversation_id_is_still_a_live_session() {
        // Measured on a live clone: Cursor fires tool calls carrying `session_id: ""`, 488 of
        // 3804 events over 3.3 hours, and for ten minutes they were the ONLY evidence that
        // clone was working. Every fold here keys on the owner, so all of it was skipped and
        // the clone read idle throughout.
        let root = fake_clone("cursorunowned");
        write_cursor(&root, 900, &["/usr/share/cursor/cursor"]);
        let t = soon();
        write_log(
            &root,
            &[
                json!({"hook_event_name": "preToolUse", "session_id": "", "tool_name": "Write",
                       "tool_use_id": "t1", "ts": t}),
                json!({"hook_event_name": "postToolUse", "session_id": "", "tool_name": "Write",
                       "tool_use_id": "t1", "ts": t + 1.0}),
            ],
        );
        let events = read_hook_events(&root);
        assert_eq!(
            events[0].session_id.as_deref(),
            Some(CURSOR_UNOWNED),
            "named at the door"
        );

        let sessions = read_cursor_sessions(&root, &events, t + 5.0);
        assert_eq!(sessions.len(), 1);
        assert_eq!(sessions[0].session_id, CURSOR_UNOWNED);
        assert_eq!(sessions[0].status.as_deref(), Some("busy"));
        assert_eq!(session_state(&sessions[0]), Verdict::Ask);

        // And the judge is told how long since it last moved, not that it has been silent for
        // an age: without an entry of its own it would inherit the no-transcript fallback.
        let view = view_of(&root, &sessions[0], &events, t + 5.0);
        assert_eq!(view["session"]["quiet_for_seconds"], json!(4.0));
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn unnamed_cursor_work_stops_being_a_session_once_it_goes_quiet() {
        // The bound that keeps it honest. Nothing ever sends a `Stop` for a conversation
        // Cursor never named, so without this it would read busy for as long as the log lived,
        // which is the exact failure a Cursor subagent used to cause.
        let root = fake_clone("cursorunownedstale");
        write_cursor(&root, 900, &["/usr/share/cursor/cursor"]);
        let t = soon();
        write_log(
            &root,
            &[
                json!({"hook_event_name": "preToolUse", "session_id": "", "tool_use_id": "t1",
                     "ts": t}),
            ],
        );
        let events = read_hook_events(&root);
        // Either side of the window, not exactly on it: `t` is a real epoch stamp, where the
        // f64 spacing is about 2.4e-7, so `(t + 60.0) - t` is not reliably 60.0 and a test
        // written on the boundary flickers.
        assert_eq!(
            read_cursor_sessions(&root, &events, t + MOVING_WINDOW_S - 1.0).len(),
            1
        );
        assert!(read_cursor_sessions(&root, &events, t + MOVING_WINDOW_S + 1.0).is_empty());
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn only_cursors_events_are_given_the_unnamed_owner() {
        // Claude Code always names its session. An event of its own arriving without one is a
        // torn read or something new, and inventing an owner for it would fold two unrelated
        // things into one session.
        let root = fake_clone("cursorunownedclaude");
        write_cursor(&root, 900, &["/usr/share/cursor/cursor"]);
        let t = soon();
        write_log(
            &root,
            &[
                json!({"hook_event_name": "PreToolUse", "session_id": "", "tool_use_id": "t1",
                     "ts": t}),
            ],
        );
        let events = read_hook_events(&root);
        assert_eq!(events[0].session_id.as_deref(), Some(""));
        assert!(read_cursor_sessions(&root, &events, t + 1.0).is_empty());
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn a_cursor_turn_in_flight_is_a_busy_session() {
        let root = fake_clone("cursorlive");
        write_cursor(&root, 900, &["/usr/share/cursor/cursor"]);
        let t = soon();
        write_log(
            &root,
            &[json!({"hook_event_name": "beforeSubmitPrompt", "session_id": "c1", "ts": t})],
        );
        let events = read_hook_events(&root);
        let sessions = read_cursor_sessions(&root, &events, clone_now(&events));
        assert_eq!(sessions.len(), 1);
        assert_eq!(sessions[0].session_id, "c1");
        // Not statusless: Cursor writes a transcript only at turn end, so the mtime fallback
        // a statusless session gets would read a live generation as silence.
        assert_eq!(sessions[0].status.as_deref(), Some("busy"));
        assert!(sessions[0].alive);
        let view = view_of(&root, &sessions[0], &events, soon() + 5.0);
        assert_eq!(view["session"]["generating"], json!(true));
        // A clone worked only through Cursor has no Claude session at all, and used to read
        // as stuck for that reason alone.
        assert_eq!(clone_state(&sessions, true), Verdict::Ask);
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn a_finished_cursor_turn_is_idle_however_it_ended() {
        for status in ["completed", "aborted", "error"] {
            let root = fake_clone(&format!("cursorend-{status}"));
            write_cursor(&root, 900, &["/usr/share/cursor/cursor"]);
            let t = soon();
            write_log(
                &root,
                &[
                    json!({"hook_event_name": "beforeSubmitPrompt", "session_id": "c1",
                           "ts": t}),
                    json!({"hook_event_name": "stop", "session_id": "c1", "status": status,
                           "ts": t + 1.0}),
                ],
            );
            let events = read_hook_events(&root);
            let sessions = read_cursor_sessions(&root, &events, clone_now(&events));
            assert_eq!(sessions[0].status.as_deref(), Some("idle"), "{status}");
            assert_eq!(clone_state(&sessions, true), Verdict::Stuck, "{status}");
            let _ = std::fs::remove_dir_all(&root);
        }
    }

    #[test]
    fn an_abort_that_closes_its_tool_after_the_stop_still_reads_as_ended() {
        let root = fake_clone("cursorabort");
        write_cursor(&root, 900, &["/usr/share/cursor/cursor"]);
        let t = soon();
        // The real order, measured: Cursor sends `stop` and only then the failure that
        // retires the tool. Anything that took the last event as the state would call this
        // clone mid-turn.
        write_log(
            &root,
            &[
                json!({"hook_event_name": "beforeSubmitPrompt", "session_id": "c1", "ts": t}),
                json!({"hook_event_name": "preToolUse", "session_id": "c1",
                       "tool_use_id": "t1", "ts": t + 1.0}),
                json!({"hook_event_name": "stop", "session_id": "c1", "status": "aborted",
                       "ts": t + 22.0}),
                json!({"hook_event_name": "postToolUseFailure", "session_id": "c1",
                       "tool_use_id": "t1", "ts": t + 22.4}),
            ],
        );
        let events = read_hook_events(&root);
        let sessions = read_cursor_sessions(&root, &events, clone_now(&events));
        assert_eq!(sessions[0].status.as_deref(), Some("idle"));
        assert_eq!(clone_state(&sessions, true), Verdict::Stuck);
        let _ = std::fs::remove_dir_all(&root);
    }

    /// A clone root holding one Codex rollout, held open by a process the way Codex holds it.
    ///
    /// The `fd` link is written with the path as it reads INSIDE the container, which is what
    /// [`codex_rollouts`] has to re-root, so the fake has to be wrong in the same way the real
    /// one is.
    fn fake_codex(tag: &str, pid: i64, id: &str, lines: &[&str]) -> PathBuf {
        let root = fake_clone(tag);
        let inside =
            format!("/home/rmng/.codex/sessions/2026/08/08/rollout-2026-08-08T02-59-54-{id}.jsonl");
        let path = root.join(inside.trim_start_matches('/'));
        std::fs::create_dir_all(path.parent().unwrap()).unwrap();
        let mut body = String::new();
        for l in lines {
            body.push_str(l);
            body.push('\n');
        }
        std::fs::write(&path, body).unwrap();

        let fds = root.join("proc").join(pid.to_string()).join("fd");
        std::fs::create_dir_all(&fds).unwrap();
        std::fs::write(
            root.join("proc").join(pid.to_string()).join("cmdline"),
            b"/home/rmng/.local/bin/codex\0",
        )
        .unwrap();
        std::os::unix::fs::symlink(&inside, fds.join("42")).unwrap();
        root
    }

    const CODEX_PROMPT: &str = r#"{"timestamp":"2026-08-08T07:00:15.962Z","type":"event_msg","payload":{"type":"user_message","message":"echo PROBE-MARKER-ALPHA"}}"#;
    const CODEX_CALL: &str = r#"{"timestamp":"2026-08-08T07:00:20.293Z","type":"response_item","payload":{"type":"custom_tool_call","call_id":"call_7q2","name":"exec","input":"tools.exec_command({\"cmd\":\"echo PROBE-MARKER-ALPHA\"})"}}"#;
    const CODEX_OUTPUT: &str = r#"{"timestamp":"2026-08-08T07:00:20.635Z","type":"response_item","payload":{"type":"custom_tool_call_output","call_id":"call_7q2","output":"PROBE-MARKER-ALPHA"}}"#;
    const CODEX_DONE: &str = r#"{"timestamp":"2026-08-08T07:02:21.281Z","type":"event_msg","payload":{"type":"task_complete","turn_id":"019fe02c","last_agent_message":"done"}}"#;

    #[test]
    fn a_codex_session_is_found_through_the_rollout_its_process_holds_open() {
        // Codex publishes no registry and writes no lock file. The rollout it keeps open for
        // append is the only exact map from a running process to the session it is running.
        let id = "019fe02b-cb2c-7ec0-8a48-77d87c7f057f";
        let root = fake_codex("codex-live", 4242, id, &[CODEX_PROMPT, CODEX_DONE]);
        let Reading {
            sessions, events, ..
        } = CodexFlavor::read(&root);
        assert_eq!(sessions.len(), 1);
        assert_eq!(sessions[0].session_id, id, "the file name carries the id");
        assert_eq!(sessions[0].pid, 4242);
        assert!(sessions[0].alive);
        assert_eq!(events.len(), 2);

        // A rollout nobody holds open is over, whatever it says. That is what keeps a Codex
        // killed mid-turn from reading as working until somebody deletes the file.
        std::fs::remove_dir_all(root.join("proc")).unwrap();
        assert!(CodexFlavor::read(&root).sessions.is_empty());
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn a_codex_turn_reads_busy_until_the_record_that_closes_it() {
        let id = "019fe02b-cb2c-7ec0-8a48-77d87c7f057f";
        let open = fake_codex("codex-open", 1, id, &[CODEX_PROMPT]);
        assert_eq!(
            CodexFlavor::read(&open).sessions[0].status.as_deref(),
            Some("busy")
        );

        let closed = fake_codex("codex-closed", 1, id, &[CODEX_PROMPT, CODEX_DONE]);
        assert_eq!(
            CodexFlavor::read(&closed).sessions[0].status.as_deref(),
            Some("idle")
        );

        // A prompt after that close opens a new turn. The order in the file decides it, so
        // this holds even though the reopening prompt carries the earlier stamp of the two.
        let again = fake_codex(
            "codex-again",
            1,
            id,
            &[CODEX_PROMPT, CODEX_DONE, CODEX_PROMPT],
        );
        let sessions = CodexFlavor::read(&again).sessions;
        assert_eq!(
            sessions[0].status.as_deref(),
            Some("busy"),
            "a later prompt reopens it"
        );

        // A session sitting at its very first prompt has nothing outstanding.
        let fresh = fake_codex("codex-fresh", 1, id, &[]);
        assert_eq!(
            CodexFlavor::read(&fresh).sessions[0].status.as_deref(),
            Some("idle")
        );
        for r in [open, closed, again, fresh] {
            let _ = std::fs::remove_dir_all(r);
        }
    }

    #[test]
    fn a_codex_call_waiting_on_a_person_is_the_call_the_session_sits_inside() {
        // Measured on `claude-test2`, 2026-08-08. Codex asking "Would you like to run the
        // following command?" writes the call and no output, which is the same shape as a
        // `PreToolUse` nobody posted, and the existing fold already knows what it means.
        let id = "019fe02b-cb2c-7ec0-8a48-77d87c7f057f";
        let waiting = fake_codex("codex-waiting", 1, id, &[CODEX_PROMPT, CODEX_CALL]);
        let events = CodexFlavor::read(&waiting).events;
        let live = in_flight_tools(&events);
        assert_eq!(live.len(), 1);
        assert_eq!(live[0].tool_name.as_deref(), Some("exec"));
        assert_eq!(live[0].tool_use_id.as_deref(), Some("call_7q2"));
        assert!(
            live[0]
                .tool_input
                .as_deref()
                .is_some_and(|i| i.contains("PROBE-MARKER-ALPHA"))
        );

        // Approving it writes the output, and the pairing is `call_id` on both.
        let answered = fake_codex(
            "codex-answered",
            1,
            id,
            &[CODEX_PROMPT, CODEX_CALL, CODEX_OUTPUT],
        );
        assert!(in_flight_tools(&CodexFlavor::read(&answered).events).is_empty());
        for r in [waiting, answered] {
            let _ = std::fs::remove_dir_all(r);
        }
    }

    #[test]
    fn a_finished_codex_turn_hands_the_judge_what_the_agent_last_said() {
        let id = "019fe02b-cb2c-7ec0-8a48-77d87c7f057f";
        let root = fake_codex(
            "codex-view",
            7,
            id,
            &[CODEX_PROMPT, CODEX_CALL, CODEX_OUTPUT, CODEX_DONE],
        );
        let Reading {
            sessions, events, ..
        } = CodexFlavor::read(&root);
        let now = 1786172541.0 + 30.0;
        let view = view_of(&root, &sessions[0], &events, now);
        assert_eq!(view["session"]["status"], "idle");
        assert_eq!(view["session"]["agent_last_said"], "done");
        assert_eq!(view["session"]["generating"], false);
        assert_eq!(view["in_flight_tool_calls"].as_array().unwrap().len(), 0);
        assert_eq!(view["session"]["turn_over_for_seconds"], 30.0);
        // The rollout's own name is not a session id, so the silence map has to strip it back
        // to one or every Codex session reads as never having been written to.
        assert!(view["session"]["quiet_for_seconds"].as_f64().unwrap() < 1.0e9);
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn a_process_that_merely_mentions_codex_is_not_one() {
        // A clone named `w-s4-codex-rev` runs `avahi-daemon [w-s4-codex-rev.local]`, and any
        // substring match reads that as a live agent.
        let root = fake_clone("codex-lookalike");
        let fds = root.join("proc/9/fd");
        std::fs::create_dir_all(&fds).unwrap();
        std::fs::write(
            root.join("proc/9/cmdline"),
            b"avahi-daemon\0[w-s4-codex-rev.local]\0",
        )
        .unwrap();
        std::os::unix::fs::symlink(
            "/home/rmng/.codex/sessions/2026/08/08/rollout-2026-08-08T02-59-54-019fe02b-cb2c-7ec0-8a48-77d87c7f057f.jsonl",
            fds.join("42"),
        )
        .unwrap();
        assert!(CodexFlavor::read(&root).sessions.is_empty());
        let _ = std::fs::remove_dir_all(&root);
    }

    /// Each gate answers for its own agent and for nobody else's. The gates are what keep a
    /// clone running one agent from paying for the other two on every tick.
    #[test]
    fn a_flavour_gate_opens_only_for_its_own_agent() {
        // A bare root: nothing has ever run in this clone.
        let bare = {
            let dir = std::env::temp_dir()
                .join(format!("rmng-stuck-gates-bare-{}", std::process::id()));
            let _ = std::fs::remove_dir_all(&dir);
            std::fs::create_dir_all(&dir).unwrap();
            dir
        };
        assert!(!ClaudeCodeFlavor::present(&bare));
        assert!(!CursorFlavor::present(&bare));
        assert!(!CodexFlavor::present(&bare));

        // `fake_clone` writes the Claude Code registry directory and nothing else.
        let claude = fake_clone("gates-claude");
        assert!(ClaudeCodeFlavor::present(&claude));
        assert!(!CursorFlavor::present(&claude));
        assert!(!CodexFlavor::present(&claude));

        let cursor = fake_clone("gates-cursor");
        write_cursor(&cursor, 900, &["/usr/share/cursor/cursor"]);
        assert!(CursorFlavor::present(&cursor));
        assert!(!CodexFlavor::present(&cursor));

        // A rollout under the sessions directory. Liveness is NOT the gate's question — it is
        // the read's, which is what keeps a Codex clone from walking `/proc` twice a tick.
        let codex = fake_codex(
            "gates-codex",
            4242,
            "019fe02b-cb2c-7ec0-8a48-77d87c7f057f",
            &[CODEX_PROMPT],
        );
        assert!(CodexFlavor::present(&codex));
        assert!(!CursorFlavor::present(&codex));

        for r in [bare, claude, cursor, codex] {
            let _ = std::fs::remove_dir_all(r);
        }
    }

    #[test]
    fn a_rollouts_name_gives_up_the_session_id_and_nothing_else_does() {
        assert_eq!(
            codex_session_id("rollout-2026-08-08T02-59-54-019fe02b-cb2c-7ec0-8a48-77d87c7f057f"),
            Some("019fe02b-cb2c-7ec0-8a48-77d87c7f057f")
        );
        // A Claude Code transcript is already a bare id, and reading it here changes nothing.
        assert_eq!(
            codex_session_id("019fe02b-cb2c-7ec0-8a48-77d87c7f057f"),
            Some("019fe02b-cb2c-7ec0-8a48-77d87c7f057f")
        );
        // Too short to hold one, and long enough but not shaped like one.
        assert_eq!(codex_session_id("agent-a18ea2842ca67cf6e"), None);
        assert_eq!(
            codex_session_id("rollout-2026-08-08T02-59-54-not-a-uuid-at-all-xx"),
            None
        );
    }

    #[test]
    fn a_cursor_subagent_is_not_a_session_of_its_own() {
        let root = fake_clone("cursorsub");
        write_cursor(&root, 900, &["/usr/share/cursor/cursor"]);
        let t = soon();
        // A subagent runs under its own conversation id, never receives a prompt of its own,
        // and never fires its own stop: it ends with a SubagentStop on the parent. Counted as
        // a session it would sit mid-turn forever and no clone would ever read as stuck.
        write_log(
            &root,
            &[
                json!({"hook_event_name": "beforeSubmitPrompt", "session_id": "parent",
                       "ts": t}),
                json!({"hook_event_name": "preToolUse", "session_id": "parent",
                       "tool_use_id": "task1", "ts": t + 1.0}),
                json!({"hook_event_name": "subagentStart", "session_id": "parent", "ts": t + 2.0}),
                json!({"hook_event_name": "preToolUse", "session_id": "sub",
                       "tool_use_id": "s1", "ts": t + 3.0}),
                json!({"hook_event_name": "postToolUse", "session_id": "sub",
                       "tool_use_id": "s1", "ts": t + 4.0}),
                json!({"hook_event_name": "subagentStop", "session_id": "parent", "ts": t + 5.0}),
                json!({"hook_event_name": "postToolUse", "session_id": "parent",
                       "tool_use_id": "task1", "ts": t + 6.0}),
                json!({"hook_event_name": "stop", "session_id": "parent",
                       "status": "completed", "ts": t + 7.0}),
            ],
        );
        let events = read_hook_events(&root);
        let sessions = read_cursor_sessions(&root, &events, clone_now(&events));
        assert_eq!(sessions.len(), 1);
        assert_eq!(sessions[0].session_id, "parent");
        assert_eq!(clone_state(&sessions, true), Verdict::Stuck);
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn a_cursor_turn_sitting_in_a_tool_call_is_blocked_not_generating() {
        let root = fake_clone("cursorblocked");
        write_cursor(&root, 900, &["/usr/share/cursor/cursor"]);
        let t = soon();
        write_log(
            &root,
            &[
                json!({"hook_event_name": "beforeSubmitPrompt", "session_id": "c1", "ts": t}),
                json!({"hook_event_name": "preToolUse", "session_id": "c1",
                       "tool_name": "Shell", "tool_use_id": "t1", "ts": t + 1.0}),
            ],
        );
        let events = read_hook_events(&root);
        let sessions = read_cursor_sessions(&root, &events, clone_now(&events));
        let view = view_of(&root, &sessions[0], &events, t + 400.0);
        // `busy` covers generating and waiting on a command. The unmatched tool call is what
        // tells them apart, and the model needs the command itself to judge the second.
        assert_eq!(view["session"]["generating"], json!(false));
        assert_eq!(view["in_flight_tool_calls"][0]["tool"], json!("Shell"));
        assert_eq!(
            view["in_flight_tool_calls"][0]["running_for_seconds"],
            json!(399.0)
        );
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn a_turn_from_a_previous_cursor_does_not_outlive_it() {
        let root = fake_clone("cursorstale");
        write_cursor(&root, 900, &["/usr/share/cursor/cursor"]);
        // Killed mid-turn, so the stop never came. The lock file was rewritten when Cursor
        // came back, which is what dates these events to the process that is gone.
        write_log(
            &root,
            &[
                json!({"hook_event_name": "beforeSubmitPrompt", "session_id": "old", "ts": 1.0}),
                json!({"hook_event_name": "preToolUse", "session_id": "old",
                       "tool_use_id": "t1", "ts": 2.0}),
            ],
        );
        let events = read_hook_events(&root);
        assert!(read_cursor_sessions(&root, &events, clone_now(&events)).is_empty());
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn cursor_gone_means_no_cursor_sessions() {
        let root = fake_clone("cursorgone");
        let t = soon();
        write_log(
            &root,
            &[json!({"hook_event_name": "beforeSubmitPrompt", "session_id": "c1", "ts": t})],
        );
        let events = read_hook_events(&root);
        // No lock file at all.
        assert!(read_cursor_sessions(&root, &events, clone_now(&events)).is_empty());

        // A lock naming a pid that a different process now holds.
        write_cursor(&root, 901, &["/usr/bin/python3", "something.py"]);
        assert!(read_cursor_sessions(&root, &events, clone_now(&events)).is_empty());

        // A lock naming one of Cursor's own renderer children rather than the main process.
        write_cursor(&root, 902, &["/usr/share/cursor/cursor", "--type=zygote"]);
        assert!(read_cursor_sessions(&root, &events, clone_now(&events)).is_empty());
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn cursor_mid_turn_beside_an_idle_claude_session_is_not_stuck() {
        let root = fake_clone("cursorboth");
        write_cursor(&root, 900, &["/usr/share/cursor/cursor"]);
        let t = soon();
        write_log(
            &root,
            &[json!({"hook_event_name": "beforeSubmitPrompt", "session_id": "c1", "ts": t})],
        );
        let events = read_hook_events(&root);
        let mut sessions = vec![session(Some("idle"), true)];
        sessions.extend(read_cursor_sessions(&root, &events, clone_now(&events)));
        assert_eq!(clone_state(&sessions, true), Verdict::Ask);
        let _ = std::fs::remove_dir_all(&root);
    }

    // --- the GPT path ---------------------------------------------------------------------

    /// Trimmed from a real `gpt-5.6-luna` reply: the same events in the same order, with the
    /// reasoning blobs cut. Note `response.completed` carrying an empty `output`, which is
    /// why the answer has to be read off the item events.
    const CODEX_STREAM: &str = r#"event: response.created
data: {"type":"response.created","response":{"id":"resp_1","status":"in_progress","output":[]}}

event: response.output_item.done
data: {"type":"response.output_item.done","item":{"id":"rs_1","type":"reasoning","content":[],"encrypted_content":"gAAAAAB","summary":[]},"output_index":0}

event: response.output_text.delta
data: {"type":"response.output_text.delta","content_index":0,"delta":"{\"will_progress\":","item_id":"msg_1","output_index":1}

event: response.output_text.delta
data: {"type":"response.output_text.delta","content_index":0,"delta":"true}","item_id":"msg_1","output_index":1}

event: response.output_text.done
data: {"type":"response.output_text.done","content_index":0,"item_id":"msg_1","output_index":1,"text":"{\"will_progress\":true,\"reason\":\"the release build is still running\"}"}

event: response.output_item.done
data: {"type":"response.output_item.done","item":{"id":"msg_1","type":"message","status":"completed","content":[{"type":"output_text","annotations":[],"text":"{\"will_progress\":true,\"reason\":\"the release build is still running\"}"}],"role":"assistant"},"output_index":1}

event: response.completed
data: {"type":"response.completed","response":{"id":"resp_1","status":"completed","output":[],"usage":{"input_tokens":67,"output_tokens":66}}}

"#;

    #[test]
    fn the_answer_is_read_out_of_the_finished_message() {
        let (text, _) = codex_answer_text(CODEX_STREAM).expect("a stream that completed");
        let answer = parse_answer(&text);
        assert_eq!(answer.will_progress, Some(true));
        assert_eq!(
            answer.reason.as_deref(),
            Some("the release build is still running")
        );
    }

    /// The deltas are the last resort, for a backend that stops sending either finished form.
    #[test]
    fn deltas_alone_still_answer() {
        let deltas: String = CODEX_STREAM
            .lines()
            .filter(|l| !l.contains("output_text.done") && !l.contains(r#""type":"message""#))
            .collect::<Vec<_>>()
            .join("\n");
        assert_eq!(
            codex_answer_text(&deltas).unwrap().0,
            r#"{"will_progress":true}"#
        );
    }

    /// The exact statement of what one call cost, which nothing else in the system has: the
    /// account's usage API answers per ACCOUNT, and every clone bills the same account.
    #[test]
    fn the_completed_event_says_what_the_call_cost() {
        let (_, usage) = codex_answer_text(CODEX_STREAM).expect("a stream that completed");
        let usage = usage.expect("response.completed carried a usage record");
        assert_eq!(usage.input_tokens, 67);
        assert_eq!(usage.output_tokens, 66);
        // The fixture was trimmed from a real reply and carries only the two totals, so the
        // detail sub-objects have to read as absent rather than as zero.
        assert_eq!(usage.cached_input_tokens, None);
        assert_eq!(usage.reasoning_output_tokens, None);
    }

    /// A backend that stops sending the record, or sends a malformed one, still answered the
    /// question. Losing the accounting is never a reason to fail a verdict.
    #[test]
    fn a_stream_with_no_usage_record_still_answers() {
        let stripped: String = CODEX_STREAM
            .lines()
            .filter(|l| !l.contains("response.completed"))
            .collect::<Vec<_>>()
            .join("\n");
        let (text, usage) = codex_answer_text(&stripped).expect("the answer is still there");
        assert_eq!(parse_answer(&text).will_progress, Some(true));
        assert_eq!(usage, None);

        // Present but not an object: same reading, and no panic on the indexing below it.
        let junk = CODEX_STREAM.replace(
            r#""usage":{"input_tokens":67,"output_tokens":66}"#,
            r#""usage":null"#,
        );
        assert_eq!(codex_answer_text(&junk).unwrap().1, None);

        // An object with neither total readable told us nothing. That is "unknown", not a call
        // that cost zero — a fake zero would read downstream as a free call.
        for shape in [
            r#""usage":{}"#,
            r#""usage":{"prompt_tokens":67,"completion_tokens":66}"#,
        ] {
            let renamed =
                CODEX_STREAM.replace(r#""usage":{"input_tokens":67,"output_tokens":66}"#, shape);
            assert_eq!(codex_answer_text(&renamed).unwrap().1, None, "{shape}");
        }
    }

    /// The public API breaks the totals down further. The endpoint has not been observed doing
    /// it, so this is read opportunistically rather than required.
    #[test]
    fn the_detail_sub_objects_are_kept_when_a_backend_sends_them() {
        let rich = CODEX_STREAM.replace(
            r#""usage":{"input_tokens":67,"output_tokens":66}"#,
            r#""usage":{"input_tokens":1913,"output_tokens":94,"input_tokens_details":{"cached_tokens":1536},"output_tokens_details":{"reasoning_tokens":28}}"#,
        );
        let usage = codex_answer_text(&rich).unwrap().1.expect("a usage record");
        assert_eq!(usage.input_tokens, 1913);
        assert_eq!(usage.cached_input_tokens, Some(1536));
        assert_eq!(usage.reasoning_output_tokens, Some(28));
    }

    /// The body verbatim from the live endpoint on 2026-08-18, when the judge account's weekly
    /// window was spent. Everything an operator needs is in it; the old line threw it away.
    #[test]
    fn a_quota_rejection_says_which_plan_and_when_it_reopens() {
        let body = r#"{"error":{"type":"usage_limit_reached","message":"The usage limit has been reached","plan_type":"pro","resets_at":1787196558,"eligible_promo":null,"resets_in_seconds":118088}}"#;
        assert_eq!(
            error_line(429, body),
            "codex 429: usage_limit_reached: The usage limit has been reached on the pro plan, \
             resets 2026-08-20T03:29:18Z"
        );
    }

    /// The type is the stable handle and the prose is what a person reads. Keeping only the
    /// type threw away everything the backend actually said about a failure.
    #[test]
    fn an_error_keeps_both_its_type_and_its_message() {
        let both =
            r#"{"error":{"type":"invalid_request_error","message":"Stream must be set to true"}}"#;
        assert_eq!(
            error_line(400, both),
            "codex 400: invalid_request_error: Stream must be set to true"
        );
        // An empty or blank type is not a name, and must not shadow the prose.
        let blank = r#"{"error":{"type":"   ","message":"Stream must be set to true"}}"#;
        assert_eq!(
            error_line(400, blank),
            "codex 400: Stream must be set to true"
        );
    }

    /// The raw path has always been bounded. Parsing a body is no reason to stop bounding it:
    /// this string reaches a per-tick warning and the decision log.
    #[test]
    fn a_parsed_error_is_capped_like_a_raw_one() {
        let body = format!(r#"{{"error":{{"message":"{}"}}}}"#, "x".repeat(5_000));
        let line = error_line(500, &body);
        assert_eq!(line.len(), "codex 500: ".len() + 200, "{line}");
    }

    /// A gateway, an outage, or a later backend can answer with anything. None of them may be
    /// made less legible than the raw body already was.
    #[test]
    fn an_unrecognised_error_body_still_reports_itself() {
        assert_eq!(
            error_line(502, "<html>bad gateway</html>"),
            "codex 502: <html>bad gateway</html>"
        );
        assert_eq!(error_line(500, "{}"), "codex 500: {}");
        // Shaped like the error envelope but with no type: the prose is the fallback.
        assert_eq!(
            error_line(400, r#"{"error":{"message":"Stream must be set to true"}}"#),
            "codex 400: Stream must be set to true"
        );
        // A 200-character cap still applies to a body that tells us nothing.
        assert_eq!(
            error_line(503, &"x".repeat(500)).len(),
            "codex 503: ".len() + 200
        );
    }

    /// A stream that died part way through has to be an error. Read as an empty answer it
    /// would parse to "no", which is a real verdict about the clone rather than about us.
    #[test]
    fn a_failed_stream_is_an_error_not_a_no() {
        let stream = "event: response.failed\ndata: {\"type\":\"response.failed\",\"response\":{\"error\":{\"message\":\"rate limit reached\"}}}\n";
        let e = codex_answer_text(stream).expect_err("a failed stream");
        assert!(format!("{e:#}").contains("rate limit reached"), "{e:#}");
    }

    // --- degraded mode --------------------------------------------------------------------

    fn view_generating(on: bool) -> Value {
        json!({"session": {"status": "busy", "generating": on, "quiet_for_seconds": 3}})
    }

    fn view_in_call(tool: &str, age: f64) -> Value {
        json!({
            "session": {"status": "busy", "generating": false},
            "in_flight_tool_calls": [
                {"tool": tool, "by": "main agent", "running_for_seconds": age}
            ],
        })
    }

    /// The prompt has always told the model this settles the question on its own, so believing
    /// it with the model unreachable invents nothing.
    #[test]
    fn a_generating_session_reads_working_without_the_judge() {
        let (state, why) = degraded_state(&view_generating(true));
        assert_eq!(state, wire::MonitorState::Working);
        assert!(why.contains("writing tokens"), "{why}");
    }

    /// The tool-age floor is enforced rather than asked precisely because it is not a judgement
    /// call, so it holds when there is nobody to ask.
    #[test]
    fn a_fresh_tool_call_reads_working_without_the_judge() {
        assert_eq!(
            degraded_state(&view_in_call("Bash", 4.0)).0,
            wire::MonitorState::Working
        );
    }

    /// Everything the two rules cannot prove. Most of a working agent's wall clock is here —
    /// inside a build older than a minute — and claiming `idle` for it is the lie that reads
    /// as "this agent stopped".
    #[test]
    fn anything_the_files_cannot_prove_reads_unknown_not_idle() {
        for view in [
            view_generating(false),
            view_in_call("Bash", 4_000.0),
            // A tool that IS the agent asking a person is never lifted, at any age.
            view_in_call("AskUserQuestion", 4.0),
            json!({"session": {"status": "shell"}}),
        ] {
            let (state, _) = degraded_state(&view);
            assert_eq!(state, wire::MonitorState::Unknown, "{view}");
            assert_ne!(state, wire::MonitorState::Idle);
        }
    }

    /// The whole safety argument: both rules only ever lift. A degraded fleet can invent a
    /// clone that is working; it can never invent one that stopped.
    #[test]
    fn degraded_mode_never_produces_idle() {
        for view in [
            view_generating(true),
            view_in_call("Bash", 4.0),
            json!({}),
            json!({"session": {}}),
        ] {
            assert_ne!(degraded_state(&view).0, wire::MonitorState::Idle, "{view}");
        }
    }

    /// A statusless entrypoint publishes no status, so `generating` there is transcript mtime
    /// with no blocked gate — a session parked in a dialog would read as writing tokens. Rule 1
    /// must not fire for it at all.
    #[test]
    fn a_statusless_entrypoint_never_lifts_on_generating() {
        // `sdk-ts` / `claude-vscode`: the record is written once at startup and never updated.
        let view = json!({"session": {"status": null, "generating": true, "quiet_for_seconds": 2}});
        assert_eq!(degraded_state(&view).0, wire::MonitorState::Unknown);

        // The same view from a `cli` session is the claim worth believing.
        let cli = json!({"session": {"status": "busy", "generating": true}});
        assert_eq!(degraded_state(&cli).0, wire::MonitorState::Working);

        // And the floor still works for a statusless session — it reads tool calls, not status.
        let in_call = json!({
            "session": {"status": null, "generating": true},
            "in_flight_tool_calls": [{"tool": "Bash", "by": "main agent", "running_for_seconds": 3.0}],
        });
        assert_eq!(degraded_state(&in_call).0, wire::MonitorState::Working);
    }

    /// A held `unknown` may not decay into a confident `idle` DURING an outage — that would
    /// raise the badge the outage is meant to hold back. It must decay once the outage is over,
    /// or the stop is not deferred, it is lost: nothing ever raises on `unknown`.
    #[test]
    fn a_held_unknown_decays_only_once_the_outage_is_over() {
        let seen = LastSeen::new();
        seen.settled("c", wire::MonitorState::Unknown);
        for _ in 0..(BLIND_TICKS + 4) {
            assert_eq!(
                seen.blind("c", true),
                wire::MonitorState::Unknown,
                "still degraded"
            );
        }
        assert_eq!(
            seen.blind("c", false),
            wire::MonitorState::Idle,
            "the judge came back"
        );

        // A held `working` decays on its own clock, outage or not.
        let seen = LastSeen::new();
        seen.settled("w", wire::MonitorState::Working);
        for _ in 0..BLIND_TICKS {
            assert_eq!(seen.blind("w", true), wire::MonitorState::Working);
        }
        assert_eq!(seen.blind("w", true), wire::MonitorState::Idle);
    }

    /// A spent allowance is the one failure that promises to still be true in an hour.
    #[test]
    fn a_spent_allowance_is_recognised_from_its_type_not_its_prose() {
        let body = r#"{"error":{"type":"usage_limit_reached","message":"The usage limit has been reached","plan_type":"pro","resets_at":1787196558}}"#;
        assert_eq!(quota_exhausted(body).unwrap().resets_at, Some(1787196558));
        // The flat shape this endpoint also sends is not a quota rejection as far as we can tell.
        assert!(quota_exhausted(r#"{"detail":"Rate limit exceeded"}"#).is_none());
        assert!(quota_exhausted(r#"{"error":{"type":"server_error"}}"#).is_none());
        assert!(quota_exhausted("<html>502</html>").is_none());
    }

    #[test]
    fn a_spent_allowance_degrades_at_once_and_anything_else_waits() {
        let mut h = JudgeHealth::default();
        h.failed(Some(Some(1787196558)));
        assert!(
            h.degraded(),
            "a spent allowance does not wait for a threshold"
        );
        assert_eq!(h.quota_resets_at, Some(1787196558));

        // A blip must not darken a fleet.
        let mut h = JudgeHealth::default();
        for _ in 1..DEGRADE_AFTER {
            h.failed(None);
            assert!(!h.degraded(), "one dropped connection is not an outage");
        }
        h.failed(None);
        assert!(h.degraded(), "but a run of them is");
    }

    #[test]
    fn one_answer_ends_an_outage() {
        let mut h = JudgeHealth::default();
        h.failed(Some(None));
        assert!(h.degraded());
        h.recovered();
        assert!(!h.degraded());
        assert_eq!(h.quota_resets_at, None);
        // And the count starts over, so an old failure cannot combine with a new one.
        h.failed(None);
        assert!(!h.degraded());
    }

    /// While degraded the fleet stops asking per session. Without a probe it would never learn
    /// the judge came back; without a bound it would be the storm it replaced.
    #[test]
    fn a_degraded_judge_is_probed_once_a_minute_and_a_healthy_one_never() {
        let mut h = JudgeHealth::default();
        let t0 = Instant::now();
        assert!(
            !h.may_probe(t0),
            "a healthy judge is asked per session, not probed"
        );

        h.failed(Some(None));
        assert!(h.may_probe(t0), "the first tick of an outage probes");
        assert!(
            !h.may_probe(t0 + Duration::from_secs(59)),
            "and then holds off"
        );
        assert!(h.may_probe(t0 + PROBE_EVERY), "until the interval is up");
    }

    /// The GPT path against the real endpoint.
    ///
    /// Everything above replays a captured stream, which cannot answer whether the request is
    /// still shaped the way ChatGPT wants it: the backend refuses `stream: false` outright,
    /// the model name has to exist, and the answer has to survive the whole prompt rather than
    /// the two-line one a probe would use. So this one is real, and `#[ignore]`d for it.
    ///
    ///     RMNG_CODEX_AUTH=$HOME/.codex/auth.json cargo test -p control-server \
    ///       gpt_answers_the_real_question -- --ignored --nocapture
    ///
    /// Two short calls on that account's ChatGPT plan. It reads the auth file and never writes
    /// it, so the refresh token it holds is not touched.
    #[tokio::test]
    #[ignore = "talks to chatgpt.com, needs RMNG_CODEX_AUTH pointing at a codex auth.json"]
    async fn gpt_answers_the_real_question() {
        let path = std::env::var("RMNG_CODEX_AUTH").expect("RMNG_CODEX_AUTH");
        let raw = std::fs::read_to_string(path).expect("a readable codex auth.json");
        let auth: Value = serde_json::from_str(&raw).unwrap();
        let token = auth["tokens"]["access_token"]
            .as_str()
            .expect("an access token");
        let account = auth["tokens"]["account_id"]
            .as_str()
            .expect("an account id");
        let http = reqwest::Client::new();

        // A release build that is still running: something machine-driven will finish it.
        let building = json!({
            "sessions": [{"status": "shell", "quiet_for_seconds": 40}],
            "background_tasks": [{"command": "cargo build --release", "running_for_seconds": 90}],
        });
        let (answer, usage) = ask_codex(&http, token, account, "gpt-5.6-luna", &building)
            .await
            .unwrap();
        assert_eq!(answer.will_progress, Some(true), "{answer:?}");
        // The live endpoint's own account of what that cost. Printed rather than asserted:
        // the exact counts move with the prompt, and this test exists to exercise the wire.
        println!("building: {answer:?} cost {usage:?}");
        assert!(
            usage.is_some(),
            "the live endpoint reports usage on response.completed"
        );

        // Finished, with a dev server it left running. Nothing there will ever wake anybody.
        let served = json!({
            "sessions": [{"status": "idle", "quiet_for_seconds": 600}],
            "background_tasks": [{"command": "npm run dev", "running_for_seconds": 900}],
            "agent_last_said": "The dev server is up on port 3000. Let me know what to build next.",
        });
        let (answer, usage) = ask_codex(&http, token, account, "gpt-5.6-luna", &served)
            .await
            .unwrap();
        assert_eq!(answer.will_progress, Some(false), "{answer:?}");
        println!("served: {answer:?} cost {usage:?}");
    }

    /// The judge's bodies are what they were before the summary shared the calls: its system
    /// prompt, a JSON answer from Gemini, and its own reasoning effort on the ChatGPT path.
    #[test]
    fn the_judge_and_the_summary_send_their_own_bodies() {
        let judge = gemini_body(SYSTEM, "{}", true);
        assert_eq!(judge["systemInstruction"]["parts"][0]["text"], SYSTEM);
        assert_eq!(judge["contents"][0]["parts"][0]["text"], "{}");
        assert_eq!(
            judge["generationConfig"]["responseMimeType"],
            "application/json"
        );
        assert_eq!(
            judge["generationConfig"]["thinkingConfig"]["thinkingLevel"],
            GEMINI_THINKING
        );
        assert_eq!(judge["generationConfig"]["temperature"], 0);

        let brief = gemini_body("shorten", "text", false);
        assert!(brief["generationConfig"].get("responseMimeType").is_none());
        assert_eq!(brief["systemInstruction"]["parts"][0]["text"], "shorten");

        let codex = codex_body(CODEX_MODEL, SYSTEM, "{}", CODEX_EFFORT);
        assert_eq!(codex["instructions"], SYSTEM);
        assert_eq!(codex["input"][0]["content"][0]["text"], "{}");
        assert_eq!(codex["reasoning"]["effort"], "medium");
        assert_eq!(codex["stream"], true);
        assert_eq!(codex["store"], false);
        assert_eq!(
            codex_body(CODEX_MODEL, "shorten", "text", BRIEF_EFFORT)["reasoning"]["effort"],
            "low"
        );
    }
}
