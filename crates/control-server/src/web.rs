//! The web API (port 9000): JSON routes, SSE, the static frontend and the viewer
//! WebSocket.

use std::convert::Infallible;
use std::time::Duration;

use axum::{
    Json, Router,
    extract::{
        ConnectInfo, DefaultBodyLimit, Multipart, Path as AxPath, Query, State,
        ws::WebSocketUpgrade,
    },
    http::{HeaderMap, StatusCode, header},
    response::sse::{Event, KeepAlive, Sse},
    response::{IntoResponse, Response},
    routing::{get, post, put},
};
use base64::Engine;
use base64::engine::general_purpose::STANDARD as B64;
use futures::stream::{Stream, StreamExt};
use serde::Deserialize;
use serde_json::json;
use tokio_stream::wrappers::BroadcastStream;
use tower_http::services::{ServeDir, ServeFile};
use tower_http::set_header::SetResponseHeader;
use tower_http::trace::TraceLayer;

/// Old addresses of the app's pages: they go to the home page.
async fn home() -> axum::response::Redirect {
    axum::response::Redirect::permanent("/")
}

/// 404 hint when no frontend dir resolves anywhere (image install missing AND no dev
/// build) — the API stays up so this only ever surfaces in a broken/dev environment.
async fn missing_frontend() -> Response {
    (
        StatusCode::NOT_FOUND,
        format!(
            "frontend not installed: expected {}/static (image) or frontend/build/client \
             (dev; run `bun run build` in frontend/)",
            crate::assets::INSTALL_DIR
        ),
    )
        .into_response()
}
use wire::{AppConfigRedacted, ConfigPutResponse, ControlState, Operation};

use crate::app::App;
use crate::config;
use crate::files;
use crate::jobs;

pub fn router(app: App) -> Router {
    let routes = Router::new()
        .route("/events", get(events))
        .route("/api/state", get(state_get))
        .route("/api/stats", get(stats_get))
        .route("/api/activate", post(activate))
        // The browser viewer: one WebSocket per monitor window of the web app (see `crate::webviewer`).
        .route("/api/viewer", get(viewer_ws))
        // A file dropped on a clone's screen in the web app, into the selected clone's home. Streamed, so the
        // 64MB cap below does not apply.
        .route(
            "/api/viewer/upload",
            post(crate::webviewer::upload).layer(DefaultBodyLimit::disable()),
        )
        .route("/api/board", put(board_put))
        .route("/api/tickets/order", put(ticket_order_put))
        // Which clones the operator has silenced. A browser-notification filter, stored here so
        // one mute covers every tab and the phone.
        .route("/api/clones/muted", put(muted_put))
        .route("/api/clone", post(clone))
        .route("/api/fork", post(fork))
        .route("/api/hosts/:id/rebase", post(rebase))
        .route("/api/layout/claim", post(layout_claim))
        .route("/api/delete", post(delete))
        .route("/api/notes/:id", get(notes_get).put(notes_save))
        .route("/api/upload", post(upload))
        .route("/api/linear/upload-relay", post(linear_upload_relay))
        .route("/api/linear/asset", get(linear_asset))
        .route("/uploads/:file", get(uploads_serve))
        // Distilled clone transcripts, kept after the clone is gone (see `crate::ledger`). Both
        // run the read server-side, so a caller gets matches back instead of a corpus.
        .route("/api/ledger/search", get(ledger_search))
        .route("/api/ledger/read", get(ledger_read))
        .route("/api/config", get(config_get).put(config_put))
        .route("/api/config/test", post(config_test))
        .route("/api/setup/env", get(setup_env))
        .route("/api/server/version", get(server_version))
        .route("/api/server/update", post(server_update))
        .route("/api/server/restart", post(server_restart))
        .route("/api/images/prebuild", post(images_prebuild))
        .route("/api/chat/:id", get(chat_get).post(chat_send))
        .route("/api/chat/:id/events", get(chat_events))
        .route("/api/chat/:id/abort", post(chat_abort))
        .route("/api/chat/:id/schedule", post(chat_schedule))
        .route(
            "/api/chat/:id/schedule/:sid",
            axum::routing::delete(chat_schedule_cancel),
        )
        .route("/api/hosts/:id/name", put(rename_clone))
        .route("/api/hosts/:id/archive", post(archive))
        .route("/api/hosts/:id/unarchive", post(unarchive))
        .route("/api/hosts/:id/mcp", post(clone_mcp))
        .route("/api/hosts/:id/exec", post(clone_exec))
        .route("/api/hosts/:id/screenshot.jpg", get(screenshot_jpg))
        // A clone's live agent sessions, their transcripts, and text into one (see
        // `crate::sessions`).
        .route("/api/hosts/:id/sessions", get(crate::sessions::list))
        .route("/api/hosts/:id/sessions/:sid", get(crate::sessions::detail))
        .route("/api/hosts/:id/sessions/:sid/events", get(crate::sessions::events))
        .route("/api/hosts/:id/sessions/:sid/message", post(crate::sessions::message))
        .route("/api/hosts/:id/sessions/:sid/keys", post(crate::sessions::keys))
        // The watch: a small fleet summary and its stream, plus mark seen and one-clone mute,
        // neither of which changes what the desk shows (see `crate::watch`).
        .route("/api/watch", get(crate::watch::get))
        .route("/api/watch/events", get(crate::watch::events))
        .route("/api/hosts/:id/seen", post(crate::watch::seen))
        .route("/api/clones/:id/mute", post(crate::watch::mute))
        // Talk: a Gemini Live token locked to one session's context, and the call's read tools
        // (see `crate::voice`).
        .route("/api/voice/session", post(crate::voice::session))
        .route("/api/voice/read", post(crate::voice::read))
        .route("/api/voice/events", get(crate::voice::events))
        .route("/api/self", get(clone_self))
        // Claude + Codex accounts. The server owns each account's OAuth refresh lifecycle and
        // pushes only short-lived access tokens into clones; these twelve are symmetric across
        // the two providers. Account POOLS are not edited here — they live in `config.json`
        // (`cloneGroups`/`codexGroups`) and are saved wholesale through `PUT /api/config`.
        // Sign in here instead of in a clone: begin hands back a URL, complete takes the
        // callback URL the browser landed on. See `crate::oauth`.
        .route("/api/login/begin", post(login_begin))
        .route("/api/login/complete", post(login_complete))
        .route("/api/claude/refresh", post(claude_refresh))
        .route("/api/claude/swap", post(claude_swap))
        .route("/api/claude/delete", post(claude_delete))
        .route("/api/claude/rotate", post(claude_rotate))
        // An account's usage resets: list them live, and use one by id.
        .route("/api/claude/resets", get(claude_resets))
        .route("/api/claude/resets/use", post(claude_reset_use))
        .route("/api/codex/resets", get(codex_resets))
        .route("/api/codex/resets/use", post(codex_reset_use))
        .route("/api/codex/refresh", post(codex_refresh))
        .route("/api/codex/swap", post(codex_swap))
        .route("/api/codex/delete", post(codex_delete))
        .route("/api/codex/rotate", post(codex_rotate));

    // Frontend from the filesystem: the image's /usr/local/share/rmng/static, else the
    // repo dev build (see `assets::static_dir`). No override: the old `static_dir` config
    // (dev hot-reload without a rebuild) is gone with the Advanced pane.
    let dir = crate::assets::static_dir();
    let routes = match dir {
        Some(dir) => {
            // The build writes a `.br` and a `.gz` beside each large file
            // (`frontend/scripts/compress.ts`); a browser that accepts one gets it.
            let index = ServeFile::new(dir.join("index.html"))
                .precompressed_br()
                .precompressed_gzip();
            // Pages are checked with the server on each load, so an open always gets the newest
            // build (the installed app depends on it, see `frontend/app/desk/pwa.ts`). The
            // code files they name change their names with each build, so they keep the
            // browser's usual caching.
            let files = ServeDir::new(&dir)
                .precompressed_br()
                .precompressed_gzip()
                .fallback(index);
            // `/` is a small page that holds the app (`/app`) in a frame and keeps the
            // fullscreen, so a new build reloads only the frame (`frontend/public/shell.html`)
            let shell = SetResponseHeader::overriding(
                ServeFile::new(dir.join("shell.html")),
                header::CACHE_CONTROL,
                header::HeaderValue::from_static("no-cache"),
            );
            routes
                .route_service("/", shell)
                .route("/ng", get(home))
                .route("/ng/", get(home))
                .route("/ng/*rest", get(home))
                .route("/viewer", get(home))
                .fallback_service(SetResponseHeader::overriding(
                    files,
                    header::CACHE_CONTROL,
                    |res: &Response<_>| {
                        res.headers()
                            .get(header::CONTENT_TYPE)
                            .is_some_and(|t| t.as_bytes().starts_with(b"text/html"))
                            .then(|| header::HeaderValue::from_static("no-cache"))
                    },
                ))
        }
        None => {
            tracing::warn!(
                "no frontend found ({}/static or the dev build) — web UI disabled, API still up",
                crate::assets::INSTALL_DIR
            );
            routes.fallback(missing_frontend)
        }
    };

    // 64MB body cap (axum defaults to 2MB): the multipart routes carry full-resolution
    // clone screenshots and note uploads. LAN-only service; JSON routes are unaffected in
    // practice.
    routes
        .layer(DefaultBodyLimit::max(64 * 1024 * 1024))
        .layer(TraceLayer::new_for_http())
        .with_state(app)
}

pub async fn serve(app: App) -> anyhow::Result<()> {
    let port = wire::PORT_WEB;
    let router = router(app);
    let addr = format!("0.0.0.0:{port}");
    let listener = tokio::net::TcpListener::bind(&addr).await?;
    use_bbr(&listener);
    small_send_queue(&listener);
    tracing::info!("web API + SSE + static + viewer on http://{addr}");
    // `with_connect_info` is what puts the peer address in reach of a handler, and
    // [`caller_clone`] needs it: a clone's address on the rmng bridge is the one thing about
    // the caller that Docker assigns and nothing inside the clone can restate.
    // No Nagle: the end of a video frame and a small message (cursor, clipboard offer) would
    // otherwise wait up to one round trip for the browser's acknowledgement.
    axum::serve(
        listener,
        router.into_make_service_with_connect_info::<std::net::SocketAddr>(),
    )
    .tcp_nodelay(true)
    .await?;
    Ok(())
}

/// BBR congestion control for the web port when the kernel has it loaded (`tcp_bbr`), else the
/// kernel's default. CUBIC cuts its rate hard at each random loss (Wi-Fi, a phone) and fills
/// the buffers on the path, which delays the viewer's video. Accepted sockets take the
/// listener's algorithm. Logs the one in use.
///
/// Only a loaded one: asking for one that is not makes the kernel load its module on the host,
/// because the server runs privileged. Loading it is the host owner's decision.
fn use_bbr(listener: &tokio::net::TcpListener) {
    use nix::sys::socket::{getsockopt, setsockopt, sockopt::TcpCongestion};
    let available =
        std::fs::read_to_string("/proc/sys/net/ipv4/tcp_available_congestion_control")
            .unwrap_or_default();
    if available.split_whitespace().any(|a| a == "bbr") {
        if let Err(e) = setsockopt(listener, TcpCongestion, &"bbr".into()) {
            tracing::warn!("web port: setting TCP congestion control bbr: {e}");
        }
    }
    match getsockopt(listener, TcpCongestion) {
        Ok(a) => tracing::info!(
            "web port TCP congestion control: {} (available: {})",
            a.to_string_lossy().trim_end_matches('\0'),
            available.trim()
        ),
        Err(e) => tracing::warn!("web port TCP congestion control: {e}"),
    }
}

/// Unsent bytes a web-port socket may hold in the kernel before a write waits
/// (`TCP_NOTSENT_LOWAT`). Without a limit several MB of video can wait there, where nothing can
/// drop it or put a control message before it; with it, video waits in the viewer's queue
/// ([`crate::outbox`]) instead. Bytes sent and not yet acknowledged by TCP do not count.
const NOTSENT_LOWAT: libc::c_int = 128 * 1024;

/// Set [`NOTSENT_LOWAT`] on the listener: accepted sockets take its value. Core TCP, so no
/// kernel module is involved.
fn small_send_queue(listener: &impl std::os::fd::AsRawFd) {
    let value = NOTSENT_LOWAT;
    // SAFETY: a valid socket fd and a c_int option value of the size given.
    let r = unsafe {
        libc::setsockopt(
            listener.as_raw_fd(),
            libc::IPPROTO_TCP,
            libc::TCP_NOTSENT_LOWAT,
            (&value as *const libc::c_int).cast(),
            std::mem::size_of::<libc::c_int>() as libc::socklen_t,
        )
    };
    if r != 0 {
        tracing::warn!(
            "web port: TCP_NOTSENT_LOWAT: {}",
            std::io::Error::last_os_error()
        );
    }
}

/// `GET /events` — five multiplexed streams on one connection:
///   - the persisted `ControlState` as the default (unnamed) event → the client's
///     `onmessage`: full snapshot on connect, then one frame per change;
///   - the volatile per-clone CPU/RAM map as a named `stats` event → the client's
///     `addEventListener("stats")`: latest snapshot on connect, then one per poll tick;
///   - CT-wide CPU/RAM/disk as a named `lxcStats` event;
///   - the server's build id as a named `version` event, once per connection;
///   - a named `ping` event every 5s (an observable heartbeat the client's reconnect
///     watchdog measures).
///
/// Stats and LXC stats ride separate SSE-only buses ([`crate::monitor::StatsBus`],
/// [`crate::monitor::LxcStatsBus`]) so they never enter `ControlState` / `state.json`
/// (which persists on every mutation). Plus a 20s low-level keep-alive comment.
async fn events(State(app): State<App>) -> Sse<impl Stream<Item = Result<Event, Infallible>>> {
    let (snapshot, rx) = app.store.subscribe();
    let state_initial = futures::stream::once(async move { Ok(Event::default().data(snapshot)) });
    let state_updates = BroadcastStream::new(rx).filter_map(|r| async move {
        match r {
            Ok(json) => Some(Ok(Event::default().data(json))),
            Err(_) => None, // lagged: next snapshot resyncs
        }
    });
    let state_stream = state_initial.chain(state_updates);

    let (stats_snapshot, stats_rx) = app.stats.subscribe();
    let stats_initial =
        futures::stream::once(
            async move { Ok(Event::default().event("stats").data(stats_snapshot)) },
        );
    let stats_updates = BroadcastStream::new(stats_rx).filter_map(|r| async move {
        match r {
            Ok(json) => Some(Ok(Event::default().event("stats").data(json))),
            Err(_) => None, // lagged: next tick resyncs
        }
    });
    let stats_stream = stats_initial.chain(stats_updates);

    let (lxc_snapshot, lxc_rx) = app.lxc_stats.subscribe();
    let lxc_initial =
        futures::stream::once(
            async move { Ok(Event::default().event("lxcStats").data(lxc_snapshot)) },
        );
    let lxc_updates = BroadcastStream::new(lxc_rx).filter_map(|r| async move {
        match r {
            Ok(json) => Some(Ok(Event::default().event("lxcStats").data(json))),
            Err(_) => None,
        }
    });
    let lxc_stream = lxc_initial.chain(lxc_updates);

    // Who the browser is talking to, sent once per connection. A page that sees this change
    // between connections is running a bundle from a server that no longer exists, so it
    // reloads itself. An upgrade drops every SSE connection, which is what makes one frame on
    // connect enough — there is no need to repeat it.
    let build_id = json!({ "buildId": app.build_id() }).to_string();
    let version_stream =
        futures::stream::once(async move { Ok(Event::default().event("version").data(build_id)) });

    Sse::new(futures::stream::select(
        state_stream,
        futures::stream::select(
            futures::stream::select(
                futures::stream::select(stats_stream, lxc_stream),
                version_stream,
            ),
            sse_heartbeat(),
        ),
    ))
    .keep_alive(
        KeepAlive::new()
            .interval(Duration::from_secs(20))
            .text("ping"),
    )
}

/// Observable heartbeat: a named `ping` event every [`SSE_PING_EVERY`]. Unlike the low-level keep-alive
/// *comment* (which `EventSource` swallows silently), the client can see this — so its
/// watchdog (`frontend/app/lib/liveEvents.ts`) can tell a wedged/half-open socket (pings stop
/// arriving → reconnect) apart from a merely idle stream (pings keep arriving → stay put).
/// First tick after one interval; each stream's initial snapshot already proves liveness on
/// connect. Short, so a page notices a dead connection (a sleep, a Wi-Fi drop) within seconds:
/// the client's `PING_MS` must match.
const SSE_PING_EVERY: Duration = Duration::from_secs(5);

fn sse_heartbeat() -> impl Stream<Item = Result<Event, Infallible>> {
    futures::stream::unfold((), |()| async {
        tokio::time::sleep(SSE_PING_EVERY).await;
        Some((
            Ok::<Event, Infallible>(Event::default().event("ping").data("{}")),
            (),
        ))
    })
}

/// `GET /api/state` — the current [`ControlState`] as a single-shot snapshot (the same
/// JSON as the first default `/events` frame). For one-off readers — the `rmng` CLI,
/// scripts — that shouldn't have to open an SSE stream to see the fleet.
async fn state_get(State(app): State<App>) -> Json<ControlState> {
    // Overlay the live daemon sessions: `store` persists rows, but connectedness
    // changes outside mutations (a Hello arrives anytime), so it is resolved here.
    let mut state = app.store.get();
    for h in &mut state.hosts {
        h.daemon_connected = app.media.is_connected(&h.id);
    }
    Json(state)
}

/// `GET /api/stats` — the current per-clone resource-usage snapshot, matching the first named
/// `stats` `/events` frame. Volatile by design: it is never persisted in [`ControlState`].
async fn stats_get(State(app): State<App>) -> Response {
    let (snapshot, _rx) = app.stats.subscribe();
    ([(header::CONTENT_TYPE, "application/json")], snapshot).into_response()
}

#[derive(Deserialize)]
struct ViewerQuery {
    monitor: u32,
    /// The window's random id, the same on each reconnect of that window.
    tab: Option<String>,
}

async fn viewer_ws(
    State(app): State<App>,
    Query(q): Query<ViewerQuery>,
    ws: WebSocketUpgrade,
) -> Response {
    // Clipboard bytes arrive in 64 KiB pieces; any message (a large paste into the terminal)
    // may still be up to the 32 MiB clipboard limit, in one frame (the default frame limit is
    // 16 MiB, and Chrome does not fragment).
    let cap = wire::socket::chunk::MAX_MESSAGE_BYTES;
    ws.max_message_size(cap)
        .max_frame_size(cap)
        .on_upgrade(move |socket| async move { crate::webviewer::serve(app, q.monitor, q.tab, socket) })
}

#[derive(Deserialize)]
struct ActivateReq {
    #[serde(default)]
    id: Option<String>,
}

async fn activate(State(app): State<App>, Json(req): Json<ActivateReq>) -> Json<ControlState> {
    // The viewer never follows an archived clone. Its container is stopped, so there is no
    // stream to show and nothing to deliver its input to, and the selection would leave the
    // viewer holding a still frame that looks live.
    //
    // The web app can still open an archived clone's chat and notes: that focus is the
    // browser's own, alongside an open ticket, and it never reaches this endpoint. So the
    // request keeps the selection where it was rather than failing, because the click that
    // produced it is a navigation, not a command.
    let req = match req.id.as_deref() {
        Some(id)
            if app
                .store
                .get()
                .hosts
                .iter()
                .any(|h| h.id == id && h.archived) =>
        {
            ActivateReq {
                id: app.store.get().selected,
            }
        }
        _ => req,
    };
    // Stamp "operator looked at this now" for both the clone being left and the one being
    // entered: each has just been on screen. The monitor reads these to suppress a later
    // working→idle notification for a clone whose output the operator already saw (see
    // `monitor::should_flag_unread`). The clone being left is the crucial one — after the
    // operator switches away, that timestamp is what marks its final output as already seen.
    let now = crate::clone_ops::now_ms();
    let previously_selected = app.store.get().selected;
    if let Some(prev) = previously_selected.as_deref() {
        app.views.mark(prev, now);
    }
    if let Some(id) = req.id.as_deref() {
        app.views.mark(id, now);
    }
    let state = app.store.mutate(|s| {
        // Selecting a clone acknowledges its prior working→not-working transition.
        if let Some(id) = req.id.as_deref() {
            if let Some(h) = s.hosts.iter_mut().find(|h| h.id == id) {
                h.unread = false;
            }
        }
        s.selected = req.id;
    });
    // The clone coming on screen takes the active layout now. It kept the monitors it was
    // last viewed with while the operator was elsewhere, so this is where a layout
    // activated in the meantime reaches it. Same-layout clones are unaffected: their session
    // holder drops a layout equal to the one it holds, and no window moves.
    if state.selected != previously_selected {
        if let Some(id) = state.selected.as_deref() {
            crate::mediaplane::apply_active_layout(&app, id);
        }
    }
    Json(state)
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct BoardPutReq {
    columns: Vec<wire::BoardColumn>,
}

/// Replace the board's columns wholesale. The frontend owns the layout rules (which clone
/// sits where, what a delete does with the leftovers) and sends the settled list, so there
/// is nothing to merge here.
///
/// A clone id may appear in more than one column only by a client bug; the board draws the
/// first occurrence and drops the rest, so this stores what it is given rather than
/// second-guessing it.
async fn board_put(State(app): State<App>, Json(req): Json<BoardPutReq>) -> Json<ControlState> {
    Json(app.store.mutate(|s| s.board_columns = req.columns))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct TicketOrderPutReq {
    ticket_ids: Vec<String>,
}

/// Replace the operator's ticket order wholesale. Same bargain as [`board_put`]: the client
/// owns the arrangement and sends the settled list, so there is nothing to merge here.
///
/// Ids are lowercased on the way in. The browser already compares them case-insensitively,
/// so mixed case would still draw correctly, but it would leave `state.json` holding a case
/// its only reader never looks at.
///
/// Ids for tickets that no longer exist are kept, not filtered. This server no longer knows
/// which tickets exist, and an entry that matches nothing costs one string.
async fn ticket_order_put(
    State(app): State<App>,
    Json(req): Json<TicketOrderPutReq>,
) -> Json<ControlState> {
    let order: Vec<String> = req.ticket_ids.iter().map(|id| id.to_lowercase()).collect();
    Json(app.store.mutate(|s| s.ticket_order = order))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct MutedPutReq {
    clone_ids: Vec<String>,
}

/// Replace the muted-clone set wholesale (`PUT /api/clones/muted`).
///
/// Muting is a browser-notification filter and nothing else: this server raises no
/// notifications, so it stores the set and reports it back over SSE. Every open tab and phone
/// then agrees on which clones are silent, which a per-browser store could not do.
///
/// Sorted and deduplicated, because the set has no order of its own and a client that sends one
/// twice should not make `state.json` churn. Ids for clones that no longer exist are kept, the
/// same bargain as [`ticket_order_put`]: an entry that matches nothing costs one string, and a
/// clone recreated under the same name is the one the operator muted anyway.
async fn muted_put(State(app): State<App>, Json(req): Json<MutedPutReq>) -> Json<ControlState> {
    let mut ids: Vec<String> = req
        .clone_ids
        .iter()
        .map(|id| id.trim().to_string())
        .filter(|id| !id.is_empty())
        .collect();
    ids.sort_unstable();
    ids.dedup();
    Json(app.store.mutate(|s| s.muted_clones = ids))
}

#[derive(Deserialize)]
struct RenameReq {
    /// The new name; empty takes the operator's name away.
    name: String,
}

/// The longest name a clone takes, in characters.
const CLONE_NAME_MAX: usize = 200;

/// Give `h` the operator's `name` (trimmed), or, empty, take it away: the clone is then named
/// as before, by its ticket's title or its id. The hostname (`id`) never changes.
fn apply_clone_name(h: &mut wire::RmngClone, name: &str) {
    let name = name.trim();
    if name.is_empty() {
        h.display_name = None;
        h.named = false;
    } else {
        h.display_name = Some(name.to_string());
        h.named = true;
    }
}

/// `PUT /api/hosts/:id/name` — the clone's display name, the operator's own. Unknown clone →
/// 404; a name over [`CLONE_NAME_MAX`] characters → 400.
async fn rename_clone(
    State(app): State<App>,
    AxPath(id): AxPath<String>,
    Json(req): Json<RenameReq>,
) -> Result<Json<ControlState>, (StatusCode, String)> {
    if req.name.trim().chars().count() > CLONE_NAME_MAX {
        return Err((
            StatusCode::BAD_REQUEST,
            format!("a clone's name is at most {CLONE_NAME_MAX} characters"),
        ));
    }
    clone_by_id(&app, &id).ok_or((StatusCode::NOT_FOUND, format!("no clone '{id}'")))?;
    Ok(Json(app.store.mutate(|s| {
        if let Some(h) = s.hosts.iter_mut().find(|h| h.id == id) {
            apply_clone_name(h, &req.name);
        }
    })))
}

// --- desktop proxy + exec (the `rmng desktop` / `rmng exec` backends) -------

/// `POST /api/hosts/:id/mcp` — proxy a desktop/window tool call to the clone's daemon MCP
/// (`:9004`). Body is [`wire::McpCallRequest`]; the response is the daemon's `content`
/// array. Unknown clone → 404; daemon unreachable / JSON-RPC error → 502. The daemon MCP
/// stays the single source of truth for the desktop tool schema — this handler is a thin
/// pass-through (`proxy_to_daemon`).
async fn clone_mcp(
    State(app): State<App>,
    AxPath(id): AxPath<String>,
    Json(req): Json<wire::McpCallRequest>,
) -> Result<Json<serde_json::Value>, (StatusCode, String)> {
    let host = clone_by_id(&app, &id).ok_or((StatusCode::NOT_FOUND, format!("no clone '{id}'")))?;
    // Headless clones have no desktop: `gnome-headless.service` and the capture daemon are
    // disabled at create time, so there is no MCP on :9004 to dial. Short-circuit with a clear
    // reason rather than letting `proxy_to_daemon` surface a bare "connection refused" 502 that
    // reads like a transient outage. Checked before `archived`: unarchiving would not give it a
    // desktop, so headlessness is the more actionable message.
    if host.headless {
        return Err((
            StatusCode::CONFLICT,
            format!(
                "clone '{id}' is headless (no desktop) — `rmng desktop` does not apply; \
                 use `rmng exec`/`rmng ssh` or the viewer's terminal instead"
            ),
        ));
    }
    if host.archived {
        return Err((
            StatusCode::CONFLICT,
            format!("clone '{id}' is archived; unarchive it first"),
        ));
    }
    let content = proxy_to_daemon(&app, &host, &req.tool, &req.args)
        .await
        .map_err(|e| (StatusCode::BAD_GATEWAY, e))?;
    Ok(Json(content))
}

#[derive(Deserialize)]
struct ScreenshotQuery {
    #[serde(default)]
    monitor: Option<u32>,
    #[serde(default)]
    w: Option<u32>,
    #[serde(default)]
    h: Option<u32>,
}

/// The largest even size inside `w`x`h` with the aspect ratio of a `nw`x`nh` monitor, never
/// above the monitor's own size. The daemon's `resolution` limits each axis on its own and so
/// stretches the picture, which is why the box is fitted here.
fn fit_box(nw: u32, nh: u32, w: u32, h: u32) -> (u32, u32) {
    let even = |v: u64| ((v as u32) & !1).max(2);
    if nw == 0 || nh == 0 {
        return (even(w as u64), even(h as u64));
    }
    let (nw, nh, w, h) = (nw as u64, nh as u64, w as u64, h as u64);
    // `a * b / c`, rounded half up, in integers so 229.5 is not read as 229.4999.
    let scaled = |a: u64, b: u64, c: u64| (2 * a * b + c) / (2 * c);
    if w * nh <= h * nw {
        let w = w.min(nw);
        (even(w), even(scaled(nh, w, nw)))
    } else {
        let h = h.min(nh);
        (even(scaled(nw, h, nh)), even(h))
    }
}

/// The id and native size of monitor `monitor` from the daemon's `list_monitors` reply: the one
/// with that id, else the one at that index.
fn monitor_size(content: &serde_json::Value, monitor: u32) -> Option<(u32, u32, u32)> {
    let text = content.as_array()?.iter().find_map(|c| c["text"].as_str())?;
    let list: Vec<serde_json::Value> = serde_json::from_str(text).ok()?;
    let m = list
        .iter()
        .find(|m| m["id"].as_u64() == Some(monitor as u64))
        .or_else(|| list.get(monitor as usize))?;
    let dim = |k: &str, fallback: &str| {
        m[k].as_u64().or_else(|| m[fallback].as_u64()).map(|v| v as u32)
    };
    // The daemon's `screenshot` finds a monitor by id, so a monitor found by its place in the
    // list is asked for by its own id.
    let id = m["id"].as_u64().map_or(monitor, |v| v as u32);
    Some((id, dim("native_width", "width")?, dim("native_height", "height")?))
}

/// `GET /api/hosts/:id/screenshot.jpg?monitor=0&w=456&h=456`: one monitor as a JPEG, scaled to
/// fit the `w`x`h` box with its aspect ratio kept (each defaults to the monitor's own size).
/// Wraps the daemon MCP `screenshot` tool, so the codes are [`clone_mcp`]'s.
async fn screenshot_jpg(
    State(app): State<App>,
    AxPath(id): AxPath<String>,
    Query(q): Query<ScreenshotQuery>,
) -> Result<Response, (StatusCode, String)> {
    let host = clone_by_id(&app, &id).ok_or((StatusCode::NOT_FOUND, format!("no clone '{id}'")))?;
    if host.headless {
        return Err((StatusCode::CONFLICT, format!("clone '{id}' is headless (no desktop)")));
    }
    if host.archived {
        return Err((
            StatusCode::CONFLICT,
            format!("clone '{id}' is archived; unarchive it first"),
        ));
    }
    let monitor = q.monitor.unwrap_or(0);
    let monitors = proxy_to_daemon(&app, &host, "list_monitors", &json!({}))
        .await
        .map_err(|e| (StatusCode::BAD_GATEWAY, e))?;
    let (id_on_daemon, nw, nh) = monitor_size(&monitors, monitor)
        .ok_or((StatusCode::NOT_FOUND, format!("clone '{id}' has no monitor {monitor}")))?;
    let (w, h) = fit_box(nw, nh, q.w.unwrap_or(nw), q.h.unwrap_or(nh));
    let args = json!({ "monitor": id_on_daemon, "resolution": format!("{w}x{h}") });
    let content = proxy_to_daemon(&app, &host, "screenshot", &args)
        .await
        .map_err(|e| (StatusCode::BAD_GATEWAY, e))?;
    let data = content
        .as_array()
        .and_then(|c| c.iter().find_map(|b| b["data"].as_str()))
        .ok_or((StatusCode::BAD_GATEWAY, "the screenshot reply carried no image".to_string()))?;
    let jpeg = B64
        .decode(data)
        .map_err(|e| (StatusCode::BAD_GATEWAY, format!("decoding the screenshot: {e}")))?;
    Ok((
        [
            (header::CONTENT_TYPE, "image/jpeg"),
            (header::CACHE_CONTROL, "no-store"),
        ],
        jpeg,
    )
        .into_response())
}

/// Proxy a desktop/window `tools/call` to a clone's clone-daemon MCP (dialed by container
/// name via Docker DNS — `App::dial_clone`) and return its `result.content`. Moved here from
/// `mcp.rs` when the global MCP was retired; behavior is unchanged.
async fn proxy_to_daemon(
    app: &App,
    host: &wire::RmngClone,
    name: &str,
    args: &serde_json::Value,
) -> Result<serde_json::Value, String> {
    let port = wire::PORT_DAEMON_MCP;
    let url = format!("http://{}:{port}/", app.dial_clone(host).await);
    let req = json!({ "jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": { "name": name, "arguments": args } });
    let resp = app
        .http
        .post(&url)
        .json(&req)
        .send()
        .await
        .map_err(|e| format!("clone-daemon MCP unreachable at {url}: {e}"))?;
    let body: serde_json::Value = resp
        .json()
        .await
        .map_err(|e| format!("decoding clone-daemon MCP reply: {e}"))?;
    if let Some(err) = body.get("error") {
        return Err(format!("clone-daemon MCP error: {err}"));
    }
    body.get("result")
        .and_then(|r| r.get("content"))
        .cloned()
        .ok_or_else(|| "clone-daemon MCP result missing content".to_string())
}

/// The clone's desktop/agent user (uid `1000`, name `rmng`) — the owner of the `systemd --user`
/// graphical session. `rmng exec` seeds its env from that session so GUI apps and the in-clone
/// `claude` CLI just work.
const DESKTOP_UID: &str = "1000";
const DESKTOP_USER: &str = "rmng";

fn is_desktop_user(user: &str) -> bool {
    user == DESKTOP_UID || user == DESKTOP_USER
}

/// Parse `systemctl show-environment` output into `KEY=VAL` env entries, keeping only lines whose
/// key is a valid environment-variable name (skips blanks / any stray non-assignment lines). The
/// value is passed through verbatim — everything after the first `=` — so entries like
/// `DBUS_SESSION_BUS_ADDRESS=unix:path=/run/user/1000/bus` survive intact.
fn parse_env_lines(s: &str) -> Vec<String> {
    s.lines()
        .filter_map(|line| {
            let (k, v) = line.split_once('=')?;
            let named = !k.is_empty()
                && k.starts_with(|c: char| c.is_ascii_alphabetic() || c == '_')
                && k.chars().all(|c| c.is_ascii_alphanumeric() || c == '_');
            named.then(|| format!("{k}={}", unquote_shell_value(v)))
        })
        .collect()
}

/// One value as `systemctl show-environment` prints it, with systemd's shell quoting undone.
///
/// It prints through systemd's `shell_maybe_quote`, so a value carrying a bracket, a space, a
/// quote, a dollar or a control byte comes back as `$'...'` with C escapes inside. Taking that
/// verbatim put the quoting INTO the value: a clone whose session held
/// `ANTHROPIC_MODEL=opus[1m]` handed every `rmng clone exec` `$'opus[1m]'`, and Claude Code
/// refused to start against a model by that name.
///
/// The escape set is what systemd's own output was measured to produce, not what the shell
/// grammar allows: `it's` comes back `$'it\'s'`, `back\slash` as `$'back\\slash'`, a tab as
/// `\t`, BEL as `\a`, byte 1 as `\001`, and `café` is not quoted at all. Octal and hex escapes
/// yield a BYTE, so this decodes into bytes and reads UTF-8 back out of them: `\303\251` is one
/// `é`, never two characters of mojibake.
fn unquote_shell_value(v: &str) -> String {
    let Some(inner) = v
        .strip_prefix("$'")
        .and_then(|rest| rest.strip_suffix('\''))
    else {
        return v.to_string();
    };
    let src = inner.as_bytes();
    let mut out: Vec<u8> = Vec::with_capacity(src.len());
    let mut i = 0;
    while i < src.len() {
        if src[i] != b'\\' {
            out.push(src[i]);
            i += 1;
            continue;
        }
        i += 1;
        let Some(&c) = src.get(i) else {
            // A trailing backslash is not an escape of anything. Keep it.
            out.push(b'\\');
            break;
        };
        i += 1;
        match c {
            b'a' => out.push(0x07),
            b'b' => out.push(0x08),
            b'f' => out.push(0x0c),
            b'n' => out.push(b'\n'),
            b'r' => out.push(b'\r'),
            b't' => out.push(b'\t'),
            b'v' => out.push(0x0b),
            b'x' => {
                let end = (i + 2).min(src.len());
                let digits = &src[i..end];
                let take = digits.iter().take_while(|b| b.is_ascii_hexdigit()).count();
                match take {
                    0 => out.push(b'x'),
                    n => {
                        let hex = std::str::from_utf8(&src[i..i + n]).unwrap_or_default();
                        out.push(u8::from_str_radix(hex, 16).unwrap_or(b'?'));
                        i += n;
                    }
                }
            }
            b'0'..=b'7' => {
                // Up to three octal digits, counting the one already taken.
                let end = (i + 2).min(src.len());
                let more = src[i..end]
                    .iter()
                    .take_while(|b| (b'0'..=b'7').contains(b))
                    .count();
                let oct = std::str::from_utf8(&src[i - 1..i + more]).unwrap_or_default();
                out.push(u8::from_str_radix(oct, 8).unwrap_or(b'?'));
                i += more;
            }
            // `\\`, `\'`, `\"`, and anything else: the character itself.
            other => out.push(other),
        }
    }
    String::from_utf8_lossy(&out).into_owned()
}

/// Merge caller `overrides` (`KEY=VAL`) over a `base` env, caller-wins: any base entry whose key a
/// caller entry also sets is dropped, then the overrides are appended.
fn merge_env(base: &mut Vec<String>, overrides: &[String]) {
    let keys: std::collections::HashSet<&str> = overrides
        .iter()
        .filter_map(|e| e.split_once('=').map(|(k, _)| k))
        .collect();
    base.retain(|e| {
        e.split_once('=')
            .map(|(k, _)| !keys.contains(k))
            .unwrap_or(true)
    });
    base.extend(overrides.iter().cloned());
}

/// The clone's live desktop-session environment, read from its `systemd --user` manager
/// (`systemctl --user show-environment`): `WAYLAND_DISPLAY`, `DISPLAY`, `XAUTHORITY`,
/// `XDG_RUNTIME_DIR`, `DBUS_SESSION_BUS_ADDRESS`, the session `PATH` (with `~/.local/bin`), plus the
/// agent/control vars the manager imports from `/etc/environment` (via the `environment.d` →
/// `/etc/environment` symlink). A bare `docker exec` inherits none of this — it gets only the
/// container's `Config.Env`, since nothing on that path runs PAM — so `clone_exec` and the
/// `termplane` tmux execs seed the exec env with it for the desktop user.
///
/// This works on a **headless** clone too: the user manager runs there (linger), it just carries no
/// compositor vars (`WAYLAND_DISPLAY`/`DISPLAY`/`XAUTHORITY`). Everything from `/etc/environment` is
/// present either way. Returns `KEY=VAL` entries, or empty (with a debug log) when the user manager
/// isn't reachable yet — a still-booting clone — in which case the exec simply runs without the
/// session env.
///
/// Whatever the manager reports is the result: gen-2 images carry no stale container
/// `Config.Env`, so nothing needs cancelling on top of the session env.
pub(crate) async fn desktop_session_env(app: &App, clone_id: &str) -> Vec<String> {
    // `show-environment` talks to the per-user bus, which needs XDG_RUNTIME_DIR; the agent user's
    // runtime dir is the fixed `/run/user/<uid>`.
    let cmd = [
        "systemctl".to_string(),
        "--user".to_string(),
        "show-environment".to_string(),
    ];
    let runtime = format!("XDG_RUNTIME_DIR=/run/user/{DESKTOP_UID}");

    match app
        .docker
        .exec_capture(clone_id, &cmd, DESKTOP_UID, None, &[runtime], None)
        .await
    {
        Ok(r) if r.exit_code == 0 => parse_env_lines(&r.stdout),
        Ok(r) => {
            tracing::debug!(
                clone = clone_id,
                code = r.exit_code,
                "show-environment unavailable: {}",
                r.stderr.trim()
            );
            Vec::new()
        }
        Err(e) => {
            tracing::debug!(clone = clone_id, "show-environment exec failed: {e}");
            Vec::new()
        }
    }
}

/// `POST /api/hosts/:id/exec` — run a single non-interactive command inside the clone via
/// docker exec (`rmng exec`). Body is [`wire::ExecRequest`]; returns [`wire::ExecResult`]
/// (exit code + captured stdout/stderr). Empty argv → 400; unknown clone → 404; a bad
/// stdin payload → 400; a daemon/exec failure (e.g. container not running) → 502. Defaults
/// the run-as user to uid `1000` (the clone's agent user) when unset.
async fn clone_exec(
    State(app): State<App>,
    AxPath(id): AxPath<String>,
    Json(req): Json<wire::ExecRequest>,
) -> Result<Json<wire::ExecResult>, (StatusCode, String)> {
    if req.cmd.is_empty() {
        return Err((StatusCode::BAD_REQUEST, "cmd must not be empty".into()));
    }
    let host = clone_by_id(&app, &id).ok_or((StatusCode::NOT_FOUND, format!("no clone '{id}'")))?;
    if host.archived {
        return Err((
            StatusCode::CONFLICT,
            format!("clone '{id}' is archived; unarchive it first"),
        ));
    }
    let stdin = match &req.stdin_b64 {
        Some(b64) => Some(
            B64.decode(b64)
                .map_err(|e| (StatusCode::BAD_REQUEST, format!("invalid stdinB64: {e}")))?,
        ),
        None => None,
    };
    let user = req.user.clone().unwrap_or_else(|| DESKTOP_UID.to_string());
    // For the desktop agent user, seed the exec env from the clone's live `systemd --user` session
    // so GUI apps and the in-clone `claude` CLI just work (WAYLAND_DISPLAY, DISPLAY, XDG_RUNTIME_DIR,
    // DBUS, the session PATH, agent vars) — a bare docker exec inherits none of it. The caller's
    // explicit `env` always wins on a key clash. Other run-as users get only what they pass (their
    // session, if any, is not the desktop one).
    let env = if is_desktop_user(&user) {
        let mut base = desktop_session_env(&app, &host.id).await;
        merge_env(&mut base, &req.env);
        base
    } else {
        req.env.clone()
    };
    // Fire-and-forget: launch detached and return at once (no capture, no wait). Any `stdin_b64` is
    // ignored — there is nothing attached to feed it to. Exit code is reported as 0 = "spawned".
    if req.detach {
        app.docker
            .exec_detached(&host.id, &req.cmd, &user, req.workdir.as_deref(), &env)
            .await
            .map_err(|e| (StatusCode::BAD_GATEWAY, e.to_string()))?;
        return Ok(Json(wire::ExecResult {
            exit_code: 0,
            stdout: String::new(),
            stderr: String::new(),
        }));
    }
    let result = app
        .docker
        .exec_capture(
            &host.id,
            &req.cmd,
            &user,
            req.workdir.as_deref(),
            &env,
            stdin.as_deref(),
        )
        .await
        .map_err(|e| (StatusCode::BAD_GATEWAY, e.to_string()))?;
    Ok(Json(result))
}

/// The managed clone reachable at `ip` on the rmng bridge, when exactly one is.
///
/// `local_ip` is refreshed from a Docker inspect on every monitor tick (4 s), so a recreated
/// container's new address is current within one tick. Two rows claiming one address means the
/// map is mid-refresh and no answer is trustworthy, so that yields `None` rather than a guess.
fn clone_at_ip(app: &App, ip: std::net::IpAddr) -> Option<String> {
    let ip = ip.to_canonical(); // an IPv4 peer on a dual-stack listener arrives as ::ffff:a.b.c.d
    let mut hit = None;
    for h in app.store.get().hosts.iter().filter(|h| h.managed) {
        if h.local_ip.as_deref().and_then(|s| s.parse().ok()) != Some(ip) {
            continue;
        }
        if hit.is_some() {
            return None;
        }
        hit = Some(h.id.clone());
    }
    hit
}

/// Which clone is calling: its address first, then the two identity headers `control-client`
/// sends.
///
/// **The peer address decides.** A clone reaches the server over the rmng bridge, container to
/// container, so the address on the connection is the one Docker gave that container. Nothing
/// running inside the clone chooses it, nothing can inherit it from an image, and it cannot go
/// stale, which is what separates it from everything else the caller could say about itself.
///
/// The headers are the fallback for a caller whose address does not name a clone: the fleet CLI
/// run on the operator's box against a remote server, a request through a proxy, dev mode.
/// `X-RMNG-Proxy-Key` says whether the caller is inside the fleet at all, being present in a
/// clone's environment and absent on a laptop, and `X-RMNG-Clone` carries the caller's container
/// hostname, which is the clone id. Between those two the hostname wins.
///
/// The key alone was wrong for a fleet's worth of clones: it travels through `/etc/environment`
/// into the lingering user manager and then into every session child, a committed image bakes
/// the source clone's copy, and a process keeps its launch environment for life. Seven clones on
/// the production fleet ran their whole desktop session (terminals, editors, agents) under the
/// identity of the clone their image was committed from.
fn caller_clone(app: &App, headers: &HeaderMap, peer: Option<std::net::IpAddr>) -> Option<String> {
    if let Some(id) = peer.and_then(|ip| clone_at_ip(app, ip)) {
        return Some(id);
    }
    let header = |name| {
        headers
            .get(name)
            .and_then(|v| v.to_str().ok())
            .map(str::trim)
    };
    let by_key = app
        .clone_keys
        .clone_for_token(header("x-rmng-proxy-key").filter(|k| !k.is_empty())?);
    let by_host = header("x-rmng-clone")
        .filter(|h| !h.is_empty())
        .filter(|h| {
            app.store
                .get()
                .hosts
                .iter()
                .any(|c| c.id == *h && c.managed)
        })
        .map(str::to_string);
    match (by_host, by_key) {
        (Some(host), Some(key)) if host != key => {
            tracing::warn!(
                "clone {host} presented {key}'s identity key, so the hostname decides. Its \
                 /etc/environment was inherited from a committed image; the clone heals on its \
                 next container restart"
            );
            Some(host)
        }
        (Some(host), _) => Some(host),
        (None, by_key) => by_key,
    }
}

/// `GET /api/self` — the clone record of whoever is calling.
///
/// Identity is [`caller_clone`]: the address the request arrived on, and the headers only when
/// that address names no clone. A caller the server cannot place is not inside a clone, which is
/// a 404 rather than an error: it is a legitimate answer for the operator laptop.
///
/// `ConnectInfo` is optional so the handler still answers under a test server built without it.
async fn clone_self(
    State(app): State<App>,
    peer: Option<ConnectInfo<std::net::SocketAddr>>,
    headers: HeaderMap,
) -> Result<Json<wire::RmngClone>, (StatusCode, String)> {
    let id = caller_clone(&app, &headers, peer.map(|p| p.0.ip())).ok_or((
        StatusCode::NOT_FOUND,
        "not running inside a managed clone".to_string(),
    ))?;
    clone_by_id(&app, &id)
        .map(Json)
        .ok_or((StatusCode::NOT_FOUND, format!("no clone '{id}'")))
}

/// Repoint any clone bound to a pool that this config save deleted.
///
/// A clone's pool binding is its clone-level `group` (+ per-side stickies). When the pool is
/// gone, all three are meaningless: the rotator skips unknown groups, so the clone is frozen
/// on its last account forever. `auto` is the honest replacement — the clone keeps working and
/// rejoins normal rotation across every imported account — and it is what the operator would
/// get had they never named a pool.
///
/// Deliberately NOT a reconciler pass: doing it here means it happens the instant the pool is
/// deleted, and only for pools that actually disappeared in THIS save. A periodic sweep would
/// also "heal" a clone whose pool is merely absent because config failed to load.
fn heal_dangling_pool_bindings(app: &App, old: &wire::AppConfig, merged: &wire::AppConfig) {
    let gone: Vec<String> = old
        .groups
        .iter()
        .filter(|b| !merged.groups.iter().any(|a| a.name == b.name))
        .map(|b| b.name.clone())
        .collect();
    if gone.is_empty() {
        return;
    }
    let mut healed: Vec<(String, String)> = Vec::new();
    app.store.mutate(|s| {
        for h in s.hosts.iter_mut() {
            if h.group.clone().is_some_and(|g| gone.contains(&g)) {
                let g = h.group.take().unwrap();
                // Only a side that was actually drawing from the pool rejoins `auto`;
                // a side pinned to an explicit email keeps its pin (operator's choice).
                if h.claude_group.is_some() {
                    h.claude_group = None;
                    h.claude_selection = Some("auto".to_string());
                }
                if h.codex_group.is_some() {
                    h.codex_group = None;
                    h.codex_selection = Some("auto".to_string());
                }
                healed.push((h.id.clone(), g));
            }
        }
    });
    for (clone, pool) in healed {
        tracing::info!(
            "clone {clone}: pool {pool:?} was deleted — repointed at `auto` so it \
             keeps rotating instead of freezing on its current account"
        );
    }
}

/// `POST /api/clone` builds a clone from a preset image onto a fresh home; `POST /api/fork`
/// copies a live clone's home instead. Both take a [`wire::CloneRequest`] and answer
/// `{ ok: true, op }` at once; progress streams over `/events`.
async fn clone(
    State(app): State<App>,
    Json(req): Json<wire::CloneRequest>,
) -> Result<Json<serde_json::Value>, (StatusCode, String)> {
    start_clone(&app, false, req)
}

async fn fork(
    State(app): State<App>,
    Json(req): Json<wire::CloneRequest>,
) -> Result<Json<serde_json::Value>, (StatusCode, String)> {
    start_clone(&app, true, req)
}

fn start_clone(
    app: &App,
    fork: bool,
    req: wire::CloneRequest,
) -> Result<Json<serde_json::Value>, (StatusCode, String)> {
    let retired = crate::ledger::reserved_names(&app.data_dir());
    let plan = crate::clone_plan::plan(&app.config(), &app.store.get(), &retired, fork, req)
        .map_err(|e| (StatusCode::BAD_REQUEST, e))?;
    Ok(Json(
        json!({ "ok": true, "op": jobs::start_clone(app, plan) }),
    ))
}

/// The effective assistant playbook for a clone: the global `agentPlaybook` plus the preset's
/// optional append (after a blank line). Empty/whitespace preset field ⇒ global only. Goes into
/// the first message of the clone's assistant chat ([`crate::chat`]).
pub(crate) fn compose_playbook(cfg: &wire::AppConfig, preset: Option<&wire::Preset>) -> String {
    let base = cfg.agent_playbook.trim();
    match preset
        .map(|p| p.agent_playbook.trim())
        .filter(|s| !s.is_empty())
    {
        Some(extra) => format!("{base}\n\n{extra}"),
        None => base.to_string(),
    }
}

/// The effective GLOBAL AGENT PROMPT for a clone (layers **a + c**): the global `globalPrompt`
/// plus the preset's optional `globalPrompt` append (after a blank line). This is the shared
/// operating-memory body written to EVERY agent's native rules file (CLAUDE.md / AGENTS.md).
/// Same shape as [`compose_playbook`] (which yields the node-agent-only b+d append).
pub(crate) fn compose_global_prompt(
    cfg: &wire::AppConfig,
    preset: Option<&wire::Preset>,
) -> String {
    let base = cfg.global_prompt.trim();
    match preset
        .map(|p| p.global_prompt.trim())
        .filter(|s| !s.is_empty())
    {
        Some(extra) => format!("{base}\n\n{extra}"),
        None => base.to_string(),
    }
}

// --- derived images (gen-2 preset builds) -----------------------------------

/// `POST /api/images/prebuild` — always rebuild a preset image with a fresh base pull,
/// even when its tag exists. The preset card's rebuild button posts the editor's current
/// text (which may be unsaved). Returns the driving Operation (kind `prebuild`).
async fn images_prebuild(
    State(app): State<App>,
    Json(body): Json<PrebuildReq>,
) -> Result<Json<serde_json::Value>, (StatusCode, String)> {
    jobs::start_prebuild(&app, body.dockerfile)
        .map(|op| Json(json!({ "ok": true, "op": op })))
        .map_err(|e| (StatusCode::BAD_REQUEST, e.to_string()))
}

#[derive(Deserialize)]
struct PrebuildReq {
    /// Full Dockerfile text to build (the preset editor's current text).
    #[serde(default)]
    dockerfile: String,
}

#[derive(Deserialize)]
struct DeleteReq {
    id: String,
}

/// `POST /api/hosts/:id/archive` — gracefully stop a managed clone but retain its data.
async fn archive(
    State(app): State<App>,
    AxPath(id): AxPath<String>,
) -> Result<Json<Operation>, (StatusCode, String)> {
    jobs::start_archive(&app, &id)
        .map(Json)
        .map_err(|e| (StatusCode::BAD_REQUEST, e.to_string()))
}

/// `POST /api/hosts/:id/unarchive` — restart a retained archived clone.
async fn unarchive(
    State(app): State<App>,
    AxPath(id): AxPath<String>,
) -> Result<Json<Operation>, (StatusCode, String)> {
    jobs::start_unarchive(&app, &id)
        .map(Json)
        .map_err(|e| (StatusCode::BAD_REQUEST, e.to_string()))
}

#[derive(Deserialize)]
struct RebaseReq {
    /// Target preset: the clone's system image becomes this preset's image (built on
    /// miss). The dataset, id, and the clone's own preset bindings are kept.
    #[serde(default)]
    preset: String,
    /// Rebuild the preset image even when its tag exists (a base release under the
    /// same tag does not invalidate it otherwise).
    #[serde(default)]
    rebuild: bool,
}

/// `POST /api/hosts/:id/rebase` — rebase a gen-2 clone onto a preset's image.
/// The old container is replaced (name == id); on failure the old tag auto-recreates.
/// Returns the driving Operation.
async fn rebase(
    State(app): State<App>,
    AxPath(id): AxPath<String>,
    Json(req): Json<RebaseReq>,
) -> Result<Json<serde_json::Value>, (StatusCode, String)> {
    jobs::start_rebase(&app, &id, &req.preset, req.rebuild)
        .map(|op| Json(json!({ "ok": true, "op": op })))
        .map_err(|e| (StatusCode::BAD_REQUEST, e.to_string()))
}

/// `POST /api/delete` — destroy a managed CT (or unregister a plain clone).
async fn delete(
    State(app): State<App>,
    Json(req): Json<DeleteReq>,
) -> Result<Json<Operation>, (StatusCode, String)> {
    // Cascade: a sub clone is torn down with its parent. Delete each child first — as its own
    // full delete op (container + volumes + token/router-key/notes teardown) — best-effort, so
    // a child that is momentarily busy doesn't block the parent's removal (the frontend renders
    // a child whose parent has vanished as top-level). One level deep ⇒ no recursion.
    let children: Vec<String> = app
        .store
        .get()
        .hosts
        .iter()
        .filter(|h| h.parent.as_deref() == Some(req.id.as_str()))
        .map(|h| h.id.clone())
        .collect();
    for child in &children {
        app.clone_keys.forget(child);
        app.claude.forget_pushed(child);
        app.codex.forget_pushed(child);
        if let Err(e) = jobs::start_delete(&app, child) {
            tracing::warn!(target: "clone", "cascade delete of sub clone '{child}' skipped: {e}");
        }
    }
    // Drop the clone's group-proxy router key so a stale bearer can never route again.
    app.clone_keys.forget(&req.id);
    app.claude.forget_pushed(&req.id);
    app.codex.forget_pushed(&req.id);
    jobs::start_delete(&app, &req.id)
        .map(Json)
        .map_err(|e| (StatusCode::BAD_REQUEST, e.to_string()))
}

/// The most monitors a layout may have, and the range of a monitor's side, in pixels.
const MAX_MONITORS: usize = 8;
const MIN_SIDE: u32 = 320;
const MAX_SIDE: u32 = 8192;

/// A layout a client sent, made one the clones can take: 1 to MAX_MONITORS monitors, each side
/// even (the encoder takes even sizes only, 4:2:0 chroma) and in range, monitor 0 the only
/// primary one, the scroll speed in range. None: no monitors, or no client id.
fn sane_layout(mut l: wire::ClientLayout) -> Option<wire::ClientLayout> {
    if l.monitors.is_empty() || l.client.trim().is_empty() {
        return None;
    }
    l.monitors.truncate(MAX_MONITORS);
    for (i, m) in l.monitors.iter_mut().enumerate() {
        m.width = m.width.clamp(MIN_SIDE, MAX_SIDE) & !1;
        m.height = m.height.clamp(MIN_SIDE, MAX_SIDE) & !1;
        m.primary = i == 0;
    }
    l.client.truncate(64);
    l.label.truncate(32);
    l.scroll_speed = if l.scroll_speed.is_finite() { l.scroll_speed.clamp(-1000.0, 1000.0) } else { 100.0 };
    Some(l)
}

/// `POST /api/layout/claim`: the client the operator uses now sends its layout
/// ([`wire::ClientLayout`]), and that layout is in force. Each client sends it on a real action
/// of the operator in it, while its window is in the foreground; never because it sees another
/// client's layout, so two clients never take turns by themselves.
///
/// The clone on screen takes new monitors at once; the rest of the fleet takes them on the
/// switch to each clone (`apply_active_layout`). A layout the same as the one in force (from any
/// client) changes no monitors; the reply says whether the monitors changed.
async fn layout_claim(
    State(app): State<App>,
    Json(layout): Json<wire::ClientLayout>,
) -> Result<Json<serde_json::Value>, (StatusCode, String)> {
    let layout = sane_layout(layout)
        .ok_or((StatusCode::BAD_REQUEST, "a layout needs a client id and a monitor".to_string()))?;
    let before = app.effective_monitors();
    if app.store.layout().as_ref() != Some(&layout) {
        // The state change makes the media plane send every window its new window set and
        // scroll settings.
        app.store.mutate(|s| s.layout = Some(layout.clone()));
    }
    let changed = app.effective_monitors() != before;
    if changed {
        if let Some(id) = app.store.selected() {
            if app.media.is_connected(&id) {
                crate::mediaplane::apply_active_layout(&app, &id);
            }
        }
    }
    Ok(Json(serde_json::json!({ "ok": true, "changed": changed })))
}

// --- notes + uploads (side stores, not in ControlState) --------------------

/// The notes editor's wire envelope, both directions: `{ "blocks": [...] }`. The
/// BlockNote document is stored on disk as a bare array; the `blocks` key is the HTTP
/// shape the frontend reads (`GET`) and writes (`PUT`) — keep them in lockstep.
#[derive(Deserialize)]
struct NotesBody {
    #[serde(default)]
    blocks: Vec<serde_json::Value>,
}

async fn notes_get(State(app): State<App>, AxPath(id): AxPath<String>) -> Json<serde_json::Value> {
    let blocks = files::load_notes(&app.data_dir(), &id).unwrap_or_default();
    Json(json!({ "blocks": blocks }))
}

async fn notes_save(
    State(app): State<App>,
    AxPath(id): AxPath<String>,
    Json(body): Json<NotesBody>,
) -> Result<StatusCode, (StatusCode, String)> {
    files::save_notes(&app.data_dir(), &id, &body.blocks)
        .map(|_| StatusCode::NO_CONTENT)
        .map_err(|e| (StatusCode::BAD_REQUEST, e.to_string()))
}

/// `POST /api/upload` — multipart image upload; returns `{ url }`.
async fn upload(
    State(app): State<App>,
    mut mp: Multipart,
) -> Result<Json<serde_json::Value>, (StatusCode, String)> {
    while let Some(field) = mp
        .next_field()
        .await
        .map_err(|e| (StatusCode::BAD_REQUEST, e.to_string()))?
    {
        if field.name() == Some("file") {
            let ct = field.content_type().unwrap_or("").to_string();
            let bytes = field
                .bytes()
                .await
                .map_err(|e| (StatusCode::BAD_REQUEST, e.to_string()))?;
            let url = files::save_upload(&app.data_dir(), &ct, &bytes)
                .map_err(|e| (StatusCode::BAD_REQUEST, e.to_string()))?;
            return Ok(Json(json!({ "url": url })));
        }
    }
    Err((StatusCode::BAD_REQUEST, "no 'file' field".into()))
}

// --- the Linear upload relay -----------------------------------------------
//
// One hop, for one reason: a browser can run Linear's `fileUpload` mutation but cannot PUT to
// the Google-signed URL it answers with. Measured twice. The bucket answers the preflight
// with HTTP 200 and `vary: Origin` alone, no `access-control-allow-origin`, so the request
// never leaves the page.
//
// So the browser posts the bytes here with the URL and the headers Linear handed it, and this
// replays the PUT. It never calls Linear's GraphQL and holds no key: the mutation, the signed
// URL, and the `assetUrl` that ends up in the markdown all stay in the browser. That is what
// keeps the control-server out of the Linear business while the bytes still get through.

/// How long the PUT may take before this gives up on it.
///
/// Linear signs the URL with `X-Goog-Expires=60`, and a PUT 68 seconds after issue comes back
/// 400 `ExpiredToken`. The browser has already spent part of that minute on the mutation and
/// on posting the bytes here, so a hop still running at 45 seconds has missed the window. The
/// caller is better served by this sentence than by waiting for the bucket to say so.
const UPLOAD_RELAY_TIMEOUT_SECS: u64 = 45;

/// Headers that describe this hop rather than the upload, and would break the replayed PUT.
///
/// `content-length` is reqwest's to set from the body it is given, and `host` is reqwest's to
/// set from the URL it is dialing. The other two are hop-by-hop by definition.
const UPLOAD_RELAY_DROPPED: [&str; 4] =
    ["host", "content-length", "transfer-encoding", "connection"];

/// The headers to replay, out of the `[{ "key": ..., "value": ... }]` the browser sent.
///
/// Forwarded verbatim, because the signature covers them. Substituting
/// `application/octet-stream` for the declared `content-type` returns 403
/// `SignatureDoesNotMatch`, and one byte outside `x-goog-content-length-range` returns 400
/// `EntityTooLarge`. Both were observed, not read.
///
/// A malformed entry is an error rather than a skip, for the same reason: a signed header
/// dropped quietly comes back as a 403 with nothing pointing at the cause.
fn relay_headers(raw: &str) -> Result<Vec<(String, String)>, String> {
    let parsed: serde_json::Value =
        serde_json::from_str(raw).map_err(|e| format!("headers is not JSON: {e}"))?;
    let entries = parsed
        .as_array()
        .ok_or_else(|| "headers must be a JSON array".to_string())?;
    let mut out = Vec::with_capacity(entries.len());
    for entry in entries {
        let key = entry.get("key").and_then(|v| v.as_str());
        let value = entry.get("value").and_then(|v| v.as_str());
        let (key, value) = match (key, value) {
            (Some(k), Some(v)) if !k.trim().is_empty() => (k.trim(), v),
            _ => return Err(format!("headers entry is not {{key, value}}: {entry}")),
        };
        if UPLOAD_RELAY_DROPPED.contains(&key.to_ascii_lowercase().as_str()) {
            continue;
        }
        out.push((key.to_string(), value.to_string()));
    }
    Ok(out)
}

/// The PUT, built but not sent: the target, every header to replay, and this hop's deadline.
///
/// Separate from the handler so a test can point it at a stub and read back what arrived. The
/// forwarding is the part with no margin in it. A header changed on the way through is a 403
/// the caller cannot see the cause of.
fn relay_request(
    http: &reqwest::Client,
    url: &str,
    headers: &[(String, String)],
) -> reqwest::RequestBuilder {
    let mut req = http
        .put(url)
        .timeout(Duration::from_secs(UPLOAD_RELAY_TIMEOUT_SECS));
    for (key, value) in headers {
        req = req.header(key, value);
    }
    req
}

/// What to tell the operator when the bucket refuses.
///
/// Google answers with an XML body whose `<Code>` names the reason, and the three that this
/// route can actually produce are worth saying plainly: an expired URL is a retry, a bad
/// signature or a size mismatch is a bug here.
fn relay_failure(status: u16, body: &str) -> String {
    match xml_tag(body, "Code").as_deref() {
        Some("ExpiredToken") => format!(
            "the signed upload URL expired before the bytes reached the bucket \
             (HTTP {status} ExpiredToken). Linear signs it for 60 seconds. Paste it again."
        ),
        Some(code) => format!("the storage bucket refused the upload (HTTP {status} {code})"),
        None => format!("the storage bucket refused the upload (HTTP {status})"),
    }
}

/// The text inside the first `<tag>…</tag>` of an XML body, when it holds one.
fn xml_tag(body: &str, tag: &str) -> Option<String> {
    let open = format!("<{tag}>");
    let close = format!("</{tag}>");
    let start = body.find(&open)? + open.len();
    let end = body[start..].find(&close)? + start;
    Some(body[start..end].trim().to_string())
}

/// `POST /api/linear/upload-relay`: replay one PUT to a Google-signed upload URL.
///
/// Multipart, three fields: `url` is the `uploadUrl` Linear signed, `headers` is its
/// `headers[]` as JSON with the declared `content-type` in front, and `file` is the bytes.
/// The whole body is bounded by the router's 64MB `DefaultBodyLimit`.
async fn linear_upload_relay(
    State(app): State<App>,
    mut mp: Multipart,
) -> Result<Json<serde_json::Value>, (StatusCode, String)> {
    let bad = |e: String| (StatusCode::BAD_REQUEST, e);
    let mut url = String::new();
    let mut headers_raw = String::new();
    let mut body: Option<Vec<u8>> = None;

    while let Some(field) = mp.next_field().await.map_err(|e| bad(e.to_string()))? {
        match field.name().unwrap_or("").to_string().as_str() {
            "url" => url = field.text().await.map_err(|e| bad(e.to_string()))?,
            "headers" => headers_raw = field.text().await.map_err(|e| bad(e.to_string()))?,
            "file" => {
                body = Some(
                    field
                        .bytes()
                        .await
                        .map_err(|e| bad(e.to_string()))?
                        .to_vec(),
                );
            }
            _ => {}
        }
    }

    let body = body.ok_or_else(|| bad("no 'file' field".into()))?;
    // Absent means no headers at all, which the bucket answers with a 403. That is the caller's
    // mistake to make, and reading it as "send nothing" beats guessing a content type.
    let headers = if headers_raw.trim().is_empty() {
        Vec::new()
    } else {
        relay_headers(&headers_raw).map_err(bad)?
    };

    let resp = relay_request(&app.http, url.trim(), &headers)
        .body(body)
        .send()
        .await
        .map_err(|e| {
            (
                StatusCode::BAD_GATEWAY,
                format!("the upload never reached the storage bucket: {e}"),
            )
        })?;

    let status = resp.status().as_u16();
    if !resp.status().is_success() {
        let text = resp.text().await.unwrap_or_default();
        tracing::warn!("linear upload relay: bucket answered {status}: {text}");
        return Err((StatusCode::BAD_GATEWAY, relay_failure(status, &text)));
    }
    Ok(Json(json!({ "ok": true, "status": status })))
}

// --- Linear asset proxy ----------------------------------------------------
//
// An image pasted into a ticket body now lives in Linear, because the body itself does: a
// `/uploads/<name>` URL resolves on this LAN and nowhere else, so an issue carrying one is a
// broken image for everyone but us. The cost is the mirror image of that problem. An
// unauthenticated GET on a Linear `assetUrl` answers:
//
//     HTTP/2 401
//     {"error":"unauthorized","message":"Please provide authorization header compatible
//      with Linear GraphQL API"}
//
// with no redirect. An `<img>` cannot send that header, and the browser cannot fetch the bytes
// itself either: `uploads.linear.app` answers a preflight with `access-control-allow-headers:
// range`, and `authorization` is not in it. Both measured.
//
// So this route is the one Linear call the control-server keeps, and it is a read: it fetches
// the asset with a preset's key and hands the bytes back same-origin, which is a source an
// `<img>` can use. The markdown saved to Linear still carries the original `assetUrl`. The
// rewrite to this route happens in the browser, at render time.

/// The most one asset may be served as. Counted as the bytes arrive, so a body that declares
/// no length or lies about one is cut off at the same place a declared one is refused.
const LINEAR_ASSET_MAX_BYTES: usize = 32 * 1024 * 1024;

/// How long the WHOLE request may take: every key attempt and the body, on one clock.
///
/// Per attempt this would be a multiplier rather than a bound. With two keys against a target
/// that never answers, a per-attempt 20 seconds measured 40.002s of held connection, and five
/// presets would be 100s. One wedged Linear connection holds one socket for this long and no
/// longer, however many presets are configured.
const LINEAR_ASSET_TIMEOUT_SECS: u64 = 20;

/// The asset's bytes, forwarded as they arrive, still under the cap and still on the clock.
///
/// Nothing between Linear and the browser holds the whole file. Reading it into a `Vec` first
/// measured VmHWM 17604kB to 56604kB for one oversized fetch, which is 32MB of resident memory
/// for one image. `deadline` is the same instant the key loop ran under, so a body that
/// trickles cannot outlast the request that asked for it.
fn asset_body(resp: reqwest::Response, deadline: tokio::time::Instant) -> axum::body::Body {
    let stream = futures::stream::try_unfold((resp, 0usize), move |(mut resp, seen)| async move {
        let chunk = match tokio::time::timeout_at(deadline, resp.chunk()).await {
            Err(_) => {
                return Err(std::io::Error::other(format!(
                    "the asset was still arriving after {LINEAR_ASSET_TIMEOUT_SECS}s"
                )));
            }
            Ok(Err(e)) => {
                return Err(std::io::Error::other(format!(
                    "the asset stopped arriving part way through: {e}"
                )));
            }
            Ok(Ok(None)) => return Ok(None),
            Ok(Ok(Some(chunk))) => chunk,
        };
        let seen = seen + chunk.len();
        if seen > LINEAR_ASSET_MAX_BYTES {
            return Err(std::io::Error::other(asset_too_large()));
        }
        Ok(Some((chunk, (resp, seen))))
    });
    axum::body::Body::from_stream(stream)
}

/// The one sentence for an asset past [`LINEAR_ASSET_MAX_BYTES`], said the same way whether
/// the length was declared up front or counted as it arrived.
fn asset_too_large() -> String {
    format!(
        "that asset is larger than the {}MB this route will read",
        LINEAR_ASSET_MAX_BYTES / (1024 * 1024)
    )
}

/// The `url` query parameter, and nothing else. The content type is the upstream's to
/// declare, so there is no field here for the caller to set it with.
#[derive(Deserialize)]
struct AssetQuery {
    url: String,
}

/// Every configured Linear key, in config order, deduped and without the blanks.
///
/// The route has no workspace to go on: an `assetUrl` names a file, not a team. So it tries
/// each key until one is allowed to read the file, which is what `fetch_issue_any` does with
/// the same problem for issues.
fn linear_keys(cfg: &wire::AppConfig) -> Vec<String> {
    let mut keys: Vec<String> = Vec::new();
    for preset in &cfg.presets {
        let key = preset.linear_key.trim();
        if key.is_empty() || keys.iter().any(|k| k == key) {
            continue;
        }
        keys.push(key.to_string());
    }
    keys
}

/// The answer from the first configured key allowed to read one asset.
///
/// Separate from the handler so a test can point it at a stub, the way [`relay_request`] is.
///
/// The body is left where it is. The handler streams it, so this returns as soon as the
/// headers are in and nothing here ever holds a file.
async fn fetch_asset(
    http: &reqwest::Client,
    url: &str,
    keys: &[String],
) -> Result<reqwest::Response, (StatusCode, String)> {
    if keys.is_empty() {
        return Err((
            StatusCode::BAD_GATEWAY,
            "no preset has a Linear API key configured, add one in Settings".into(),
        ));
    }

    let mut last = String::new();
    for key in keys {
        // No per-attempt deadline: the caller holds one for the whole request, keys and body
        // together, so that adding a preset cannot add 20 seconds to how long one hop runs.
        let resp = match http
            .get(url)
            .header(header::AUTHORIZATION, key)
            .send()
            .await
        {
            Ok(r) => r,
            Err(e) => {
                last = format!("the asset host was unreachable: {e}");
                continue;
            }
        };

        if !resp.status().is_success() {
            // 401 and 403 are "not this key", which is the whole reason for the loop. Every
            // other status is remembered the same way, so what gets reported is the last
            // answer seen rather than a guess about which key should have worked.
            last = format!(
                "Linear answered HTTP {} for that asset",
                resp.status().as_u16()
            );
            continue;
        }
        return Ok(resp);
    }

    // What Linear said about the last key tried, which is the answer that describes the file.
    Err((StatusCode::BAD_GATEWAY, last))
}

/// One asset read and made into a response, under one deadline for the whole of it.
///
/// Split from the handler for the reason [`fetch_asset`] is: a stub is how a test drives the
/// key loop, the deadline, and the size cap. `budget` is that deadline, and it is what the
/// handler spends [`LINEAR_ASSET_TIMEOUT_SECS`] on.
async fn asset_response(
    http: &reqwest::Client,
    url: &str,
    keys: &[String],
    budget: Duration,
) -> Result<Response, (StatusCode, String)> {
    // One deadline, taken once and carried into the body stream. Every key attempt and every
    // byte runs under it, so one hop takes this long and never a multiple of it.
    let deadline = tokio::time::Instant::now() + budget;
    let slow = || {
        (
            StatusCode::GATEWAY_TIMEOUT,
            format!("Linear did not answer for that asset within {budget:?}"),
        )
    };
    let resp = tokio::time::timeout_at(deadline, fetch_asset(http, url, keys))
        .await
        .map_err(|_| slow())??;

    // Whatever Linear declared. It stores the `contentType` its uploader sent and hands the
    // same string back on a read, so this is the only description of the bytes that exists.
    let mime = resp
        .headers()
        .get(header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
        .unwrap_or("application/octet-stream")
        .to_string();
    // A length past the cap is refused before a byte is read, so the common oversized case
    // costs one round trip and the caller gets a status rather than a cut-off image.
    if resp
        .content_length()
        .is_some_and(|n| n > LINEAR_ASSET_MAX_BYTES as u64)
    {
        return Err((StatusCode::BAD_GATEWAY, asset_too_large()));
    }
    Ok((
        [
            (header::CONTENT_TYPE, mime),
            // An `assetUrl` addresses one immutable file, so a reload should not cost another
            // round trip to Linear. Private: these bytes sit behind a key.
            (header::CACHE_CONTROL, "private, max-age=3600".to_string()),
        ],
        asset_body(resp, deadline),
    )
        .into_response())
}

/// `GET /api/linear/asset?url=<assetUrl>`: read one Linear-hosted image, same-origin.
async fn linear_asset(
    State(app): State<App>,
    axum::extract::Query(q): axum::extract::Query<AssetQuery>,
) -> Result<Response, (StatusCode, String)> {
    let keys = linear_keys(&app.config());
    asset_response(
        &app.http,
        q.url.trim(),
        &keys,
        Duration::from_secs(LINEAR_ASSET_TIMEOUT_SECS),
    )
    .await
}

// --- transcript ledger (see `crate::ledger`) --------------------------------

#[derive(Deserialize)]
struct LedgerSearchQuery {
    /// The pattern, as a case-insensitive substring of the whole ledger line.
    q: String,
    /// One clone id, or absent for every clone the ledger knows.
    #[serde(default)]
    clone: Option<String>,
    /// Epoch milliseconds, both inclusive.
    #[serde(default)]
    since: Option<i64>,
    #[serde(default)]
    until: Option<i64>,
    /// `true` keeps only subagent turns, `false` only the conversation, absent keeps both.
    #[serde(default)]
    sidechain: Option<bool>,
    /// One subagent's id, as a record's `agentId`.
    #[serde(default)]
    agent: Option<String>,
    #[serde(default)]
    limit: Option<usize>,
}

/// `GET /api/ledger/search?q=&clone=&since=&until=&limit=`: grep every clone's distilled
/// transcripts, including clones that no longer exist.
///
/// The search runs here rather than in the caller, so an assistant asking how a piece of work was
/// done gets the matching lines back instead of the corpus. Each hit carries the byte offset of
/// its line, which is what [`ledger_read`] takes to read the conversation around it.
async fn ledger_search(
    State(app): State<App>,
    axum::extract::Query(q): axum::extract::Query<LedgerSearchQuery>,
) -> Result<Json<crate::ledger::SearchResult>, (StatusCode, String)> {
    let pattern = q.q.trim().to_string();
    if pattern.is_empty() {
        return Err((StatusCode::BAD_REQUEST, "q is required".into()));
    }
    let data_dir = app.data_dir();
    let query = crate::ledger::SearchQuery {
        pattern,
        clone: q
            .clone
            .map(|c| c.trim().to_string())
            .filter(|c| !c.is_empty()),
        since_ms: q.since,
        until_ms: q.until,
        sidechain: q.sidechain,
        agent: q
            .agent
            .map(|a| a.trim().to_string())
            .filter(|a| !a.is_empty()),
        limit: q.limit.unwrap_or_else(crate::ledger::default_limit),
    };
    // Blocking: one search can read every ledger file on disk.
    tokio::task::spawn_blocking(move || crate::ledger::search(&data_dir, &query))
        .await
        .map(Json)
        .map_err(|e| (StatusCode::INTERNAL_SERVER_ERROR, e.to_string()))
}

#[derive(Deserialize)]
struct LedgerReadQuery {
    clone: String,
    session: String,
    #[serde(default)]
    offset: Option<u64>,
    #[serde(default)]
    len: Option<u64>,
}

/// `GET /api/ledger/read?clone=&session=&offset=&len=`: a byte range of one session's ledger.
///
/// The range is snapped outward to line boundaries, so the response is always whole NDJSON lines.
/// Pass an offset below a hit's own to read what led up to it.
async fn ledger_read(
    State(app): State<App>,
    axum::extract::Query(q): axum::extract::Query<LedgerReadQuery>,
) -> Result<Json<crate::ledger::Range>, (StatusCode, String)> {
    let data_dir = app.data_dir();
    let offset = q.offset.unwrap_or(0);
    let len = q.len.unwrap_or(64 * 1024);
    tokio::task::spawn_blocking(move || {
        crate::ledger::read_range(&data_dir, q.clone.trim(), q.session.trim(), offset, len)
    })
    .await
    .map_err(|e| (StatusCode::INTERNAL_SERVER_ERROR, e.to_string()))?
    .map(Json)
    .map_err(|e| (StatusCode::BAD_REQUEST, e))
}

/// `GET /uploads/:file` — serve a stored upload by its generated name.
async fn uploads_serve(State(app): State<App>, AxPath(file): AxPath<String>) -> Response {
    match files::read_upload(&app.data_dir(), &file) {
        Ok((bytes, ct)) => ([(header::CONTENT_TYPE, ct)], bytes).into_response(),
        Err(_) => StatusCode::NOT_FOUND.into_response(),
    }
}

// --- config API (redacted read / validated write / live-apply) -------------

/// Copy the config's account pools into ControlState so the sidebar usage list groups
/// by them over the live `/events` SSE. Idempotent; call after any change to `groups`
/// and once at boot. Without this the sidebar renders the page-load pool list against
/// live accounts, and an account a fresh pool claims still reads as ungrouped.
pub(crate) fn mirror_groups_to_state(app: &App) {
    let groups = app.config().groups.clone();
    app.store.mutate(|s| {
        s.groups = groups.clone();
    });
}

/// Repoint every clone whose group is blank or dangling at the first configured group.

/// `GET /api/config` — the redacted view, each preset's Linear key included verbatim.
async fn config_get(State(app): State<App>) -> Json<AppConfigRedacted> {
    Json(app.config().redacted())
}

/// `PUT /api/config` — merge a partial update, persist (0600), apply live. The response
/// carries the merged config and, when finishing setup could not ensure the `rmng`
/// network, a warning to show.
async fn config_put(
    State(app): State<App>,
    Json(incoming): Json<serde_json::Value>,
) -> Result<Json<ConfigPutResponse>, (StatusCode, String)> {
    let old = app.config();
    let touches_groups = incoming.get("groups").is_some();
    let merged = config::merge_update(&old, incoming)
        .map_err(|e| (StatusCode::BAD_REQUEST, e.to_string()))?;
    config::save(&merged).map_err(|e| (StatusCode::INTERNAL_SERVER_ERROR, e.to_string()))?;
    // Publish BEFORE the sweep below, not after the handler's work. `sweep_ungrouped` reads
    // pool membership back off `app.config()`, so while this line sat at the end of the
    // handler the sweep judged the NEW membership against the OLD config: every account the
    // caller had just added to a pool still counted as claimed by nobody, and was deleted.
    // Adding a freshly imported account to a pool could therefore never succeed — the file
    // ended up correct and the account was gone. Nothing between here and the end wants the
    // old value: `heal_dangling_pool_bindings` takes `old` explicitly.
    *app.cfg.write().unwrap() = merged.clone();
    // Account pools are replaced wholesale by this endpoint, so an omitted pool is a deletion —
    // and a clone still naming it would be stranded: `claude::rotate_once` skips a group it
    // cannot find (`continue`), so that clone freezes on whatever account it last held and is
    // never rebalanced again, with nothing logged. Repoint those clones at `auto` here, while we
    // can still see WHICH pools went away.
    heal_dangling_pool_bindings(&app, &old, &merged);
    // The group tree's rule: an account in zero groups is removed. Only when the patch
    // touched the pools — otherwise a plain settings save would eat a freshly imported
    // account that was never assigned to a pool yet.
    if touches_groups {
        crate::pool::sweep_ungrouped(&app)
            .await
            .map_err(|e| (StatusCode::BAD_REQUEST, e.to_string()))?;
    }
    // Keep the DockerCtl's cached subnet in lockstep with the just-saved config BEFORE the
    // lazy `rmng` bridge is materialized (the wizard-finish flip below, and the first clone).
    // The ctl snapshots the subnet at boot from the DEFAULT config; without this, finishing
    // the wizard with a non-default subnet would create the bridge with that stale default,
    // then the next boot (ctl rebuilt from config) would reject the mismatched network.
    // A wizard-finish flip (`setupComplete` false → true) is where the lazy `rmng` network is
    // first materialized AND the control-server attaches itself at `.2` — both live in
    // `self_setup` (gated on `setup_complete`, which was still false at startup, so this flip
    // is the first run that does either). Re-running it here means a clone create later finds
    // the network up and the baked `.2` control URL already resolving. A failure is NON-fatal
    // (the config is already saved); `self_setup` records only a genuine network / self-attach
    // failure in `network_detail` (failing *required* env rows were already gated by the env
    // step and are not a wizard-finish failure), which we surface as `networkWarning` so the
    // wizard can show it (the network also gets re-ensured on the first clone).
    let mut network_warning: Option<String> = None;
    if !old.setup_complete && merged.setup_complete {
        // Bounded: the shared bollard client tolerates 1 h requests (commits); a wedged
        // daemon must not hang this PUT for that long.
        match tokio::time::timeout(
            std::time::Duration::from_secs(60),
            app.docker.self_setup(true),
        )
        .await
        {
            Ok(report) => {
                if let Some(detail) = report.network_detail {
                    tracing::warn!(
                        "self_setup network/self-attach at wizard finish failed: {detail}"
                    );
                    network_warning = Some(detail);
                }
            }
            Err(_) => {
                let detail = "Docker self-setup timed out after 60s (daemon unresponsive?); \
                              the rmng network will be re-ensured on the first clone"
                    .to_string();
                tracing::warn!("{detail}");
                network_warning = Some(detail);
            }
        }
    }
    // Propagate any SSH key change to the bastion + running clones immediately.
    if old.ssh.authorized_keys != merged.ssh.authorized_keys {
        // Bound the immediate push: apply_now does Docker calls to running clones; a wedged
        // daemon must not hang this PUT. The reconcile loop retries within ~10s regardless.
        if tokio::time::timeout(
            std::time::Duration::from_secs(30),
            crate::ssh::apply_now(&app),
        )
        .await
        .is_err()
        {
            tracing::warn!("ssh apply_now timed out; reconcile loop will retry");
        }
    }
    // Keep the sidebar's pool sections in sync: a fresh/renamed pool must regroup the live
    // accounts on the next SSE frame, not after a page reload.
    mirror_groups_to_state(&app);
    // Fan out content convergence: prompts, presets, and keys changed above reach running
    // clones now — env, parity, and MCP merges re-resolve from the saved config. Detached:
    // the PUT must not wait on Docker calls to a wedged clone (same reasoning as the SSH
    // push above); each step is stamped and idempotent, so a slow fleet just converges late.
    {
        let app = app.clone();
        tokio::spawn(async move {
            crate::clone_reconcile::sync_all_running(&app, "settings-save").await;
        });
    }
    Ok(Json(ConfigPutResponse {
        config: merged.redacted(),
        network_warning,
    }))
}

#[derive(Deserialize)]
struct TestReq {
    what: String,
    /// A value to test INSTEAD of the stored one, for a credential the operator has typed
    /// but not saved. Without it, "paste key, press Test" would test the previous key and
    /// report on something the operator is not looking at.
    #[serde(default)]
    value: String,
    /// Same idea for the judge provider: `"judge"` uses `value` as the unsaved Gemini key
    /// and this as the unsaved provider (`"codex"` / `"gemini"`, empty = stored).
    #[serde(default)]
    model: String,
}

/// `POST /api/config/test` — validate a setting from the UI. `"docker"` re-runs the Docker
/// self-setup probe and collapses the [`crate::docker::EnvReport`] into a single
/// `(ok, message)` verdict (the row-by-row breakdown is `GET /api/setup/env`).
/// `"judge"` puts one real stuck-detection question to the picked backend. `"voice"` opens one
/// Talk session on Vertex AI with `value` as the unsaved service account key.
async fn config_test(State(app): State<App>, Json(req): Json<TestReq>) -> Json<serde_json::Value> {
    let (ok, message) = match req.what.as_str() {
        "docker" => {
            let setup_complete = app.config().setup_complete;
            let report = app.docker.self_setup(setup_complete).await;
            collapse_env_report(&report)
        }
        "judge" => crate::stuck::probe_judge(&app, &req.model, &req.value).await,
        "voice" => crate::voice::probe(&app, &req.value).await,
        other => (false, format!("unknown test '{other}'")),
    };
    Json(json!({ "ok": ok, "message": message }))
}

/// Collapse the self-setup report into a one-line `(ok, message)` verdict: `ok` iff nothing
/// required failed; the message names the first failing required check (or a success line).
fn collapse_env_report(report: &crate::docker::EnvReport) -> (bool, String) {
    let env = report.to_setup_env();
    let failing: Vec<&str> = env
        .rows
        .iter()
        .filter(|r| r.required && !r.ok)
        .map(|r| r.label.as_str())
        .collect();
    if failing.is_empty() {
        let ver = report.daemon_version.as_deref().unwrap_or("reachable");
        (true, format!("Docker {ver} — all required checks pass"))
    } else {
        (false, format!("failing: {}", failing.join(", ")))
    }
}

/// `GET /api/setup/env` — the setup wizard's environment preflight rows, from the cached
/// self-setup report (`SetupEnv`: daemon reachability, self-container detection, sock mount,
/// render node). The report is refreshed at startup + by `config_test("docker")`.
async fn setup_env(State(app): State<App>) -> Json<wire::SetupEnv> {
    Json(app.docker.env().await.to_setup_env())
}

/// `GET /api/server/version` — the control-server's own version + whether Hub has a newer
/// image (registry digest compare, no pull). Never 500s: registry/daemon failures land in
/// `UpdateStatus.error` so the UI always renders.
async fn server_version(State(app): State<App>) -> Json<wire::UpdateStatus> {
    let reference = wire::SERVER_IMAGE;
    let self_id = app.docker.env().await.self_container;
    Json(app.docker.check_update(reference, self_id.as_deref()).await)
}

/// `POST /api/server/update` — pull `config.docker.serverImage` and swap the running
/// control-server container onto it. Returns the driving Operation (kind `update`); the
/// server restarts mid-op, and the rebooted server's reconcile finalizes it.
async fn server_update(State(app): State<App>) -> Result<Json<Operation>, (StatusCode, String)> {
    let reference = wire::SERVER_IMAGE;
    jobs::start_update(&app, reference)
        .map(Json)
        .map_err(|e| (StatusCode::BAD_REQUEST, e.to_string()))
}

/// `POST /api/server/restart` — restart the control-server in place; it re-reads config.json
/// on boot. The response is sent before the daemon tears us down; the UI reconnects when we're back.
async fn server_restart(
    State(app): State<App>,
) -> Result<Json<serde_json::Value>, (StatusCode, String)> {
    let self_id = app.docker.env().await.self_container.ok_or_else(|| {
        (
            StatusCode::BAD_REQUEST,
            "not running as a container (dev mode) — restart manually".to_string(),
        )
    })?;
    let docker = app.docker.clone();
    // Spawn the restart so the HTTP response flushes to the client BEFORE the daemon stops us
    // (otherwise the browser sees a dropped connection instead of {ok:true}).
    tokio::spawn(async move {
        // Small delay to let the response return.
        tokio::time::sleep(std::time::Duration::from_millis(300)).await;
        if let Err(e) = docker.restart_self(&self_id).await {
            tracing::error!(target: "update", "self-restart failed: {e:#}");
        }
    });
    Ok(Json(serde_json::json!({ "ok": true })))
}

// --- clone → group binding -------------------------------------------------

// --- per-clone chat ---------------------------------------------------------

fn clone_by_id(app: &App, id: &str) -> Option<wire::RmngClone> {
    app.store.get().hosts.into_iter().find(|h| h.id == id)
}

#[derive(Deserialize, Default)]
struct ChatQuery {
    /// Only the last this many messages.
    #[serde(default)]
    tail: Option<usize>,
}

/// `GET /api/chat/:id?tail=N`: current chat snapshot (busy + activity + messages).
async fn chat_get(
    State(app): State<App>,
    AxPath(id): AxPath<String>,
    Query(q): Query<ChatQuery>,
) -> Response {
    let (snapshot, _rx) = crate::chat::subscribe(&app, &id);
    let snapshot = crate::chat::tail_snapshot(snapshot, q.tail);
    ([(header::CONTENT_TYPE, "application/json")], snapshot).into_response()
}

#[derive(Deserialize)]
struct ChatSendReq {
    text: String,
}

/// `POST /api/chat/:id` — send a message; the reply arrives over `/events`.
async fn chat_send(
    State(app): State<App>,
    AxPath(id): AxPath<String>,
    Json(req): Json<ChatSendReq>,
) -> Result<StatusCode, (StatusCode, String)> {
    let host = clone_by_id(&app, &id)
        .ok_or_else(|| (StatusCode::BAD_REQUEST, format!("unknown clone '{id}'")))?;
    if host.archived {
        return Err((
            StatusCode::CONFLICT,
            format!("clone '{id}' is archived; unarchive it first"),
        ));
    }
    crate::chat::send_chat(&app, &host, &req.text).map_err(|e| (StatusCode::CONFLICT, e))?;
    Ok(StatusCode::ACCEPTED)
}

/// `GET /api/chat/:id/events?tail=N`: per-clone chat SSE (snapshot + on change), plus the same
/// named `ping` heartbeat as `/events` ([`sse_heartbeat`]).
async fn chat_events(
    State(app): State<App>,
    AxPath(id): AxPath<String>,
    Query(q): Query<ChatQuery>,
) -> Sse<impl Stream<Item = Result<Event, Infallible>>> {
    // The monitor follows running clones' chats; this covers an archived clone's history too.
    if let Some(host) = clone_by_id(&app, &id) {
        crate::chat::ensure_listener(&app, &host);
    }
    let (snapshot, rx) = crate::chat::subscribe(&app, &id);
    let tail = q.tail;
    let snapshot = crate::chat::tail_snapshot(snapshot, tail);
    let initial = futures::stream::once(async move { Ok(Event::default().data(snapshot)) });
    let updates = BroadcastStream::new(rx).filter_map(move |r| async move {
        r.ok()
            .map(|json| Ok(Event::default().data(crate::chat::tail_snapshot(json, tail))))
    });
    Sse::new(futures::stream::select(
        initial.chain(updates),
        sse_heartbeat(),
    ))
    .keep_alive(
        KeepAlive::new()
            .interval(Duration::from_secs(20))
            .text("ping"),
    )
}

/// `POST /api/chat/:id/abort` — interrupt the in-flight turn.
async fn chat_abort(
    State(app): State<App>,
    AxPath(id): AxPath<String>,
) -> Result<StatusCode, (StatusCode, String)> {
    if let Some(host) = clone_by_id(&app, &id) {
        if host.archived {
            return Err((
                StatusCode::CONFLICT,
                format!("clone '{id}' is archived; unarchive it first"),
            ));
        }
        crate::chat::abort_chat(&app, &host).await;
    }
    Ok(StatusCode::NO_CONTENT)
}

#[derive(Deserialize)]
struct ChatScheduleReq {
    text: String,
    /// Delivery time, epoch milliseconds.
    at: i64,
}

/// `POST /api/chat/:id/schedule` — queue a message for later delivery. The pending queue
/// rides the existing `/events` frame, so there is nothing to poll after this returns.
async fn chat_schedule(
    State(app): State<App>,
    AxPath(id): AxPath<String>,
    Json(req): Json<ChatScheduleReq>,
) -> Result<(StatusCode, Json<wire::ScheduledMessage>), (StatusCode, String)> {
    let host = clone_by_id(&app, &id)
        .ok_or_else(|| (StatusCode::BAD_REQUEST, format!("unknown clone '{id}'")))?;
    // Archived clones reject scheduling for the same reason they reject sending: the queue
    // would just sit there. Being *busy*, by contrast, is fine — that's the point of scheduling.
    if host.archived {
        return Err((
            StatusCode::CONFLICT,
            format!("clone '{id}' is archived; unarchive it first"),
        ));
    }
    let msg = crate::chat::schedule_message(&app, &host.id, &req.text, req.at)
        .map_err(|e| (StatusCode::BAD_REQUEST, e))?;
    Ok((StatusCode::CREATED, Json(msg)))
}

/// `DELETE /api/chat/:id/schedule/:sid` — cancel a pending scheduled message.
async fn chat_schedule_cancel(
    State(app): State<App>,
    AxPath((id, sid)): AxPath<(String, String)>,
) -> Result<StatusCode, (StatusCode, String)> {
    if !crate::files::is_safe_id(&id) {
        return Err((StatusCode::BAD_REQUEST, format!("invalid clone id '{id}'")));
    }
    if !crate::chat::cancel_schedule(&app, &id, &sid) {
        return Err((
            StatusCode::NOT_FOUND,
            format!("no pending scheduled message '{sid}'"),
        ));
    }
    Ok(StatusCode::NO_CONTENT)
}

// --- Claude + Codex accounts ------------------------------------------------

/// An error body the frontend's `postJson` reads as `{ error }` (vs. a bare string).
fn err_json(code: StatusCode, msg: impl ToString) -> (StatusCode, Json<serde_json::Value>) {
    (code, Json(json!({ "error": msg.to_string() })))
}

type JsonResult = Result<Json<serde_json::Value>, (StatusCode, Json<serde_json::Value>)>;

/// `POST /api/claude/import/check` — confirm a clone is signed in to Claude Code via
/// claude.ai and report the account identity (so the UI can show it before the
/// operator mints + pastes a long-lived token).
#[derive(Deserialize)]
struct LoginBeginReq {
    /// `"claude"` or `"codex"`.
    provider: String,
}

/// `POST /api/login/begin` — start an account sign-in and return the URL to open.
///
/// Nothing is stored against an account yet. What is held is the PKCE verifier, keyed by
/// the `state` that will come back in the callback, until the paste or the timeout.
async fn login_begin(State(app): State<App>, Json(req): Json<LoginBeginReq>) -> JsonResult {
    let provider = crate::oauth::Provider::parse(&req.provider).ok_or_else(|| {
        err_json(
            StatusCode::BAD_REQUEST,
            format!("unknown provider '{}'", req.provider),
        )
    })?;
    let url = crate::oauth::begin(&app, provider)
        .map_err(|e| err_json(StatusCode::INTERNAL_SERVER_ERROR, format!("{e:#}")))?;
    Ok(Json(serde_json::json!({ "url": url })))
}

#[derive(Deserialize)]
struct LoginCompleteReq {
    provider: String,
    /// Whatever the operator copied: the callback URL, its query, or `code=…&state=…`.
    pasted: String,
    /// The pool to join, or empty for none. Must already exist. Ignored when `replaces` is
    /// set: a replacement inherits the pools of the account it stands in for.
    #[serde(default)]
    group: String,
    /// An imported account this sign-in stands in for, or empty for a plain import. The
    /// replaced account's pools and clones move to the new one, and it is then deleted.
    #[serde(default)]
    replaces: String,
}

/// `POST /api/login/complete` — redeem the pasted callback and store the account.
///
/// With `replaces` set, the stored account then takes over from that one (pools, pinned
/// clones, current assignments) and the old one is deleted. That is the whole of the
/// "sign in again" badge: recovering a dead account used to mean deleting it and importing
/// its replacement by hand, rebuilding its pools and pins from memory.
///
/// A 400 covers everything the operator can fix by pasting again; the provider refusing the
/// code is one of those, so it is not a 502.
async fn login_complete(State(app): State<App>, Json(req): Json<LoginCompleteReq>) -> JsonResult {
    let provider = crate::oauth::Provider::parse(&req.provider).ok_or_else(|| {
        err_json(
            StatusCode::BAD_REQUEST,
            format!("unknown provider '{}'", req.provider),
        )
    })?;
    let replaces = req.replaces.trim().to_string();
    // A replacement joins its predecessor's pools, so the modal's pool pick is not asked for
    // and must not be applied on top of them.
    let group = if replaces.is_empty() {
        req.group.as_str()
    } else {
        ""
    };
    let email = crate::oauth::complete(&app, provider, &req.pasted, group)
        .await
        .map_err(|e| err_json(StatusCode::BAD_REQUEST, format!("{e:#}")))?;

    let mut moved: Vec<String> = Vec::new();
    if !replaces.is_empty() {
        // The account is stored either way. A failure here leaves it imported alongside the
        // one it was meant to replace, which is recoverable by hand, so it reports rather
        // than pretending the sign-in did not happen.
        moved = match provider {
            crate::oauth::Provider::Claude => {
                crate::pool::replace_account::<crate::pool::ClaudePool>(&app, &replaces, &email)
                    .await
            }
            crate::oauth::Provider::Codex => {
                crate::pool::replace_account::<crate::pool::CodexPool>(&app, &replaces, &email)
                    .await
            }
        }
        .map_err(|e| {
            err_json(
                StatusCode::BAD_REQUEST,
                format!("{email} was signed in, but taking over from {replaces} failed: {e:#}"),
            )
        })?;
    }

    // Put its usage on screen without making the browser wait, exactly as the clone import
    // does. The account is already stored by the line above.
    let app2 = app.clone();
    tokio::spawn(async move {
        match provider {
            crate::oauth::Provider::Claude => crate::claude::poll_once(&app2).await,
            crate::oauth::Provider::Codex => crate::codex::poll_once(&app2).await,
        }
    });
    Ok(Json(serde_json::json!({
        "ok": true,
        "email": email,
        "replaced": if replaces.is_empty() { None } else { Some(replaces) },
        "moved": moved,
    })))
}

/// `POST /api/claude/refresh` — force one usage poll now.
async fn claude_refresh(State(app): State<App>) -> Json<serde_json::Value> {
    Json(
        refresh_response(
            crate::claude::poll_once(&app),
            crate::claude::rotate_once(&app),
        )
        .await,
    )
}

async fn refresh_response(
    poll: impl Future<Output = anyhow::Result<bool>>,
    rotate: impl Future<Output = ()>,
) -> serde_json::Value {
    match poll.await {
        Ok(any429) => {
            rotate.await;
            json!({ "ok": true, "rateLimited": any429, "rotated": true })
        }
        Err(_) => json!({ "ok": true, "rateLimited": false, "rotated": false }),
    }
}

/// `POST /api/claude/swap` — change a clone's Claude account/pool. `account` is an
/// email (pin), `auto` (rotate in the clone's pool, or fleet-wide when unbound), or legacy
/// `group:<name>` (rebinds the pool). Binding to a pool enrolls the clone in rotation; a
/// side with no pin and no provider members in scope runs with no token.
async fn claude_swap(
    State(app): State<App>,
    Json(req): Json<crate::pool::SwapRequest>,
) -> Result<Json<serde_json::Value>, (StatusCode, String)> {
    swap_reply(crate::pool::swap_side::<crate::pool::ClaudePool>(&app, &req).await)
}

/// The finished swap as HTTP: the binding as JSON, or the pool's refusal mapped onto a
/// status. A rejected request is the operator's to fix (400); an undelivered one means the
/// account resolved and the clone would not take it, which is the clone's fault (502).
fn swap_reply(
    out: std::result::Result<crate::pool::SideBinding, crate::pool::SwapError>,
) -> Result<Json<serde_json::Value>, (StatusCode, String)> {
    match out {
        Ok(b) => Ok(Json(
            json!({ "ok": true, "account": b.email, "group": b.group, "selection": b.selection }),
        )),
        Err(crate::pool::SwapError::Rejected(msg)) => Err((StatusCode::BAD_REQUEST, msg)),
        Err(crate::pool::SwapError::Undelivered(msg)) => Err((StatusCode::BAD_GATEWAY, msg)),
    }
}

/// A request naming a single imported account by email — the body for the delete endpoints.
#[derive(Deserialize)]
struct AccountRef {
    account: String,
}

/// `POST /api/claude/delete` — remove an imported Claude account by email. 400 if any clone
/// is pinned to it (the message lists them); otherwise deletes the token and reassigns
/// auto/group clones off it. Returns the ids of clones that were moved.
async fn claude_delete(State(app): State<App>, Json(req): Json<AccountRef>) -> JsonResult {
    let moved = crate::pool::delete_account::<crate::pool::ClaudePool>(&app, req.account.trim())
        .await
        .map_err(|e| err_json(StatusCode::BAD_REQUEST, e))?;
    Ok(Json(json!({ "ok": true, "moved": moved })))
}

/// `POST /api/claude/rotate` — run one group-rotation pass immediately (the rotator
/// otherwise runs every 10 min). Useful for ops + testing.
async fn claude_rotate(State(app): State<App>) -> Json<serde_json::Value> {
    crate::claude::rotate_once(&app).await;
    Json(json!({ "ok": true }))
}

// --- Usage resets (both providers) ------------------------------------------

#[derive(Deserialize)]
struct ResetsQuery {
    account: String,
}

#[derive(Deserialize)]
struct UseResetReq {
    account: String,
    /// The reset's id, as `GET /api/{claude,codex}/resets` lists it.
    id: String,
}

/// 404 for an email with no imported account on this side, else `None`.
fn unknown_account(
    known: bool,
    provider: &str,
    email: &str,
) -> Option<(StatusCode, Json<serde_json::Value>)> {
    (!known).then(|| {
        err_json(
            StatusCode::NOT_FOUND,
            format!("no imported {provider} account {email}"),
        )
    })
}

/// `GET /api/claude/resets?account=<email>` — every reset grant the account holds, read live
/// from Anthropic. 502 when Anthropic cannot be read.
async fn claude_resets(State(app): State<App>, Query(q): Query<ResetsQuery>) -> JsonResult {
    let email = q.account.trim();
    if let Some(e) = unknown_account(app.claude.get_by_email(email).is_some(), "Claude", email) {
        return Err(e);
    }
    let r = crate::claude::list_resets(&app, email)
        .await
        .map_err(|e| err_json(StatusCode::BAD_GATEWAY, format!("{e:#}")))?;
    Ok(Json(json!(r)))
}

/// `POST /api/claude/resets/use` `{ account, id }` — use one reset of grant `id`. 200 with
/// `ok: false` when Anthropic refused it (the reply says why); 502 when it could not be asked.
async fn claude_reset_use(State(app): State<App>, Json(req): Json<UseResetReq>) -> JsonResult {
    let email = req.account.trim();
    if let Some(e) = unknown_account(app.claude.get_by_email(email).is_some(), "Claude", email) {
        return Err(e);
    }
    let r = crate::claude::use_reset(&app, email, req.id.trim())
        .await
        .map_err(|e| err_json(StatusCode::BAD_GATEWAY, format!("{e:#}")))?;
    Ok(Json(json!(r)))
}

/// `GET /api/codex/resets?account=<email>` — the account's reset credits, as one reset with
/// id `credit` (or none), read live.
async fn codex_resets(State(app): State<App>, Query(q): Query<ResetsQuery>) -> JsonResult {
    let email = q.account.trim();
    if let Some(e) = unknown_account(app.codex.get_by_email(email).is_some(), "Codex", email) {
        return Err(e);
    }
    let r = crate::codex::list_resets(&app, email)
        .await
        .map_err(|e| err_json(StatusCode::BAD_GATEWAY, format!("{e:#}")))?;
    Ok(Json(json!(r)))
}

/// `POST /api/codex/resets/use` `{ account, id: "credit" }` — spend one reset credit.
async fn codex_reset_use(State(app): State<App>, Json(req): Json<UseResetReq>) -> JsonResult {
    let email = req.account.trim();
    if let Some(e) = unknown_account(app.codex.get_by_email(email).is_some(), "Codex", email) {
        return Err(e);
    }
    if req.id.trim() != crate::codex::CREDIT_ID {
        return Err(err_json(
            StatusCode::BAD_REQUEST,
            format!(
                "a Codex account has one reset, id \"{}\"",
                crate::codex::CREDIT_ID
            ),
        ));
    }
    let r = crate::codex::use_reset(&app, email, req.id.trim())
        .await
        .map_err(|e| err_json(StatusCode::BAD_GATEWAY, format!("{e:#}")))?;
    Ok(Json(json!(r)))
}

// --- Codex accounts --------------------------------------------------------

/// `POST /api/codex/refresh` — force one usage poll now.
async fn codex_refresh(State(app): State<App>) -> Json<serde_json::Value> {
    Json(
        refresh_response(
            crate::codex::poll_once(&app),
            crate::codex::rotate_once(&app),
        )
        .await,
    )
}

/// `POST /api/codex/swap` — change a clone's Codex account/pool. Same body and same rules
/// as [`claude_swap`], on the other side of the clone.
async fn codex_swap(
    State(app): State<App>,
    Json(req): Json<crate::pool::SwapRequest>,
) -> Result<Json<serde_json::Value>, (StatusCode, String)> {
    swap_reply(crate::pool::swap_side::<crate::pool::CodexPool>(&app, &req).await)
}

/// `POST /api/codex/delete` — remove an imported Codex account by email (the Codex twin of
/// [`claude_delete`]). 400 if any clone is pinned to it; otherwise deletes + reassigns.
async fn codex_delete(State(app): State<App>, Json(req): Json<AccountRef>) -> JsonResult {
    let moved = crate::pool::delete_account::<crate::pool::CodexPool>(&app, req.account.trim())
        .await
        .map_err(|e| err_json(StatusCode::BAD_REQUEST, e))?;
    Ok(Json(json!({ "ok": true, "moved": moved })))
}

/// `POST /api/codex/rotate` — run one Codex group-rotation pass immediately.
async fn codex_rotate(State(app): State<App>) -> Json<serde_json::Value> {
    crate::codex::rotate_once(&app).await;
    Json(json!({ "ok": true }))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Arc;

    /// A name is trimmed and marks the clone named; an empty one takes the name away. The
    /// hostname is never touched.
    #[test]
    fn renaming_a_clone_sets_or_clears_its_own_name_only() {
        let mut h = wire::RmngClone {
            id: "pega-we-142".into(),
            display_name: Some("Encoder drops frames".into()),
            ..Default::default()
        };
        apply_clone_name(&mut h, "  Encoder work  ");
        assert_eq!((h.id.as_str(), h.display_name.as_deref(), h.named), ("pega-we-142", Some("Encoder work"), true));
        apply_clone_name(&mut h, "   ");
        assert_eq!((h.id.as_str(), h.display_name.as_deref(), h.named), ("pega-we-142", None, false));
    }

    /// An accepted socket takes the listener's `TCP_NOTSENT_LOWAT`, so setting it once on the
    /// listener covers every viewer.
    #[test]
    fn accepted_sockets_take_the_listeners_notsent_lowat() {
        use std::os::fd::AsRawFd;
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        small_send_queue(&listener);
        let _client = std::net::TcpStream::connect(listener.local_addr().unwrap()).unwrap();
        let (accepted, _) = listener.accept().unwrap();
        let mut value: libc::c_int = 0;
        let mut len = std::mem::size_of::<libc::c_int>() as libc::socklen_t;
        // SAFETY: a valid socket fd and a c_int out value of the size given.
        let r = unsafe {
            libc::getsockopt(
                accepted.as_raw_fd(),
                libc::IPPROTO_TCP,
                libc::TCP_NOTSENT_LOWAT,
                (&mut value as *mut libc::c_int).cast(),
                &mut len,
            )
        };
        assert_eq!(r, 0);
        assert_eq!(value, NOTSENT_LOWAT);
    }

    /// The box keeps the monitor's aspect ratio, never upscales, and is even.
    #[test]
    fn a_screenshot_box_keeps_the_aspect_ratio() {
        assert_eq!(fit_box(2560, 1440, 456, 456), (456, 256));
        assert_eq!(fit_box(1440, 2560, 456, 456), (256, 456));
        assert_eq!(fit_box(2560, 1440, 408, 408), (408, 230));
        assert_eq!(fit_box(1920, 1080, 4000, 4000), (1920, 1080), "never above native");
        assert_eq!(fit_box(3440, 1440, 480, 270), (480, 200));
        let (w, h) = fit_box(1001, 999, 3, 3);
        assert!(w % 2 == 0 && h % 2 == 0 && w >= 2 && h >= 2);
    }

    #[test]
    fn a_monitor_size_is_read_from_list_monitors() {
        let content = json!([{ "type": "text", "text": json!([
            { "id": 0, "width": 1920, "height": 1080, "native_width": 2560, "native_height": 1440 },
            { "id": 1, "width": 1080, "height": 1920, "native_width": 1440, "native_height": 2560 },
        ]).to_string() }]);
        assert_eq!(monitor_size(&content, 0), Some((0, 2560, 1440)));
        assert_eq!(monitor_size(&content, 1), Some((1, 1440, 2560)));
        assert_eq!(monitor_size(&content, 5), None);
        // Ids that do not start at 0: monitor 0 is the first in the list, asked for by its id.
        let renumbered = json!([{ "type": "text", "text": json!([
            { "id": 1, "width": 1920, "height": 1080 },
            { "id": 2, "width": 1280, "height": 720 },
        ]).to_string() }]);
        assert_eq!(monitor_size(&renumbered, 0), Some((1, 1920, 1080)));
        assert_eq!(monitor_size(&renumbered, 2), Some((2, 1280, 720)));
    }

    #[test]
    fn a_chat_tail_keeps_the_newest_messages() {
        let snap = json!({ "busy": false, "messages": [{"id": "1"}, {"id": "2"}, {"id": "3"}], "scheduled": [] }).to_string();
        let cut: serde_json::Value = serde_json::from_str(&crate::chat::tail_snapshot(snap.clone(), Some(2))).unwrap();
        assert_eq!(cut["messages"], json!([{"id": "2"}, {"id": "3"}]));
        assert_eq!(crate::chat::tail_snapshot(snap.clone(), None), snap);
        let all: serde_json::Value = serde_json::from_str(&crate::chat::tail_snapshot(snap, Some(10))).unwrap();
        assert_eq!(all["messages"].as_array().unwrap().len(), 3);
    }

    #[tokio::test]
    async fn a_screenshot_of_a_headless_or_unknown_clone_is_refused() {
        let app = App::test_app();
        app.store.mutate(|s| {
            s.hosts = vec![wire::RmngClone { id: "h".into(), headless: true, managed: true, ..Default::default() }];
        });
        let q = || Query(ScreenshotQuery { monitor: None, w: Some(456), h: Some(456) });
        let e = screenshot_jpg(State(app.clone()), AxPath("h".into()), q()).await.unwrap_err();
        assert_eq!(e.0, StatusCode::CONFLICT);
        let e = screenshot_jpg(State(app), AxPath("x".into()), q()).await.unwrap_err();
        assert_eq!(e.0, StatusCode::NOT_FOUND);
    }

    fn test_app() -> App {
        static N: std::sync::atomic::AtomicU32 = std::sync::atomic::AtomicU32::new(0);
        let dir = std::env::temp_dir().join(format!(
            "rmng-web-test-{}-{}",
            std::process::id(),
            N.fetch_add(1, std::sync::atomic::Ordering::Relaxed)
        ));
        std::fs::create_dir_all(&dir).unwrap();
        let store = Arc::new(crate::state::StateStore::load(dir.join("state.json")).unwrap());
        let cfg = wire::AppConfig::default();
        App::new(store, cfg, &dir.to_string_lossy())
    }

    fn column(id: &str, clone_ids: &[&str]) -> wire::BoardColumn {
        wire::BoardColumn {
            id: id.into(),
            title: id.into(),
            clone_ids: clone_ids.iter().map(|s| (*s).to_string()).collect(),
            archive: false,
        }
    }

    #[tokio::test]
    async fn board_columns_are_replaced_wholesale_and_persist() {
        let app = App::test_app();

        board_put(
            State(app.clone()),
            Json(BoardPutReq {
                columns: vec![column("todo", &["a"])],
            }),
        )
        .await;
        // A second write is a replacement, not a merge: the operator deleting a column has to
        // be able to make the board smaller.
        let after = board_put(
            State(app.clone()),
            Json(BoardPutReq {
                columns: vec![column("doing", &[])],
            }),
        )
        .await;

        assert_eq!(after.0.board_columns, vec![column("doing", &[])]);
        assert_eq!(app.store.get().board_columns, vec![column("doing", &[])]);
    }

    #[tokio::test]
    async fn an_empty_column_list_clears_the_board() {
        let app = App::test_app();
        board_put(
            State(app.clone()),
            Json(BoardPutReq {
                columns: vec![column("todo", &[])],
            }),
        )
        .await;

        board_put(
            State(app.clone()),
            Json(BoardPutReq {
                columns: Vec::new(),
            }),
        )
        .await;

        // Deleting the last column is legal; the frontend falls back to a default column so
        // no clone is ever left without one.
        assert!(app.store.get().board_columns.is_empty());
    }

    #[test]
    fn mirror_groups_to_state_publishes_pool_list() {
        // The sidebar groups by the pools in the live state: a pool change must reach
        // the next SSE frame, not wait for a page reload.
        let app = test_app();
        assert!(app.store.get().groups.is_empty());
        app.cfg.write().unwrap().groups = vec![wire::CloneGroup {
            name: "demo".into(),
            accounts: vec!["a@example.com".into()],
        }];
        mirror_groups_to_state(&app);
        let groups = app.store.get().groups;
        assert_eq!(groups.len(), 1);
        assert_eq!(groups[0].name, "demo");
        assert_eq!(groups[0].accounts, vec![wire::GroupMember::from("a@example.com")]);
    }

    /// Putting a freshly imported account into a pool must not delete that account.
    ///
    /// `sweep_ungrouped` reads pool membership back off `app.config()`, so the merged config
    /// has to be published BEFORE it runs. While that publish sat at the end of `config_put`,
    /// the sweep judged the new membership against the OLD config: every account the patch
    /// had just added still counted as claimed by nobody, and was deleted. The file ended up
    /// correct and the accounts were gone, which is the worst shape for the failure to take —
    /// the panel redraws as if it worked. Seen on CT 204: one PUT moving six accounts into
    /// `Default` left zero accounts behind.
    #[tokio::test]
    async fn adding_an_account_to_a_pool_keeps_it() {
        use crate::pool::PoolProvider;

        // `config::save` writes a RELATIVE `config.json`, so this is the one test that leaves
        // an artifact in the crate directory. Remove it however the test ends.
        struct Cleanup;
        impl Drop for Cleanup {
            fn drop(&mut self) {
                std::fs::remove_file(crate::config::config_path()).ok();
            }
        }
        let _cleanup = Cleanup;

        let app = test_app();
        crate::pool::ClaudePool::store(&app)
            .upsert(crate::claude::StoredClaudeAccount {
                id: "new@example.com".into(),
                email: "new@example.com".into(),
                account_uuid: String::new(),
                org_uuid: String::new(),
                org_name: String::new(),
                active: true,
                access_token: "sk-ant-oat01-x".into(),
                refresh_token: String::new(),
                // Far-future, so nothing here attempts a (network) refresh.
                expires_at: 4_102_444_800_000,
                scopes: Vec::new(),
                last_refresh: None,
            })
            .unwrap();
        // The pool does not list it yet — the state the settings panel is in right after an
        // import, and the state CT 204 was found in.
        app.cfg.write().unwrap().groups = vec![wire::CloneGroup {
            name: "Default".into(),
            accounts: Vec::new(),
        }];

        let _ = config_put(
            State(app.clone()),
            Json(serde_json::json!({
                "groups": [{ "name": "Default", "accounts": ["new@example.com"] }]
            })),
        )
        .await
        .expect("config_put");

        assert_eq!(
            crate::pool::ClaudePool::store(&app).emails(),
            vec!["new@example.com".to_string()],
            "the sweep deleted the account the same patch had just put in the pool"
        );
        assert_eq!(
            app.config().groups[0].accounts,
            vec![wire::GroupMember::from("new@example.com")],
            "a bare-string member deserializes as an untagged (both-sides) row"
        );
    }

    // --- POST /api/activate (selection, and the layout that follows it) ---

    /// Selecting a clone is what brings it to the active layout. A preset activated while the
    /// operator was elsewhere never reached this clone, precisely so the fleet would not
    /// rebuild every Mutter session at once, so the switch is the only place left to apply it.
    #[tokio::test]
    async fn selecting_a_clone_pushes_the_active_layout_to_it() {
        let app = test_app();
        let (client, conn) = crate::mediaplane::accepted_conn("web-activate");
        app.media.insert_conn_for_test("w2", conn);
        app.store.mutate(|s| {
            for id in ["w1", "w2"] {
                s.hosts.push(wire::RmngClone {
                    id: id.into(),
                    host: id.into(),
                    managed: true,
                    ..Default::default()
                });
            }
            s.selected = Some("w1".into());
        });

        let _ = activate(
            State(app.clone()),
            Json(ActivateReq {
                id: Some("w2".into()),
            }),
        )
        .await;

        let got = crate::mediaplane::recv_now(&client).expect("the clone got a layout push");
        match serde_json::from_slice::<wire::socket::ServerMsg>(&got).unwrap() {
            wire::socket::ServerMsg::SetMonitors { monitors } => {
                assert_eq!(monitors, app.effective_monitors());
            }
            other => panic!("expected SetMonitors, got {other:?}"),
        }

        // Re-selecting the same clone is not a switch. Nothing changed, so nothing is pushed.
        let _ = activate(
            State(app.clone()),
            Json(ActivateReq {
                id: Some("w2".into()),
            }),
        )
        .await;
        assert!(
            crate::mediaplane::recv_now(&client).is_none(),
            "a no-op select pushed a layout"
        );
    }

    // --- GET /api/state (single-shot snapshot for the rmng CLI) ---

    // --- POST /api/clone + POST /api/fork (one request type, one plan) ---

    fn push_forkable(app: &App, id: &str) {
        app.store.mutate(|s| {
            s.hosts.push(wire::RmngClone {
                id: id.into(),
                host: id.into(),
                managed: true,
                base_tag: Some("rmng-p-0".into()),
                ..Default::default()
            });
        });
    }

    fn titled(title: &str) -> wire::CloneRequest {
        wire::CloneRequest {
            linear: Some(wire::LinearMeta {
                display_name: Some(title.into()),
                ..Default::default()
            }),
            ..Default::default()
        }
    }

    #[tokio::test]
    async fn clone_registers_an_op_and_answers_the_plan_error() {
        let app = test_app();
        let resp = clone(State(app.clone()), Json(titled("encoder scratch")))
            .await
            .unwrap()
            .0;
        assert_eq!(resp["ok"], true);
        let op: Operation = serde_json::from_value(resp["op"].clone()).unwrap();
        assert_eq!(op.kind, wire::OperationKind::Clone);
        assert!(app.store.get().operations.iter().any(|o| o.id == op.id));

        let err = clone(State(app.clone()), Json(wire::CloneRequest::default()))
            .await
            .unwrap_err();
        assert_eq!(err.0, StatusCode::BAD_REQUEST);
        assert!(err.1.contains("title is required"), "msg: {}", err.1);
    }

    #[tokio::test]
    async fn fork_resolves_its_source_and_records_it_on_the_op() {
        let app = test_app();
        push_forkable(&app, "old");
        push_forkable(&app, "new");
        let resp = fork(State(app.clone()), Json(wire::CloneRequest::default()))
            .await
            .unwrap()
            .0;
        let op: Operation = serde_json::from_value(resp["op"].clone()).unwrap();
        assert_eq!(op.source.as_deref(), Some("old"));
    }

    // --- sub clones: parent resolution + cascade delete ---

    fn push_clone(app: &App, id: &str, managed: bool, parent: Option<&str>) {
        app.store.mutate(|s| {
            s.hosts.push(wire::RmngClone {
                id: id.into(),
                host: id.into(),
                managed,
                parent: parent.map(str::to_string),
                ..Default::default()
            });
        });
    }

    /// Deleting a pool must not strand the clones bound to it.
    ///
    /// Pools are replaced wholesale by `PUT /api/config`, so an omitted pool is a deletion.
    /// `claude::rotate_once` skips a group it cannot find, so a clone left naming a deleted pool
    /// is never rebalanced again — it freezes on its last account, silently, forever.
    #[test]
    fn deleting_a_pool_repoints_its_clones_at_auto() {
        let app = test_app();
        let pool = |n: &str| wire::CloneGroup {
            name: n.into(),
            accounts: vec![],
        };
        let old = wire::AppConfig {
            groups: vec![pool("keep"), pool("doomed"), pool("gpt")],
            ..Default::default()
        };
        app.store.mutate(|s| {
            s.hosts = vec![
                wire::RmngClone {
                    id: "bound".into(),
                    group: Some("doomed".into()),
                    claude_group: Some("doomed".into()),
                    claude_selection: Some("auto".into()),
                    ..Default::default()
                },
                wire::RmngClone {
                    id: "survivor".into(),
                    group: Some("keep".into()),
                    claude_group: Some("keep".into()),
                    claude_selection: Some("auto".into()),
                    ..Default::default()
                },
                wire::RmngClone {
                    id: "pinned".into(),
                    claude_selection: Some("me@x.com".into()),
                    claude_account_email: Some("me@x.com".into()),
                    ..Default::default()
                },
                wire::RmngClone {
                    id: "mixed".into(),
                    group: Some("gpt".into()),
                    codex_group: Some("gpt".into()),
                    codex_selection: Some("auto".into()),
                    claude_selection: Some("me@x.com".into()),
                    claude_account_email: Some("me@x.com".into()),
                    ..Default::default()
                },
            ];
        });

        // Drop `doomed` and `gpt`; keep `keep`.
        let merged = wire::AppConfig {
            groups: vec![pool("keep")],
            ..Default::default()
        };
        heal_dangling_pool_bindings(&app, &old, &merged);

        let by_id = |id: &str| {
            app.store
                .get()
                .hosts
                .into_iter()
                .find(|h| h.id == id)
                .unwrap()
        };
        // The stranded clone keeps working, on `auto`, and no longer names a pool that is gone.
        let bound = by_id("bound");
        assert_eq!(bound.group, None);
        assert_eq!(bound.claude_selection.as_deref(), Some("auto"));
        assert_eq!(bound.claude_group, None);
        // A clone on a surviving pool is untouched — healing must be scoped to what was deleted.
        let survivor = by_id("survivor");
        assert_eq!(survivor.group.as_deref(), Some("keep"));
        assert_eq!(survivor.claude_selection.as_deref(), Some("auto"));
        assert_eq!(survivor.claude_group.as_deref(), Some("keep"));
        // A pinned clone is not a pool clone; an explicit pin is the operator's choice to keep.
        let pinned = by_id("pinned");
        assert_eq!(pinned.claude_selection.as_deref(), Some("me@x.com"));
        // A clone whose group is gone heals on both sides even when one side was pinned:
        // the pin stays (operator's choice) but the dead binding is gone.
        let mixed = by_id("mixed");
        assert_eq!(mixed.group, None);
        assert_eq!(mixed.codex_selection.as_deref(), Some("auto"));
        assert_eq!(mixed.codex_group, None);
        assert_eq!(mixed.claude_selection.as_deref(), Some("me@x.com"));
    }

    #[test]
    fn binding_to_an_unknown_pool_is_rejected() {
        let app = test_app();
        *app.cfg.write().unwrap() = wire::AppConfig {
            groups: vec![wire::CloneGroup {
                name: "team".into(),
                accounts: Vec::new(),
            }],
            ..Default::default()
        };
        let cfg = app.config();
        assert!(crate::clone_ops::validate_group(&cfg, Some("team")).is_ok());
        assert!(crate::clone_ops::validate_group(&cfg, None).is_ok());
        let err = crate::clone_ops::validate_group(&cfg, Some("typo")).unwrap_err();
        assert!(err.to_string().contains("typo"), "err: {err}");
    }

    #[tokio::test]
    async fn save_sweep_deletes_accounts_no_pool_claims() {
        let app = test_app();
        crate::claude::upsert_account(
            &app,
            crate::claude::StoredClaudeAccount {
                id: "kept".into(),
                email: "kept@x.com".into(),
                account_uuid: "uuid-kept".into(),
                org_uuid: String::new(),
                org_name: String::new(),
                active: true,
                access_token: "sk-ant-oat01-x".into(),
                refresh_token: String::new(),
                expires_at: 4_102_444_800_000,
                scopes: Vec::new(),
                last_refresh: None,
            },
        )
        .unwrap();
        crate::claude::upsert_account(
            &app,
            crate::claude::StoredClaudeAccount {
                id: "gone".into(),
                email: "gone@x.com".into(),
                account_uuid: "uuid-gone".into(),
                org_uuid: String::new(),
                org_name: String::new(),
                active: true,
                access_token: "sk-ant-oat01-x".into(),
                refresh_token: String::new(),
                expires_at: 4_102_444_800_000,
                scopes: Vec::new(),
                last_refresh: None,
            },
        )
        .unwrap();
        // Only kept@x.com is claimed; gone@x.com sits in no pool.
        *app.cfg.write().unwrap() = wire::AppConfig {
            groups: vec![wire::CloneGroup {
                name: "team".into(),
                accounts: vec!["kept@x.com".into()],
            }],
            ..Default::default()
        };
        crate::pool::sweep_ungrouped(&app).await.unwrap();
        assert!(app.claude.get_by_email("kept@x.com").is_some());
        assert!(app.claude.get_by_email("gone@x.com").is_none());
    }

    #[tokio::test]
    async fn delete_cascades_to_sub_clones() {
        let app = test_app();
        // Unmanaged rows so teardown needs no Docker; the cascade wiring is what we assert.
        push_clone(&app, "p", false, None);
        push_clone(&app, "c1", false, Some("p"));
        push_clone(&app, "c2", false, Some("p"));
        push_clone(&app, "other", false, None);

        delete(State(app.clone()), Json(DeleteReq { id: "p".into() }))
            .await
            .unwrap();

        // A delete op was enqueued for the parent and each of its sub clones, but not for the
        // unrelated top-level clone.
        let ops = app.store.get().operations;
        let deleting = |id: &str| {
            ops.iter()
                .any(|o| o.target == id && o.kind == wire::OperationKind::Delete)
        };
        assert!(deleting("p") && deleting("c1") && deleting("c2"));
        assert!(!deleting("other"));
    }

    // --- POST /api/hosts/:id/mcp + /exec (the rmng desktop / exec backends) ---

    #[tokio::test]
    async fn clone_mcp_unknown_clone_is_404() {
        let app = test_app(); // no clones registered
        let err = clone_mcp(
            State(app.clone()),
            AxPath("ghost".into()),
            Json(wire::McpCallRequest {
                tool: "screenshot".into(),
                args: json!({}),
            }),
        )
        .await
        .unwrap_err();
        assert_eq!(err.0, StatusCode::NOT_FOUND);
        assert!(err.1.contains("ghost"), "msg: {}", err.1);
    }

    #[tokio::test]
    async fn clone_exec_unknown_clone_is_404() {
        let app = test_app();
        let err = clone_exec(
            State(app.clone()),
            AxPath("ghost".into()),
            Json(wire::ExecRequest {
                cmd: vec!["echo".into(), "hi".into()],
                ..Default::default()
            }),
        )
        .await
        .unwrap_err();
        assert_eq!(err.0, StatusCode::NOT_FOUND);
    }

    #[tokio::test]
    async fn clone_exec_empty_cmd_is_400() {
        let app = test_app();
        let err = clone_exec(
            State(app.clone()),
            AxPath("anything".into()),
            Json(wire::ExecRequest::default()),
        )
        .await
        .unwrap_err();
        assert_eq!(err.0, StatusCode::BAD_REQUEST);
        assert!(err.1.contains("cmd"), "msg: {}", err.1);
    }

    /// Two managed clones on the rmng bridge, addressed the way Docker's IPAM addresses them.
    /// `pega-template` is the clone the fleet's images were committed from, so it is the one a
    /// stale key names.
    fn two_clones() -> App {
        let app = test_app();
        for (id, ip) in [("pega-template", "10.99.0.4"), ("pega-we-649", "10.99.0.6")] {
            app.store.mutate(|s| {
                s.hosts.push(wire::RmngClone {
                    id: id.into(),
                    host: id.into(),
                    managed: true,
                    local_ip: Some(ip.into()),
                    ..Default::default()
                })
            });
        }
        app
    }

    fn connect_info(ip: Option<std::net::IpAddr>) -> Option<ConnectInfo<std::net::SocketAddr>> {
        ip.map(|ip| ConnectInfo(std::net::SocketAddr::new(ip, 44444)))
    }

    /// Two clones on the rmng bridge, and the caller holds the wrong one's key while also
    /// naming the wrong one in its hostname header. That is the shape a clone born from an image
    /// that baked `pega-template`'s `/etc/environment` has for its whole life, and it is why
    /// neither of those is allowed to outrank the address the request arrived on.
    #[tokio::test]
    async fn the_address_outranks_anything_the_caller_says_about_itself() {
        let app = two_clones();
        let stale = app.clone_keys.mint("pega-template");
        let mut headers = HeaderMap::new();
        headers.insert("x-rmng-proxy-key", stale.parse().unwrap());
        headers.insert("x-rmng-clone", "pega-template".parse().unwrap());
        let peer = Some(std::net::IpAddr::from([10, 99, 0, 6]));

        assert_eq!(
            caller_clone(&app, &headers, peer).as_deref(),
            Some("pega-we-649")
        );
        let me = clone_self(State(app.clone()), connect_info(peer), headers.clone())
            .await
            .unwrap();
        assert_eq!(me.0.id, "pega-we-649");
    }

    /// An IPv4 peer on a dual-stack listener arrives mapped into IPv6, and the same clone has to
    /// come back.
    #[tokio::test]
    async fn a_v4_mapped_peer_resolves_to_the_same_clone() {
        let app = two_clones();
        let mapped = Some("::ffff:10.99.0.6".parse::<std::net::IpAddr>().unwrap());
        assert_eq!(
            caller_clone(&app, &HeaderMap::new(), mapped).as_deref(),
            Some("pega-we-649")
        );
    }

    /// An address that names no clone, which is every request from the operator's LAN, falls
    /// through to the headers rather than guessing.
    #[tokio::test]
    async fn an_address_off_the_bridge_falls_through_to_the_headers() {
        let app = two_clones();
        let lan = Some(std::net::IpAddr::from([10, 0, 0, 15]));
        let mut headers = HeaderMap::new();
        assert_eq!(caller_clone(&app, &headers, lan), None);
        headers.insert(
            "x-rmng-proxy-key",
            app.clone_keys.mint("pega-we-649").parse().unwrap(),
        );
        assert_eq!(
            caller_clone(&app, &headers, lan).as_deref(),
            Some("pega-we-649")
        );
    }

    /// Two rows on one address means the IP map is mid-refresh, so it answers nothing at all.
    #[tokio::test]
    async fn a_duplicated_address_is_not_an_identity() {
        let app = two_clones();
        app.store.mutate(|s| {
            for h in &mut s.hosts {
                h.local_ip = Some("10.99.0.6".into());
            }
        });
        let peer = Some(std::net::IpAddr::from([10, 99, 0, 6]));
        assert_eq!(caller_clone(&app, &HeaderMap::new(), peer), None);
    }

    #[tokio::test]
    async fn clone_self_from_an_unplaceable_caller_is_404_not_a_guess() {
        let app = two_clones();
        let err = clone_self(State(app.clone()), None, HeaderMap::new())
            .await
            .unwrap_err();
        assert_eq!(err.0, StatusCode::NOT_FOUND);
        assert!(err.1.contains("not running inside"), "msg: {}", err.1);
    }

    /// The hostname alone proves nothing. An operator laptop that happens to be named after a
    /// clone sends no key, and must stay outside the fleet.
    #[tokio::test]
    async fn a_hostname_without_a_key_is_not_a_clone() {
        let app = two_clones();
        let mut headers = HeaderMap::new();
        headers.insert("x-rmng-clone", "pega-we-649".parse().unwrap());
        assert_eq!(caller_clone(&app, &headers, None), None);
    }

    /// An unmanaged host's name is not an identity either, so the key still decides. This is
    /// also the old-CLI path: no hostname header at all.
    #[tokio::test]
    async fn the_key_still_answers_when_the_hostname_names_nothing() {
        let app = two_clones();
        let key = app.clone_keys.mint("pega-we-649");
        let mut headers = HeaderMap::new();
        headers.insert("x-rmng-proxy-key", key.parse().unwrap());
        assert_eq!(
            caller_clone(&app, &headers, None).as_deref(),
            Some("pega-we-649")
        );
        headers.insert("x-rmng-clone", "someones-laptop".parse().unwrap());
        assert_eq!(
            caller_clone(&app, &headers, None).as_deref(),
            Some("pega-we-649")
        );
    }

    #[tokio::test]
    async fn headless_clone_mcp_returns_conflict_with_reason() {
        let app = test_app();
        app.store.mutate(|s| {
            s.hosts.push(wire::RmngClone {
                id: "term-only".into(),
                host: "term-only".into(),
                managed: true,
                headless: true,
                ..Default::default()
            });
        });

        let err = clone_mcp(
            State(app.clone()),
            AxPath("term-only".into()),
            Json(wire::McpCallRequest {
                tool: "screenshot".into(),
                args: json!({}),
            }),
        )
        .await
        .unwrap_err();
        assert_eq!(err.0, StatusCode::CONFLICT);
        assert!(err.1.contains("headless"), "msg: {}", err.1);
    }

    #[tokio::test]
    async fn archived_clone_runtime_calls_return_conflict() {
        let app = test_app();
        app.store.mutate(|s| {
            s.hosts.push(wire::RmngClone {
                id: "stored".into(),
                host: "stored".into(),
                managed: true,
                archived: true,
                ..Default::default()
            });
        });

        let mcp = clone_mcp(
            State(app.clone()),
            AxPath("stored".into()),
            Json(wire::McpCallRequest {
                tool: "screenshot".into(),
                args: json!({}),
            }),
        )
        .await
        .unwrap_err();
        assert_eq!(mcp.0, StatusCode::CONFLICT);

        let chat = chat_send(
            State(app.clone()),
            AxPath("stored".into()),
            Json(ChatSendReq {
                text: "hello".into(),
            }),
        )
        .await
        .unwrap_err();
        assert_eq!(chat.0, StatusCode::CONFLICT);

        let abort = chat_abort(State(app), AxPath("stored".into()))
            .await
            .unwrap_err();
        assert_eq!(abort.0, StatusCode::CONFLICT);
    }

    #[test]
    fn exec_request_result_map_camel_case() {
        // Request: snake-cased Rust fields serialize as the camelCase wire the CLI sends.
        let req = wire::ExecRequest {
            cmd: vec!["cat".into()],
            user: Some("1000".into()),
            workdir: Some("/tmp".into()),
            env: vec!["A=1".into()],
            stdin_b64: Some("aGk=".into()),
            detach: false,
        };
        let v = serde_json::to_value(&req).unwrap();
        assert_eq!(v["cmd"][0], "cat");
        assert_eq!(v["stdinB64"], "aGk=");
        assert!(v.get("stdin_b64").is_none(), "must use camelCase key");
        // `detach` is omitted when false (skip_serializing_if) and present when set.
        assert!(
            v.get("detach").is_none(),
            "detach:false must be omitted from the wire"
        );
        let detached = serde_json::to_value(wire::ExecRequest {
            cmd: vec!["x".into()],
            detach: true,
            ..Default::default()
        })
        .unwrap();
        assert_eq!(detached["detach"], true);
        // Result: exitCode maps back onto the i64 exit_code field.
        let res: wire::ExecResult =
            serde_json::from_str(r#"{ "exitCode": 3, "stdout": "out", "stderr": "err" }"#).unwrap();
        assert_eq!(res.exit_code, 3);
        assert_eq!(res.stdout, "out");
        assert_eq!(res.stderr, "err");
    }

    #[test]
    fn parse_env_lines_keeps_assignments_and_unquoted_values() {
        // Real `systemctl --user show-environment` shape: one KEY=VALUE per line, values may
        // themselves contain `=` (DBUS address) and need no quoting. Blank lines and any
        // non-assignment noise are dropped.
        let out = "\
WAYLAND_DISPLAY=wayland-0
DISPLAY=:0
XDG_RUNTIME_DIR=/run/user/1000
DBUS_SESSION_BUS_ADDRESS=unix:path=/run/user/1000/bus
PATH=/home/rmng/.local/bin:/usr/bin

not a var line
";
        let got = parse_env_lines(out);
        assert_eq!(
            got,
            vec![
                "WAYLAND_DISPLAY=wayland-0".to_string(),
                "DISPLAY=:0".to_string(),
                "XDG_RUNTIME_DIR=/run/user/1000".to_string(),
                "DBUS_SESSION_BUS_ADDRESS=unix:path=/run/user/1000/bus".to_string(),
                "PATH=/home/rmng/.local/bin:/usr/bin".to_string(),
            ]
        );
    }

    #[test]
    fn a_shell_quoted_value_arrives_as_the_value_itself() {
        // PER-58. Every form below was measured against `systemctl --user show-environment`
        // inside a clone, not taken from the shell grammar.
        let out = "\
ANTHROPIC_MODEL=$'opus[1m]'
SPACED=$'a b'
APOSTROPHE=$'it\\'s'
BACKSLASH=$'back\\\\slash'
TABBED=$'tab\\there'
BELL=$'bell\\a'
CTRL=$'ctrl\\001byte'
DOLLAR=$'dollar$x'
UTF8=café
PLAIN=plainvalue
";
        assert_eq!(
            parse_env_lines(out),
            vec![
                "ANTHROPIC_MODEL=opus[1m]".to_string(),
                "SPACED=a b".to_string(),
                "APOSTROPHE=it's".to_string(),
                "BACKSLASH=back\\slash".to_string(),
                "TABBED=tab\there".to_string(),
                "BELL=bell\u{7}".to_string(),
                "CTRL=ctrl\u{1}byte".to_string(),
                "DOLLAR=dollar$x".to_string(),
                "UTF8=café".to_string(),
                "PLAIN=plainvalue".to_string(),
            ]
        );
    }

    #[test]
    fn an_octal_escape_is_one_byte_not_one_character() {
        // `é` is two bytes, and systemd escapes each on its own. Decoding per character would
        // hand the clone two characters of mojibake instead.
        assert_eq!(unquote_shell_value("$'caf\\303\\251'"), "café");
        assert_eq!(unquote_shell_value("$'caf\\xc3\\xa9'"), "café");
    }

    #[test]
    fn a_value_that_only_looks_quoted_is_left_alone() {
        // The opening `$'` is what marks systemd's quoting. Anything else is a value.
        assert_eq!(unquote_shell_value("plain"), "plain");
        assert_eq!(unquote_shell_value("'quoted'"), "'quoted'");
        assert_eq!(unquote_shell_value("$'unterminated"), "$'unterminated");
        assert_eq!(unquote_shell_value(""), "");
    }

    #[test]
    fn merge_env_lets_caller_override_and_appends_new() {
        let mut base = vec![
            "WAYLAND_DISPLAY=wayland-0".to_string(),
            "PATH=/session/bin".to_string(),
            "XDG_RUNTIME_DIR=/run/user/1000".to_string(),
        ];
        // Caller overrides PATH and adds a brand-new key; the untouched session vars remain.
        merge_env(
            &mut base,
            &["PATH=/caller/bin".to_string(), "FOO=1".to_string()],
        );
        assert_eq!(
            base,
            vec![
                "WAYLAND_DISPLAY=wayland-0".to_string(),
                "XDG_RUNTIME_DIR=/run/user/1000".to_string(),
                "PATH=/caller/bin".to_string(),
                "FOO=1".to_string(),
            ]
        );
    }

    /// End-to-end through the real router: the notes editor saves with `PUT` and the
    /// `{ blocks }` envelope, and reads the same shape back. Goes over a live loopback
    /// socket (not a direct handler call) so it also pins the route *method* — a `POST`-
    /// only route would 405 the frontend's `PUT`, which is exactly the save bug.
    #[tokio::test]
    async fn notes_put_then_get_round_trips_over_http() {
        let app = test_app();
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move { axum::serve(listener, router(app)).await.unwrap() });
        let base = format!("http://{addr}");
        let http = reqwest::Client::new();

        // A clone with no notes yet reads back an empty `blocks` array (not a bare `[]`).
        let empty: serde_json::Value = http
            .get(format!("{base}/api/notes/h1"))
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        assert_eq!(empty, serde_json::json!({ "blocks": [] }));

        // Save via PUT with the frontend's `{ blocks }` envelope → 204, no body.
        let doc = serde_json::json!({ "blocks": [{ "type": "paragraph", "id": "b1" }] });
        let put = http
            .put(format!("{base}/api/notes/h1"))
            .json(&doc)
            .send()
            .await
            .unwrap();
        assert_eq!(put.status(), reqwest::StatusCode::NO_CONTENT);

        // ...and the next GET returns exactly what was saved.
        let got: serde_json::Value = http
            .get(format!("{base}/api/notes/h1"))
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        assert_eq!(got, doc);
    }

    /// End-to-end through the real router: the ticket column saves its order with `PUT` and
    /// the `{ ticketIds }` envelope, and the patched state comes straight back.
    ///
    /// Two things this pins that a direct handler call could not. First the route itself:
    /// `/api/tickets/:id` is also a `PUT`, so `order` would be a perfectly good `:id` if the
    /// matcher preferred the parameter, and the save would silently try to write a Linear
    /// issue called "order". Second the reload path: a second `GET /api/state` proves the
    /// order is in the state document and not just in the response body.
    #[tokio::test]
    async fn ticket_order_put_round_trips_over_http() {
        let app = test_app();
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move { axum::serve(listener, router(app)).await.unwrap() });
        let base = format!("http://{addr}");
        let http = reqwest::Client::new();

        // Mixed case in, lowercase out: the browser ranks by lowercased id, so that is the
        // only case worth storing.
        let put = http
            .put(format!("{base}/api/tickets/order"))
            .json(&serde_json::json!({ "ticketIds": ["WE-142", "dev-7", "We-9"] }))
            .send()
            .await
            .unwrap();
        assert_eq!(put.status(), reqwest::StatusCode::OK);
        let patched: wire::ControlState = put.json().await.unwrap();
        assert_eq!(patched.ticket_order, vec!["we-142", "dev-7", "we-9"]);

        // ...and it survives into the state a reloading page reads.
        let state: wire::ControlState = http
            .get(format!("{base}/api/state"))
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        assert_eq!(state.ticket_order, vec!["we-142", "dev-7", "we-9"]);

        // An empty list is a real value (the operator cleared the arrangement), not a no-op.
        let cleared: wire::ControlState = http
            .put(format!("{base}/api/tickets/order"))
            .json(&serde_json::json!({ "ticketIds": [] }))
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        assert!(cleared.ticket_order.is_empty());
    }

    // --- POST /api/linear/upload-relay ---
    //
    // The route exists because a page cannot PUT to Linear's signed bucket URL. It holds no
    // key and never calls Linear, so what is worth pinning is narrow: whether the headers
    // and the bytes arrive as they left.

    #[test]
    fn signed_headers_are_forwarded_verbatim_and_hop_headers_are_not() {
        let parsed = relay_headers(
            r#"[{"key":"content-type","value":"image/png"},
                {"key":"x-goog-content-length-range","value":"0,7"},
                {"key":"Host","value":"elsewhere.example"},
                {"key":"content-length","value":"999"}]"#,
        )
        .unwrap();

        // The two the signature covers survive exactly. The two that describe this hop do not.
        assert_eq!(
            parsed,
            vec![
                ("content-type".to_string(), "image/png".to_string()),
                ("x-goog-content-length-range".to_string(), "0,7".to_string()),
            ]
        );
    }

    #[test]
    fn a_malformed_header_entry_is_refused_rather_than_dropped() {
        assert!(relay_headers("[{\"key\":\"content-type\"}]").is_err());
        assert!(relay_headers("[{\"key\":\"\",\"value\":\"x\"}]").is_err());
        assert!(relay_headers("{\"content-type\":\"image/png\"}").is_err());
        assert!(relay_headers("nonsense").is_err());
        assert!(relay_headers("[]").unwrap().is_empty());
    }

    #[test]
    fn a_bucket_refusal_names_the_reason_it_gave() {
        let expired = relay_failure(
            400,
            "<?xml version='1.0'?><Error><Code>ExpiredToken</Code><Message>…</Message></Error>",
        );
        assert!(expired.contains("expired"), "{expired}");
        assert!(expired.contains("60 seconds"), "{expired}");

        let signature = relay_failure(403, "<Error><Code>SignatureDoesNotMatch</Code></Error>");
        assert!(signature.contains("SignatureDoesNotMatch"), "{signature}");

        // A body with no XML at all still names the status rather than saying nothing.
        assert!(relay_failure(500, "").contains("500"));
    }

    /// The bytes and every header reach the target unchanged. A real PUT goes to Google, so
    /// this drives `relay_request` directly against a stub that answers with what it received,
    /// which is the way to observe the forwarding at all.
    #[tokio::test]
    async fn the_relay_sends_the_declared_content_type_and_the_size_range_it_was_given() {
        use axum::extract::Request;

        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let stub = Router::new().route(
            "/put",
            put(|req: Request| async move {
                let seen: Vec<String> = req
                    .headers()
                    .iter()
                    .map(|(k, v)| format!("{k}: {}", v.to_str().unwrap_or("")))
                    .collect();
                let body = axum::body::to_bytes(req.into_body(), 1 << 20)
                    .await
                    .unwrap();
                Json(json!({ "headers": seen, "len": body.len() }))
            }),
        );
        tokio::spawn(async move { axum::serve(listener, stub).await.unwrap() });

        let headers =
            relay_headers(r#"[{"key":"content-type","value":"image/png"},{"key":"x-goog-content-length-range","value":"0,8"}]"#)
                .unwrap();
        let bytes = b"\x89PNG\r\n\x1a\n".to_vec();
        let seen: serde_json::Value = relay_request(
            &reqwest::Client::new(),
            &format!("http://{addr}/put"),
            &headers,
        )
        .body(bytes.clone())
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();

        let lines = seen["headers"].as_array().unwrap();
        let has = |want: &str| lines.iter().any(|l| l.as_str() == Some(want));
        // Exactly what was declared, not a substitute: `application/octet-stream` here is a
        // 403 SignatureDoesNotMatch from the real bucket.
        assert!(has("content-type: image/png"), "{lines:?}");
        // Exactly the range that was signed: one byte outside it is a 400 EntityTooLarge.
        assert!(has("x-goog-content-length-range: 0,8"), "{lines:?}");
        assert_eq!(seen["len"].as_u64(), Some(bytes.len() as u64));
    }

    // --- GET /api/linear/asset ---
    //
    // The read half. A Linear `assetUrl` answers an unauthenticated GET with 401 and no
    // redirect, and `uploads.linear.app` leaves `authorization` out of its CORS allow-list, so
    // neither an `<img>` nor a `fetch` in the page can read one. This route holds a key and
    // hands the bytes back same-origin.

    /// An `assetUrl` names a file, not a team, so there is no workspace to pick a key from.
    /// Each configured key is tried until one is allowed to read it, the way `fetch_issue_any`
    /// answers the same question for issues. Driven against a stub, as the relay's forwarding
    /// test is, so the loop is observable at all.
    #[tokio::test]
    async fn the_asset_proxy_tries_every_configured_key_until_one_can_read_the_file() {
        use axum::extract::Request;
        use std::sync::atomic::{AtomicUsize, Ordering};

        let png = b"\x89PNG\r\n\x1a\nrmng".to_vec();
        let served = png.clone();
        let tries = Arc::new(AtomicUsize::new(0));
        let counter = tries.clone();

        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let stub = Router::new().route(
            "/asset",
            get(move |req: Request| {
                let (served, counter) = (served.clone(), counter.clone());
                async move {
                    counter.fetch_add(1, Ordering::SeqCst);
                    let key = req
                        .headers()
                        .get(header::AUTHORIZATION)
                        .and_then(|v| v.to_str().ok())
                        .unwrap_or("");
                    if key != "second" {
                        return (
                            StatusCode::UNAUTHORIZED,
                            [(header::CONTENT_TYPE, "application/json")],
                            b"{\"error\":\"unauthorized\"}".to_vec(),
                        );
                    }
                    (
                        StatusCode::OK,
                        [(header::CONTENT_TYPE, "image/png")],
                        served,
                    )
                }
            }),
        );
        tokio::spawn(async move { axum::serve(listener, stub).await.unwrap() });

        let app = test_app();
        let url = format!("http://{addr}/asset");

        // The second key is the one with access. The bytes and the upstream's own content
        // type come back, and both keys were spent getting there.
        let keys = vec!["first".to_string(), "second".to_string()];
        let resp = fetch_asset(&app.http, &url, &keys).await.unwrap();
        assert_eq!(resp.headers()[header::CONTENT_TYPE], "image/png");
        assert_eq!(resp.bytes().await.unwrap().to_vec(), png);
        assert_eq!(tries.load(Ordering::SeqCst), 2);

        // No key has access: the answer reports what Linear said about the last one tried.
        let (status, text) = fetch_asset(&app.http, &url, &["first".into(), "third".into()])
            .await
            .unwrap_err();
        assert_eq!(status, StatusCode::BAD_GATEWAY);
        assert!(text.contains("401"), "{text}");

        // No key configured at all says so, instead of reporting a network failure.
        let (_, text) = fetch_asset(&app.http, &url, &[]).await.unwrap_err();
        assert!(text.contains("no preset has a Linear API key"), "{text}");
    }

    /// Both Linear routes, against Linear, in the order the browser drives them.
    #[test]
    fn the_asset_proxy_takes_every_distinct_configured_key_in_config_order() {
        let preset = |key: &str| wire::Preset {
            linear_key: key.into(),
            ..Default::default()
        };
        let cfg = wire::AppConfig {
            presets: vec![
                preset(""),
                preset("K2"),
                preset("K1"),
                preset("K2"),
                preset("  "),
            ],
            ..Default::default()
        };
        assert_eq!(linear_keys(&cfg), vec!["K2".to_string(), "K1".to_string()]);
        assert!(linear_keys(&wire::AppConfig::default()).is_empty());
    }

    /// One asset through the whole read path: the type Linear declared reaches the browser as
    /// the type Linear declared, and the bytes arrive intact.
    #[tokio::test]
    async fn an_asset_is_served_as_the_type_linear_declared() {
        let png = b"\x89PNG\r\n\x1a\nrmng".to_vec();
        let served = png.clone();

        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let stub = Router::new().route(
            "/png",
            get(move || {
                let body = served.clone();
                async move { ([(header::CONTENT_TYPE, "image/png")], body) }
            }),
        );
        tokio::spawn(async move { axum::serve(listener, stub).await.unwrap() });

        let app = test_app();
        let ok = asset_response(
            &app.http,
            &format!("http://{addr}/png"),
            &["k".to_string()],
            Duration::from_secs(10),
        )
        .await
        .unwrap();
        assert_eq!(ok.status(), StatusCode::OK);
        assert_eq!(ok.headers()[header::CONTENT_TYPE], "image/png");
        let bytes = axum::body::to_bytes(ok.into_body(), usize::MAX)
            .await
            .unwrap();
        assert_eq!(bytes.to_vec(), png);
    }

    /// The deadline bounds the request, not each key attempt.
    ///
    /// Per attempt it is a multiplier: two keys against a target that never answers measured
    /// 40.002s of held connection at a 20-second per-attempt timeout, and five presets would
    /// be 100s. Three keys here, one budget, and the whole thing has to end inside a budget
    /// and a bit rather than three of them.
    #[tokio::test]
    async fn the_asset_deadline_bounds_the_request_and_not_each_key() {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        // Accepts and then never writes a byte, which is the shape a stalled fetch has.
        tokio::spawn(async move {
            let mut held = Vec::new();
            while let Ok((sock, _)) = listener.accept().await {
                held.push(sock);
            }
        });

        let app = test_app();
        let keys = vec!["one".to_string(), "two".to_string(), "three".to_string()];
        let budget = Duration::from_millis(400);
        let started = std::time::Instant::now();
        let (status, text) = asset_response(&app.http, &format!("http://{addr}/x"), &keys, budget)
            .await
            .unwrap_err();
        let took = started.elapsed();

        println!("three keys, one {budget:?} budget, stalled target: {took:?} -> {status} {text}");
        assert_eq!(status, StatusCode::GATEWAY_TIMEOUT, "{text}");
        assert!(text.contains("within 400ms"), "{text}");
        // Three keys times the budget would be 1.2s. Generous headroom, and still nowhere
        // near what a per-attempt bound would take.
        assert!(
            took < budget * 2,
            "one budget for three keys, took {took:?}"
        );
    }

    /// The bytes are forwarded as they arrive, never collected first.
    ///
    /// Reading the body into a `Vec` measured VmHWM 17604kB to 56604kB for one oversized
    /// fetch, which is memory an unauthenticated caller pins per request. The stub here holds
    /// its second half back until the client has read its first, so a proxy that buffers
    /// cannot answer at all and this test times out instead of passing.
    #[tokio::test]
    async fn an_asset_is_forwarded_as_it_arrives_rather_than_collected_first() {
        let (tx, rx) = tokio::sync::oneshot::channel::<()>();
        let gate = Arc::new(tokio::sync::Mutex::new(Some(rx)));

        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let stub = Router::new().route(
            "/slow",
            get(move || {
                let gate = gate.clone();
                async move {
                    let stream = futures::stream::once(async move {
                        Ok::<_, std::io::Error>(vec![b'a'; 64 * 1024])
                    })
                    .chain(futures::stream::once(async move {
                        let rx = gate.lock().await.take().unwrap();
                        let _ = rx.await;
                        Ok::<_, std::io::Error>(vec![b'b'; 16])
                    }));
                    (
                        [(header::CONTENT_TYPE, "image/png")],
                        axum::body::Body::from_stream(stream),
                    )
                }
            }),
        );
        tokio::spawn(async move { axum::serve(listener, stub).await.unwrap() });

        let app = test_app();
        let proxy = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let proxy_addr = proxy.local_addr().unwrap();
        let (client, upstream) = (app.http.clone(), format!("http://{addr}/slow"));
        let router = Router::new().route(
            "/asset",
            get(move || {
                let (client, upstream) = (client.clone(), upstream.clone());
                async move {
                    asset_response(
                        &client,
                        &upstream,
                        &["k".to_string()],
                        Duration::from_secs(20),
                    )
                    .await
                }
            }),
        );
        tokio::spawn(async move { axum::serve(proxy, router).await.unwrap() });

        let mut got = reqwest::Client::new()
            .get(format!("http://{proxy_addr}/asset"))
            .send()
            .await
            .unwrap();
        assert_eq!(got.status(), reqwest::StatusCode::OK);

        // The head of the body arrives while the tail is still held back upstream.
        let first = tokio::time::timeout(Duration::from_secs(5), got.chunk())
            .await
            .expect("a buffering proxy cannot answer until the stub finishes")
            .unwrap()
            .unwrap();
        assert_eq!(first[0], b'a');

        tx.send(()).unwrap();
        let mut rest = first.len();
        while let Some(chunk) = got.chunk().await.unwrap() {
            rest += chunk.len();
        }
        assert_eq!(rest, 64 * 1024 + 16);
    }

    /// The cap holds whether the length was declared or not.
    ///
    /// A declared length past it is refused before a byte is read. Without one the count runs
    /// as the bytes arrive, so a body that declares nothing is cut off at the same place.
    #[tokio::test]
    async fn an_asset_past_the_cap_is_refused_declared_or_not() {
        // Hand-written, because axum sets `content-length` from the body it is given and this
        // stub's whole point is a declared length whose bytes never come.
        let raw = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let raw_addr = raw.local_addr().unwrap();
        tokio::spawn(async move {
            use tokio::io::AsyncWriteExt;
            let mut held = Vec::new();
            while let Ok((mut sock, _)) = raw.accept().await {
                let head = format!(
                    "HTTP/1.1 200 OK\r\ncontent-type: image/png\r\ncontent-length: {}\r\n\r\n",
                    LINEAR_ASSET_MAX_BYTES as u64 + 1
                );
                sock.write_all(head.as_bytes()).await.unwrap();
                sock.flush().await.unwrap();
                held.push(sock);
            }
        });

        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let stub = Router::new().route(
            "/chunked",
            get(|| async {
                // 33MB in 1MB pieces, no length declared.
                let stream = futures::stream::iter(
                    (0..33).map(|_| Ok::<_, std::io::Error>(vec![0u8; 1024 * 1024])),
                );
                (
                    [(header::CONTENT_TYPE, "image/png")],
                    axum::body::Body::from_stream(stream),
                )
            }),
        );
        tokio::spawn(async move { axum::serve(listener, stub).await.unwrap() });

        let app = test_app();
        let keys = vec!["k".to_string()];
        let budget = Duration::from_secs(30);

        let (status, text) = asset_response(
            &app.http,
            &format!("http://{raw_addr}/declared"),
            &keys,
            budget,
        )
        .await
        .unwrap_err();
        assert_eq!(status, StatusCode::BAD_GATEWAY);
        assert!(text.contains("32MB"), "{text}");

        // No length to go on: the response starts, and the body stops at the cap.
        let ok = asset_response(&app.http, &format!("http://{addr}/chunked"), &keys, budget)
            .await
            .unwrap();
        assert_eq!(ok.status(), StatusCode::OK);
        let cut = axum::body::to_bytes(ok.into_body(), usize::MAX).await;
        assert!(cut.is_err(), "an over-cap body must not read to completion");
    }

    // What stays here is the control-server half of the boundary: the internal token-delta
    // intake's auth.

    /// Spin up `/events` and read the opening bytes. The multiplexed streams send a
    /// snapshot on connect: the default (unnamed) `ControlState` frame plus the named
    /// `stats` and `version` frames. Guards the stream `select` wiring.
    #[tokio::test]
    async fn events_stream_multiplexes_snapshots_on_connect() {
        use futures::stream::StreamExt;
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move { axum::serve(listener, router(test_app())).await.unwrap() });

        let resp = reqwest::Client::new()
            .get(format!("http://{addr}/events"))
            .header("accept", "text/event-stream")
            .send()
            .await
            .unwrap();
        assert!(resp.status().is_success());

        let mut stream = resp.bytes_stream();
        let mut buf = String::new();
        while let Ok(Some(chunk)) =
            tokio::time::timeout(Duration::from_secs(5), stream.next()).await
        {
            buf.push_str(&String::from_utf8_lossy(&chunk.unwrap()));
            let seen = buf.replace(' ', "");
            if seen.contains("event:stats") && seen.contains("event:version")
            {
                break;
            }
        }
        let seen = buf.replace(' ', "");
        assert!(seen.contains("data:"), "no default state frame in: {buf:?}");
        assert!(
            seen.contains("event:stats"),
            "no stats snapshot in: {buf:?}"
        );
        // The browser reloads when this changes between connections, so it has to be here
        // on every connect and it has to carry a value.
        assert!(
            seen.contains("event:version"),
            "no build identity in: {buf:?}"
        );
        assert!(
            seen.contains("\"buildId\":\"boot-"),
            "build identity should fall back to a boot id with no image label: {buf:?}"
        );
    }

    fn layout(client: &str, sizes: &[(u32, u32)]) -> wire::ClientLayout {
        wire::ClientLayout {
            client: client.into(),
            label: "desktop".into(),
            monitors: sizes
                .iter()
                .map(|&(width, height)| wire::MonitorSpec { width, height, x: 0, y: 0, primary: false })
                .collect(),
            scroll_mode: wire::ScrollMode::Auto,
            scroll_speed: 100.0,
        }
    }

    /// The layout in force is the last one a client sent, whichever client that was; the same
    /// layout again changes nothing.
    #[tokio::test]
    async fn the_last_client_that_sends_its_layout_has_it() {
        let app = test_app();
        let claim = |l: wire::ClientLayout| layout_claim(State(app.clone()), Json(l));
        assert_eq!(app.effective_monitors(), wire::default_monitors());

        let phone = layout("phone", &[(1426, 972)]);
        assert_eq!(claim(phone.clone()).await.unwrap().0["changed"], true);
        assert_eq!(app.store.get().layout.unwrap().client, "phone");
        let m = app.effective_monitors();
        assert_eq!((m.len(), m[0].width, m[0].primary), (1, 1426, true));
        assert_eq!(claim(phone).await.unwrap().0["changed"], false);

        let desk = layout("desk", &[(1920, 1080), (2560, 1440)]);
        assert_eq!(claim(desk).await.unwrap().0["changed"], true);
        assert_eq!(app.store.get().layout.unwrap().client, "desk");
        assert_eq!(app.effective_monitors().len(), 2);
    }

    /// A layout is made one the clones take: even sides in range, monitor 0 the only primary
    /// one, at most MAX_MONITORS; one with no monitor or no client id is refused.
    #[tokio::test]
    async fn a_claimed_layout_is_made_sane() {
        let app = test_app();
        let mut l = layout("x", &[(1427, 99_999), (10, 1080)]);
        l.monitors[1].primary = true;
        l.scroll_speed = f64::NAN;
        let _ = layout_claim(State(app.clone()), Json(l)).await.unwrap();
        let m = app.effective_monitors();
        assert_eq!((m[0].width, m[0].height, m[0].primary), (1426, MAX_SIDE, true));
        assert_eq!((m[1].width, m[1].primary), (MIN_SIDE, false));
        assert_eq!(app.effective_scroll().1, 100.0);

        let many = layout("x", &[(1920, 1080); 12]);
        let _ = layout_claim(State(app.clone()), Json(many)).await.unwrap();
        assert_eq!(app.effective_monitors().len(), MAX_MONITORS);

        assert!(layout_claim(State(app.clone()), Json(layout("x", &[]))).await.is_err());
        assert!(layout_claim(State(app.clone()), Json(layout(" ", &[(1920, 1080)]))).await.is_err());
    }

    /// Pages go back to the server on each load, so the installed app opens the newest build;
    /// code files keep normal caching. `/` is the shell around the app. Needs a frontend
    /// build, so it passes without one.
    #[tokio::test]
    async fn pages_are_not_cached_and_code_files_are() {
        let Some(dir) = crate::assets::static_dir() else {
            return;
        };
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move { axum::serve(listener, router(test_app())).await.unwrap() });
        let cache = |path: String| async move {
            let resp = reqwest::get(format!("http://{addr}{path}")).await.unwrap();
            assert!(resp.status().is_success(), "{path}: {}", resp.status());
            resp.headers()
                .get(header::CACHE_CONTROL)
                .map(|v| v.to_str().unwrap().to_string())
        };

        for page in ["/", "/?monitor=1", "/app", "/app?monitor=1", "/screen-area"] {
            assert_eq!(cache(page.into()).await.as_deref(), Some("no-cache"), "{page}");
        }
        // `/` is the shell, `/app` the app in its frame
        let body = |path: &'static str| async move {
            reqwest::get(format!("http://{addr}{path}")).await.unwrap().text().await.unwrap()
        };
        assert!(body("/").await.contains("rmngShell"));
        assert!(!body("/app").await.contains("rmngShell"));
        let code = std::fs::read_dir(dir.join("assets"))
            .unwrap()
            .map(|e| e.unwrap().file_name().into_string().unwrap())
            .find(|n| n.ends_with(".js"))
            .unwrap();
        assert_eq!(cache(format!("/assets/{code}")).await, None);
    }

    /// Old addresses go to the home page. Needs a frontend build, so it passes without one.
    #[tokio::test]
    async fn old_addresses_go_to_the_home_page() {
        if crate::assets::static_dir().is_none() {
            return;
        }
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move { axum::serve(listener, router(test_app())).await.unwrap() });
        let client = reqwest::Client::builder().redirect(reqwest::redirect::Policy::none()).build().unwrap();
        for old in ["/ng", "/ng/", "/ng?clone=a", "/ng/app?control-panel", "/ng/screen-area", "/viewer?monitor=1"] {
            let resp = client.get(format!("http://{addr}{old}")).send().await.unwrap();
            assert_eq!(resp.status(), StatusCode::PERMANENT_REDIRECT, "{old}");
            assert_eq!(resp.headers()[header::LOCATION], "/", "{old}");
        }
    }

    #[test]
    fn the_build_id_is_stable_until_an_image_revision_replaces_it() {
        let app = App::test_app();
        let boot = app.build_id();

        assert!(
            boot.starts_with("boot-"),
            "dev runs get a per-boot id, got {boot}"
        );
        assert_eq!(
            app.build_id(),
            boot,
            "must not change while the process lives"
        );

        // An image built without `GIT_SHA` labels an empty revision; keep the boot id rather
        // than publish an empty identity every client would compare equal.
        app.set_build_id("");
        assert_eq!(app.build_id(), boot);

        app.set_build_id("2ae7f50");
        assert_eq!(app.build_id(), "2ae7f50");
    }
}

#[cfg(test)]
mod playbook_tests {
    use super::*;

    fn cfg_with(global: &str) -> wire::AppConfig {
        wire::AppConfig {
            agent_playbook: global.into(),
            ..Default::default()
        }
    }
    fn preset_with(pb: &str) -> wire::Preset {
        wire::Preset {
            name: "p".into(),
            agent_playbook: pb.into(),
            ..Default::default()
        }
    }

    #[test]
    fn global_only_when_no_preset() {
        assert_eq!(compose_playbook(&cfg_with("BASE"), None), "BASE");
    }

    #[test]
    fn global_only_when_preset_field_empty() {
        assert_eq!(
            compose_playbook(&cfg_with("BASE"), Some(&preset_with("  "))),
            "BASE"
        );
    }

    #[test]
    fn appends_preset_after_global_with_blank_line() {
        assert_eq!(
            compose_playbook(&cfg_with("BASE"), Some(&preset_with("EXTRA"))),
            "BASE\n\nEXTRA"
        );
    }

    // ---- compose_global_prompt (layers a + c) ----

    fn cfg_global(a: &str) -> wire::AppConfig {
        wire::AppConfig {
            global_prompt: a.into(),
            ..Default::default()
        }
    }
    fn preset_global(c: &str) -> wire::Preset {
        wire::Preset {
            name: "p".into(),
            global_prompt: c.into(),
            ..Default::default()
        }
    }

    #[test]
    fn global_prompt_is_a_then_c() {
        // a only (no preset / empty c) → just a; a+c → joined with a blank line.
        assert_eq!(compose_global_prompt(&cfg_global("A"), None), "A");
        assert_eq!(
            compose_global_prompt(&cfg_global("A"), Some(&preset_global("   "))),
            "A"
        );
        assert_eq!(
            compose_global_prompt(&cfg_global("A"), Some(&preset_global("C"))),
            "A\n\nC"
        );
    }

    // --- the /cc tombstone ---------------------------------------------------------------
}
