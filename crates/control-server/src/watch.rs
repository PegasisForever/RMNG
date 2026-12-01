//! The watch summary (`/api/watch`), its stream, and the small per-clone actions a watch takes
//! without changing what the desk shows: mark seen and mute.
//!
//! The summary is a projection of the stored state plus two in-memory facts, the host agent's
//! chat state ([`crate::chat`]) and each clone's session counts ([`crate::sessions::Book`]).
//! [`run`] rebuilds it on every state change and once a second, and the stream sends it only
//! when it changed by value, so a watch hears about a fleet whose token counts move every few
//! seconds only when something it shows moves.

use std::collections::HashMap;
use std::convert::Infallible;
use std::sync::RwLock;
use std::time::Duration;

use axum::{
    Json,
    extract::{Path as AxPath, State},
    http::StatusCode,
    response::sse::{Event, KeepAlive, Sse},
};
use futures::stream::{Stream, StreamExt};
use tokio::sync::broadcast;
use tokio_stream::wrappers::BroadcastStream;
use wire::watch::{
    MuteRequest, SessionCounts, WATCH_VERSION, WatchAccount, WatchAttention, WatchBrief,
    WatchClone, WatchHost, WatchOp, WatchState, WatchSummary,
};
use wire::{ControlState, MonitorState, OperationStatus, Provider};

use crate::app::App;

/// The longest clone title in the summary, in characters.
const TITLE_MAX: usize = 48;
/// The stream's `ping` cadence. A watch radio wakes for each event, so this is slower than
/// the web app's five seconds.
const PING_EVERY: Duration = Duration::from_secs(25);
/// How often [`run`] rebuilds the summary when no state change woke it: the host agent's
/// activity and the session counts change without one.
const REBUILD_EVERY: Duration = Duration::from_secs(1);

/// What the watch stream carries besides its pings.
#[derive(Debug, Clone)]
pub enum WatchEvent {
    /// A changed summary, as JSON.
    Summary(String),
    /// A [`WatchAttention`], as JSON.
    Attention(String),
    /// A [`WatchBrief`], as JSON.
    Brief(String),
}

/// The newest summary and the stream's fan-out.
pub struct WatchBus {
    tx: broadcast::Sender<WatchEvent>,
    latest: RwLock<Option<WatchSummary>>,
    /// The `brief` events' summaries, by message.
    pub(crate) briefs: crate::brief::Briefs,
}

impl Default for WatchBus {
    fn default() -> Self {
        Self::new()
    }
}

impl WatchBus {
    pub fn new() -> Self {
        let (tx, _) = broadcast::channel(32);
        Self {
            tx,
            latest: RwLock::new(None),
            briefs: crate::brief::Briefs::default(),
        }
    }

    pub fn subscribe(&self) -> broadcast::Receiver<WatchEvent> {
        self.tx.subscribe()
    }

    /// Take a rebuilt summary. Sends it when it differs from the last one by value, and an
    /// attention event for each clone it newly asks attention for. Returns those events.
    pub(crate) fn publish(
        &self,
        next: WatchSummary,
        at: i64,
        last_said: impl Fn(&str) -> Option<String>,
    ) -> Vec<WatchAttention> {
        let prev = {
            let mut latest = self.latest.write().unwrap();
            if latest.as_ref() == Some(&next) {
                return Vec::new();
            }
            latest.replace(next.clone())
        };
        let raised: Vec<WatchAttention> = match &prev {
            Some(prev) => attention_edges(prev, &next)
                .into_iter()
                .map(|c| WatchAttention {
                    id: c.id.clone(),
                    title: c.title.clone(),
                    offline: c.state == WatchState::Offline,
                    at,
                    last_said: last_said(&c.id),
                })
                .collect(),
            // The first summary is the baseline: nothing is news on a server start.
            None => Vec::new(),
        };
        if let Ok(json) = serde_json::to_string(&next) {
            let _ = self.tx.send(WatchEvent::Summary(json));
        }
        for a in &raised {
            if let Ok(json) = serde_json::to_string(a) {
                let _ = self.tx.send(WatchEvent::Attention(json));
            }
        }
        raised
    }

    /// Send a `brief` event ([`crate::brief`]).
    pub(crate) fn send_brief(&self, brief: &WatchBrief) {
        if let Ok(json) = serde_json::to_string(brief) {
            let _ = self.tx.send(WatchEvent::Brief(json));
        }
    }
}

/// The clones of `next` whose `unread` went from false to true since `prev` and that pass the
/// notification filter. A clone `prev` did not have is a baseline, never an edge.
fn attention_edges<'a>(prev: &WatchSummary, next: &'a WatchSummary) -> Vec<&'a WatchClone> {
    let was: HashMap<&str, bool> = prev
        .clones
        .iter()
        .map(|c| (c.id.as_str(), c.unread))
        .collect();
    next.clones
        .iter()
        .filter(|c| next.attention.contains(&c.id))
        .filter(|c| was.get(c.id.as_str()) == Some(&false))
        .collect()
}

/// `s` cut to `max` characters, the last one an ellipsis when anything was cut.
pub(crate) fn clip(s: &str, max: usize) -> String {
    match s.char_indices().nth(max.saturating_sub(1)) {
        Some((cut, _)) if s[cut..].chars().nth(1).is_some() => format!("{}…", &s[..cut]),
        _ => s.to_string(),
    }
}

/// Whether `id` is muted by its own mute or an ancestor's.
fn is_muted(state: &ControlState, id: &str) -> bool {
    muted_by(state, id).is_some()
}

/// The clone whose mute silences `id`: `id` itself or an ancestor. Sub clones are one level
/// deep, and the walk is bounded so a malformed chain still ends.
fn muted_by(state: &ControlState, id: &str) -> Option<String> {
    let mut current = Some(id.to_string());
    for _ in 0..8 {
        let id = current?;
        if state.muted_clones.contains(&id) {
            return Some(id);
        }
        current = state
            .hosts
            .iter()
            .find(|h| h.id == id)
            .and_then(|h| h.parent.clone());
    }
    None
}

/// The summary of `state`, with the host agents' chat state and the session counts from the
/// two lookups.
pub(crate) fn project(
    state: &ControlState,
    host: impl Fn(&str) -> WatchHost,
    counts: impl Fn(&str) -> Option<SessionCounts>,
) -> WatchSummary {
    let mut clones: Vec<WatchClone> = state
        .hosts
        .iter()
        .filter(|h| !h.archived)
        .map(|h| WatchClone {
            id: h.id.clone(),
            title: clip(
                h.display_name
                    .as_deref()
                    .filter(|n| !n.trim().is_empty())
                    .unwrap_or(&h.id)
                    .trim(),
                TITLE_MAX,
            ),
            state: match (h.activity_unknown, h.monitor_state) {
                (true, _) | (_, None) | (_, Some(MonitorState::Unknown)) => WatchState::Unknown,
                (false, Some(MonitorState::Working)) => WatchState::Working,
                (false, Some(MonitorState::Idle)) => WatchState::Idle,
                (false, Some(MonitorState::Offline)) => WatchState::Offline,
            },
            unread: h.unread,
            muted: is_muted(state, &h.id),
            parent: h.parent.clone(),
            headless: h.headless,
            ticket: h.linear_ticket.as_deref().map(str::to_uppercase),
            host: host(&h.id),
            sessions: counts(&h.id),
        })
        .collect();
    let wants = |c: &WatchClone| c.unread && c.parent.is_none() && !c.muted;
    let rank = |c: &WatchClone| match (wants(c), c.state) {
        (true, _) => 0,
        (false, WatchState::Working) => 1,
        _ => 2,
    };
    clones.sort_by_key(rank);
    let attention = clones
        .iter()
        .filter(|c| wants(c))
        .map(|c| c.id.clone())
        .collect();
    let accounts = state
        .claude_accounts
        .iter()
        .map(|a| WatchAccount {
            id: a.id.clone(),
            provider: match a.provider {
                Some(Provider::Codex) => "codex",
                _ => "claude",
            }
            .to_string(),
            label: a.email.split('@').next().unwrap_or_default().to_string(),
            assignable: a.assignable.unwrap_or(true),
            d7: a.seven_day.as_ref().map(|w| w.pct),
            d7_resets_at: a.seven_day.as_ref().and_then(|w| w.resets_at.clone()),
            h5: a.five_hour.as_ref().map(|w| w.pct),
            fable: a.fable.as_ref().map(|w| w.pct),
            resets: a.reset_credits.unwrap_or(0),
        })
        .collect();
    let ops = state
        .operations
        .iter()
        .filter(|o| o.status == OperationStatus::Running)
        .map(|o| WatchOp {
            id: o.id.clone(),
            kind: serde_json::to_value(o.kind)
                .ok()
                .and_then(|v| v.as_str().map(str::to_string))
                .unwrap_or_default(),
            target: o.target.clone(),
            pct: o.pct,
            status: "running".to_string(),
        })
        .collect();
    WatchSummary {
        v: WATCH_VERSION,
        selected: state.selected.clone(),
        attention,
        clones,
        accounts,
        ops,
    }
}

/// The summary as of now.
pub(crate) fn summary(app: &App) -> WatchSummary {
    project(
        &app.store.get(),
        |id| WatchHost {
            busy: crate::chat::is_busy(app, id),
            activity: crate::chat::activity(app, id),
        },
        |id| app.sessions.counts(id),
    )
}

/// Rebuild the summary on every state change and once a second, and publish it. Spawned once
/// at startup.
pub async fn run(app: App) {
    let (_, mut changes) = app.store.subscribe();
    loop {
        tokio::select! {
            got = changes.recv() => {
                // The store outlives this loop, so a closed channel is never expected. Should
                // it happen, the loop keeps its one-second cadence instead of spinning.
                if matches!(got, Err(broadcast::error::RecvError::Closed)) {
                    tokio::time::sleep(REBUILD_EVERY).await;
                }
            }
            _ = tokio::time::sleep(REBUILD_EVERY) => {}
        }
        let next = summary(&app);
        let at = crate::clone_ops::now_ms();
        for a in app.watch.publish(next, at, |id| app.sessions.last_said(id)) {
            tracing::debug!(clone = %a.id, "watch attention");
            // The alert goes out at once. A summary for a watch follows when the model answers.
            if a.last_said.as_deref().is_some_and(crate::brief::wanted) {
                tokio::spawn(crate::brief::run(app.clone(), a));
            }
        }
    }
}

/// `GET /api/watch`.
pub(crate) async fn get(State(app): State<App>) -> Json<WatchSummary> {
    Json(summary(&app))
}

/// `GET /api/watch/events`: the summary on connect and on each change, `attention` events, the
/// `brief` events that follow some of them, and a `ping` every 25 s.
pub(crate) async fn events(
    State(app): State<App>,
) -> Sse<impl Stream<Item = Result<Event, Infallible>>> {
    let rx = app.watch.subscribe();
    let first = serde_json::to_string(&summary(&app)).unwrap_or_default();
    let initial = futures::stream::once(async move { Ok(Event::default().data(first)) });
    let updates = BroadcastStream::new(rx).filter_map(|r| async move {
        match r {
            Ok(WatchEvent::Summary(json)) => Some(Ok(Event::default().data(json))),
            Ok(WatchEvent::Attention(json)) => {
                Some(Ok(Event::default().event("attention").data(json)))
            }
            Ok(WatchEvent::Brief(json)) => Some(Ok(Event::default().event("brief").data(json))),
            // Lagged: the next summary resyncs.
            Err(_) => None,
        }
    });
    let pings = futures::stream::unfold((), |()| async {
        tokio::time::sleep(PING_EVERY).await;
        Some((
            Ok::<Event, Infallible>(Event::default().event("ping").data("{}")),
            (),
        ))
    });
    Sse::new(futures::stream::select(initial.chain(updates), pings)).keep_alive(
        KeepAlive::new()
            .interval(Duration::from_secs(20))
            .text("ping"),
    )
}

/// `POST /api/hosts/:id/seen`: clear `unread` and mark the clone viewed, the two things
/// selecting it does, without selecting it.
pub(crate) async fn seen(
    State(app): State<App>,
    AxPath(id): AxPath<String>,
) -> Result<StatusCode, (StatusCode, String)> {
    let host = app
        .store
        .get()
        .hosts
        .into_iter()
        .find(|h| h.id == id)
        .ok_or((StatusCode::NOT_FOUND, format!("no clone '{id}'")))?;
    app.views.mark(&id, crate::clone_ops::now_ms());
    if host.unread {
        app.store.mutate(|s| {
            if let Some(h) = s.hosts.iter_mut().find(|h| h.id == id) {
                h.unread = false;
            }
        });
    }
    Ok(StatusCode::NO_CONTENT)
}

/// `muted` with `id` in or out, sorted and without repeats, the way `PUT /api/clones/muted`
/// stores the set.
fn toggle_mute(muted: &[String], id: &str, on: bool) -> Vec<String> {
    let mut ids: Vec<String> = muted.iter().filter(|m| m.as_str() != id).cloned().collect();
    if on {
        ids.push(id.to_string());
    }
    ids.sort_unstable();
    ids.dedup();
    ids
}

/// `POST /api/clones/:id/mute`: one clone in or out of the muted set, so two clients muting
/// different clones cannot overwrite each other the way two wholesale writes can. 409 for an
/// unmute of a clone that only its parent's mute silences, which this write cannot change.
pub(crate) async fn mute(
    State(app): State<App>,
    AxPath(id): AxPath<String>,
    Json(req): Json<MuteRequest>,
) -> Result<StatusCode, (StatusCode, String)> {
    let state = app.store.get();
    if !state.hosts.iter().any(|h| h.id == id) {
        return Err((StatusCode::NOT_FOUND, format!("no clone '{id}'")));
    }
    if let Some(parent) = muted_by(&state, &id).filter(|by| !req.muted && *by != id) {
        return Err((
            StatusCode::CONFLICT,
            format!("'{id}' is muted by its parent '{parent}': unmute '{parent}'"),
        ));
    }
    if toggle_mute(&state.muted_clones, &id, req.muted) != state.muted_clones {
        app.store
            .mutate(|s| s.muted_clones = toggle_mute(&s.muted_clones, &id, req.muted));
    }
    Ok(StatusCode::NO_CONTENT)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn clone(id: &str, parent: Option<&str>, state: MonitorState, unread: bool) -> wire::RmngClone {
        wire::RmngClone {
            id: id.into(),
            parent: parent.map(str::to_string),
            monitor_state: Some(state),
            unread,
            managed: true,
            ..Default::default()
        }
    }

    fn idle_host(_: &str) -> WatchHost {
        WatchHost {
            busy: false,
            activity: None,
        }
    }

    fn fleet(hosts: Vec<wire::RmngClone>, muted: &[&str]) -> ControlState {
        ControlState {
            hosts,
            muted_clones: muted.iter().map(|s| s.to_string()).collect(),
            ..Default::default()
        }
    }

    /// Attention is unread, top level and not muted, and a parent's mute covers its sub clones.
    #[test]
    fn attention_follows_the_browser_filter() {
        let state = fleet(
            vec![
                clone("a", None, MonitorState::Idle, true),
                clone("b", None, MonitorState::Idle, true),
                clone("b-sub", Some("b"), MonitorState::Idle, true),
                clone("c-sub", Some("c"), MonitorState::Idle, true),
                clone("c", None, MonitorState::Working, false),
                clone("d", None, MonitorState::Idle, true),
            ],
            &["b", "d"],
        );
        let s = project(&state, idle_host, |_| None);
        assert_eq!(s.attention, vec!["a".to_string()]);
        let muted: Vec<(&str, bool)> = s.clones.iter().map(|c| (c.id.as_str(), c.muted)).collect();
        assert!(
            muted.contains(&("b-sub", true)),
            "a parent's mute covers its sub clone"
        );
        assert!(muted.contains(&("c-sub", false)));
    }

    /// Attention first, then working, then the rest, each in fleet order. Archived clones are
    /// left out.
    #[test]
    fn clones_sort_attention_then_working() {
        let mut archived = clone("z", None, MonitorState::Working, false);
        archived.archived = true;
        let mut unknown = clone("u", None, MonitorState::Idle, false);
        unknown.activity_unknown = true;
        let state = fleet(
            vec![
                clone("i", None, MonitorState::Idle, false),
                clone("w", None, MonitorState::Working, false),
                archived,
                unknown,
                clone("n", None, MonitorState::Idle, true),
            ],
            &[],
        );
        let s = project(&state, idle_host, |_| None);
        let order: Vec<&str> = s.clones.iter().map(|c| c.id.as_str()).collect();
        assert_eq!(order, vec!["n", "w", "i", "u"]);
        assert_eq!(s.clones[3].state, WatchState::Unknown);
    }

    #[test]
    fn a_title_is_the_display_name_cut_to_48() {
        let mut h = clone("pega-we-142", None, MonitorState::Idle, false);
        h.display_name = Some("x".repeat(60));
        h.linear_ticket = Some("we-142".into());
        let s = project(&fleet(vec![h], &[]), idle_host, |_| {
            Some(SessionCounts {
                busy: 1,
                waiting: 0,
                idle: 2,
            })
        });
        assert_eq!(s.clones[0].title.chars().count(), 48);
        assert!(s.clones[0].title.ends_with('…'));
        assert_eq!(s.clones[0].ticket.as_deref(), Some("WE-142"));
        assert_eq!(
            s.clones[0].sessions,
            Some(SessionCounts {
                busy: 1,
                waiting: 0,
                idle: 2
            })
        );
    }

    #[test]
    fn running_operations_only() {
        let op = |id: &str, status| wire::Operation {
            id: id.into(),
            kind: wire::OperationKind::Clone,
            target: "c".into(),
            source: None,
            status,
            step: String::new(),
            pct: 40.0,
            message: String::new(),
            log: Vec::new(),
            started_at: 0,
            finished_at: None,
        };
        let mut state = fleet(Vec::new(), &[]);
        state.operations = vec![
            op("1", OperationStatus::Running),
            op("2", OperationStatus::Done),
        ];
        let s = project(&state, idle_host, |_| None);
        assert_eq!(s.ops.len(), 1);
        assert_eq!(
            (s.ops[0].kind.as_str(), s.ops[0].status.as_str()),
            ("clone", "running")
        );
    }

    /// The same summary twice sends nothing the second time, and an unread edge on an attention
    /// clone raises one attention event, while the first summary raises none.
    #[test]
    fn the_bus_dedupes_and_raises_attention_on_the_edge() {
        let bus = WatchBus::new();
        let mut rx = bus.subscribe();
        let quiet = project(
            &fleet(
                vec![
                    clone("a", None, MonitorState::Working, false),
                    clone("m", None, MonitorState::Working, false),
                ],
                &["m"],
            ),
            idle_host,
            |_| None,
        );
        assert!(bus.publish(quiet.clone(), 1, |_| None).is_empty());
        assert!(matches!(rx.try_recv(), Ok(WatchEvent::Summary(_))));
        assert!(bus.publish(quiet, 2, |_| None).is_empty());
        assert!(rx.try_recv().is_err(), "an equal summary is not sent again");

        let stopped = project(
            &fleet(
                vec![
                    clone("a", None, MonitorState::Idle, true),
                    clone("m", None, MonitorState::Idle, true),
                ],
                &["m"],
            ),
            idle_host,
            |_| None,
        );
        let raised = bus.publish(stopped, 3, |id| Some(format!("{id} said done")));
        assert_eq!(raised.len(), 1, "the muted clone raises nothing");
        assert_eq!(raised[0].id, "a");
        assert_eq!(raised[0].last_said.as_deref(), Some("a said done"));
        assert_eq!(raised[0].at, 3);
        assert!(!raised[0].offline);
        assert!(matches!(rx.try_recv(), Ok(WatchEvent::Summary(_))));
        assert!(matches!(rx.try_recv(), Ok(WatchEvent::Attention(_))));
    }

    /// The phone matches a brief to its alert by `id` and `at`, the field names it reads.
    #[test]
    fn a_brief_goes_out_as_its_own_event() {
        let bus = WatchBus::new();
        let mut rx = bus.subscribe();
        bus.send_brief(&WatchBrief {
            id: "a".into(),
            at: 3,
            brief: "Tests pass.".into(),
        });
        let Ok(WatchEvent::Brief(json)) = rx.try_recv() else {
            panic!("no brief event");
        };
        assert_eq!(json, r#"{"id":"a","at":3,"brief":"Tests pass."}"#);
    }

    #[test]
    fn the_first_summary_is_a_baseline() {
        let bus = WatchBus::new();
        let s = project(
            &fleet(vec![clone("a", None, MonitorState::Idle, true)], &[]),
            idle_host,
            |_| None,
        );
        assert!(bus.publish(s, 1, |_| None).is_empty());
    }

    #[test]
    fn mute_toggles_one_clone() {
        let set = vec!["a".to_string(), "c".to_string()];
        assert_eq!(toggle_mute(&set, "b", true), vec!["a", "b", "c"]);
        assert_eq!(toggle_mute(&set, "a", false), vec!["c"]);
        assert_eq!(toggle_mute(&set, "a", true), set);
    }

    #[tokio::test]
    async fn seen_clears_unread_without_selecting() {
        let app = App::test_app();
        app.store.mutate(|s| {
            s.hosts = vec![clone("a", None, MonitorState::Idle, true)];
            s.selected = Some("b".into());
        });
        assert_eq!(
            seen(State(app.clone()), AxPath("a".into())).await.unwrap(),
            StatusCode::NO_CONTENT
        );
        let state = app.store.get();
        assert!(!state.hosts[0].unread);
        assert_eq!(state.selected.as_deref(), Some("b"));
        assert!(app.views.last_viewed("a").is_some());
        assert_eq!(
            seen(State(app), AxPath("nope".into())).await.unwrap_err().0,
            StatusCode::NOT_FOUND
        );
    }

    #[tokio::test]
    async fn mute_writes_one_clone_and_404s_an_unknown_one() {
        let app = App::test_app();
        app.store
            .mutate(|s| s.hosts = vec![clone("a", None, MonitorState::Idle, false)]);
        mute(
            State(app.clone()),
            AxPath("a".into()),
            Json(MuteRequest { muted: true }),
        )
        .await
        .unwrap();
        assert_eq!(app.store.get().muted_clones, vec!["a".to_string()]);
        let err = mute(
            State(app),
            AxPath("x".into()),
            Json(MuteRequest { muted: true }),
        )
        .await
        .unwrap_err();
        assert_eq!(err.0, StatusCode::NOT_FOUND);
    }

    /// A sub clone silenced only by its parent's mute cannot be unmuted on its own, so the
    /// write answers 409 rather than a 204 that changed nothing.
    #[tokio::test]
    async fn unmuting_a_sub_clone_its_parent_mutes_is_a_conflict() {
        let app = App::test_app();
        app.store.mutate(|s| {
            s.hosts = vec![
                clone("b", None, MonitorState::Idle, false),
                clone("b-sub", Some("b"), MonitorState::Idle, false),
            ];
            s.muted_clones = vec!["b".into()];
        });
        let unmute = |id: &str, muted: bool| {
            mute(
                State(app.clone()),
                AxPath(id.into()),
                Json(MuteRequest { muted }),
            )
        };
        let err = unmute("b-sub", false).await.unwrap_err();
        assert_eq!(err.0, StatusCode::CONFLICT);
        assert!(err.1.contains("parent 'b'"), "{}", err.1);
        assert_eq!(app.store.get().muted_clones, vec!["b".to_string()]);
        // Its own mute, beside the parent's, comes off.
        unmute("b-sub", true).await.unwrap();
        unmute("b-sub", false).await.unwrap();
        assert_eq!(app.store.get().muted_clones, vec!["b".to_string()]);
        unmute("b", false).await.unwrap();
        assert!(app.store.get().muted_clones.is_empty());
        // Unmuting a clone nobody muted changes nothing and is no conflict.
        unmute("b-sub", false).await.unwrap();
    }
}
