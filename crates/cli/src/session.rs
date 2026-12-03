//! `rmng session`: the live agent sessions inside one clone, over
//! `/api/hosts/:id/sessions*` (see `docs/API.md`, "Agent sessions").
//!
//! Every verb but `ls` names a session by id or by a unique prefix of at least
//! [`MIN_PREFIX`] characters. The CLI lists the clone's sessions and settles the prefix to a
//! full id itself, so a prefix that matches two sessions names both in the error, and text is
//! never sent to a session the caller did not mean.

use anyhow::{Result, anyhow, bail};
use control_client::{Client, SessionEvent};
use futures::StreamExt;
use serde_json::json;
use wire::session::{AgentSession, Priority, Rec, RecKind, SendVia, SessionStatus};

use crate::args::SessionCmd;
use crate::output::table;

/// The shortest id prefix a session can be named by, the same as the server takes.
const MIN_PREFIX: usize = 4;

/// How many characters of an id `session ls` shows, at the least. More where two ids share them.
const SHORT_ID: usize = 8;

pub async fn run(client: &Client, cmd: &SessionCmd, json: bool) -> Result<u8> {
    match cmd {
        SessionCmd::Ls { clone } => ls(client, clone, json).await,
        SessionCmd::Tail {
            clone,
            session,
            follow,
            tail,
            full,
        } => {
            let s = resolve(client, clone, session).await?;
            if *follow {
                follow_tail(client, clone, &s.id, *tail, *full, json).await
            } else {
                print_tail(client, clone, &s.id, *tail, *full, json).await
            }
        }
        SessionCmd::Send {
            clone,
            session,
            text,
            now,
        } => {
            let text = if text.len() == 1 && text[0] == "-" {
                std::io::read_to_string(std::io::stdin())?
                    .trim_end()
                    .to_string()
            } else {
                text.join(" ")
            };
            let s = resolve(client, clone, session).await?;
            let priority = if *now { Priority::Now } else { Priority::Next };
            let sent = client
                .session_message(clone, &s.id, &text, priority)
                .await?;
            if json {
                emit_json(&sent)?;
            } else {
                println!("sent to {} via {}", s.id, via(sent.via));
            }
            Ok(0)
        }
        SessionCmd::Keys {
            clone,
            session,
            keys,
        } => {
            let s = resolve(client, clone, session).await?;
            client.session_keys(clone, &s.id, keys).await?;
            if json {
                emit_json(&json!({ "ok": true }))?;
            } else {
                println!("pressed {} in {}", keys.join(" "), s.id);
            }
            Ok(0)
        }
    }
}

fn emit_json<T: serde::Serialize>(v: &T) -> Result<()> {
    println!("{}", serde_json::to_string_pretty(v)?);
    Ok(())
}

/// The session `want` names among `sessions`: its exact id, else the one id it is a prefix of.
pub fn pick<'a>(sessions: &'a [AgentSession], clone: &str, want: &str) -> Result<&'a AgentSession> {
    if let Some(s) = sessions.iter().find(|s| s.id == want) {
        return Ok(s);
    }
    if sessions.is_empty() {
        bail!("clone '{clone}' has no live agent sessions");
    }
    if want.chars().count() < MIN_PREFIX {
        bail!(
            "session '{want}' is too short to name one: give at least {MIN_PREFIX} characters of its id \
             (`rmng session ls {clone}` lists them)"
        );
    }
    let hits: Vec<&AgentSession> = sessions.iter().filter(|s| s.id.starts_with(want)).collect();
    match hits.as_slice() {
        [one] => Ok(one),
        [] => Err(anyhow!(
            "no live session in clone '{clone}' has an id starting with '{want}' \
             (`rmng session ls {clone}` lists them)"
        )),
        many => Err(anyhow!(
            "'{want}' starts {} session ids in clone '{clone}': {}. Give more of the id",
            many.len(),
            many.iter()
                .map(|s| s.id.as_str())
                .collect::<Vec<_>>()
                .join(", ")
        )),
    }
}

/// The clone's session that `want` names, read fresh from the server.
async fn resolve(client: &Client, clone: &str, want: &str) -> Result<AgentSession> {
    let list = client.sessions(clone).await?;
    pick(&list.sessions, clone, want).cloned()
}

/// Each id cut to the shortest prefix of at least [`SHORT_ID`] characters that no other id in
/// `ids` shares. Codex ids are time-ordered UUIDs, so two Codex sessions started a minute
/// apart can share their first eight characters.
pub fn short_ids(ids: &[&str]) -> Vec<String> {
    ids.iter()
        .enumerate()
        .map(|(i, id)| {
            let chars: Vec<char> = id.chars().collect();
            let mut n = SHORT_ID.min(chars.len());
            loop {
                let head: String = chars[..n].iter().collect();
                let shared = ids
                    .iter()
                    .enumerate()
                    .any(|(j, other)| j != i && other.starts_with(&head));
                if !shared || n == chars.len() {
                    return head;
                }
                n += 1;
            }
        })
        .collect()
}

fn agent(a: wire::session::AgentKind) -> &'static str {
    match a {
        wire::session::AgentKind::Claude => "claude",
        wire::session::AgentKind::Codex => "codex",
        wire::session::AgentKind::Cursor => "cursor",
    }
}

fn via(v: SendVia) -> &'static str {
    match v {
        SendVia::Socket => "socket",
        SendVia::Tmux => "tmux",
    }
}

/// `busy`, or `waiting (permission prompt)` with what a waiting session wants.
pub fn status(s: &AgentSession) -> String {
    let word = match s.status {
        SessionStatus::Busy => "busy",
        SessionStatus::Idle => "idle",
        SessionStatus::Waiting => "waiting",
        SessionStatus::Shell => "shell",
        SessionStatus::Unknown => "unknown",
    };
    match &s.waiting_for {
        Some(w) => format!("{word} ({w})"),
        None => word.to_string(),
    }
}

/// Newlines shown as `⏎`, so one value stays on one table row (the ledger table's way).
fn flat(s: &str) -> String {
    s.trim().replace('\n', " ⏎ ")
}

fn truncate(s: &str, max: usize) -> String {
    if s.chars().count() <= max {
        s.to_string()
    } else {
        let mut t: String = s.chars().take(max.saturating_sub(1)).collect();
        t.push('…');
        t
    }
}

/// What a session is doing: its tool call in flight, else the call it waits on, else the last
/// thing it said.
pub fn activity(s: &AgentSession) -> String {
    let text = if let Some(t) = &s.tool {
        let input = t.input.as_deref().map(flat).unwrap_or_default();
        format!("{} {input} ({}s)", t.name, t.running_for_seconds)
    } else if let Some(p) = &s.pending {
        let input = p.input.as_deref().map(flat).unwrap_or_default();
        format!("asks {} {input}", p.tool)
    } else {
        s.last_said.as_deref().map(flat).unwrap_or_default()
    };
    text.split_whitespace().collect::<Vec<_>>().join(" ")
}

/// `12s`, `5m`, `3h` or `2d` from `since_ms` to `now_ms`.
pub fn age(since_ms: i64, now_ms: i64) -> String {
    let s = (now_ms - since_ms).max(0) / 1000;
    match s {
        0..60 => format!("{s}s"),
        60..3600 => format!("{}m", s / 60),
        3600..86400 => format!("{}h", s / 3600),
        _ => format!("{}d", s / 86400),
    }
}

fn now_ms() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

/// `rmng session ls <clone>`.
async fn ls(client: &Client, clone: &str, json: bool) -> Result<u8> {
    let list = client.sessions(clone).await?;
    if json {
        emit_json(&list)?;
        return Ok(0);
    }
    if list.sessions.is_empty() {
        eprintln!("clone '{clone}' has no live agent sessions");
        return Ok(0);
    }
    let ids: Vec<&str> = list.sessions.iter().map(|s| s.id.as_str()).collect();
    let now = now_ms();
    let rows: Vec<Vec<String>> = list
        .sessions
        .iter()
        .zip(short_ids(&ids))
        .map(|(s, id)| {
            vec![
                id,
                agent(s.agent).to_string(),
                status(s),
                s.since.map(|t| age(t, now)).unwrap_or_default(),
                s.send.map(via).unwrap_or_default().to_string(),
                s.name.clone().unwrap_or_default(),
                truncate(&flat(s.title.as_deref().unwrap_or_default()), 40),
                truncate(&activity(s), 60),
            ]
        })
        .collect();
    print!(
        "{}",
        table(
            &[
                "ID", "AGENT", "STATUS", "SINCE", "SEND", "NAME", "TITLE", "ACTIVITY"
            ],
            &rows
        )
    );
    Ok(0)
}

/// The one-line view of a session that `tail` prints to stderr before its records.
fn header(s: &AgentSession) -> String {
    let mut parts = vec![s.id.clone(), agent(s.agent).to_string(), status(s)];
    parts.extend(s.name.clone());
    parts.extend(s.title.as_deref().map(flat));
    if s.send.is_none() {
        parts.push("read only".to_string());
    }
    parts.join("  ")
}

/// `HH:MM:SS` in local time, with the date in front when it is not `today`'s.
fn stamp(t: i64, today: (i32, u32, u32)) -> String {
    let (date, hms) = local_time(t);
    if date == today {
        hms
    } else {
        format!("{:04}-{:02}-{:02} {hms}", date.0, date.1, date.2)
    }
}

/// Epoch seconds as a local `(year, month, day)` and `HH:MM:SS`.
#[cfg(unix)]
fn local_time(t: i64) -> ((i32, u32, u32), String) {
    let secs = t as libc::time_t;
    // SAFETY: `localtime_r` writes only into `tm`, which outlives the call.
    let mut tm: libc::tm = unsafe { std::mem::zeroed() };
    if unsafe { libc::localtime_r(&secs, &mut tm) }.is_null() {
        return utc_time(t);
    }
    (
        (tm.tm_year + 1900, tm.tm_mon as u32 + 1, tm.tm_mday as u32),
        format!("{:02}:{:02}:{:02}", tm.tm_hour, tm.tm_min, tm.tm_sec),
    )
}

#[cfg(not(unix))]
fn local_time(t: i64) -> ((i32, u32, u32), String) {
    utc_time(t)
}

/// Epoch seconds as a UTC `(year, month, day)` and `HH:MM:SS`.
fn utc_time(t: i64) -> ((i32, u32, u32), String) {
    let days = t.div_euclid(86_400);
    let secs = t.rem_euclid(86_400);
    // Howard Hinnant's days-to-civil.
    let z = days + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z.rem_euclid(146_097);
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let day = (doy - (153 * mp + 2) / 5 + 1) as u32;
    let month = if mp < 10 { mp + 3 } else { mp - 9 } as u32;
    let year = (yoe + era * 400 + i64::from(month <= 2)) as i32;
    (
        (year, month, day),
        format!("{:02}:{:02}:{:02}", secs / 3600, secs / 60 % 60, secs % 60),
    )
}

/// One record as one line (more when its text has line breaks):
/// `14:03:25  tool Bash  cargo test`. A subagent's record carries its label in brackets.
pub fn rec_line(r: &Rec, today: (i32, u32, u32)) -> String {
    let kind = match r.k {
        RecKind::User if r.op => "operator".to_string(),
        RecKind::User => "user".to_string(),
        RecKind::Assistant => "assistant".to_string(),
        RecKind::Tool => format!("tool {}", r.tool.as_deref().unwrap_or("?")),
        RecKind::Result => "result".to_string(),
        RecKind::Title => "title".to_string(),
        RecKind::Compact => "compact".to_string(),
    };
    let who = if r.sc {
        format!("[{}] {kind}", r.a.as_deref().unwrap_or("subagent"))
    } else {
        kind
    };
    let text = r.x.trim_end().replace('\n', "\n    ");
    format!("{}  {who}  {text}", stamp(r.t, today))
}

fn today() -> (i32, u32, u32) {
    local_time(now_ms() / 1000).0
}

/// `rmng session tail <clone> <session>`: one read, then exit.
async fn print_tail(
    client: &Client,
    clone: &str,
    sid: &str,
    tail: Option<usize>,
    full: bool,
    json: bool,
) -> Result<u8> {
    let detail = client.session(clone, sid, tail, full).await?;
    if json {
        emit_json(&detail)?;
        return Ok(0);
    }
    eprintln!("{}", header(&detail.session));
    let today = today();
    for r in &detail.records {
        println!("{}", rec_line(r, today));
    }
    Ok(0)
}

/// `rmng session tail -f`: the `/events` stream until the session ends.
///
/// With `--json` each event is one line `{"event", "data"}`, so a reader takes them one at a
/// time. A stream that ends before the session did is an error (exit 1): the server went
/// away, or the connection did.
async fn follow_tail(
    client: &Client,
    clone: &str,
    sid: &str,
    tail: Option<usize>,
    full: bool,
    json: bool,
) -> Result<u8> {
    let mut events = client.session_events(clone, sid, tail, full).await?;
    let today = today();
    let mut last_status = None;
    while let Some(ev) = events.next().await {
        let ev = ev?;
        if json {
            let line = match &ev {
                SessionEvent::Snapshot(d) => json!({ "event": "snapshot", "data": d }),
                SessionEvent::Record(r) => json!({ "event": "record", "data": r }),
                SessionEvent::Session(s) => json!({ "event": "session", "data": s }),
                SessionEvent::Gone => json!({ "event": "gone", "data": {} }),
            };
            println!("{line}");
        } else {
            match &ev {
                SessionEvent::Snapshot(d) => {
                    eprintln!("{}", header(&d.session));
                    last_status = Some(status(&d.session));
                    for r in &d.records {
                        println!("{}", rec_line(r, today));
                    }
                }
                SessionEvent::Record(r) => println!("{}", rec_line(r, today)),
                SessionEvent::Session(s) => {
                    let now = status(s);
                    if last_status.as_ref() != Some(&now) {
                        eprintln!("session is now {now}");
                        last_status = Some(now);
                    }
                }
                SessionEvent::Gone => eprintln!("session ended"),
            }
        }
        if ev == SessionEvent::Gone {
            return Ok(0);
        }
    }
    bail!("the event stream closed before the session ended (did the server restart?)")
}

#[cfg(test)]
mod tests {
    use super::*;
    use wire::session::{AgentKind, SessionPending, SessionTool};

    fn session(id: &str) -> AgentSession {
        AgentSession {
            id: id.into(),
            agent: AgentKind::Claude,
            name: None,
            title: None,
            cwd: None,
            entrypoint: None,
            status: SessionStatus::Idle,
            waiting_for: None,
            since: None,
            started_at: None,
            last_said: None,
            tool: None,
            pending: None,
            permission_mode: None,
            send: None,
            keys: false,
            tmux: None,
        }
    }

    fn rec(k: RecKind, x: &str) -> Rec {
        Rec {
            k,
            t: 1_795_931_901,
            x: x.into(),
            tool: None,
            sc: false,
            a: None,
            op: false,
        }
    }

    #[test]
    fn an_exact_id_or_a_unique_prefix_names_a_session() {
        let list = [
            session("49a5c0de-1111"),
            session("49a5ffff-2222"),
            session("7b3e"),
        ];
        assert_eq!(
            pick(&list, "c", "49a5c0de-1111").unwrap().id,
            "49a5c0de-1111"
        );
        assert_eq!(pick(&list, "c", "49a5c").unwrap().id, "49a5c0de-1111");
        // An exact id wins even under the prefix minimum.
        assert_eq!(pick(&list, "c", "7b3e").unwrap().id, "7b3e");
    }

    #[test]
    fn a_short_shared_or_unknown_prefix_says_why() {
        let list = [session("49a5c0de-1111"), session("49a5ffff-2222")];
        let short = pick(&list, "c1", "49a").unwrap_err().to_string();
        assert!(short.contains("at least 4 characters"), "{short}");
        let both = pick(&list, "c1", "49a5").unwrap_err().to_string();
        assert!(
            both.contains("49a5c0de-1111, 49a5ffff-2222") && both.contains("starts 2 session ids"),
            "{both}"
        );
        let none = pick(&list, "c1", "dead").unwrap_err().to_string();
        assert!(none.contains("no live session in clone 'c1'"), "{none}");
        let empty = pick(&[], "c1", "49a5").unwrap_err().to_string();
        assert_eq!(empty, "clone 'c1' has no live agent sessions");
    }

    /// Eight characters, or as many more as it takes to tell two ids apart.
    #[test]
    fn short_ids_grow_until_they_differ() {
        let ids = [
            "019a7c3e-aaaa-7000-8000-000000000001",
            "019a7c3e-abbb-7000-8000-000000000002",
            "49a5c0de-1111",
            "abc",
        ];
        assert_eq!(
            short_ids(&ids),
            ["019a7c3e-aa", "019a7c3e-ab", "49a5c0de", "abc"]
        );
    }

    #[test]
    fn status_and_activity_read_off_the_session() {
        let mut s = session("x");
        s.status = SessionStatus::Waiting;
        s.waiting_for = Some("permission prompt".into());
        s.pending = Some(SessionPending {
            tool: "Bash".into(),
            input: Some("rm -rf\ntarget".into()),
            full: None,
        });
        assert_eq!(status(&s), "waiting (permission prompt)");
        assert_eq!(activity(&s), "asks Bash rm -rf ⏎ target");
        s.tool = Some(SessionTool {
            name: "Bash".into(),
            input: Some("cargo test".into()),
            running_for_seconds: 12,
        });
        assert_eq!(activity(&s), "Bash cargo test (12s)");
        let mut s = session("y");
        s.last_said = Some("Done.\n\nAll green.".into());
        assert_eq!(activity(&s), "Done. ⏎ ⏎ All green.");
    }

    #[test]
    fn ages_read_in_the_largest_whole_unit() {
        let now = 1_000_000_000;
        assert_eq!(age(now - 12_000, now), "12s");
        assert_eq!(age(now - 5 * 60_000, now), "5m");
        assert_eq!(age(now - 3 * 3_600_000, now), "3h");
        assert_eq!(age(now - 2 * 86_400_000, now), "2d");
        assert_eq!(age(now + 5_000, now), "0s");
    }

    #[test]
    fn utc_time_matches_known_instants() {
        assert_eq!(utc_time(0), ((1970, 1, 1), "00:00:00".to_string()));
        // 2026-11-29T13:45:07Z
        assert_eq!(
            utc_time(1_795_959_907),
            ((2026, 11, 29), "13:45:07".to_string())
        );
        assert_eq!(utc_time(951_782_400).0, (2000, 2, 29));
    }

    /// Each kind has its word, the operator's prompts and subagents are marked, and a line
    /// break in the text is indented under the record.
    #[test]
    fn records_print_one_per_line_with_their_kind() {
        let day = local_time(1_795_931_901).0;
        let hms = local_time(1_795_931_901).1;
        let mut op = rec(RecKind::User, "fix the login");
        op.op = true;
        assert_eq!(
            rec_line(&op, day),
            format!("{hms}  operator  fix the login")
        );
        let mut tool = rec(RecKind::Tool, "cargo test");
        tool.tool = Some("Bash".into());
        tool.sc = true;
        tool.a = Some("read:api".into());
        assert_eq!(
            rec_line(&tool, day),
            format!("{hms}  [read:api] tool Bash  cargo test")
        );
        assert_eq!(
            rec_line(&rec(RecKind::Assistant, "one\ntwo\n"), day),
            format!("{hms}  assistant  one\n    two")
        );
        // A record from another day carries its date.
        let other = rec_line(&rec(RecKind::Title, "t"), (1999, 1, 1));
        assert!(other.contains(&format!(" {hms}  title  t")), "{other}");
        assert!(other.starts_with("20"), "{other}");
    }

    #[test]
    fn the_header_says_when_a_session_is_read_only() {
        let mut s = session("49a5");
        s.name = Some("rmng-d5".into());
        s.title = Some("Fix login".into());
        assert_eq!(
            header(&s),
            "49a5  claude  idle  rmng-d5  Fix login  read only"
        );
        s.send = Some(SendVia::Tmux);
        assert_eq!(header(&s), "49a5  claude  idle  rmng-d5  Fix login");
    }
}
