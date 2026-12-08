//! Typed HTTP + SSE client for the control-server web API (port 9000), shared by the
//! `rmng` fleet CLI and integration tests. Response shapes are the [`wire`] types
//! verbatim — this crate adds transport + error surfacing, never its own schema.

use std::collections::{HashMap, VecDeque};
use std::time::Duration;

use anyhow::{Result, anyhow, bail};
use futures::{Stream, StreamExt};
use serde_json::{Value, json};
use wire::session::{
    AgentSession, Priority, Rec, SessionDetail, SessionKeys, SessionList, SessionMessage,
    SessionMessageSent,
};
use wire::{
    AppConfigRedacted, BoardColumn, ContainerStats, ControlState, ExecRequest, ExecResult,
    LedgerRange, LedgerSearch, Operation, RmngClone,
};

/// How long a session's `/events` stream may stay silent before the client gives it up. The
/// server sends a `ping` event every 5 s and a keep-alive comment every 20 s, so 30 s of
/// nothing means the connection is gone without having closed.
pub const SESSION_STREAM_IDLE: Duration = Duration::from_secs(30);

/// One event of a session's `/events` stream. `Snapshot` comes first, then `Record` and
/// `Session` in any order, and `Gone` last when the session ends. `ping` events are dropped.
#[derive(Debug, Clone, PartialEq)]
pub enum SessionEvent {
    /// The session and its newest records, the same as `GET /api/hosts/:id/sessions/:sid`.
    Snapshot(SessionDetail),
    /// One new transcript record.
    Record(Rec),
    /// The session's view, whenever it changed by value.
    Session(AgentSession),
    /// The session ended. The server closes the stream after it.
    Gone,
}

/// A session stream's SSE event as a [`SessionEvent`], or `None` for the ones it drops (`ping`,
/// and any name it does not know).
pub fn session_event(ev: &SseEvent) -> Option<Result<SessionEvent>> {
    fn parse<T: serde::de::DeserializeOwned>(name: &str, data: &str) -> Result<T> {
        serde_json::from_str(data).map_err(|e| anyhow!("bad session '{name}' event: {e}"))
    }
    Some(match ev.event.as_deref() {
        None => parse("snapshot", &ev.data).map(SessionEvent::Snapshot),
        Some("record") => parse("record", &ev.data).map(SessionEvent::Record),
        Some("session") => parse("session", &ev.data).map(SessionEvent::Session),
        Some("gone") => Ok(SessionEvent::Gone),
        Some(_) => return None,
    })
}

/// The `?tail=N&full=1` query of the session reads, leaving out what takes the default.
fn tail_query(tail: Option<usize>, full: bool) -> Vec<(&'static str, String)> {
    let mut q = Vec::new();
    if let Some(n) = tail {
        q.push(("tail", n.to_string()));
    }
    if full {
        q.push(("full", "1".to_string()));
    }
    q
}

/// True when `resp` says its body is of the media type `want` (`application/json`).
fn has_type(resp: &reqwest::Response, want: &str) -> bool {
    resp.headers()
        .get(reqwest::header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
        .is_some_and(|v| v.starts_with(want))
}

/// A response body as SSE events, with an error when no byte arrives for `idle`.
fn sse_stream(
    resp: reqwest::Response,
    idle: Duration,
) -> impl Stream<Item = Result<SseEvent>> + Unpin {
    let bytes = resp.bytes_stream();
    Box::pin(futures::stream::unfold(
        (bytes, SseParser::default(), VecDeque::new(), false),
        move |(mut bytes, mut parser, mut queue, done)| async move {
            loop {
                if let Some(ev) = queue.pop_front() {
                    return Some((Ok(ev), (bytes, parser, queue, done)));
                }
                if done {
                    return None;
                }
                match tokio::time::timeout(idle, bytes.next()).await {
                    Ok(Some(Ok(chunk))) => queue.extend(parser.push(&chunk)),
                    Ok(Some(Err(e))) => return Some((Err(e.into()), (bytes, parser, queue, true))),
                    Ok(None) => return None,
                    Err(_) => {
                        let e = anyhow!("the server sent nothing for {} s", idle.as_secs());
                        return Some((Err(e), (bytes, parser, queue, true)));
                    }
                }
            }
        },
    ))
}

/// A connected control-server client.
#[derive(Clone)]
pub struct Client {
    base: String,
    http: reqwest::Client,
}

/// This container's hostname, which for a managed clone is its clone id.
///
/// Read from `/proc/sys/kernel/hostname` (the live UTS namespace) rather than from the
/// `HOSTNAME` env var or `/etc/hostname`. The env var is a bash-ism that fish never sets and
/// that a long-lived process can carry from a previous container, and both files can be baked
/// into a committed image. The proc entry belongs to the running namespace and nothing else.
///
/// `None` off Linux, where the CLI is not inside a clone anyway.
fn hostname() -> Option<String> {
    std::fs::read_to_string("/proc/sys/kernel/hostname")
        .ok()
        .map(|s| s.trim().to_string())
}

/// What narrows a ledger search beside its pattern. Every field absent searches the whole corpus.
#[derive(Debug, Default, Clone)]
pub struct LedgerFilter<'a> {
    /// One clone id. Absent searches every clone the ledger knows, live or retired.
    pub clone: Option<&'a str>,
    /// Epoch milliseconds, both inclusive.
    pub since: Option<i64>,
    pub until: Option<i64>,
    /// `Some(true)` keeps only subagent turns, `Some(false)` only the conversation.
    pub sidechain: Option<bool>,
    /// One subagent's id, as a hit's `agentId`.
    pub agent: Option<&'a str>,
    /// Hits to return. Absent takes the server's default of 50.
    pub limit: Option<usize>,
}

impl Client {
    /// `base` is the web-API origin, e.g. `http://rmng-control:9000` (no trailing slash).
    pub fn new(base: impl Into<String>) -> Self {
        let base = base.into().trim_end_matches('/').to_string();
        Self {
            base,
            http: reqwest::Client::new(),
        }
    }

    pub fn base(&self) -> &str {
        &self.base
    }

    /// Surface a non-2xx response as an error carrying the API's message. Handlers
    /// return either a plain-string body or `{ "error": … }` — accept both.
    async fn check(resp: reqwest::Response) -> Result<reqwest::Response> {
        let status = resp.status();
        if status.is_success() {
            return Ok(resp);
        }
        let body = resp.text().await.unwrap_or_default();
        let msg = serde_json::from_str::<Value>(&body)
            .ok()
            .and_then(|v| v.get("error").and_then(Value::as_str).map(str::to_string))
            .unwrap_or(body);
        bail!("{status}: {}", msg.trim())
    }

    async fn get_json<T: serde::de::DeserializeOwned>(&self, path: &str) -> Result<T> {
        let resp = self.http.get(format!("{}{path}", self.base)).send().await?;
        Ok(Self::check(resp).await?.json().await?)
    }

    /// Attach this process's own clone identity, when it has one.
    ///
    /// Both headers are a fallback. The server identifies a calling clone by the address the
    /// request arrives on, and reads these only when that address names no clone: the CLI run
    /// on an operator's box against a remote server, a proxy in front, dev mode.
    ///
    /// `RMNG_PROXY_KEY` is present in a clone's environment and absent on an operator laptop,
    /// so it decides whether the caller is inside the fleet at all, and nothing is sent without
    /// it. `X-RMNG-Clone` carries the container's hostname, which is the clone id, and decides
    /// *which* clone. The hostname outranks the key because the key can be stale: it reaches a
    /// process through `/etc/environment` → the lingering `systemd --user` manager → every
    /// session child, and a process keeps the environment it was launched with for life. A clone
    /// booted from an image that baked another clone's key ran its whole desktop session
    /// (terminals, editors, agents) under that clone's identity.
    fn with_identity(req: reqwest::RequestBuilder) -> reqwest::RequestBuilder {
        let Some(key) = std::env::var("RMNG_PROXY_KEY")
            .ok()
            .filter(|k| !k.is_empty())
        else {
            return req;
        };
        let req = req.header("X-RMNG-Proxy-Key", key);
        match hostname().filter(|h| !h.is_empty()) {
            Some(host) => req.header("X-RMNG-Clone", host),
            None => req,
        }
    }

    async fn post_json<T: serde::de::DeserializeOwned>(
        &self,
        path: &str,
        body: &Value,
    ) -> Result<T> {
        let resp = self
            .http
            .post(format!("{}{path}", self.base))
            .json(body)
            .send()
            .await?;
        Ok(Self::check(resp).await?.json().await?)
    }

    async fn put_json<T: serde::de::DeserializeOwned>(
        &self,
        path: &str,
        body: &Value,
    ) -> Result<T> {
        let resp = self
            .http
            .put(format!("{}{path}", self.base))
            .json(body)
            .send()
            .await?;
        Ok(Self::check(resp).await?.json().await?)
    }

    /// POST an op-starting endpoint. Clone/fork/rebase/prebuild answer
    /// `{"ok": true, "op": {...}}` (the web app reads `.op` off the same
    /// envelope), so unwrap it here rather than in every caller.
    async fn post_op(&self, path: &str, body: &Value) -> Result<Operation> {
        let resp = self
            .http
            .post(format!("{}{path}", self.base))
            .json(body)
            .send()
            .await?;
        let v: Value = Self::check(resp).await?.json().await?;
        Ok(serde_json::from_value(
            v.get("op")
                .cloned()
                .ok_or_else(|| anyhow!("{} reply missing op", path))?,
        )?)
    }

    /// Current fleet state, single-shot. `GET /api/state`; falls back to reading the
    /// first default `/events` frame against a server predating the endpoint. That
    /// fallback triggers on a non-JSON reply, not just 404 — an old server serves the
    /// frontend's index.html (200, text/html) for any unknown route via the SPA
    /// fallback.
    pub async fn state(&self) -> Result<ControlState> {
        let resp = self
            .http
            .get(format!("{}/api/state", self.base))
            .send()
            .await?;
        let json_ct = resp
            .headers()
            .get(reqwest::header::CONTENT_TYPE)
            .and_then(|v| v.to_str().ok())
            .map(|v| v.starts_with("application/json"))
            .unwrap_or(false);
        if resp.status() == reqwest::StatusCode::NOT_FOUND
            || (resp.status().is_success() && !json_ct)
        {
            let mut events = self.events().await?;
            return events
                .next()
                .await
                .ok_or_else(|| anyhow!("event stream ended before a state frame"))?;
        }
        Ok(Self::check(resp).await?.json().await?)
    }

    /// Current volatile per-clone resource-usage map, matching the named `stats` SSE snapshot.
    pub async fn stats(&self) -> Result<HashMap<String, ContainerStats>> {
        self.get_json("/api/stats").await
    }

    /// The `/events` SSE stream, filtered to the default (unnamed) frames = full
    /// [`ControlState`] snapshots: one on connect, then one per change. Named events
    /// (`stats`, `lxcStats`, `version`, `ping`) and keep-alive comments are skipped.
    pub async fn events(&self) -> Result<impl Stream<Item = Result<ControlState>> + Unpin> {
        let resp = self
            .http
            .get(format!("{}/events", self.base))
            .header("accept", "text/event-stream")
            .send()
            .await?;
        let resp = Self::check(resp).await?;
        let bytes = resp.bytes_stream();
        let stream = futures::stream::unfold(
            (
                bytes,
                SseParser::default(),
                std::collections::VecDeque::new(),
            ),
            |(mut bytes, mut parser, mut queue)| async move {
                loop {
                    if let Some(item) = queue.pop_front() {
                        return Some((item, (bytes, parser, queue)));
                    }
                    match bytes.next().await {
                        Some(Ok(chunk)) => {
                            for ev in parser.push(&chunk) {
                                if ev.event.is_none() {
                                    queue.push_back(
                                        serde_json::from_str::<ControlState>(&ev.data)
                                            .map_err(|e| anyhow!("bad state frame: {e}")),
                                    );
                                }
                            }
                        }
                        Some(Err(e)) => return Some((Err(e.into()), (bytes, parser, queue))),
                        None => return None,
                    }
                }
            },
        );
        Ok(Box::pin(stream))
    }

    /// Select the clone shown in the viewer (`None` clears the selection).
    pub async fn activate(&self, id: Option<&str>) -> Result<ControlState> {
        self.post_json("/api/activate", &json!({ "id": id })).await
    }

    /// Start a clone: `POST /api/fork` copies a live clone's home when `fork`, else
    /// `POST /api/clone` builds one from the preset's image. The server names it and fills
    /// in whatever the request leaves open.
    pub async fn start_clone(&self, fork: bool, req: &wire::CloneRequest) -> Result<Operation> {
        let path = if fork { "/api/fork" } else { "/api/clone" };
        self.post_op(path, &serde_json::to_value(req)?).await
    }

    /// Rebuild a preset image from its Dockerfile text, always pulling fresh base and
    /// rebuilding even when its tag exists. Returns the driving Operation; progress
    /// streams over /events.
    pub async fn prebuild(&self, dockerfile: &str) -> Result<Operation> {
        self.post_op("/api/images/prebuild", &json!({ "dockerfile": dockerfile }))
            .await
    }
    /// Rebase a gen-2 clone onto a preset's image (dataset + id kept). `rebuild`
    /// forces a fresh image build even when the tag exists.
    pub async fn rebase(&self, id: &str, preset: &str, rebuild: bool) -> Result<Operation> {
        self.post_op(
            &format!("/api/hosts/{id}/rebase"),
            &json!({ "preset": preset, "rebuild": rebuild }),
        )
        .await
    }

    /// Destroy a managed clone (or unregister a plain clone).
    pub async fn delete(&self, id: &str) -> Result<Operation> {
        self.post_json("/api/delete", &json!({ "id": id })).await
    }

    /// Stop a managed clone while retaining its container, volumes, notes, and chat history.
    pub async fn archive(&self, id: &str) -> Result<Operation> {
        self.post_json(&format!("/api/hosts/{id}/archive"), &json!({}))
            .await
    }

    /// Restart a retained archived clone.
    pub async fn unarchive(&self, id: &str) -> Result<Operation> {
        self.post_json(&format!("/api/hosts/{id}/unarchive"), &json!({}))
            .await
    }

    /// Hot-swap a clone's Claude account. `account` is a selection: an email, `auto`,
    /// `none`, or `group:<pool>`. `POST /api/claude/swap`.
    pub async fn claude_swap(&self, host: &str, account: &str) -> Result<Value> {
        self.post_json(
            "/api/claude/swap",
            &json!({ "host": host, "account": account }),
        )
        .await
    }

    /// Hot-swap a clone's Codex account. `POST /api/codex/swap`.
    pub async fn codex_swap(&self, host: &str, account: &str) -> Result<Value> {
        self.post_json(
            "/api/codex/swap",
            &json!({ "host": host, "account": account }),
        )
        .await
    }

    /// Delete an imported Claude account by email. Errors (surfaced by `check`) if a clone
    /// is pinned to it. Returns the API's `{ ok, moved: [clone ids] }`.
    pub async fn claude_delete(&self, account: &str) -> Result<Value> {
        self.post_json("/api/claude/delete", &json!({ "account": account }))
            .await
    }

    /// Delete an imported Codex account by email.
    pub async fn codex_delete(&self, account: &str) -> Result<Value> {
        self.post_json("/api/codex/delete", &json!({ "account": account }))
            .await
    }

    /// Every usage reset one account holds, read live from its provider.
    /// `GET /api/{claude,codex}/resets?account=<email>`.
    pub async fn resets(&self, codex: bool, account: &str) -> Result<wire::AccountResets> {
        let side = if codex { "codex" } else { "claude" };
        let resp = self
            .http
            .get(format!("{}/api/{side}/resets", self.base))
            .query(&[("account", account)])
            .send()
            .await?;
        Ok(Self::check(resp).await?.json().await?)
    }

    /// Use one reset (`id`, as [`Client::resets`] lists it) on one account.
    /// `POST /api/{claude,codex}/resets/use`.
    pub async fn use_reset(
        &self,
        codex: bool,
        account: &str,
        id: &str,
    ) -> Result<wire::UseResetReply> {
        let side = if codex { "codex" } else { "claude" };
        self.post_json(
            &format!("/api/{side}/resets/use"),
            &json!({ "account": account, "id": id }),
        )
        .await
    }

    /// The redacted server config (presets, account groups, docker settings — no secrets).
    pub async fn config(&self) -> Result<AppConfigRedacted> {
        self.get_json("/api/config").await
    }

    /// Replace one preset's startup script (`PUT /api/config` carrying the preset list).
    /// The e2e sets a marker script before creating and restores the original after.
    pub async fn set_preset_startup_script(&self, preset: &str, script: &str) -> Result<()> {
        let mut cfg = self.config().await?;
        let row = cfg
            .presets
            .iter_mut()
            .find(|p| p.name == preset)
            .ok_or_else(|| anyhow!("preset '{preset}' not in server config"))?;
        row.startup_script = script.to_string();
        let _: Value = self
            .put_json("/api/config", &json!({ "presets": cfg.presets }))
            .await?;
        Ok(())
    }

    /// Proxy a desktop-automation tool call to a clone's daemon MCP
    /// (`POST /api/hosts/:id/mcp`). Returns the daemon's `content` array verbatim (a
    /// JSON array of `{type:"text",…}` / `{type:"image",…}` items). Unknown clone → the
    /// server's 404, daemon error → its 502, both surfaced as errors by `check`.
    pub async fn desktop(&self, host: &str, tool: &str, args: Value) -> Result<Value> {
        self.post_json(
            &format!("/api/hosts/{host}/mcp"),
            &json!({ "tool": tool, "args": args }),
        )
        .await
    }

    /// Search every clone's distilled transcripts (`GET /api/ledger/search`), retired clones
    /// included. `pattern` is a case-insensitive substring of the whole ledger line. The search
    /// runs server-side, so what comes back is the matching lines rather than the corpus.
    pub async fn ledger_search(
        &self,
        pattern: &str,
        filter: &LedgerFilter<'_>,
    ) -> Result<LedgerSearch> {
        let mut query: Vec<(&str, String)> = vec![("q", pattern.to_string())];
        if let Some(id) = filter.clone {
            query.push(("clone", id.to_string()));
        }
        if let Some(ms) = filter.since {
            query.push(("since", ms.to_string()));
        }
        if let Some(ms) = filter.until {
            query.push(("until", ms.to_string()));
        }
        if let Some(want) = filter.sidechain {
            query.push(("sidechain", want.to_string()));
        }
        if let Some(id) = filter.agent {
            query.push(("agent", id.to_string()));
        }
        if let Some(n) = filter.limit {
            query.push(("limit", n.to_string()));
        }
        let resp = self
            .http
            .get(format!("{}/api/ledger/search", self.base))
            .query(&query)
            .send()
            .await?;
        Ok(Self::check(resp).await?.json().await?)
    }

    /// A byte range of one session's ledger (`GET /api/ledger/read`), snapped outward to whole
    /// NDJSON lines. Pass an offset below a hit's own to read what led up to it.
    pub async fn ledger_read(
        &self,
        clone: &str,
        session: &str,
        offset: u64,
        len: u64,
    ) -> Result<LedgerRange> {
        let resp = self
            .http
            .get(format!("{}/api/ledger/read", self.base))
            .query(&[
                ("clone", clone.to_string()),
                ("session", session.to_string()),
                ("offset", offset.to_string()),
                ("len", len.to_string()),
            ])
            .send()
            .await?;
        Ok(Self::check(resp).await?.json().await?)
    }

    /// Run a single non-interactive command inside a clone (`POST /api/hosts/:id/exec`).
    /// Returns the command's exit code plus its captured stdout/stderr.
    pub async fn exec(&self, host: &str, req: &ExecRequest) -> Result<ExecResult> {
        self.post_json(
            &format!("/api/hosts/{host}/exec"),
            &serde_json::to_value(req)?,
        )
        .await
    }

    /// Replace the board's columns wholesale.
    ///
    /// The server applies no rules here, so the caller sends the settled list. `wire::board`
    /// holds those rules, mirrored from the browser's copy so both clients arrange a board
    /// the same way. `PUT`, matching the route and the browser.
    pub async fn board_put(&self, columns: &[BoardColumn]) -> Result<ControlState> {
        let resp = self
            .http
            .put(format!("{}/api/board", self.base))
            .json(&json!({ "columns": columns }))
            .send()
            .await?;
        Ok(Self::check(resp).await?.json().await?)
    }

    /// The error for a route the server at `base` does not have. A control-server older than
    /// the route answers an unknown GET with the web app's `index.html` (200, `text/html`) and
    /// an unknown POST with 405, so neither says "missing route" by itself.
    fn no_route(&self, route: &str) -> anyhow::Error {
        anyhow!(
            "the server at {} has no {route} route: its control-server is older than this rmng",
            self.base
        )
    }

    /// GET JSON from a route an older server may lack, telling that case apart from an answer.
    async fn get_route<T: serde::de::DeserializeOwned>(
        &self,
        route: &str,
        req: reqwest::RequestBuilder,
    ) -> Result<T> {
        let resp = Self::check(req.send().await?).await?;
        if !has_type(&resp, "application/json") {
            return Err(self.no_route(route));
        }
        Ok(resp.json().await?)
    }

    /// POST JSON to a route an older server may lack, giving back the successful response.
    async fn post_route(
        &self,
        route: &str,
        path: &str,
        body: &impl serde::Serialize,
    ) -> Result<reqwest::Response> {
        let resp = self
            .http
            .post(format!("{}{path}", self.base))
            .json(body)
            .send()
            .await?;
        if resp.status() == reqwest::StatusCode::METHOD_NOT_ALLOWED {
            return Err(self.no_route(route));
        }
        Self::check(resp).await
    }

    /// A clone's live agent sessions (`GET /api/hosts/:id/sessions`), busy and waiting first.
    pub async fn sessions(&self, clone: &str) -> Result<SessionList> {
        let req = self
            .http
            .get(format!("{}/api/hosts/{clone}/sessions", self.base));
        self.get_route("GET /api/hosts/:id/sessions", req).await
    }

    /// One session and its newest transcript records (`GET /api/hosts/:id/sessions/:sid`).
    /// `tail` absent takes the server's default of 40. `full` cuts records at 4000 characters
    /// instead of 280 and keeps a tool result's later lines.
    pub async fn session(
        &self,
        clone: &str,
        sid: &str,
        tail: Option<usize>,
        full: bool,
    ) -> Result<SessionDetail> {
        let req = self
            .http
            .get(format!("{}/api/hosts/{clone}/sessions/{sid}", self.base))
            .query(&tail_query(tail, full));
        self.get_route("GET /api/hosts/:id/sessions/:sid", req)
            .await
    }

    /// A session's live transcript (`GET /api/hosts/:id/sessions/:sid/events`). The stream
    /// ends after [`SessionEvent::Gone`], or with an error when the connection drops or stays
    /// silent for [`SESSION_STREAM_IDLE`].
    pub async fn session_events(
        &self,
        clone: &str,
        sid: &str,
        tail: Option<usize>,
        full: bool,
    ) -> Result<impl Stream<Item = Result<SessionEvent>> + Unpin> {
        let route = "GET /api/hosts/:id/sessions/:sid/events";
        let resp = self
            .http
            .get(format!(
                "{}/api/hosts/{clone}/sessions/{sid}/events",
                self.base
            ))
            .query(&tail_query(tail, full))
            .header("accept", "text/event-stream")
            .send()
            .await?;
        let resp = Self::check(resp).await?;
        if !has_type(&resp, "text/event-stream") {
            return Err(self.no_route(route));
        }
        Ok(sse_stream(resp, SESSION_STREAM_IDLE).filter_map(|ev| {
            futures::future::ready(ev.map_or_else(|e| Some(Err(e)), |ev| session_event(&ev)))
        }))
    }

    /// Put text into a session (`POST /api/hosts/:id/sessions/:sid/message`). The reply says
    /// whether it went in through the session's tmux pane or its messaging socket.
    pub async fn session_message(
        &self,
        clone: &str,
        sid: &str,
        text: &str,
        priority: Priority,
    ) -> Result<SessionMessageSent> {
        let body = SessionMessage {
            text: text.to_string(),
            priority,
        };
        let resp = self
            .post_route(
                "POST /api/hosts/:id/sessions/:sid/message",
                &format!("/api/hosts/{clone}/sessions/{sid}/message"),
                &body,
            )
            .await?;
        Ok(resp.json().await?)
    }

    /// Press tmux keys in a session's pane (`POST /api/hosts/:id/sessions/:sid/keys`).
    pub async fn session_keys(&self, clone: &str, sid: &str, keys: &[String]) -> Result<()> {
        let body = SessionKeys {
            keys: keys.to_vec(),
        };
        self.post_route(
            "POST /api/hosts/:id/sessions/:sid/keys",
            &format!("/api/hosts/{clone}/sessions/{sid}/keys"),
            &body,
        )
        .await?;
        Ok(())
    }

    /// This process's own clone record, or `None` when not running inside a clone.
    pub async fn clone_self(&self) -> Result<Option<RmngClone>> {
        let req = Self::with_identity(self.http.get(format!("{}/api/self", self.base)));
        let resp = req.send().await?;
        if resp.status() == reqwest::StatusCode::NOT_FOUND {
            return Ok(None);
        }
        Ok(Self::check(resp).await?.json().await?)
    }
}

/// True when `err` is a transport failure — the server was unreachable (connection
/// refused) or timed out — rather than an error the server itself returned (a 4xx/5xx
/// surfaced by [`Client::check`], which is a plain string error with no `reqwest::Error`
/// in its chain). The CLI uses this to decide whether the "check your --server" hint is
/// actually relevant: a `404 no clone 'x'` from a perfectly reachable server should not
/// nudge the caller toward a connectivity fix.
pub fn is_transport_error(err: &anyhow::Error) -> bool {
    err.chain().any(|e| {
        e.downcast_ref::<reqwest::Error>()
            .is_some_and(|re| re.is_connect() || re.is_timeout())
    })
}

/// One parsed SSE event: optional `event:` name + the joined `data:` payload.
#[derive(Debug, PartialEq)]
pub struct SseEvent {
    pub event: Option<String>,
    pub data: String,
}

/// Incremental server-sent-events parser. Feed raw chunks; complete events come out.
/// Handles the subset the control-server emits: `event:`/`data:` fields, comment
/// keep-alives (`: ping`), events terminated by a blank line. Buffers bytes so a
/// UTF-8 code point or line split across chunks reassembles correctly (`\n` is
/// single-byte in UTF-8, so splitting on it never lands inside a code point).
#[derive(Default)]
pub struct SseParser {
    buf: Vec<u8>,
    event: Option<String>,
    data: Vec<String>,
}

impl SseParser {
    pub fn push(&mut self, chunk: &[u8]) -> Vec<SseEvent> {
        self.buf.extend_from_slice(chunk);
        let mut out = Vec::new();
        // Consume complete lines; keep the trailing partial line buffered.
        while let Some(nl) = self.buf.iter().position(|&b| b == b'\n') {
            let line: Vec<u8> = self.buf.drain(..=nl).collect();
            let line = String::from_utf8_lossy(&line);
            let line = line.trim_end_matches(['\n', '\r']);
            if line.is_empty() {
                // Blank line = event boundary.
                if !self.data.is_empty() {
                    out.push(SseEvent {
                        event: self.event.take(),
                        data: self.data.join("\n"),
                    });
                    self.data.clear();
                } else {
                    self.event = None;
                }
            } else if let Some(rest) = line.strip_prefix("data:") {
                self.data
                    .push(rest.strip_prefix(' ').unwrap_or(rest).to_string());
            } else if let Some(rest) = line.strip_prefix("event:") {
                self.event = Some(rest.trim().to_string());
            }
            // Comments (leading ':') and unknown fields are ignored per the SSE spec.
        }
        out
    }
}

#[cfg(test)]
mod sse_tests {
    use super::*;

    fn parse_all(chunks: &[&str]) -> Vec<SseEvent> {
        let mut p = SseParser::default();
        chunks.iter().flat_map(|c| p.push(c.as_bytes())).collect()
    }

    #[test]
    fn api_error_is_not_a_transport_error() {
        // A server-returned error (the shape `check` produces) must not be treated as a
        // connectivity failure — otherwise the CLI would wrongly print the --server hint.
        let err = anyhow::anyhow!("404 Not Found: no clone 'x'");
        assert!(!is_transport_error(&err));
    }

    #[test]
    fn single_frame_shapes() {
        // Unnamed event, named event, keepalive comments, CRLF line endings.
        for (chunks, expect) in [
            (
                vec!["data: {\"hosts\":[]}\n\n"],
                vec![SseEvent {
                    event: None,
                    data: "{\"hosts\":[]}".into(),
                }],
            ),
            (
                vec!["event: stats\ndata: {}\n\n"],
                vec![SseEvent {
                    event: Some("stats".into()),
                    data: "{}".into(),
                }],
            ),
            (
                vec![": ping\n\n", "data: 1\n\n"],
                vec![SseEvent {
                    event: None,
                    data: "1".into(),
                }],
            ),
            (
                vec!["data: x\r\n\r\n"],
                vec![SseEvent {
                    event: None,
                    data: "x".into(),
                }],
            ),
        ] {
            assert_eq!(parse_all(&chunks), expect);
        }
    }

    #[test]
    fn reassembles_events_split_across_chunks() {
        let evs = parse_all(&["data: {\"sel", "ected\":null}", "\n", "\n"]);
        assert_eq!(
            evs,
            vec![SseEvent {
                event: None,
                data: "{\"selected\":null}".into()
            }]
        );
    }

    #[test]
    fn name_does_not_leak_into_next_event() {
        let evs = parse_all(&["event: stats\ndata: a\n\ndata: b\n\n"]);
        assert_eq!(evs[0].event.as_deref(), Some("stats"));
        assert_eq!(evs[1].event, None);
    }

    #[test]
    fn multibyte_utf8_split_across_chunks_survives() {
        let s = "data: {\"note\":\"éclair\"}\n\n".as_bytes();
        let (a, b) = s.split_at(13); // splits inside the two-byte 'é'
        let mut p = SseParser::default();
        let mut evs = p.push(a);
        evs.extend(p.push(b));
        assert_eq!(evs[0].data, "{\"note\":\"éclair\"}");
    }
}

#[cfg(test)]
mod session_tests {
    use super::*;
    use tokio::io::{AsyncReadExt, AsyncWriteExt};

    /// Answer the first request on a fresh local port with `reply`, then close. The handle
    /// gives back the request as it arrived (head and body).
    async fn serve_once(reply: String) -> (String, tokio::task::JoinHandle<String>) {
        let l = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let base = format!("http://{}", l.local_addr().unwrap());
        let h = tokio::spawn(async move {
            let (mut s, _) = l.accept().await.unwrap();
            let mut buf = Vec::new();
            let mut chunk = [0u8; 4096];
            loop {
                let n = s.read(&mut chunk).await.unwrap();
                buf.extend_from_slice(&chunk[..n]);
                let text = String::from_utf8_lossy(&buf).to_string();
                if let Some(end) = text.find("\r\n\r\n") {
                    let len = text[..end]
                        .lines()
                        .find_map(|l| {
                            l.to_ascii_lowercase()
                                .strip_prefix("content-length:")
                                .map(|v| v.trim().parse::<usize>().unwrap())
                        })
                        .unwrap_or(0);
                    if buf.len() >= end + 4 + len {
                        break;
                    }
                }
                if n == 0 {
                    break;
                }
            }
            s.write_all(reply.as_bytes()).await.unwrap();
            s.shutdown().await.ok();
            String::from_utf8_lossy(&buf).to_string()
        });
        (base, h)
    }

    fn reply(status: &str, content_type: &str, body: &str) -> String {
        format!(
            "HTTP/1.1 {status}\r\ncontent-type: {content_type}\r\ncontent-length: {}\r\nconnection: close\r\n\r\n{body}",
            body.len()
        )
    }

    const SESSION: &str =
        r#"{"id":"49a5c0de-0000","agent":"claude","status":"busy","send":"tmux","keys":true}"#;

    /// An older server answers an unknown GET with the web app's page, which is no answer.
    #[tokio::test]
    async fn a_web_page_reply_means_the_route_is_missing() {
        let (base, _) = serve_once(reply("200 OK", "text/html", "<!doctype html>")).await;
        let err = Client::new(&base).sessions("c1").await.unwrap_err();
        let msg = format!("{err:#}");
        assert!(
            msg.contains("has no GET /api/hosts/:id/sessions route"),
            "{msg}"
        );
        assert!(msg.contains(&base), "{msg}");
        assert!(!is_transport_error(&err));
    }

    #[tokio::test]
    async fn a_405_means_the_post_route_is_missing() {
        let (base, _) = serve_once(reply("405 Method Not Allowed", "text/plain", "")).await;
        let err = Client::new(&base)
            .session_keys("c1", "49a5c0de", &["1".into()])
            .await
            .unwrap_err();
        assert!(format!("{err:#}").contains("has no POST /api/hosts/:id/sessions/:sid/keys route"));
    }

    /// A server that has the route says why it refused, and that message stays.
    #[tokio::test]
    async fn an_api_404_keeps_the_servers_message() {
        let (base, _) = serve_once(reply("404 Not Found", "text/plain", "no clone 'c9'")).await;
        let err = Client::new(&base).sessions("c9").await.unwrap_err();
        assert_eq!(format!("{err:#}"), "404 Not Found: no clone 'c9'");
    }

    #[tokio::test]
    async fn a_session_list_and_detail_parse() {
        let body = format!(r#"{{"sessions":[{SESSION}]}}"#);
        let (base, req) = serve_once(reply("200 OK", "application/json", &body)).await;
        let list = Client::new(&base).sessions("c1").await.unwrap();
        assert_eq!(list.sessions[0].id, "49a5c0de-0000");
        assert!(
            req.await
                .unwrap()
                .starts_with("GET /api/hosts/c1/sessions HTTP/1.1")
        );

        let body = format!(
            r#"{{"session":{SESSION},"records":[{{"k":"user","t":5,"x":"go","op":true}}]}}"#
        );
        let (base, req) = serve_once(reply("200 OK", "application/json", &body)).await;
        let d = Client::new(&base)
            .session("c1", "49a5c0de-0000", None, false)
            .await
            .unwrap();
        assert!(d.records[0].op);
        // The defaults are left to the server.
        assert!(
            req.await
                .unwrap()
                .starts_with("GET /api/hosts/c1/sessions/49a5c0de-0000 HTTP/1.1")
        );
    }

    /// The stream in order, with `ping` events and keep-alive comments dropped.
    #[tokio::test]
    async fn session_events_come_in_order_and_end_with_gone() {
        let body = format!(
            "data: {{\"session\":{SESSION},\"records\":[]}}\n\n\
             : ping\n\n\
             event: ping\ndata: {{}}\n\n\
             event: record\ndata: {{\"k\":\"tool\",\"t\":6,\"x\":\"cargo test\",\"tool\":\"Bash\"}}\n\n\
             event: session\ndata: {}\n\n\
             event: gone\ndata: {{}}\n\n",
            SESSION.replace("busy", "idle")
        );
        let (base, req) = serve_once(format!(
            "HTTP/1.1 200 OK\r\ncontent-type: text/event-stream\r\nconnection: close\r\n\r\n{body}"
        ))
        .await;
        let events: Vec<SessionEvent> = Client::new(&base)
            .session_events("c1", "49a5c0de-0000", Some(5), true)
            .await
            .unwrap()
            .map(Result::unwrap)
            .collect()
            .await;
        assert_eq!(events.len(), 4, "{events:?}");
        assert!(matches!(&events[0], SessionEvent::Snapshot(d) if d.records.is_empty()));
        assert!(matches!(&events[1], SessionEvent::Record(r) if r.tool.as_deref() == Some("Bash")));
        assert!(
            matches!(&events[2], SessionEvent::Session(s) if s.status == wire::session::SessionStatus::Idle)
        );
        assert_eq!(events[3], SessionEvent::Gone);
        assert!(
            req.await.unwrap().starts_with(
                "GET /api/hosts/c1/sessions/49a5c0de-0000/events?tail=5&full=1 HTTP/1.1"
            )
        );
    }

    #[tokio::test]
    async fn a_message_sends_its_priority_and_reads_the_route_taken() {
        let (base, req) = serve_once(reply(
            "200 OK",
            "application/json",
            r#"{"ok":true,"via":"socket"}"#,
        ))
        .await;
        let sent = Client::new(&base)
            .session_message("c1", "49a5c0de-0000", "carry on", Priority::Now)
            .await
            .unwrap();
        assert_eq!(sent.via, wire::session::SendVia::Socket);
        let req = req.await.unwrap();
        assert!(req.starts_with("POST /api/hosts/c1/sessions/49a5c0de-0000/message HTTP/1.1"));
        assert!(
            req.ends_with(r#"{"text":"carry on","priority":"now"}"#),
            "{req}"
        );
    }

    /// A connection that stays open but silent ends the stream with an error instead of
    /// hanging the caller.
    #[tokio::test]
    async fn a_silent_stream_ends_with_an_error() {
        let l = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let base = format!("http://{}", l.local_addr().unwrap());
        let held = tokio::spawn(async move {
            let (mut s, _) = l.accept().await.unwrap();
            let mut chunk = [0u8; 4096];
            let _ = s.read(&mut chunk).await.unwrap();
            s.write_all(b"HTTP/1.1 200 OK\r\ncontent-type: text/event-stream\r\n\r\ndata: 1\n\n")
                .await
                .unwrap();
            tokio::time::sleep(Duration::from_secs(5)).await;
        });
        let resp = reqwest::get(&base).await.unwrap();
        let mut events = sse_stream(resp, Duration::from_millis(200));
        assert_eq!(events.next().await.unwrap().unwrap().data, "1");
        let err = events.next().await.unwrap().unwrap_err();
        assert!(format!("{err}").contains("sent nothing"), "{err}");
        assert!(events.next().await.is_none());
        held.abort();
    }
}
