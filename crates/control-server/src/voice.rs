//! Talk: the watch's real-time voice conversations with Gemini Live (`/api/voice/*`).
//!
//! The server does every piece of context work, so the watch only streams audio, runs light
//! tool calls and forwards strings:
//!
//! - `POST /api/voice/session` reads the session the watch shows, has the judge model write a
//!   spoken brief of what it asks and of the host agent's last reply, has
//!   [`crate::voice_prompt`] write the system instruction, and answers with the Live setup
//!   (model, generation config, system instruction and tools) and a short-lived access token of
//!   the Vertex AI service account. The watch opens the Live WebSocket itself with the token and
//!   sends the setup with its own fields added, so the watch never gets the account's key.
//! - `POST /api/voice/read` serves the read tools with text already cut for speech.
//! - `GET /api/voice/events` follows the session and the host chat and sends ready notes.
//!
//! [`crate::vertex`] has Google's side: the token, the endpoint and the model name.

use std::collections::HashSet;
use std::convert::Infallible;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use axum::{
    Json,
    extract::{Query, State},
    http::StatusCode,
    response::sse::{Event, KeepAlive, Sse},
};
use futures::stream::Stream;
use serde::Deserialize;
use serde_json::{Value, json};
use tokio::sync::{broadcast, mpsc};
use wire::session::{AgentKind, AgentSession, SessionStatus};
use wire::voice::{
    VoiceNote, VoiceRead, VoiceReadKind, VoiceReadRequest, VoiceSession, VoiceSessionRequest,
    VoiceState,
};
use wire::{ChatMessage, ChatRole, ServiceAccountKey, VertexConfig, VoiceConfig};

use crate::app::App;
use crate::sessions::{Followed, Follower};
use crate::voice_prompt::{self, CallContext, HostChat};

type HttpError = (StatusCode, String);

/// How long the Settings test waits for Vertex AI's `setupComplete`.
const PROBE_TIMEOUT: Duration = Duration::from_secs(15);
/// How long a spoken brief from the judge model may take. Without one the context goes out
/// with the question as it is.
const BRIEF_TIMEOUT: Duration = Duration::from_secs(3);
/// How long a host agent reply's summary may take during a call.
const HOST_SUMMARY_TIMEOUT: Duration = Duration::from_secs(8);
/// The longest spoken brief of what a session asks.
const PENDING_BRIEF_MAX: usize = 200;
/// The longest summary of a host agent reply.
const HOST_SUMMARY_MAX: usize = 300;
/// Records the start context is built from.
const CONTEXT_RECORDS: usize = 20;
/// How long a mid-call note waits for the whole input of a new question or prompt. Without it
/// the note goes out with the hook's 400 characters.
const NOTE_READ_TIMEOUT: Duration = Duration::from_secs(3);
/// The `ping` cadence of `GET /api/voice/events`.
const PING_EVERY: Duration = Duration::from_secs(5);

/// `POST /api/voice/session`.
pub(crate) async fn session(
    State(app): State<App>,
    Json(req): Json<VoiceSessionRequest>,
) -> Result<Json<VoiceSession>, HttpError> {
    let cfg = app.config();
    let vx = ready(&cfg)?;
    let mut call = read_call(&app, &req.clone, &req.sid, CONTEXT_RECORDS).await?;
    let now_ms = now_secs() * 1000;
    let pending_input = voice_prompt::pending_brief_input(&call.detail.session);
    let host_input = call
        .host
        .as_ref()
        .and_then(|h| voice_prompt::recent_host_reply(h, now_ms))
        .map(|m| m.text.clone());
    let (pending_brief, host_brief, token) = tokio::join!(
        judge_opt(
            &app,
            voice_prompt::PENDING_BRIEF_SYSTEM,
            pending_input,
            PENDING_BRIEF_MAX,
            BRIEF_TIMEOUT
        ),
        judge_opt(
            &app,
            voice_prompt::HOST_SUMMARY_SYSTEM,
            host_input,
            HOST_SUMMARY_MAX,
            BRIEF_TIMEOUT
        ),
        crate::vertex::access_token(&app.http, &vx.key),
    );
    let token = token?;
    call.pending_brief = pending_brief;
    call.host_brief = host_brief;
    let ctx = call.context();
    let tools = tools_for(
        &req.tools,
        ctx.session,
        !cfg.assistant.url.trim().is_empty(),
    );
    let system = voice_prompt::system_instruction(&ctx, &cfg.voice, &tools);
    let model = vx.model(&cfg.voice);
    let setup = live_setup(
        &cfg.voice,
        &model,
        &system,
        &voice_prompt::tool_declarations(&tools),
    );
    Ok(Json(VoiceSession {
        token: token.token,
        ws_url: crate::vertex::ws_url(&vx.host),
        model,
        expires_at: crate::docker::epoch_to_rfc3339(token.expires_at),
        setup,
        tools: tools.iter().map(|t| t.to_string()).collect(),
        vocabulary: voice_prompt::vocabulary(&ctx),
        opening: voice_prompt::opening().to_string(),
        message_prefix: voice_prompt::message_prefix(&cfg.voice),
        host_task_prefix: voice_prompt::host_task_prefix(&cfg.voice, &ctx),
        state: state_of(ctx.session, &cfg.voice),
    }))
}

/// `POST /api/voice/read`.
pub(crate) async fn read(
    State(app): State<App>,
    Json(req): Json<VoiceReadRequest>,
) -> Result<Json<VoiceRead>, HttpError> {
    let records = match req.what {
        VoiceReadKind::Transcript => req.count.unwrap_or(10).clamp(1, 40) as usize,
        _ => 0,
    };
    let call = read_call(&app, &req.clone, &req.sid, records).await?;
    let ctx = call.context();
    let text = match req.what {
        VoiceReadKind::Session => voice_prompt::session_text(&ctx),
        VoiceReadKind::Transcript => {
            voice_prompt::transcript_answer(ctx.records, req.include_tools)
        }
        VoiceReadKind::HostChat => match ctx.host.as_ref() {
            Some(h) => voice_prompt::host_text(h, req.count.unwrap_or(3).clamp(1, 10) as usize),
            None => "This clone has no host agent chat.".to_string(),
        },
    };
    Ok(Json(VoiceRead {
        text,
        state: state_of(ctx.session, &app.config().voice),
    }))
}

#[derive(Debug, Deserialize)]
pub(crate) struct EventsQuery {
    clone: String,
    sid: String,
}

/// `GET /api/voice/events?clone=&sid=`: named `note` events ([`VoiceNote`]) while the call
/// lasts, a `ping` every 5 s, and `gone` after the session ended.
pub(crate) async fn events(
    State(app): State<App>,
    Query(q): Query<EventsQuery>,
) -> Result<Sse<impl Stream<Item = Result<Event, Infallible>>>, HttpError> {
    let (session, follower) = crate::sessions::follow(&app, &q.clone, &q.sid).await?;
    let (snapshot, chat_rx) = crate::chat::subscribe(&app, &q.clone);
    let seen = host_chat(&snapshot)
        .map(|h| h.messages.into_iter().map(|m| m.id).collect())
        .unwrap_or_default();
    let (tx, rx) = mpsc::channel(16);
    tokio::spawn(notes(
        app.clone(),
        q.clone.clone(),
        session,
        follower,
        chat_rx,
        seen,
        tx,
    ));
    struct St {
        rx: mpsc::Receiver<VoiceNote>,
        ping: tokio::time::Interval,
        done: bool,
    }
    let st = St {
        rx,
        ping: tokio::time::interval_at(tokio::time::Instant::now() + PING_EVERY, PING_EVERY),
        done: false,
    };
    let stream = futures::stream::unfold(st, |mut st| async move {
        if st.done {
            return None;
        }
        tokio::select! {
            _ = st.ping.tick() => Some((Ok(Event::default().event("ping").data("{}")), st)),
            got = st.rx.recv() => match got {
                Some(note) => {
                    let data = serde_json::to_string(&note).unwrap_or_default();
                    Some((Ok(Event::default().event("note").data(data)), st))
                }
                None => {
                    st.done = true;
                    Some((Ok(Event::default().event("gone").data("{}")), st))
                }
            },
        }
    });
    Ok(Sse::new(stream).keep_alive(
        KeepAlive::new()
            .interval(Duration::from_secs(20))
            .text("ping"),
    ))
}

/// Turns the session's tail and the host chat into notes until the session ends or the
/// stream's reader leaves. Ends right after the `gone` note.
async fn notes(
    app: App,
    clone: String,
    mut before: AgentSession,
    mut follower: Follower,
    mut chat_rx: broadcast::Receiver<String>,
    mut seen: HashSet<String>,
    tx: mpsc::Sender<VoiceNote>,
) {
    loop {
        let note = tokio::select! {
            _ = tx.closed() => return,
            ev = follower.next() => match ev {
                Followed::Rec(r) => voice_prompt::record_note(&r),
                Followed::Session(s) => {
                    let mut now = *s;
                    if voice_prompt::asks_anew(&before, &now) {
                        with_full(&app, &clone, &mut now).await;
                    }
                    let note = voice_prompt::session_note(&before, &now);
                    before = now;
                    note
                }
                Followed::Gone => {
                    let _ = tx.send(voice_prompt::gone_note()).await;
                    return;
                }
            },
            got = chat_rx.recv() => match got {
                Ok(snapshot) => match new_host_reply(&snapshot, &mut seen) {
                    Some(text) => {
                        let summary = judge(
                            &app,
                            voice_prompt::HOST_SUMMARY_SYSTEM,
                            &text,
                            HOST_SUMMARY_MAX,
                            HOST_SUMMARY_TIMEOUT,
                        )
                        .await;
                        Some(voice_prompt::host_reply_note(&text, summary.as_deref()))
                    }
                    None => None,
                },
                Err(broadcast::error::RecvError::Lagged(_)) => None,
                Err(broadcast::error::RecvError::Closed) => {
                    chat_rx = crate::chat::subscribe(&app, &clone).1;
                    None
                }
            },
        };
        if let Some(n) = note
            && tx.send(n).await.is_err()
        {
            return;
        }
    }
}

/// Sets `now.pending.full` from a fresh read of the session, as the call's start context has
/// it, when that read sees the same open call within [`NOTE_READ_TIMEOUT`]. The tail's view
/// never carries `full`, and a long question's options are past the hook's 400 characters.
pub(crate) async fn with_full(app: &App, clone: &str, now: &mut AgentSession) {
    let read = tokio::time::timeout(
        NOTE_READ_TIMEOUT,
        crate::sessions::detail_of(app, clone, &now.id, 0, false),
    )
    .await;
    if let (Some(p), Ok(Ok(d))) = (now.pending.as_mut(), read)
        && let Some(fresh) = d.session.pending
        && fresh.tool == p.tool
        && fresh.input == p.input
    {
        p.full = fresh.full;
    }
}

/// The text of the newest assistant message in a chat snapshot that `seen` does not hold yet,
/// once the host agent is idle, so a reply counts when it is final. Marks every message seen.
pub(crate) fn new_host_reply(snapshot: &str, seen: &mut HashSet<String>) -> Option<String> {
    let h = host_chat(snapshot)?;
    if h.busy {
        return None;
    }
    let mut reply = None;
    for m in h.messages {
        if seen.insert(m.id.clone()) && m.role == ChatRole::Assistant && !m.text.trim().is_empty() {
            reply = Some(m.text);
        }
    }
    reply
}

/// Where Talk reaches Vertex AI, and as whom.
#[derive(Debug)]
pub(crate) struct Vertex {
    pub key: ServiceAccountKey,
    pub project: String,
    pub location: String,
    /// The Live endpoint's host for [`Self::location`].
    pub host: String,
}

impl Vertex {
    /// The full model name for the configured Live model.
    pub(crate) fn model(&self, voice: &VoiceConfig) -> String {
        crate::vertex::model_name(&self.project, &self.location, voice.model())
    }
}

/// The Vertex AI settings with `key_override`, an unsaved key, in place of the stored key when
/// it is not empty. The error is one line for the operator.
pub(crate) fn vertex_of(cfg: &VertexConfig, key_override: &str) -> Result<Vertex, String> {
    let text = match key_override.trim() {
        "" => cfg
            .key_text()
            .ok_or("no Vertex AI service account is set")?
            .to_string(),
        k => k.to_string(),
    };
    let key = wire::parse_service_account(&text).map_err(|e| format!("Vertex AI: {e}"))?;
    let project = cfg.project_for(&key);
    if project.is_empty() {
        return Err(
            "Vertex AI: the service account key has no project_id, and Settings names no project"
                .to_string(),
        );
    }
    let location = cfg.location().to_string();
    let host = crate::vertex::host(&location).map_err(|e| format!("Vertex AI: {e}"))?;
    Ok(Vertex {
        key,
        project,
        location,
        host,
    })
}

/// Where Talk reaches Vertex AI, or why Talk cannot start (409).
fn ready(cfg: &wire::AppConfig) -> Result<Vertex, HttpError> {
    if !cfg.voice.enabled {
        return Err((
            StatusCode::CONFLICT,
            "Talk is turned off in Settings".to_string(),
        ));
    }
    vertex_of(&cfg.vertex, "").map_err(|e| (StatusCode::CONFLICT, e))
}

/// What one call reads about its clone and session.
struct CallRead {
    clone_title: String,
    ticket: Option<String>,
    detail: wire::session::SessionDetail,
    host: Option<HostChat>,
    pending_brief: Option<String>,
    host_brief: Option<String>,
}

impl CallRead {
    fn context(&self) -> CallContext<'_> {
        CallContext {
            clone_title: &self.clone_title,
            ticket: self.ticket.as_deref(),
            session: &self.detail.session,
            records: &self.detail.records,
            host: self.host.as_ref().map(|h| HostChat {
                busy: h.busy,
                activity: h.activity.clone(),
                messages: h.messages.clone(),
            }),
            now_ms: now_secs() * 1000,
            pending_brief: self.pending_brief.clone(),
            host_brief: self.host_brief.clone(),
        }
    }
}

/// The session with its newest `records` and `pending.full`, the clone row, and the host chat.
/// 404 and 409 as the session routes answer them.
async fn read_call(
    app: &App,
    clone: &str,
    sid: &str,
    records: usize,
) -> Result<CallRead, HttpError> {
    let detail = crate::sessions::detail_of(app, clone, sid, records, true).await?;
    let host = app
        .store
        .get()
        .hosts
        .into_iter()
        .find(|h| h.id == clone)
        .ok_or((StatusCode::NOT_FOUND, format!("no clone '{clone}'")))?;
    let title = host
        .display_name
        .as_deref()
        .map(str::trim)
        .filter(|n| !n.is_empty())
        .unwrap_or(&host.id)
        .to_string();
    Ok(CallRead {
        clone_title: title,
        ticket: host.linear_ticket.as_deref().map(str::to_uppercase),
        detail,
        host: host_chat(&crate::chat::snapshot_json(app, &host.id)),
        pending_brief: None,
        host_brief: None,
    })
}

/// The host chat out of its snapshot JSON. `None` when it does not parse.
fn host_chat(snapshot: &str) -> Option<HostChat> {
    #[derive(Deserialize)]
    struct Snap {
        #[serde(default)]
        busy: bool,
        #[serde(default)]
        activity: Option<String>,
        #[serde(default)]
        messages: Vec<ChatMessage>,
    }
    let s: Snap = serde_json::from_str(snapshot).ok()?;
    Some(HostChat {
        busy: s.busy,
        activity: s.activity,
        messages: s.messages,
    })
}

/// [`judge`] on `input` when there is one.
async fn judge_opt(
    app: &App,
    system: &str,
    input: Option<String>,
    max: usize,
    limit: Duration,
) -> Option<String> {
    judge(app, system, &input?, max, limit).await
}

/// One answer from the judge model (the Gemini key or Codex account set up for stuck
/// detection) as one plain paragraph of at most `max` characters. `None` when no judge is set
/// up, it fails, or it takes longer than `limit`.
async fn judge(
    app: &App,
    system: &str,
    input: &str,
    max: usize,
    limit: Duration,
) -> Option<String> {
    // The limit covers getting the backend too: a Codex token refresh can take seconds.
    let answer = tokio::time::timeout(limit, async {
        let backend = crate::stuck::backend(app).await.0?;
        crate::stuck::complete_text(&app.http, &backend, system, input.trim())
            .await
            .ok()
    })
    .await
    .ok()??;
    plain(&answer, max)
}

/// A model's answer as one plain paragraph: lines joined, markdown emphasis and code ticks
/// dropped, wrapping quotes trimmed, at most `max` characters.
pub(crate) fn plain(answer: &str, max: usize) -> Option<String> {
    let joined = answer
        .replace("**", "")
        .replace('`', "")
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ");
    let text = joined
        .trim_matches(|c| matches!(c, '"' | '\u{201C}' | '\u{201D}'))
        .trim();
    (!text.is_empty()).then(|| crate::watch::clip(text, max))
}

/// The tools to declare: those the watch asked for that the server knows and that can work on
/// this session. Picking a menu option and allowing a prompt need Claude Code, whose dialogs
/// are probed (`docs/API.md`). Codex prompt letters are not, and Cursor has no pane. The host
/// agent needs an assistant set up.
pub(crate) fn tools_for<'a>(
    asked: &'a [String],
    session: &AgentSession,
    host_agent: bool,
) -> Vec<&'a str> {
    asked
        .iter()
        .map(String::as_str)
        .filter(|n| voice_prompt::KNOWN_TOOLS.contains(n))
        .filter(|n| match *n {
            "propose_answer" | "propose_approve" => session.agent == AgentKind::Claude,
            "propose_host_task" | "get_host_chat" => host_agent,
            _ => true,
        })
        .fold(Vec::new(), |mut out, n| {
            if !out.contains(&n) {
                out.push(n);
            }
            out
        })
}

/// The server's part of the setup message: model, generation config, system instruction and
/// tools. `model` is the full Vertex AI name. No `thinkingConfig`, so the model runs in its fast
/// mode, which allows `BLOCKING` tools.
pub(crate) fn live_setup(cfg: &VoiceConfig, model: &str, system: &str, tools: &[Value]) -> Value {
    let mut generation = json!({ "responseModalities": ["AUDIO"] });
    let mut speech = serde_json::Map::new();
    if let Some(v) = cfg.voice_name() {
        speech.insert(
            "voiceConfig".into(),
            json!({ "prebuiltVoiceConfig": { "voiceName": v } }),
        );
    }
    if let Some(l) = cfg.language() {
        speech.insert("languageCode".into(), json!(l));
    }
    if !speech.is_empty() {
        generation["speechConfig"] = Value::Object(speech);
    }
    let mut setup = json!({
        "model": model,
        "generationConfig": generation,
        "systemInstruction": { "parts": [{ "text": system }] },
    });
    if !tools.is_empty() {
        setup["tools"] = json!([{ "functionDeclarations": tools }]);
    }
    setup
}

/// `setup` with the fields the watch adds to it, as `LiveProtocol.setup` in the watch app
/// writes them with its default voice activity settings and no resumption handle. Only the
/// Settings test uses it, so that test sends the whole first message a call sends. Keep the
/// two in step.
pub(crate) fn with_watch_fields(mut setup: Value, vocabulary: &[&str]) -> Value {
    setup["sessionResumption"] = json!({});
    setup["contextWindowCompression"] = json!({ "slidingWindow": {} });
    setup["inputAudioTranscription"] = if vocabulary.is_empty() {
        json!({})
    } else {
        json!({ "customVocabulary": vocabulary })
    };
    setup["outputAudioTranscription"] = json!({});
    setup["realtimeInputConfig"] = json!({
        "automaticActivityDetection": { "silenceDurationMs": 700, "prefixPaddingMs": 300 }
    });
    setup
}

/// The facts a proposal is checked against, with a key that changes whenever the status, the
/// pending call or the last status change does.
pub(crate) fn state_of(s: &AgentSession, cfg: &VoiceConfig) -> VoiceState {
    let qs = voice_prompt::questions(s);
    let question_count = qs.len() as u32;
    let first = qs.into_iter().next();
    let destructive = voice_prompt::destructive(s);
    // `full` stays out of the key: a read of it that timed out must not look like a new
    // question. The hook's input and the status change time identify the prompt.
    let mut h = Fnv::default();
    h.add(format!("{:?}", s.status).as_bytes());
    if let Some(p) = s.pending.as_ref() {
        h.add(p.tool.as_bytes());
        h.add(p.input.as_deref().unwrap_or("").as_bytes());
    }
    h.add(&s.since.unwrap_or(0).to_le_bytes());
    VoiceState {
        agent: s.agent,
        status: s.status,
        waiting_for: s
            .waiting_for
            .clone()
            .filter(|_| s.status == SessionStatus::Waiting),
        pending_tool: s.pending.as_ref().map(|p| p.tool.clone()),
        question: first.as_ref().map(|q| q.question.clone()),
        options: first
            .map(|q| q.options.into_iter().map(|(label, _)| label).collect())
            .unwrap_or_default(),
        question_count,
        send: s.send,
        keys: s.keys,
        destructive,
        // A subagent's prompt is tap only whatever the setting: nobody heard what it runs.
        tap_only: (destructive && cfg.tap_only_destructive) || voice_prompt::hidden_prompt(s),
        key: format!("{:016x}", h.0),
    }
}

/// FNV-1a, 64 bit: stable across builds, unlike the standard library's hasher.
struct Fnv(u64);

impl Default for Fnv {
    fn default() -> Self {
        Self(0xcbf2_9ce4_8422_2325)
    }
}

impl Fnv {
    fn add(&mut self, bytes: &[u8]) {
        for b in bytes {
            self.0 ^= u64::from(*b);
            self.0 = self.0.wrapping_mul(0x0100_0000_01b3);
        }
        // A separator, so ("ab", "c") and ("a", "bc") differ.
        self.0 ^= 0xff;
        self.0 = self.0.wrapping_mul(0x0100_0000_01b3);
    }
}

pub(crate) fn now_secs() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_or(0, |d| d.as_secs() as i64)
}

/// `POST /api/config/test` with `what: "voice"`: gets an access token and opens one Live
/// session with a short fixed instruction, every tool declaration Talk can send and the fields
/// the watch adds, waits for `setupComplete`, and closes it. Nothing is spoken. `key_override`
/// is an unsaved service account key, empty for the stored one.
pub(crate) async fn probe(app: &App, key_override: &str) -> (bool, String) {
    let cfg = app.config();
    let vx = match vertex_of(&cfg.vertex, key_override) {
        Ok(v) => v,
        Err(why) => return (false, why),
    };
    let token = match crate::vertex::access_token(&app.http, &vx.key).await {
        Ok(t) => t,
        Err((_, why)) => return (false, why),
    };
    let model = vx.model(&cfg.voice);
    // Every declaration goes along, so a schema Google refuses fails the test, not a call.
    let setup = with_watch_fields(
        live_setup(
            &cfg.voice,
            &model,
            "Say hello.",
            &voice_prompt::tool_declarations(voice_prompt::KNOWN_TOOLS),
        ),
        &["RMNG"],
    );
    let url = crate::vertex::ws_url(&vx.host);
    match crate::vertex::open_live(&url, &token.token, &setup, PROBE_TIMEOUT).await {
        Ok(()) => (
            true,
            format!(
                "Vertex AI opened a Talk session with {} in {}, {}, as {}{}",
                cfg.voice.model(),
                vx.project,
                vx.location,
                vx.key.client_email,
                if cfg.voice.enabled {
                    ""
                } else {
                    ". Talk is turned off"
                }
            ),
        ),
        Err(why) => (false, why),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use wire::session::{SendVia, SessionPending};

    fn session(agent: AgentKind) -> AgentSession {
        AgentSession {
            id: "49a5".into(),
            agent,
            name: None,
            title: Some("Fix login".into()),
            cwd: None,
            entrypoint: None,
            status: SessionStatus::Waiting,
            waiting_for: Some("input needed".into()),
            since: Some(10),
            started_at: None,
            last_said: None,
            tool: None,
            pending: Some(SessionPending {
                tool: "AskUserQuestion".into(),
                input: None,
                full: Some(
                    r#"{"questions":[{"question":"Which?","options":[{"label":"A"},{"label":"B"}]}]}"#
                        .into(),
                ),
            }),
            permission_mode: None,
            send: Some(SendVia::Tmux),
            keys: true,
            tmux: None,
        }
    }

    const MODEL: &str = "projects/p/locations/us-central1/publishers/google/models/gemini-3.8-live";

    #[test]
    fn the_setup_carries_the_full_model_name_voice_language_and_tools() {
        let cfg = VoiceConfig {
            voice: "Kore".into(),
            language_code: "en-US".into(),
            ..VoiceConfig::default()
        };
        let tools = voice_prompt::tool_declarations(&["get_session"]);
        assert_eq!(
            live_setup(&cfg, MODEL, "SYSTEM", &tools),
            json!({
                "model": MODEL,
                "generationConfig": {
                    "responseModalities": ["AUDIO"],
                    "speechConfig": {
                        "voiceConfig": {"prebuiltVoiceConfig": {"voiceName": "Kore"}},
                        "languageCode": "en-US"
                    }
                },
                "systemInstruction": {"parts": [{"text": "SYSTEM"}]},
                "tools": [{"functionDeclarations": tools}]
            })
        );
        // The fields the watch owns stay out of the server's part.
        let setup = live_setup(&cfg, MODEL, "S", &tools);
        for own in [
            "sessionResumption",
            "realtimeInputConfig",
            "inputAudioTranscription",
        ] {
            assert!(setup.get(own).is_none(), "{own}");
        }
    }

    #[test]
    fn a_default_voice_sends_no_speech_config_and_no_tools_sends_no_tools() {
        assert_eq!(
            live_setup(&VoiceConfig::default(), MODEL, "S", &[]),
            json!({
                "model": MODEL,
                "generationConfig": {"responseModalities": ["AUDIO"]},
                "systemInstruction": {"parts": [{"text": "S"}]},
            })
        );
    }

    /// The Settings test sends the first message as the watch does.
    #[test]
    fn the_probe_setup_adds_the_watchs_fields() {
        let s = with_watch_fields(
            live_setup(&VoiceConfig::default(), MODEL, "S", &[]),
            &["RMNG"],
        );
        assert_eq!(s["model"], MODEL);
        assert_eq!(s["sessionResumption"], json!({}));
        assert_eq!(s["contextWindowCompression"], json!({"slidingWindow": {}}));
        assert_eq!(
            s["inputAudioTranscription"],
            json!({"customVocabulary": ["RMNG"]})
        );
        assert_eq!(s["outputAudioTranscription"], json!({}));
        assert_eq!(
            s["realtimeInputConfig"]["automaticActivityDetection"],
            json!({"silenceDurationMs": 700, "prefixPaddingMs": 300})
        );
    }

    fn test_key() -> String {
        json!({
            "type": "service_account",
            "project_id": "proj-1",
            "private_key_id": "k1",
            "private_key": include_str!("testdata/vertex-test-key.pem"),
            "client_email": "talk@proj-1.iam.gserviceaccount.com",
        })
        .to_string()
    }

    #[test]
    fn talk_needs_a_service_account_and_the_switch_on() {
        let mut cfg = wire::AppConfig::default();
        assert_eq!(
            ready(&cfg).unwrap_err(),
            (
                StatusCode::CONFLICT,
                "no Vertex AI service account is set".to_string()
            )
        );
        // The judge's AI Studio key does not count.
        cfg.judge.gemini_key = "AIzaSyK".into();
        assert_eq!(ready(&cfg).unwrap_err().0, StatusCode::CONFLICT);
        cfg.vertex.service_account = test_key();
        let vx = ready(&cfg).unwrap();
        assert_eq!(vx.project, "proj-1");
        assert_eq!(vx.location, "us-central1");
        assert_eq!(vx.host, "us-central1-aiplatform.googleapis.com");
        assert_eq!(
            vx.model(&cfg.voice),
            "projects/proj-1/locations/us-central1/publishers/google/models/gemini-3.8-live"
        );
        cfg.vertex.project = "bill-2".into();
        cfg.vertex.location = "eu".into();
        cfg.voice.live_model = "gemini-live-2.5-flash-native-audio".into();
        let vx = ready(&cfg).unwrap();
        assert_eq!(vx.host, "aiplatform.eu.rep.googleapis.com");
        assert_eq!(
            vx.model(&cfg.voice),
            "projects/bill-2/locations/eu/publishers/google/models/gemini-live-2.5-flash-native-audio"
        );
        cfg.vertex.location = "eu/../x".into();
        let (code, why) = ready(&cfg).unwrap_err();
        assert_eq!(code, StatusCode::CONFLICT);
        assert!(why.contains("not a Vertex AI location"), "{why}");
        cfg.vertex.location = String::new();
        cfg.voice.enabled = false;
        assert_eq!(
            ready(&cfg).unwrap_err(),
            (
                StatusCode::CONFLICT,
                "Talk is turned off in Settings".to_string()
            )
        );
    }

    /// An Express mode key or an AI Studio key pasted as the account fails with words that
    /// say what is wrong, and never quote the key.
    #[test]
    fn a_pasted_api_key_is_refused_without_quoting_it() {
        let cfg = VertexConfig::default();
        let why = vertex_of(&cfg, "AQ.Ab8SECRETSECRET").unwrap_err();
        assert!(
            why.starts_with("Vertex AI: the service account key"),
            "{why}"
        );
        assert!(!why.contains("SECRET"), "{why}");
        // An unsaved key wins over the stored one, and the stored one serves when none is given.
        let stored = VertexConfig {
            service_account: "{}".into(),
            ..VertexConfig::default()
        };
        assert!(vertex_of(&stored, "").is_err());
        assert_eq!(vertex_of(&stored, &test_key()).unwrap().project, "proj-1");
        let no_project = json!({
            "type": "service_account",
            "private_key": include_str!("testdata/vertex-test-key.pem"),
            "client_email": "talk@x.iam.gserviceaccount.com",
        })
        .to_string();
        assert!(
            vertex_of(&cfg, &no_project)
                .unwrap_err()
                .contains("no project_id")
        );
    }

    #[test]
    fn tools_are_cut_to_what_the_session_and_server_support() {
        let asked: Vec<String> = [
            "get_session",
            "propose_answer",
            "propose_approve",
            "propose_host_task",
            "get_host_chat",
            "teleport",
            "get_session",
        ]
        .iter()
        .map(|s| s.to_string())
        .collect();
        assert_eq!(
            tools_for(&asked, &session(AgentKind::Claude), true),
            [
                "get_session",
                "propose_answer",
                "propose_approve",
                "propose_host_task",
                "get_host_chat"
            ]
        );
        assert_eq!(
            tools_for(&asked, &session(AgentKind::Codex), false),
            ["get_session"]
        );
    }

    #[test]
    fn the_state_key_follows_the_question() {
        let cfg = VoiceConfig::default();
        let s = session(AgentKind::Claude);
        let st = state_of(&s, &cfg);
        assert_eq!(st.options, ["A", "B"]);
        assert_eq!(st.question.as_deref(), Some("Which?"));
        assert_eq!(st.pending_tool.as_deref(), Some("AskUserQuestion"));
        assert!(!st.destructive && !st.tap_only);
        assert_eq!(st.key, state_of(&s.clone(), &cfg).key);

        let mut moved = s.clone();
        moved.since = Some(11);
        assert_ne!(state_of(&moved, &cfg).key, st.key);
        let mut asked = s.clone();
        asked.pending.as_mut().unwrap().input = Some("{\"questions\":[{\"q".into());
        assert_ne!(state_of(&asked, &cfg).key, st.key);
        // A `full` that could not be read this time is not a new question.
        let mut unread = s.clone();
        unread.pending.as_mut().unwrap().full = None;
        assert_eq!(state_of(&unread, &cfg).key, st.key);
        let mut idle = s;
        idle.status = SessionStatus::Idle;
        idle.pending = None;
        let st = state_of(&idle, &cfg);
        assert_ne!(st.key, state_of(&session(AgentKind::Claude), &cfg).key);
        assert!(st.options.is_empty());
        assert_eq!(st.question_count, 0);
        assert_eq!(st.waiting_for, None);
    }

    #[test]
    fn the_state_counts_the_menus_questions() {
        let cfg = VoiceConfig::default();
        assert_eq!(
            state_of(&session(AgentKind::Claude), &cfg).question_count,
            1
        );
        let mut two = session(AgentKind::Claude);
        two.pending.as_mut().unwrap().full = Some(
            r#"{"questions":[{"question":"Which?","options":[{"label":"A"},{"label":"B"}]},
            {"question":"Migrate?","options":[{"label":"Yes"},{"label":"No"}]}]}"#
                .into(),
        );
        let st = state_of(&two, &cfg);
        assert_eq!(st.question_count, 2);
        // The first question still names the menu for the model.
        assert_eq!(st.options, ["A", "B"]);
    }

    #[test]
    fn a_destructive_prompt_is_tap_only_while_the_flag_is_on() {
        let mut s = session(AgentKind::Claude);
        s.pending = Some(SessionPending {
            tool: "Bash".into(),
            input: Some("git push --force".into()),
            full: Some(r#"{"command":"git push --force","description":"push"}"#.into()),
        });
        let on = state_of(&s, &VoiceConfig::default());
        assert!(on.destructive && on.tap_only);
        assert!(on.options.is_empty());
        let off = VoiceConfig {
            tap_only_destructive: false,
            ..VoiceConfig::default()
        };
        let st = state_of(&s, &off);
        assert!(st.destructive && !st.tap_only);
    }

    /// The hook's input names the call that asks. A `full` that reads harmless cannot make
    /// a destructive prompt allowable by voice.
    #[test]
    fn a_destructive_hook_input_stays_tap_only_whatever_full_says() {
        let mut s = session(AgentKind::Claude);
        s.pending = Some(SessionPending {
            tool: "Bash".into(),
            input: Some("rm -rf dist".into()),
            full: Some(r#"{"command":"npm run build"}"#.into()),
        });
        let st = state_of(&s, &VoiceConfig::default());
        assert!(st.destructive && st.tap_only);
    }

    /// While a subagent asks, the main agent's open call is its `Agent` or `Task` call, and
    /// the server cannot see the subagent's command. Allowing it takes a tap, even with the
    /// destructive rule off.
    #[test]
    fn a_subagents_prompt_is_tap_only() {
        let off = VoiceConfig {
            tap_only_destructive: false,
            ..VoiceConfig::default()
        };
        for tool in ["Agent", "Task"] {
            let mut s = session(AgentKind::Claude);
            s.waiting_for = Some("permission prompt".into());
            s.pending = Some(SessionPending {
                tool: tool.into(),
                input: Some("Push the fix".into()),
                full: Some(r#"{"description":"Push the fix","prompt":"git push"}"#.into()),
            });
            for cfg in [VoiceConfig::default(), off.clone()] {
                let st = state_of(&s, &cfg);
                assert!(st.tap_only, "{tool}");
                assert!(!st.destructive, "{tool}");
            }
        }
    }

    #[test]
    fn a_host_reply_counts_once_and_only_when_the_host_agent_is_idle() {
        let snap = |busy: bool, msgs: &str| {
            format!(r#"{{"busy":{busy},"messages":[{msgs}],"scheduled":[]}}"#)
        };
        let old = r#"{"id":"1","role":"assistant","text":"old","ts":1}"#;
        let ask = r#"{"id":"2","role":"user","text":"check it","ts":2}"#;
        let new = r#"{"id":"3","role":"assistant","text":"It passes.","ts":3}"#;
        let mut seen: HashSet<String> = ["1".to_string()].into();
        assert_eq!(
            new_host_reply(&snap(false, &format!("{old},{ask}")), &mut seen),
            None
        );
        // While busy, nothing counts and nothing is marked seen.
        assert_eq!(
            new_host_reply(&snap(true, &format!("{old},{ask},{new}")), &mut seen),
            None
        );
        assert_eq!(
            new_host_reply(&snap(false, &format!("{old},{ask},{new}")), &mut seen).as_deref(),
            Some("It passes.")
        );
        assert_eq!(
            new_host_reply(&snap(false, &format!("{old},{ask},{new}")), &mut seen),
            None
        );
    }

    #[test]
    fn a_judge_answer_becomes_one_plain_paragraph() {
        assert_eq!(
            plain("\"It **found** the `auth` bug.\nTests pass.\"", 300).as_deref(),
            Some("It found the auth bug. Tests pass.")
        );
        assert_eq!(plain("  \n", 300), None);
        assert_eq!(plain(&"w ".repeat(400), 50).unwrap().chars().count(), 50);
    }

    #[test]
    fn the_host_chat_parses_from_its_snapshot() {
        let h = host_chat(
            r#"{"busy":true,"activity":"⚙ Bash: ls","messages":[{"id":"1","role":"assistant","text":"hi","ts":5}],"scheduled":[]}"#,
        )
        .unwrap();
        assert!(h.busy);
        assert_eq!(h.messages[0].text, "hi");
        assert!(host_chat("nope").is_none());
    }
}
