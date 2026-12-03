//! Talk: the watch's real-time voice conversations with Gemini Live on Vertex AI
//! (`/api/voice/*`).
//!
//! The server writes the Live setup (model, generation config, system instruction and tools)
//! and gets a short-lived Google access token from its Vertex AI service account. The watch
//! opens the Live WebSocket with the token, sends that setup with its own fields added, and
//! runs Gemini's tool calls. Every read goes through `POST /api/voice/read`, which answers
//! with text the server has already cut to a size worth speaking, so the watch never fetches
//! or trims transcripts.
//!
//! Serde-only, like [`crate::session`].

use serde::{Deserialize, Serialize};

use crate::session::{AgentKind, SendVia, SessionStatus};

/// `POST /api/voice/session`.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct VoiceSessionRequest {
    pub clone: String,
    pub sid: String,
    /// The tool names the watch implements. The setup declares those the server knows too.
    #[serde(default)]
    pub tools: Vec<String>,
}

/// What `POST /api/voice/session` answers.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct VoiceSession {
    /// A Google OAuth 2 access token of the server's service account. The watch sends it as
    /// `Authorization: Bearer <token>` when it opens [`Self::ws_url`].
    pub token: String,
    /// The Vertex AI Live endpoint, `wss://<location host>/ws/google.cloud.aiplatform.v1beta1.
    /// LlmBidiService/BidiGenerateContent`. It carries no credential.
    pub ws_url: String,
    /// `projects/<project>/locations/<location>/publishers/google/models/<id>`, as in `setup`.
    pub model: String,
    /// RFC 3339. The token stops working after this. A connection that is open goes on.
    pub expires_at: String,
    /// The server's part of the first message's `setup` object: `model`, `generationConfig`,
    /// `systemInstruction` and `tools`. The watch adds session resumption, context window
    /// compression, transcription and voice activity detection, and sends it.
    pub setup: serde_json::Value,
    /// The tools `setup` declares, a subset of what the watch asked for.
    pub tools: Vec<String>,
    /// Words to bias input transcription toward: titles and option labels.
    pub vocabulary: Vec<String>,
    /// The first user turn, which the watch sends once the setup is complete. The Live API
    /// waits for user input before it speaks.
    pub opening: String,
    /// Put before the text of every message Talk sends to the session. Empty when the config
    /// turns the spoken marker off.
    pub message_prefix: String,
    /// Put before the text of every job Talk hands to the host agent: names the session, and
    /// carries the spoken marker when it is on.
    pub host_task_prefix: String,
    /// The session as it stood when the setup was written.
    pub state: VoiceState,
}

/// One named `note` event of `GET /api/voice/events`: text for the model, ready to send.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct VoiceNote {
    /// Starts with `[update]` or `[host agent replied]`.
    pub text: String,
    /// True: send it as a turn the model answers (`turnComplete: true`), once neither side
    /// is speaking. False: send it as silent context (`turnComplete: false`).
    pub speak: bool,
}

/// Which read `POST /api/voice/read` does.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum VoiceReadKind {
    /// The session's status, its pending question and what the agent last said.
    Session,
    /// The newest transcript records.
    Transcript,
    /// The host agent's newest chat messages.
    HostChat,
}

/// `POST /api/voice/read`.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct VoiceReadRequest {
    pub clone: String,
    pub sid: String,
    pub what: VoiceReadKind,
    /// How many records or messages. The server clamps it.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub count: Option<u32>,
    /// Transcript reads: include tool calls and results, one line each.
    #[serde(default)]
    pub include_tools: bool,
}

/// What `POST /api/voice/read` answers.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct VoiceRead {
    /// Plain text for the model, inside the read's character budget.
    pub text: String,
    pub state: VoiceState,
}

/// The few facts the watch checks a proposed action against.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct VoiceState {
    pub agent: AgentKind,
    pub status: SessionStatus,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub waiting_for: Option<String>,
    /// The tool a `waiting` session asks about.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub pending_tool: Option<String>,
    /// The question an `AskUserQuestion` menu shows first.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub question: Option<String>,
    /// The option labels of the question an `AskUserQuestion` menu shows first, in menu order:
    /// key `1` picks the first. Empty for any other dialog.
    #[serde(default)]
    pub options: Vec<String>,
    /// How many questions the `AskUserQuestion` menu shows, one at a time. Talk answers only
    /// a menu with one: a number key answers whichever question is on screen, and the server
    /// cannot see which one that is. 0 for any other dialog, or when the questions do not parse.
    #[serde(default)]
    pub question_count: u32,
    /// How `POST .../message` delivers, or `null` when the session is read only.
    pub send: Option<SendVia>,
    /// A tmux pane is known, so `POST .../keys` works.
    pub keys: bool,
    /// The pending permission prompt runs a destructive command: `rm`, `sudo`, a force push,
    /// a hard reset and the like.
    #[serde(default)]
    pub destructive: bool,
    /// Destructive, and the config takes no spoken yes for it: only a tap on the watch's
    /// Confirm runs an action, and a refusal by voice still works.
    #[serde(default)]
    pub tap_only: bool,
    /// Changes whenever the status, the pending call or the last status change does. An
    /// action proposed under one key runs only while the session still has it.
    pub key: String,
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_read_request_names_its_kind_in_snake_case() {
        let r: VoiceReadRequest =
            serde_json::from_str(r#"{"clone":"c","sid":"s","what":"host_chat","count":3}"#)
                .unwrap();
        assert_eq!(r.what, VoiceReadKind::HostChat);
        assert_eq!(r.count, Some(3));
        assert!(!r.include_tools);
    }

    #[test]
    fn a_state_keeps_send_as_null_and_options_as_a_list() {
        let s = VoiceState {
            agent: AgentKind::Claude,
            status: SessionStatus::Idle,
            waiting_for: None,
            pending_tool: None,
            question: None,
            options: Vec::new(),
            question_count: 0,
            send: None,
            keys: false,
            destructive: false,
            tap_only: false,
            key: "k".into(),
        };
        assert_eq!(
            serde_json::to_value(&s).unwrap(),
            serde_json::json!({
                "agent": "claude", "status": "idle", "options": [], "questionCount": 0, "send": null,
                "keys": false, "destructive": false, "tapOnly": false, "key": "k"
            })
        );
    }
}
