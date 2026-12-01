//! The watch summary: a small projection of the fleet for a wrist screen or a phone
//! notification service (`GET /api/watch`, `GET /api/watch/events`).
//!
//! Serde-only, like [`crate::session`]. `/api/state` carries the same facts at about fifteen
//! times the size and changes on every token count, which is what this exists to avoid.

use serde::{Deserialize, Serialize};

/// The summary's shape version.
pub const WATCH_VERSION: u32 = 1;

/// `GET /api/watch`, and the default event of `GET /api/watch/events`.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct WatchSummary {
    pub v: u32,
    /// The clone on the desk, if any.
    pub selected: Option<String>,
    /// Clones that stopped working and want a look: unread, top level, and not muted (a parent's
    /// mute covers its sub clones). The web app's notification filter.
    pub attention: Vec<String>,
    /// Every clone that is not archived: attention first, then working, then the rest.
    pub clones: Vec<WatchClone>,
    pub accounts: Vec<WatchAccount>,
    /// Running operations only.
    pub ops: Vec<WatchOp>,
}

/// A clone's working state, with `unknown` where the server has no reading.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum WatchState {
    Working,
    Idle,
    Offline,
    Unknown,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct WatchClone {
    pub id: String,
    /// The display name, else the id, at most 48 characters.
    pub title: String,
    pub state: WatchState,
    pub unread: bool,
    /// Muted by its own mute or its parent's.
    pub muted: bool,
    pub parent: Option<String>,
    pub headless: bool,
    /// The Linear ticket, uppercase (`WE-142`).
    pub ticket: Option<String>,
    /// The host agent's chat.
    pub host: WatchHost,
    /// The clone's agent sessions by status, left out until the server has read them.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub sessions: Option<SessionCounts>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct WatchHost {
    pub busy: bool,
    /// What the host agent is doing right now, while busy.
    pub activity: Option<String>,
}

/// Agent sessions by status. `busy` counts `shell` too.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize)]
pub struct SessionCounts {
    pub busy: u32,
    pub waiting: u32,
    pub idle: u32,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct WatchAccount {
    pub id: String,
    /// `claude` or `codex`.
    pub provider: String,
    /// The email's local part.
    pub label: String,
    pub assignable: bool,
    /// The weekly window, percent used.
    pub d7: Option<f64>,
    pub d7_resets_at: Option<String>,
    /// The five-hour window, percent used.
    pub h5: Option<f64>,
    /// The Fable weekly window, percent used (Claude only).
    pub fable: Option<f64>,
    /// Usage resets left.
    pub resets: i64,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct WatchOp {
    pub id: String,
    pub kind: String,
    pub target: String,
    pub pct: f64,
    pub status: String,
}

/// The named `attention` event: a clone stopped working and passes the notification filter.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct WatchAttention {
    pub id: String,
    pub title: String,
    /// The clone went offline rather than idle.
    pub offline: bool,
    /// Epoch ms the server saw the clone stop.
    pub at: i64,
    /// The last thing one of its agents said.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub last_said: Option<String>,
}

/// The named `brief` event: a one-line summary of an `attention` event's `lastSaid`, short
/// enough for a watch. It follows that event, matched by `id` and `at`, when the server's judge
/// model is set up and `lastSaid` is too long for a watch screen.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct WatchBrief {
    pub id: String,
    /// The `at` of the attention event this summarizes.
    pub at: i64,
    pub brief: String,
}

/// `POST /api/clones/:id/mute`.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct MuteRequest {
    pub muted: bool,
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_clone_without_session_counts_leaves_them_out() {
        let c = WatchClone {
            id: "c1".into(),
            title: "c1".into(),
            state: WatchState::Unknown,
            unread: false,
            muted: false,
            parent: None,
            headless: true,
            ticket: None,
            host: WatchHost {
                busy: false,
                activity: None,
            },
            sessions: None,
        };
        assert_eq!(
            serde_json::to_value(&c).unwrap(),
            serde_json::json!({
                "id": "c1", "title": "c1", "state": "unknown", "unread": false, "muted": false,
                "parent": null, "headless": true, "ticket": null,
                "host": {"busy": false, "activity": null},
            })
        );
    }

    #[test]
    fn an_account_uses_camel_case() {
        let a = WatchAccount {
            id: "g|claude|a@x".into(),
            provider: "claude".into(),
            label: "a".into(),
            assignable: true,
            d7: Some(38.0),
            d7_resets_at: None,
            h5: None,
            fable: Some(13.0),
            resets: 2,
        };
        let v = serde_json::to_value(&a).unwrap();
        assert_eq!(v["d7ResetsAt"], serde_json::Value::Null);
        assert_eq!(v["resets"], 2);
    }
}
