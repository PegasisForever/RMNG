//! Talk: the watch's real-time voice conversations with Gemini Live (`/api/voice/*`).
//!
//! The server does every piece of context work, so the watch only streams audio, runs light
//! tool calls and forwards strings:
//!
//! - `POST /api/voice/session` reads the session the watch shows, has the judge model write a
//!   spoken brief of what it asks and of the host agent's last reply, has
//!   [`crate::voice_prompt`] write the system instruction, and mints a Gemini ephemeral token
//!   that locks the model, the generation config, the system instruction and the tools. The
//!   watch opens the Live WebSocket itself with the token, so the watch never gets the key.
//! - `POST /api/voice/read` serves the read tools with text already cut for speech.
//! - `GET /api/voice/events` follows the session and the host chat and sends ready notes.
//!
//! Google's API, as its docs give it (aistudio.google.com/docs/live-api/ephemeral-tokens and
//! aistudio.google.com/api-reference/live, read 2026-12-03): `POST /v1beta/auth_tokens` with
//! `x-goog-api-key` returns an `AuthToken` whose `name` is the token. With
//! `bidiGenerateContentSetup` and a non-empty `fieldMask`, the masked fields of the token's
//! setup override the client's setup message and the rest of the client's setup stands, which
//! is how the watch keeps its own session resumption handle. The docs give no mask example.
//! [`field_mask`] builds it the way Google's Python SDK does (`tokens.py`, `_get_field_masks`).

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
use wire::{ChatMessage, ChatRole, VoiceConfig};

use crate::app::App;
use crate::sessions::{Followed, Follower};
use crate::voice_prompt::{self, CallContext, HostChat};

type HttpError = (StatusCode, String);

/// The Live endpoint that takes an ephemeral token. The watch adds `?access_token=`.
pub(crate) const LIVE_WS_URL: &str = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContentConstrained";
/// Where tokens are minted. Tokens work with `v1beta` only (ephemeral-tokens page).
const AUTH_TOKENS_URL: &str = "https://generativelanguage.googleapis.com/v1beta/auth_tokens";
/// How long the token takes messages: Google's default.
const TOKEN_LIFETIME: Duration = Duration::from_secs(30 * 60);
/// How long the watch has to open the session: Google's default.
const NEW_SESSION_WINDOW: Duration = Duration::from_secs(60);
/// The mint call's limit. The phone relay gives up on the whole request after 15 s, and the
/// session read and the briefs come before it.
const MINT_TIMEOUT: Duration = Duration::from_secs(7);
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
/// The longest Google error line passed on.
const ERROR_LINE_MAX: usize = 300;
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
    let key = ready(&cfg)?;
    let mut call = read_call(&app, &req.clone, &req.sid, CONTEXT_RECORDS).await?;
    let now_ms = now_secs() * 1000;
    let pending_input = voice_prompt::pending_brief_input(&call.detail.session);
    let host_input = call
        .host
        .as_ref()
        .and_then(|h| voice_prompt::recent_host_reply(h, now_ms))
        .map(|m| m.text.clone());
    let (pending_brief, host_brief) = tokio::join!(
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
    );
    call.pending_brief = pending_brief;
    call.host_brief = host_brief;
    let ctx = call.context();
    let tools = tools_for(
        &req.tools,
        ctx.session,
        !cfg.assistant.url.trim().is_empty(),
    );
    let system = voice_prompt::system_instruction(&ctx, &cfg.voice, &tools);
    let setup = live_setup(
        &cfg.voice,
        &system,
        &voice_prompt::tool_declarations(&tools),
    );
    let body = token_request(&setup, now_secs());
    let token = mint(&app.http, AUTH_TOKENS_URL, &key, &body).await?;
    Ok(Json(VoiceSession {
        token,
        ws_url: LIVE_WS_URL.to_string(),
        model: setup["model"].as_str().unwrap_or_default().to_string(),
        expires_at: body["expireTime"].as_str().unwrap_or_default().to_string(),
        new_session_expires_at: body["newSessionExpireTime"]
            .as_str()
            .unwrap_or_default()
            .to_string(),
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

/// The Gemini key, or why Talk cannot start.
fn ready(cfg: &wire::AppConfig) -> Result<String, HttpError> {
    if !cfg.voice.enabled {
        return Err((
            StatusCode::CONFLICT,
            "Talk is turned off in Settings".to_string(),
        ));
    }
    let key = cfg.judge.gemini_key.trim();
    if key.is_empty() {
        return Err((StatusCode::CONFLICT, "no Gemini API key is set".to_string()));
    }
    Ok(key.to_string())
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

/// The setup the token locks: model, generation config, system instruction and tools. No
/// `thinkingConfig`, so the model runs in its fast mode, which allows `BLOCKING` tools.
pub(crate) fn live_setup(cfg: &VoiceConfig, system: &str, tools: &[Value]) -> Value {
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
        "model": format!("models/{}", cfg.model()),
        "generationConfig": generation,
        "systemInstruction": { "parts": [{ "text": system }] },
    });
    if !tools.is_empty() {
        setup["tools"] = json!([{ "functionDeclarations": tools }]);
    }
    setup
}

/// The paths of `setup` to lock, comma-separated: each top-level field, and each field of a
/// non-empty object one level down. The same paths Google's Python SDK sends.
pub(crate) fn field_mask(setup: &Value) -> String {
    let Some(obj) = setup.as_object() else {
        return String::new();
    };
    let mut paths = Vec::new();
    for (k, v) in obj {
        match v.as_object() {
            Some(inner) if !inner.is_empty() => {
                paths.extend(inner.keys().map(|kk| format!("{k}.{kk}")));
            }
            _ => paths.push(k.clone()),
        }
    }
    paths.join(",")
}

/// The `auth_tokens` request body: one use, Google's default lifetimes made explicit, and the
/// locked setup with its mask.
pub(crate) fn token_request(setup: &Value, now_secs: i64) -> Value {
    let at = |d: Duration| crate::docker::epoch_to_rfc3339(now_secs + d.as_secs() as i64);
    json!({
        "uses": 1,
        "expireTime": at(TOKEN_LIFETIME),
        "newSessionExpireTime": at(NEW_SESSION_WINDOW),
        "bidiGenerateContentSetup": setup,
        "fieldMask": field_mask(setup),
    })
}

/// Mints a token at `url`. 502 with Google's own first line when it fails.
pub(crate) async fn mint(
    http: &reqwest::Client,
    url: &str,
    key: &str,
    body: &Value,
) -> Result<String, HttpError> {
    let resp = http
        .post(url)
        .timeout(MINT_TIMEOUT)
        .header("x-goog-api-key", key)
        .json(body)
        .send()
        .await
        .map_err(|e| {
            (
                StatusCode::BAD_GATEWAY,
                format!("Gemini unreachable: {}", e.without_url()),
            )
        })?;
    let status = resp.status().as_u16();
    let text = resp.text().await.unwrap_or_default();
    token_of(status, &text)
}

/// The token out of Google's answer, or the error to pass on.
pub(crate) fn token_of(status: u16, body: &str) -> Result<String, HttpError> {
    let v: Option<Value> = serde_json::from_str(body).ok();
    if (200..300).contains(&status) {
        return v
            .as_ref()
            .and_then(|v| v["name"].as_str())
            .filter(|n| !n.is_empty())
            .map(str::to_string)
            .ok_or((
                StatusCode::BAD_GATEWAY,
                "Gemini answered the token request without a token".to_string(),
            ));
    }
    let message = v
        .as_ref()
        .and_then(|v| v.pointer("/error/message"))
        .and_then(Value::as_str)
        .map(str::to_string)
        .or_else(|| {
            body.lines()
                .map(str::trim)
                .find(|l| !l.is_empty())
                .map(str::to_string)
        })
        .unwrap_or_else(|| "no detail".to_string());
    let line = message.lines().next().unwrap_or("").trim();
    Err((
        StatusCode::BAD_GATEWAY,
        format!(
            "Gemini refused the token ({status}): {}",
            crate::watch::clip(line, ERROR_LINE_MAX)
        ),
    ))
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

fn now_secs() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_or(0, |d| d.as_secs() as i64)
}

/// `POST /api/config/test` with `what: "voice"`: mints one token with a short fixed
/// instruction and reports. `key_override` is an unsaved key, empty for the stored one.
pub(crate) async fn probe(app: &App, key_override: &str) -> (bool, String) {
    let cfg = app.config();
    let key = if key_override.trim().is_empty() {
        cfg.judge.gemini_key.trim().to_string()
    } else {
        key_override.trim().to_string()
    };
    if key.is_empty() {
        return (false, "no Gemini API key is set".to_string());
    }
    // Every declaration goes along, so a schema Google refuses fails the test, not a call.
    let setup = live_setup(
        &cfg.voice,
        "Say hello.",
        &voice_prompt::tool_declarations(voice_prompt::KNOWN_TOOLS),
    );
    let body = token_request(&setup, now_secs());
    match mint(&app.http, AUTH_TOKENS_URL, &key, &body).await {
        Ok(_) => (
            true,
            format!(
                "Gemini minted a Talk token for {}{}",
                cfg.voice.model(),
                if cfg.voice.enabled {
                    ""
                } else {
                    ". Talk is turned off"
                }
            ),
        ),
        Err((_, why)) => (false, why),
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

    #[test]
    fn the_token_request_locks_the_setup_and_keeps_the_clients_resumption() {
        let cfg = VoiceConfig {
            voice: "Kore".into(),
            language_code: "en-US".into(),
            ..VoiceConfig::default()
        };
        let tools = voice_prompt::tool_declarations(&["get_session"]);
        let setup = live_setup(&cfg, "SYSTEM", &tools);
        let body = token_request(&setup, 1_764_720_000);
        assert_eq!(
            body,
            json!({
                "uses": 1,
                "expireTime": "2025-12-03T00:30:00Z",
                "newSessionExpireTime": "2025-12-03T00:01:00Z",
                "bidiGenerateContentSetup": {
                    "model": "models/gemini-4-live",
                    "generationConfig": {
                        "responseModalities": ["AUDIO"],
                        "speechConfig": {
                            "voiceConfig": {"prebuiltVoiceConfig": {"voiceName": "Kore"}},
                            "languageCode": "en-US"
                        }
                    },
                    "systemInstruction": {"parts": [{"text": "SYSTEM"}]},
                    "tools": [{"functionDeclarations": tools}]
                },
                "fieldMask": "generationConfig.responseModalities,generationConfig.speechConfig,\
                              model,systemInstruction.parts,tools"
            })
        );
        // The mask leaves the fields the watch sets to the watch.
        let mask = body["fieldMask"].as_str().unwrap();
        for own in [
            "sessionResumption",
            "realtimeInputConfig",
            "inputAudioTranscription",
        ] {
            assert!(!mask.contains(own), "{own}");
        }
    }

    #[test]
    fn a_default_voice_sends_no_speech_config_and_no_tools_sends_no_tools() {
        let setup = live_setup(&VoiceConfig::default(), "S", &[]);
        assert_eq!(
            setup,
            json!({
                "model": "models/gemini-4-live",
                "generationConfig": {"responseModalities": ["AUDIO"]},
                "systemInstruction": {"parts": [{"text": "S"}]},
            })
        );
        assert_eq!(
            field_mask(&setup),
            "generationConfig.responseModalities,model,systemInstruction.parts"
        );
    }

    #[test]
    fn google_errors_become_one_line_502s() {
        assert_eq!(
            token_of(200, r#"{"name":"auth_tokens/abc","uses":1}"#),
            Ok("auth_tokens/abc".to_string())
        );
        let (code, msg) = token_of(200, "{}").unwrap_err();
        assert_eq!(code, StatusCode::BAD_GATEWAY);
        assert!(msg.contains("without a token"));
        let (code, msg) = token_of(
            400,
            r#"{"error":{"code":400,"message":"API key not valid. Please pass a valid API key.\nmore","status":"INVALID_ARGUMENT"}}"#,
        )
        .unwrap_err();
        assert_eq!(code, StatusCode::BAD_GATEWAY);
        assert_eq!(
            msg,
            "Gemini refused the token (400): API key not valid. Please pass a valid API key."
        );
        let (_, msg) = token_of(503, "\n  upstream connect error\nreset").unwrap_err();
        assert_eq!(
            msg,
            "Gemini refused the token (503): upstream connect error"
        );
        let (_, msg) = token_of(500, "").unwrap_err();
        assert_eq!(msg, "Gemini refused the token (500): no detail");
    }

    #[test]
    fn talk_needs_a_key_and_the_switch_on() {
        let mut cfg = wire::AppConfig::default();
        assert_eq!(
            ready(&cfg).unwrap_err(),
            (StatusCode::CONFLICT, "no Gemini API key is set".to_string())
        );
        cfg.judge.gemini_key = " K ".into();
        assert_eq!(ready(&cfg), Ok("K".to_string()));
        cfg.voice.enabled = false;
        assert_eq!(ready(&cfg).unwrap_err().0, StatusCode::CONFLICT);
    }

    /// The mint call against a stub of Google's endpoint: the key travels as the header, the
    /// body as JSON, and a refusal comes back as a 502.
    #[tokio::test]
    async fn mint_sends_the_key_header_and_maps_refusals() {
        use axum::{Router, http::HeaderMap, routing::post};
        let app = Router::new().route(
            "/v1beta/auth_tokens",
            post(|headers: HeaderMap, Json(body): Json<Value>| async move {
                let key = headers
                    .get("x-goog-api-key")
                    .and_then(|v| v.to_str().ok())
                    .unwrap_or("");
                if key == "good" && body["uses"] == 1 {
                    (StatusCode::OK, r#"{"name":"auth_tokens/t1"}"#.to_string())
                } else {
                    (
                        StatusCode::FORBIDDEN,
                        r#"{"error":{"message":"Permission denied"}}"#.to_string(),
                    )
                }
            }),
        );
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let url = format!(
            "http://{}/v1beta/auth_tokens",
            listener.local_addr().unwrap()
        );
        tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
        let http = reqwest::Client::new();
        let body = token_request(&live_setup(&VoiceConfig::default(), "S", &[]), 0);
        assert_eq!(
            mint(&http, &url, "good", &body).await,
            Ok("auth_tokens/t1".to_string())
        );
        assert_eq!(
            mint(&http, &url, "bad", &body).await.unwrap_err(),
            (
                StatusCode::BAD_GATEWAY,
                "Gemini refused the token (403): Permission denied".to_string()
            )
        );
        let (code, msg) = mint(&http, "http://127.0.0.1:1/x", "good", &body)
            .await
            .unwrap_err();
        assert_eq!(code, StatusCode::BAD_GATEWAY);
        assert!(msg.starts_with("Gemini unreachable"), "{msg}");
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
