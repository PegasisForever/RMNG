//! Agent-session DTOs: the live Claude Code, Codex and Cursor sessions inside one clone, their
//! distilled transcript records, and the two ways to put text into one
//! (`/api/hosts/:id/sessions*`).
//!
//! Serde-only, like [`crate::ledger`]. The readers are the control-server, the `rmng` CLI and
//! the watch. The web app keeps hand-written TypeScript for these, the chat API's precedent.

use serde::{Deserialize, Serialize};

/// Which agent runs a session.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum AgentKind {
    Claude,
    Codex,
    Cursor,
}

/// What a session is doing, as its own registry or turn boundaries say.
///
/// `busy` is mid-turn, `idle` is at its prompt with nothing pending, `waiting` has a dialog up
/// (see [`AgentSession::waiting_for`]), and `shell` is Claude Code running a foreground shell
/// command the operator started. `unknown` is a session that publishes no status and has no
/// turn boundary to read one from.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum SessionStatus {
    Busy,
    Idle,
    Waiting,
    Shell,
    Unknown,
}

/// How `POST .../message` delivers to a session.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum SendVia {
    /// Claude Code's own messaging socket, as a message from another session.
    Socket,
    /// Keystrokes into the session's tmux pane, which is a real user turn.
    Tmux,
}

/// One live agent session in a clone.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AgentSession {
    /// Claude Code's `sessionId`, the Codex rollout uuid, or the Cursor conversation id.
    pub id: String,
    pub agent: AgentKind,
    /// The registry name Claude Code gives a session (`rmng-d5`).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub name: Option<String>,
    /// The newest `ai-title` in the transcript.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub title: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub cwd: Option<String>,
    /// Claude Code's `entrypoint`: `cli`, `claude-vscode`, `sdk-ts`.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub entrypoint: Option<String>,
    pub status: SessionStatus,
    /// What a `waiting` session wants: `permission prompt`, `input needed`, `dialog open`.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub waiting_for: Option<String>,
    /// Epoch ms of the last status change.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub since: Option<i64>,
    /// Epoch ms the session started.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub started_at: Option<i64>,
    /// The last thing the agent said, at most 700 characters.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub last_said: Option<String>,
    /// The main agent's tool call in flight.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub tool: Option<SessionTool>,
    /// The tool call a `waiting` session is asking about.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub pending: Option<SessionPending>,
    /// The newest `permissionMode` the transcript records: `bypassPermissions`, `default`,
    /// `auto`, `acceptEdits`, `plan`.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub permission_mode: Option<String>,
    /// How `POST .../message` delivers, or `null` when the session is read only.
    pub send: Option<SendVia>,
    /// A tmux pane is known, so `POST .../keys` works.
    pub keys: bool,
    /// The registry's tmux target, `<session>:@<window>.%<pane>`.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub tmux: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SessionTool {
    pub name: String,
    /// The tool's input by its command, path or pattern when it names one, else as the hook
    /// saw it: JSON, at most 400 characters.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub input: Option<String>,
    pub running_for_seconds: u64,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SessionPending {
    pub tool: String,
    /// The same as [`SessionTool::input`].
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub input: Option<String>,
    /// The open call's whole input JSON, read from the transcript's `tool_use` block with the
    /// hook's tool use id for that call, at most 16 KB. Only `GET /api/hosts/:id/sessions/:sid` sets it, never the list or the
    /// event stream.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub full: Option<String>,
}

/// A transcript record's kind.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum RecKind {
    User,
    Assistant,
    Tool,
    Result,
    Title,
    Compact,
}

/// One distilled transcript record, kept short for a watch screen.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Rec {
    pub k: RecKind,
    /// Epoch seconds.
    pub t: i64,
    /// The text, clipped with "…" (280 characters, or 4000 with `full=1`). A `tool` record is
    /// its call's command, path or pattern when it names one. A `result` is its first line plus
    /// ` (+N bytes)`, the rest of the result, unless `full=1`.
    pub x: String,
    /// The tool's name, on a `tool` record.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub tool: Option<String>,
    /// The record belongs to a subagent.
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub sc: bool,
    /// The subagent's label: a workflow agent's `description`, else its id's first 8 characters.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub a: Option<String>,
    /// A prompt the operator sent: typed into the session, or sent through RMNG.
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub op: bool,
}

/// `GET /api/hosts/:id/sessions`.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct SessionList {
    pub sessions: Vec<AgentSession>,
}

/// `GET /api/hosts/:id/sessions/:sid`, and the first event of its `/events` stream.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct SessionDetail {
    pub session: AgentSession,
    pub records: Vec<Rec>,
}

/// When a message reaches a busy session.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Priority {
    /// After the tool call the session is in, inside the same turn.
    #[default]
    Next,
    /// At once: the running turn is interrupted.
    Now,
}

/// `POST /api/hosts/:id/sessions/:sid/message`.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct SessionMessage {
    pub text: String,
    #[serde(default)]
    pub priority: Priority,
}

/// What `POST .../message` answers.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct SessionMessageSent {
    pub ok: bool,
    pub via: SendVia,
}

/// `POST /api/hosts/:id/sessions/:sid/keys`: tmux key names (`1`, `Escape`, `Enter`, `Up`).
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct SessionKeys {
    pub keys: Vec<String>,
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Absent options are left out, `send` stays as `null`, and the enums are lowercase.
    #[test]
    fn a_session_serializes_in_camel_case_with_send_kept() {
        let s = AgentSession {
            id: "49a5".into(),
            agent: AgentKind::Claude,
            name: Some("rmng-d5".into()),
            title: None,
            cwd: None,
            entrypoint: Some("cli".into()),
            status: SessionStatus::Waiting,
            waiting_for: Some("permission prompt".into()),
            since: Some(1),
            started_at: None,
            last_said: None,
            tool: None,
            pending: Some(SessionPending {
                tool: "Bash".into(),
                input: None,
                full: None,
            }),
            permission_mode: Some("default".into()),
            send: None,
            keys: false,
            tmux: None,
        };
        let v = serde_json::to_value(&s).unwrap();
        assert_eq!(
            v,
            serde_json::json!({
                "id": "49a5", "agent": "claude", "name": "rmng-d5", "entrypoint": "cli",
                "status": "waiting", "waitingFor": "permission prompt", "since": 1,
                "pending": {"tool": "Bash"}, "permissionMode": "default",
                "send": null, "keys": false,
            })
        );
        let back: AgentSession = serde_json::from_value(v).unwrap();
        assert_eq!(back, s);
    }

    #[test]
    fn a_rec_leaves_out_false_flags() {
        let r = Rec {
            k: RecKind::Tool,
            t: 5,
            x: "cargo test".into(),
            tool: Some("Bash".into()),
            sc: false,
            a: None,
            op: false,
        };
        assert_eq!(
            serde_json::to_string(&r).unwrap(),
            r#"{"k":"tool","t":5,"x":"cargo test","tool":"Bash"}"#
        );
    }

    #[test]
    fn a_message_without_priority_is_next() {
        let m: SessionMessage = serde_json::from_str(r#"{"text":"go"}"#).unwrap();
        assert_eq!(m.priority, Priority::Next);
        let m: SessionMessage = serde_json::from_str(r#"{"text":"go","priority":"now"}"#).unwrap();
        assert_eq!(m.priority, Priority::Now);
    }
}
