//! Control-plane state — broadcast over `/events` and persisted to `state.json`.
//!
//! The TypeScript bindings in `frontend/app/lib/wire/` are generated from these types, and
//! the `rmng` CLI parses the same JSON.

use serde::{Deserialize, Serialize};
use ts_rs::TS;

use super::config::CloneGroup;

/// One monitor in the global desired layout: size, position (top-left in the unified
/// desktop, pixels) and whether it's primary. `x`/`y`/`primary` default for back-compat
/// with size-only configs.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, TS)]
#[ts(export, export_to = "../../../frontend/app/lib/wire/")]
pub struct MonitorSpec {
    pub width: u32,
    pub height: u32,
    #[serde(default)]
    pub x: u32,
    #[serde(default)]
    pub y: u32,
    #[serde(default)]
    pub primary: bool,
}

/// The monitor layout in force: the one of the client the operator used last.
///
/// Each client (a desktop browser, a phone) keeps its own layout in its own
/// browser storage, and sends it on each real action of the operator in it while its window
/// is in the foreground (`POST /api/layout/claim`). The server keeps only the last one it got,
/// and gives the clones its monitors. Never set: the built-in default ([`default_monitors`]).
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, TS)]
#[serde(rename_all = "camelCase")]
#[ts(export, export_to = "../../../frontend/app/lib/wire/")]
pub struct ClientLayout {
    /// The client that sent it: a random id the client keeps.
    pub client: String,
    /// What the client is, for people: "desktop" or "phone".
    #[serde(default)]
    pub label: String,
    /// Monitor 0 is the primary one.
    pub monitors: Vec<MonitorSpec>,
    /// How the viewer reads wheel events.
    #[serde(default)]
    pub scroll_mode: ScrollMode,
    /// Scroll distance in percent: 100 sends what the device reported, a negative speed
    /// scrolls the other way.
    #[serde(default = "default_scroll_speed")]
    pub scroll_speed: f64,
}

/// The monitors before any client sent a layout: two 2560×1440 side by side, the primary on
/// the right.
pub fn default_monitors() -> Vec<MonitorSpec> {
    vec![
        MonitorSpec { width: 2560, height: 1440, x: 2560, y: 0, primary: true },
        MonitorSpec { width: 2560, height: 1440, x: 0, y: 0, primary: false },
    ]
}

fn default_scroll_speed() -> f64 {
    100.0
}

/// How the viewer reads wheel events: `Auto` tells a mouse wheel from a trackpad per event,
/// `Trackpad` and `Mouse` take every event as one of them.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize, TS)]
#[serde(rename_all = "lowercase")]
#[ts(export, export_to = "../../../frontend/app/lib/wire/")]
pub enum ScrollMode {
    #[default]
    Auto,
    Trackpad,
    Mouse,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, TS)]
#[serde(rename_all = "lowercase")]
#[ts(export, export_to = "../../../frontend/app/lib/wire/")]
pub enum Provider {
    Claude,
    Codex,
}

/// One column of the board (the web app's Clones tab), holding clone ids top to bottom.
///
/// A clone the operator has not filed anywhere is not stored: the board draws it in the
/// first column, which is how a newly created clone shows up without anyone writing it here
/// first. Ids of clones that no longer exist are harmless — the board ignores them, and the
/// next move rewrites the column without them.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, TS, Default)]
#[serde(rename_all = "camelCase")]
#[ts(export, export_to = "../../../frontend/app/lib/wire/")]
pub struct BoardColumn {
    pub id: String,
    pub title: String,
    #[serde(default)]
    pub clone_ids: Vec<String>,
    /// Dropping a clone here archives it, and dragging one out starts it again.
    ///
    /// This is a rule about the *gesture*, not a filter on the contents: a clone archived
    /// from its own menu stays in whatever column it was already in. Nothing enforces that
    /// the two agree, which is what lets the card sit still while the server works — the
    /// column is where the operator put it, and `archived` is what the server made of it.
    #[serde(default)]
    pub archive: bool,
}

/// Server-owned lifecycle state. Docker supplies container liveness; `working` versus `idle`
/// answers one question about the clone's agent, "will it get any further without a person",
/// so a clone that has finished, asked something, or wedged all read `idle`.
///
/// `unknown` is the fourth answer, and it is about US rather than about the clone: the judge
/// that decides `working` could not be reached, and the files could not settle this session on
/// their own. It exists because `idle` had been carrying two meanings — "I know it is idle" and
/// "I cannot tell" — and an outage at the provider turned the whole fleet into the second while
/// it read as the first. A clone reading `unknown` may well be working; nothing here knows.
///
/// **`Unknown` is deliberately not part of the wire vocabulary.** The `rmng` CLI is injected
/// into a clone when it is created and existing clones keep theirs across a server upgrade, so
/// the fleet is full of binaries compiled against the three-value enum. Serde fails the WHOLE
/// document on an unknown variant, which would break `rmng clone ls`, `ssh`, `select` and `bind`
/// in every pre-existing clone for exactly as long as an outage lasted. A new struct FIELD is
/// ignored by those parsers; a new enum VALUE is not, so the fourth state travels as
/// [`RmngClone::activity_unknown`] and this serializes as `idle` — which is what those clients
/// showed for an unreachable judge before any of this existed.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Deserialize, TS)]
#[serde(rename_all = "lowercase")]
#[ts(export, export_to = "../../../frontend/app/lib/wire/")]
pub enum MonitorState {
    Working,
    Idle,
    Offline,
    /// Never serialized under this name. See the type docs.
    #[serde(skip)]
    #[ts(skip)]
    Unknown,
}

impl serde::Serialize for MonitorState {
    fn serialize<S: serde::Serializer>(&self, s: S) -> Result<S::Ok, S::Error> {
        s.serialize_str(match self {
            Self::Working => "working",
            Self::Idle | Self::Unknown => "idle",
            Self::Offline => "offline",
        })
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, TS, Default)]
#[serde(rename_all = "camelCase")]
// The Rust type is `RmngClone` (a bare `Clone` would shadow `std::clone::Clone`); the
// exported TypeScript type and every user-facing reference is a plain `Clone`.
#[ts(
    export,
    rename = "Clone",
    export_to = "../../../frontend/app/lib/wire/"
)]
pub struct RmngClone {
    /// Stable id; equals the Docker container name for a managed clone.
    pub id: String,
    /// Endpoint hostname/IP for unmanaged rows. Display-only on managed clones (it
    /// records the container name == `id`; dials resolve via Docker DNS / inspect).
    pub host: String,
    /// True for a managed clone: a Docker container whose *name equals this clone's id*
    /// backs it (every Docker call addresses it by that name — no stored container id).
    /// False is a plain unmanaged row (legacy/hand-added, deletable in the UI). Old
    /// `state.json` rows carrying the retired `ctid`/`container` keys load as
    /// unmanaged — serde drops the stale keys.
    #[serde(default)]
    pub managed: bool,
    /// True when this managed clone is intentionally stopped but retained. Its container,
    /// named volumes, notes, and chat history remain available for a later unarchive.
    #[serde(default)]
    pub archived: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub source: Option<String>,
    /// Email of the imported Claude account whose access token is written into this clone's
    /// `~/.claude/.credentials.json`. The control-server owns the refresh lifecycle and
    /// re-pushes on every rotation; the clone never holds a refresh token.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub claude_account_email: Option<String>,
    /// Name of the Claude group this clone is balanced within (sticky — it moves only
    /// when its account exhausts); `None` when bound to a single fixed account. When
    /// set, `claude_account_email` holds the current pick.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub claude_group: Option<String>,
    /// The operator's Claude *selection*: `"auto"` or an account email (a pin — any
    /// imported account, even outside the clone's group). Distinguishes an auto-managed
    /// clone (server picks the best account in scope and may hot-swap it) from one pinned
    /// to a fixed account — `claude_account_email` alone can't tell these apart. Group
    /// binding moved to the shared [`RmngClone::group`]: with a group set, an `"auto"`
    /// selection resolves inside it, otherwise fleet-wide. Every writer stores it through
    /// the control-server's `pool::normalize_selection`, which stores a legacy `"none"` as
    /// `"auto"`; a retired `"group:<name>"` from an old client is stored as sent and still
    /// binds that group.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub claude_selection: Option<String>,
    /// Email of the imported Codex (ChatGPT) account whose token is written into this
    /// clone's `~/.codex/auth.json`. Independent of `claude_account_email` — a clone can
    /// hold both. `None` when no Codex account is assigned.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub codex_account_email: Option<String>,
    /// Name of the Codex group this clone is balanced within (sticky, like `claude_group`);
    /// `None` when bound to a single fixed Codex account.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub codex_group: Option<String>,
    /// The operator's Codex *selection*: `"auto"` or an account email (a pin) — the
    /// Codex twin of `claude_selection`. Group binding is shared (see [`RmngClone::group`]).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub codex_selection: Option<String>,
    /// Name of the single account pool this clone draws BOTH providers' accounts from
    /// (`None` = no pool). With a group set, an `"auto"` per-side selection resolves to
    /// the least-used member of that side's provider inside the group; an explicit email
    /// on a side overrides the group for that side only. `claude_group` /
    /// `codex_group` record the group each side's current account was picked from.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub group: Option<String>,
    /// Lowercase Linear workspace name / ticket prefix (e.g. `"we"`). An open
    /// string: the workspace set is config (Settings → Linear API keys), not an enum.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub linear_workspace: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub linear_ticket: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub linear_ticket_url: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub linear_branch: Option<String>,
    /// Clone preset name used at creation. New control-server versions persist this so
    /// reconciliation can rebuild `/etc/environment` without relying on a guest-side
    /// legacy env file. Older clones may not have it.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub preset_name: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub display_name: Option<String>,
    /// The operator renamed the clone (`PUT /api/hosts/:id/name`): `display_name` is their
    /// name, and the UI shows it over the live title of the clone's ticket. False: the
    /// ticket's title shows when there is one, `display_name` (set at create) otherwise.
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub named: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub linear_label: Option<String>,
    /// Current server-owned lifecycle state. Derived from Docker liveness plus the clone's own
    /// Claude Code session registry and agent hooks, never reported by a clone-local process.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub monitor_state: Option<MonitorState>,
    /// Whether `monitor_state` is a reading at all, or only the absence of one.
    ///
    /// Set when the judge that decides `working` could not be reached and the files could not
    /// settle the clone on their own. `monitor_state` reads `idle` alongside it, which is what
    /// an older client showed in that situation anyway — so a client that does not know this
    /// field is exactly as right as it was before, and one that does can say "no reading"
    /// instead of asserting the agent stopped. A clone flagged here may well be working.
    #[serde(default)]
    pub activity_unknown: bool,
    /// The clone container's IPv4 on the rmng bridge network — the address other
    /// clones can dial it at directly (alongside its `id`, which Docker's embedded
    /// DNS resolves to the same clone). Populated by the monitor poller from a Docker
    /// inspect each tick; `None` for unmanaged rows or a stopped/detached container.
    /// A recreated container's new IP self-heals on the next poll.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub local_ip: Option<String>,
    /// Set when a clone transitions from `working` to `idle`/`offline` while it is not selected.
    /// Clearing the selection state is an explicit operator action, not a clone report.
    #[serde(default)]
    pub unread: bool,
    /// A headless clone has **no desktop**: its display (`gnome-headless.service`) and capture
    /// daemon (`rmng-clone-daemon.service`) are disabled at create time, so it streams no video.
    /// Selecting it drives the viewer's tmux tab view instead of an H.264 desktop stream (see
    /// the control-server `termplane`). Created from the same template as a regular clone.
    #[serde(default)]
    pub headless: bool,
    /// The id of this clone's parent, when it is a sub clone. One level deep only — a clone
    /// that has a parent is never itself a parent. `None` = top-level. Purely cosmetic
    /// grouping in the sidebar and `rmng clone ls`; a sub clone is otherwise an ordinary managed
    /// clone (its own group binding, router key, tokens, and video). Cascade-deleted with
    /// its parent.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub parent: Option<String>,
    /// Gen-2 home dataset name, e.g. `tank/rmng/homes/<id>`. `None` on pre-gen-2 rows
    /// (serde-defaulted so old `state.json` loads); the dataset bind mount on the
    /// container marks a gen-2 clone, no separate gen label is kept.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub dataset: Option<String>,
    /// Derived image tag this clone was created from (`rmng-p-<hash>`). Recorded so
    /// fork and rebase resolve the same base, and delete can purge the tag when no
    /// remaining clone references it.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub base_tag: Option<String>,
    /// Whether the clone-daemon currently holds its media-socket session. Volatile:
    /// overlaid at `/api/state` serve time from the live connection table, never
    /// a persisted fact (a `state.json` copy may hold a stale value). Headless and
    /// archived clones read false — no daemon runs there to connect.
    #[serde(default)]
    pub daemon_connected: bool,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, TS)]
#[serde(rename_all = "lowercase")]
#[ts(export, export_to = "../../../frontend/app/lib/wire/")]
pub enum OperationKind {
    Clone,
    Delete,
    Archive,
    Unarchive,
    /// Pull the clone template from a registry.
    Pull,
    /// Warm a gen-2 derived image tag without creating (`POST /api/images/prebuild`).
    Prebuild,
    /// Self-update the control-server: pull a new image + swap the running container.
    Update,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, TS)]
#[serde(rename_all = "lowercase")]
#[ts(export, export_to = "../../../frontend/app/lib/wire/")]
pub enum OperationStatus {
    Running,
    Done,
    Error,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, TS)]
#[serde(rename_all = "camelCase")]
#[ts(export, export_to = "../../../frontend/app/lib/wire/")]
pub struct Operation {
    pub id: String,
    pub kind: OperationKind,
    /// Clone id being created, archived, restored, or removed; image reference for template jobs.
    pub target: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub source: Option<String>,
    pub status: OperationStatus,
    /// Current step key (maps to a coarse percentage in the UI).
    pub step: String,
    /// 0–100.
    pub pct: f64,
    pub message: String,
    /// Rolling log lines for the operation.
    #[serde(default)]
    pub log: Vec<String>,
    pub started_at: i64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub finished_at: Option<i64>,
}

/// Live per-container resource usage, sampled by the monitor poller each tick and pushed
/// to the frontend as a named `stats` SSE event carrying a `{ hostId: ContainerStats }`
/// map. Deliberately NOT a field of [`ControlState`] / [`RmngClone`]: it changes every tick, so
/// routing it through the state store would rewrite `state.json` every few seconds (every
/// `ControlState` mutation persists — see the control-server's `state.rs`). It rides the
/// same `/events` stream on a separate SSE-only bus instead.
#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize, TS)]
#[serde(rename_all = "camelCase")]
#[ts(export, export_to = "../../../frontend/app/lib/wire/")]
pub struct ContainerStats {
    /// CPU use as a percentage of total host capacity (100 == every available core busy).
    pub cpu_pct: f64,
    /// RAM usage excluding reclaimable page cache, plus swap usage, in bytes. Tmpfs and
    /// shared-memory charges remain included.
    pub mem_used: u64,
    /// RAM plus swap limit in bytes; 0 when either cgroup limit is unbounded or unavailable.
    pub mem_limit: u64,
}

/// Live resource usage for the entire CT 105 LXC that hosts RMNG. Published as the volatile
/// `lxcStats` SSE event, separately from per-clone [`ContainerStats`] rows, so control-server,
/// Docker, registry, cache, and unmanaged CT work are included without entering `state.json`.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, TS)]
#[serde(rename_all = "camelCase")]
#[ts(export, export_to = "../../../frontend/app/lib/wire/")]
pub struct LxcStats {
    /// CT-wide CPU use; 100 means CT 105's enforced 16-CPU capacity was busy. `None` is
    /// emitted until two cgroup samples establish a rate.
    pub cpu_pct: Option<f64>,
    /// RAM usage excluding reclaimable page cache, plus swap usage, in bytes. Tmpfs and
    /// shared-memory charges remain included.
    pub mem_used: u64,
    /// RAM plus swap limit in bytes; 0 when either cgroup limit is unbounded or unavailable.
    pub mem_limit: u64,
    /// Physical, compression-aware disk use of the whole CT, in bytes: its ZFS root
    /// filesystem plus every clone-home dataset mounted under the homes root. The root
    /// filesystem alone omits the homes tree, which is where a fleet's disk use actually
    /// accumulates.
    pub disk_used: Option<u64>,
}

/// Version + update-available status for the control-server itself, served by
/// `GET /api/server/version`. `current_*` come from the running image's OCI labels /
/// RepoDigest; `remote_digest` from a registry manifest query (no pull). `available` is
/// true when a remote digest was fetched and differs from the running one. `error` carries
/// a non-fatal detail (e.g. registry unreachable) so the UI can show "couldn't check".
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, TS)]
#[serde(rename_all = "camelCase")]
#[ts(export, export_to = "../../../frontend/app/lib/wire/")]
pub struct UpdateStatus {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub current_revision: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub current_created: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub current_digest: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub remote_digest: Option<String>,
    pub available: bool,
    pub reference: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

/// 0–100 utilization for a rolling usage window + when it resets.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, TS)]
#[serde(rename_all = "camelCase")]
#[ts(export, export_to = "../../../frontend/app/lib/wire/")]
pub struct ClaudeUsageWindow {
    pub pct: f64,
    /// ISO timestamp when the window resets, or null if unknown.
    pub resets_at: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, TS)]
#[serde(rename_all = "camelCase")]
#[ts(export, export_to = "../../../frontend/app/lib/wire/")]
pub struct ClaudeSpend {
    pub used_cents: i64,
    pub limit_cents: Option<i64>,
    pub pct: f64,
    pub currency: String,
    pub resets_at: Option<String>,
}

/// A non-secret per-account usage view (tokens never enter this struct).
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, TS)]
#[serde(rename_all = "camelCase")]
#[ts(export, export_to = "../../../frontend/app/lib/wire/")]
pub struct ClaudeUsage {
    /// Stable, unique id: `${group}|${provider}|${email}` (group- and provider-scoped, since
    /// one email can be authenticated into several groups and, within a group, under more than
    /// one provider). Used only as an opaque key — never parsed positionally.
    pub id: String,
    pub email: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub provider: Option<Provider>,
    pub active: bool,
    /// Whether the account can run a clone right now: true while the token the server
    /// holds for it has not expired, false once a broken refresh chain has outlived the
    /// last token it minted. The rotator hands clones only to assignable accounts, so an
    /// account that goes false is one the fleet moves off by itself. A failed usage poll
    /// alone does not change it (see `stale`/`error` for that).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub assignable: Option<bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub stale: Option<bool>,
    pub last_updated: i64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub five_hour: Option<ClaudeUsageWindow>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub seven_day: Option<ClaudeUsageWindow>,
    /// Claude only: the model-scoped weekly limit for the Fable model family. Purely
    /// informational — it never gates account rotation (see the rotator, which keys off
    /// `five_hour`/`seven_day` only). `None` for Codex and when the account has no such
    /// scoped limit.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub fable: Option<ClaudeUsageWindow>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub spend: Option<ClaudeSpend>,
    /// Usage resets left on the account that clear the all-models limit. Codex: its banked
    /// rate-limit reset credits. Claude: the resets left on its grants that clear the
    /// all-models weekly (or five-hour) window, summed (`None` while it holds no such
    /// grant). `None` when usage is unavailable.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub reset_credits: Option<i64>,
    /// Claude only: the resets left on its grants that clear only a model-scoped limit
    /// (today the Fable weekly limit), summed. Kept apart from `reset_credits` because such a
    /// reset does not free an account that is at its all-models cap. `None` with no such
    /// grant.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub fable_reset_credits: Option<i64>,
    /// Claude only: one line per reset grant (what it clears, how many are left, until when,
    /// and why it cannot be used now), for the count's tooltip. `None` with no grant.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub reset_detail: Option<String>,
}

/// What a usage reset clears.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, TS)]
#[serde(rename_all = "lowercase")]
#[ts(export, export_to = "../../../frontend/app/lib/wire/")]
pub enum ResetScope {
    /// The all-models limit (Claude `seven_day` / `five_hour`, every Codex credit). Some
    /// grants of this kind clear the Fable limit too.
    All,
    /// Only a model-scoped limit (today the Claude Fable weekly limit).
    Fable,
}

/// One usage reset an account holds, as `GET /api/{claude,codex}/resets` lists it. A Claude
/// account holds one per reset grant; a Codex account holds at most one, its pool of banked
/// reset credits (id `credit`).
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, TS)]
#[serde(rename_all = "camelCase")]
#[ts(export, export_to = "../../../frontend/app/lib/wire/")]
pub struct UsageReset {
    /// The id to pass to `POST /api/{claude,codex}/resets/use`.
    pub id: String,
    /// What the provider calls it, e.g. "One full limit reset (November 2026)".
    pub label: String,
    pub scope: ResetScope,
    /// Resets left on it.
    pub left: i64,
    /// Resets it started with, when the provider says.
    pub total: Option<i64>,
    /// ISO time after which it is gone, when the provider says.
    pub ends_at: Option<String>,
    /// The provider's names for the windows one use clears (`seven_day`,
    /// `seven_day_overage_included`, ...).
    pub clears: Vec<String>,
    /// The provider says one can be used right now.
    pub usable_now: bool,
    /// Why it cannot be used now (`cooldown`, `needs_limit`, `paused`, ...), when it cannot.
    pub unavailable_reason: Option<String>,
}

/// The reply of `GET /api/{claude,codex}/resets`: every reset one account holds, read live.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, TS)]
#[serde(rename_all = "camelCase")]
#[ts(export, export_to = "../../../frontend/app/lib/wire/")]
pub struct AccountResets {
    pub email: String,
    pub provider: Provider,
    pub resets: Vec<UsageReset>,
}

/// The reply of `POST /api/{claude,codex}/resets/use`.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, TS)]
#[serde(rename_all = "camelCase")]
#[ts(export, export_to = "../../../frontend/app/lib/wire/")]
pub struct UseResetReply {
    /// True when the provider cleared the limit.
    pub ok: bool,
    /// The provider's answer: Claude `reset`, `already_used`, `not_limited`, `cooldown`,
    /// `ineligible`, `unavailable`; Codex `reset`, `nothingToReset`, `noCredit`,
    /// `alreadyRedeemed`.
    pub result: String,
    /// The provider's reason, when it gave one.
    pub reason: Option<String>,
    /// Resets left on that reset after the use, when the provider says.
    pub resets_left: Option<i64>,
}

/// One recorded auto-consumed (or reserved) usage reset, Codex or Claude (each side keeps
/// its own list). Persisted in `ControlState` so a server restart can't re-spend on an
/// account already reset this 7d window.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, TS)]
#[serde(rename_all = "camelCase")]
#[ts(export, export_to = "../../../frontend/app/lib/wire/")]
pub struct CodexResetMark {
    pub account_id: String,
    /// The 7d window (its `resets_at` epoch **seconds**) this reset was spent against —
    /// the cooldown key. An account is on cooldown while its current 7d window matches.
    pub window_resets_at: i64,
    /// Wall-clock ms when the mark was reserved / consume attempted (audit / UI tooltip).
    pub consumed_at: i64,
    /// Idempotency key sent to `/consume` for this reservation (audit; enables a future
    /// safe same-key retry — v1 does not retry within a window).
    pub redeem_request_id: String,
}

/// All-time token totals for one clone, summed across both providers.
///
/// Accumulated from the agent CLIs' own session logs — the JSONL transcripts under
/// `~/.claude/projects` and `~/.codex/sessions` — which every agent writes regardless of
/// whether RMNG or a human at a shell launched it. Cumulative
/// since the clone was first scanned and persisted in `state.json`, because both CLIs prune
/// old session files — a figure re-derived from whatever logs still exist would silently
/// shrink as history ages out.
///
/// Counts the *clone*, not the account: hot-swapping a clone's account leaves the total
/// climbing across the swap. It answers "which clone is expensive", not "what did this
/// account spend" — the per-account 5h/7d windows in [`ClaudeUsage`] answer the latter.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, TS, Default)]
#[serde(rename_all = "camelCase")]
#[ts(export, export_to = "../../../frontend/app/lib/wire/")]
pub struct CloneTokens {
    /// Newly processed input tokens. Cache *reads* are excluded — one sampled response had
    /// 210,735 cache-read tokens against 1 real input token, so including them would swamp
    /// the figure. Cache *creation* is included: those tokens really were processed.
    pub input_tokens: u64,
    /// Newly generated output tokens, including Codex reasoning tokens (its client-facing
    /// `output_tokens` does not already include them).
    pub output_tokens: u64,
    /// True when this clone's most recent Claude response came from the Fable model family
    /// within the last few minutes. Derived server-side from a private timestamp (never
    /// sent) and re-projected each scan so it decays back to false; drives the sidebar
    /// badge beside the Claude account.
    #[serde(default)]
    pub fable_active: bool,
}

/// The top-level state broadcast over `/events` and persisted to `state.json`.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, TS, Default)]
#[serde(rename_all = "camelCase")]
#[ts(export, export_to = "../../../frontend/app/lib/wire/")]
pub struct ControlState {
    /// Id of the clone that should be displayed. May be absent or point at a clone
    /// not in the list; consumers must tolerate both.
    #[serde(default)]
    pub selected: Option<String>,
    /// The layout in force: the last one a client sent (see [`ClientLayout`]). None until one
    /// did: the clones have [`default_monitors`].
    #[serde(default)]
    pub layout: Option<ClientLayout>,
    #[serde(default)]
    pub hosts: Vec<RmngClone>,
    /// The board's columns, left to right. Empty until the operator makes one, in which
    /// case the frontend draws a single default column so no clone is ever hidden.
    #[serde(default)]
    pub board_columns: Vec<BoardColumn>,
    /// The operator's own arrangement of the ticket column, top to bottom. Linear owns which
    /// issues exist. Their arrangement is the one thing about them rmng owns, which is why
    /// it is the one thing about them that is stored here.
    ///
    /// Ids are stored lowercased, because that is how the browser compares them when it
    /// applies the order. An id for a ticket that no longer exists is ignored rather than
    /// pruned: a closed ticket costs one stale string, and no consumer has to run a cleanup
    /// pass to keep this honest.
    #[serde(default)]
    pub ticket_order: Vec<String>,
    /// Clones the operator has silenced. Purely a browser-notification filter: a muted clone
    /// runs, reports and flags itself unread exactly as it did before, and only the desktop
    /// notification for it is suppressed.
    ///
    /// Stored here rather than in a browser so one mute covers the desktop and the phone, which
    /// is the whole point of muting a clone that notifies too often.
    ///
    /// A parent's mute covers its sub clones; that rule is applied where the notification is
    /// raised, not here, so unmuting a parent restores its children without a second write.
    /// An id for a clone that no longer exists is ignored rather than pruned, the same as
    /// [`Self::ticket_order`].
    #[serde(default)]
    pub muted_clones: Vec<String>,
    #[serde(default)]
    pub operations: Vec<Operation>,
    /// The single configured account-pool list, mirrored from config so pool membership
    /// renders + regroups over the live `/events` SSE. Idempotent; refreshed by
    /// `mirror_groups_to_state` after any pool change and once at boot.
    #[serde(default)]
    pub groups: Vec<CloneGroup>,
    /// Per-account usage view (no tokens). Despite the name it holds **both** providers'
    /// rows, distinguished by [`ClaudeUsage::provider`]; `clone_ops::replace_provider_views`
    /// is what lets the Claude and Codex pollers publish here without clobbering each other.
    #[serde(default)]
    pub claude_accounts: Vec<ClaudeUsage>,
    /// Codex auto-reset bookkeeping (cooldown). Non-secret; changes at most once per
    /// account per week, so it belongs in `state.json` (unlike per-tick stats).
    #[serde(default)]
    pub codex_reset_marks: Vec<CodexResetMark>,
    /// The same for Claude's auto-reset: one mark per account and weekly window.
    #[serde(default)]
    pub claude_reset_marks: Vec<CodexResetMark>,
    /// All-time per-clone token totals, keyed by clone id. Unlike the volatile CPU/RAM
    /// stats map (which rides its own SSE bus precisely because it changes every tick),
    /// this is persisted: it is cumulative, and the logs it is derived from get pruned.
    ///
    /// **`BTreeMap`, not `HashMap`, and that is load-bearing.** This is the only map in
    /// `ControlState`, and `state.rs`'s file watcher decides whether an on-disk change came
    /// from outside by *string-comparing* a reserialization against what it last wrote. A
    /// `HashMap` reserializes in a different key order after a round-trip through the parser,
    /// so with two or more entries that compare never matches: every one of our own writes
    /// would look like a hand-edit, triggering a redundant full-state SSE broadcast and a
    /// racy out-of-band state replacement. `BTreeMap`'s ordered output keeps the gate honest.
    /// The JSON shape is identical either way, so no consumer can tell the difference.
    #[serde(default)]
    pub clone_tokens: std::collections::BTreeMap<String, CloneTokens>,
}

// --- per-clone chat (stored at data/chats/<id>.json, not in ControlState) ---

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, TS)]
#[serde(rename_all = "lowercase")]
#[ts(export, export_to = "../../../frontend/app/lib/wire/")]
pub enum ChatRole {
    User,
    Assistant,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, TS)]
#[ts(export, export_to = "../../../frontend/app/lib/wire/")]
pub struct ChatMessage {
    pub id: String,
    pub role: ChatRole,
    pub text: String,
    pub ts: i64,
}

/// A user message the operator queued for later delivery to a clone's agent.
///
/// Stored apart from the `Chat` itself (`data/schedules/<id>.json`): a scheduled message
/// is not part of the conversation until it actually fires, at which point it enters the
/// chat as an ordinary `ChatMessage` and disappears from here. Keeping the two files
/// separate means a delivery never has to rewrite the transcript and vice-versa.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, TS)]
#[serde(rename_all = "camelCase")]
#[ts(export, export_to = "../../../frontend/app/lib/wire/")]
pub struct ScheduledMessage {
    pub id: String,
    pub text: String,
    /// When to deliver it, epoch milliseconds (UTC). The UI collects a *local* wall-clock
    /// time and converts; the server only ever compares absolute instants, so a client in
    /// another timezone (or a DST shift between now and then) can't move the delivery.
    pub at: i64,
    /// When the operator queued it, epoch milliseconds. Purely informational.
    pub created_at: i64,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, TS, Default)]
#[serde(rename_all = "camelCase")]
#[ts(export, export_to = "../../../frontend/app/lib/wire/")]
pub struct Chat {
    /// The clone's chat on the assistant (a pi-web session id). `None` until the first
    /// message creates it. The assistant owns the conversation itself.
    #[serde(default)]
    pub session_id: Option<String>,
    /// Lines RMNG wrote into the thread itself, never sent to the assistant: an expired
    /// scheduled message, or a send that could not reach the assistant. The panel shows
    /// them between the assistant's messages by time.
    #[serde(default)]
    pub notices: Vec<ChatMessage>,
}

/// The Linear ticket a clone was made for: what its row stores, what the board draws, and
/// what the agent is started on. `display_name` is the clone's title — the issue's own for a
/// ticket clone, whatever was typed for one without.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize, TS)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
#[ts(export, export_to = "../../../frontend/app/lib/wire/")]
pub struct LinearMeta {
    /// Lowercase workspace / ticket prefix, e.g. `we`.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[ts(optional)]
    pub workspace: Option<String>,
    /// Ticket identifier, e.g. `WE-142`. Names the clone when present.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[ts(optional)]
    pub ticket: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[ts(optional)]
    pub ticket_url: Option<String>,
    /// Linear's own `branchName`.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[ts(optional)]
    pub branch: Option<String>,
    /// The clone's title.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[ts(optional)]
    pub display_name: Option<String>,
    /// The issue's first label, which is the only one a clone carries.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[ts(optional)]
    pub label: Option<String>,
}

/// The body of `POST /api/clone` (a clone built from a preset image onto a fresh home) and
/// of `POST /api/fork` (a copy of a live clone's home). One type: the two requests differ
/// only in where the home comes from, which is the route.
///
/// What an omitted field becomes is decided in one place, the control-server's `clone_plan`:
/// the preset, the pool and both accounts, and the clone's own name — which no client can
/// pick, because a free name needs the live clone list. `Default` leaves every flag off, so
/// a caller building one by hand states `run_startup_script` itself.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize, TS)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
#[ts(export, export_to = "../../../frontend/app/lib/wire/")]
pub struct CloneRequest {
    /// Fork only: the clone whose home is copied. Omitted, the preset's default fork clone
    /// where it is still forkable, else the newest live clone.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[ts(optional)]
    pub source: Option<String>,
    /// Fork only: the id recorded as this clone's parent (one level deep — a subclone is
    /// never itself a parent). Cosmetic: the ls tree and mute coverage read it.
    /// Omitted means top-level.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[ts(optional)]
    pub parent: Option<String>,
    /// Preset name: its Dockerfile builds the image and its vars are the clone's
    /// environment. Required while any presets exist, except on a fork, which keeps its
    /// source's preset when this is omitted.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[ts(optional)]
    pub preset: Option<String>,
    /// The ticket this clone is for, `displayName` carrying its title. A clone built from a
    /// preset image needs a title; a fork without this keeps its source's ticket.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[ts(optional)]
    pub linear: Option<LinearMeta>,
    /// This side's account: an email pins it, `auto` rotates inside the pool, a legacy `none`
    /// reads as `auto`, and a legacy `group:<pool>` binds that pool. Omitted, the side
    /// follows the plan's pool with a fresh pick.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[ts(optional)]
    pub claude_account: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[ts(optional)]
    pub codex_account: Option<String>,
    /// The pool both sides draw their accounts from: a name binds, `none` unbinds to every
    /// pool. Omitted, the named preset's pool, else (on a fork) the source's.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[ts(optional)]
    pub group: Option<String>,
    /// Sent to the agent as its first turn once the clone is up.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[ts(optional)]
    pub first_message: Option<String>,
    /// Appended to the clone agent's and to Claude Code's default instructions.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[ts(optional)]
    pub agent_instructions: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[ts(optional)]
    pub claude_instructions: Option<String>,
    /// Send the agent its first turn once the clone is up: the ticket URL, else
    /// `first_message`, with both instruction fields appended. Off unless asked, so a caller
    /// that leaves it out never starts an agent — not even on a ticket a fork inherited.
    #[serde(default)]
    pub kickoff: bool,
    /// No desktop: the viewer shows a tmux tab view instead of a video stream.
    #[serde(default)]
    pub headless: bool,
    /// Run the preset's startup script as the clone user, as the last step of the build.
    #[serde(default = "default_true")]
    pub run_startup_script: bool,
    /// Build the preset's image fresh, with a fresh base pull, even when its tag exists.
    #[serde(default)]
    pub rebuild: bool,
}

fn default_true() -> bool {
    true
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_legacy_shared_example() {
        // An old `state.json`: clones carry the retired RDP keys (`port`, `username`,
        // `password`, `domain`, `gdm_*`) and the state the retired top-level `monitors`.
        // Serde drops them all, and the next save leaves them out.
        let json = r#"{
            "selected": "host-a",
            "monitors": [{ "width": 1920, "height": 1080 }],
            "hosts": [
                { "id": "host-a", "host": "10.0.0.5", "username": "user", "password": "pw" },
                { "id": "host-b", "host": "10.0.0.6", "port": 3390, "username": "user", "password": "pw",
                  "domain": "d", "gdm_username": "g", "gdm_password": "gp" }
            ]
        }"#;
        let state: ControlState = serde_json::from_str(json).unwrap();
        assert_eq!(state.hosts.len(), 2);
        assert_eq!(state.selected.as_deref(), Some("host-a"));
        assert_eq!(state.hosts[0].host, "10.0.0.5");
        assert!(state.operations.is_empty());
        assert!(state.claude_accounts.is_empty());
        let saved = serde_json::to_string(&state).unwrap();
        for key in ["\"port\"", "\"username\"", "\"password\"", "\"domain\"", "gdm_", "\"monitors\""] {
            assert!(!saved.contains(key), "{key} came back: {saved}");
        }
    }

    #[test]
    fn legacy_state_loads_unmanaged() {
        // Old `state.json` shapes: Proxmox-era clones carry the retired `ctid` key (plus
        // the top-level `templates` list); early docker-port clones carry the retired
        // `container` id. All are stale and dropped by serde; such clones load as plain
        // unmanaged rows (`managed: false`).
        let json = r#"{
            "hosts": [
                { "id": "pega-old", "host": "10.0.0.9", "username": "u", "password": "p", "ctid": 5 },
                { "id": "pega-mid", "host": "10.99.0.10", "username": "u", "password": "p",
                  "container": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef" }
            ],
            "templates": ["rmng-template"]
        }"#;
        let state: ControlState = serde_json::from_str(json).unwrap();
        assert_eq!(state.hosts.len(), 2);
        assert!(!state.hosts[0].managed);
        assert!(!state.hosts[1].managed);
    }

    #[test]
    fn a_clone_request_without_kickoff_starts_no_agent() {
        // Every client older than the field, and every caller that just leaves it out,
        // must create a quiet clone: the first message goes out only when asked for.
        let req: CloneRequest =
            serde_json::from_str(r#"{"firstMessage":"go","headless":false}"#).unwrap();
        assert!(!req.kickoff);
        assert!(req.run_startup_script, "the other default is unchanged");
        let req: CloneRequest = serde_json::from_str(r#"{"kickoff":true}"#).unwrap();
        assert!(req.kickoff);
    }

    #[test]
    fn operation_kind_serde() {
        // Canonical serialization is the lowercase variant name.
        assert_eq!(
            serde_json::to_string(&OperationKind::Pull).unwrap(),
            "\"pull\""
        );
        assert_eq!(
            serde_json::to_string(&OperationKind::Archive).unwrap(),
            "\"archive\""
        );
        assert_eq!(
            serde_json::to_string(&OperationKind::Unarchive).unwrap(),
            "\"unarchive\""
        );
        assert_eq!(
            serde_json::from_str::<OperationKind>("\"pull\"").unwrap(),
            OperationKind::Pull
        );
        assert_eq!(
            serde_json::from_str::<OperationKind>("\"archive\"").unwrap(),
            OperationKind::Archive
        );
        assert_eq!(
            serde_json::from_str::<OperationKind>("\"unarchive\"").unwrap(),
            OperationKind::Unarchive
        );
        // Retired or unknown tags fail loudly: operations prune within a minute and
        // stale `Running` rows are failed at boot, so no live `state.json` can still
        // carry `bootstrap`/`commit`/`migrate` — and a corrupt row must surface as a
        // parse error (degraded mode, never persisted over) rather than render as a
        // mystery row.
        for tag in ["\"bootstrap\"", "\"commit\"", "\"migrate\"", "\"no-such-kind\""] {
            assert!(
                serde_json::from_str::<OperationKind>(tag).is_err(),
                "{tag} must fail to parse"
            );
        }
    }

    #[test]
    fn legacy_clone_defaults_to_active_and_archive_state_roundtrips() {
        let legacy: RmngClone = serde_json::from_str(r#"{ "id": "h", "host": "h" }"#).unwrap();
        assert!(!legacy.archived);

        let archived = RmngClone {
            id: "h".into(),
            host: "h".into(),
            managed: true,
            archived: true,
            ..Default::default()
        };
        let value = serde_json::to_value(&archived).unwrap();
        assert_eq!(value["archived"], true);
        assert!(serde_json::from_value::<RmngClone>(value).unwrap().archived);
    }

    #[test]
    fn clone_codex_fields_camelcase() {
        let h = RmngClone {
            id: "h".into(),
            host: "1.2.3.4".into(),
            claude_account_email: Some("a@b.c".into()),
            codex_account_email: Some("z@openai.com".into()),
            codex_group: Some("team".into()),
            codex_selection: Some("group:team".into()),
            ..Default::default()
        };
        let v = serde_json::to_value(&h).unwrap();
        assert_eq!(v["codexAccountEmail"], "z@openai.com");
        assert_eq!(v["codexGroup"], "team");
        assert_eq!(v["codexSelection"], "group:team");
        // Claude fields still present and untouched.
        assert_eq!(v["claudeAccountEmail"], "a@b.c");
        // Omitted account fields are not serialized — the six are independent options, so a
        // clone with no accounts assigned carries none of the keys at all.
        let bare = RmngClone {
            id: "h2".into(),
            ..Default::default()
        };
        let bv = serde_json::to_value(&bare).unwrap();
        assert!(bv.get("codexAccountEmail").is_none());
        assert!(bv.get("claudeAccountEmail").is_none());
        // A `state.json` row carrying the single clone-level `group` parses it back.
        let old: RmngClone =
            serde_json::from_str(r#"{"id":"h3","host":"h3","group":"team"}"#).unwrap();
        assert_eq!(old.id, "h3");
        assert_eq!(old.group.as_deref(), Some("team"));
        assert!(old.claude_account_email.is_none());
        // Round-trips.
        let back: RmngClone = serde_json::from_value(v).unwrap();
        assert_eq!(back.codex_selection.as_deref(), Some("group:team"));
    }

    #[test]
    fn controlstate_roundtrip_camelcase() {
        let st = ControlState {
            selected: Some("h".into()),
            claude_accounts: vec![ClaudeUsage {
                id: "a@b|org".into(),
                email: "a@b".into(),
                provider: Some(Provider::Claude),
                active: true,
                assignable: Some(true),
                error: None,
                stale: None,
                last_updated: 123,
                five_hour: Some(ClaudeUsageWindow {
                    pct: 12.5,
                    resets_at: None,
                }),
                seven_day: None,
                fable: None,
                spend: None,
                reset_credits: Some(3),
                fable_reset_credits: Some(1),
                reset_detail: None,
            }],
            ..Default::default()
        };
        let s = serde_json::to_string(&st).unwrap();
        let back: ControlState = serde_json::from_str(&s).unwrap();
        assert_eq!(st, back);
    }
}

#[cfg(test)]
mod forward_tests {
    use super::*;

    /// Clones once stored port-forward rules. A `state.json` written then still loads, and
    /// the next save drops them.
    #[test]
    fn an_old_clone_with_forwards_still_loads() {
        let json = r#"{"selected":"h","hosts":[{"id":"h","host":"h","forwards":[{"id":"f8080","remotePort":8080,"localPort":8080,"enabled":true}]}]}"#;
        let st: ControlState = serde_json::from_str(json).unwrap();
        assert_eq!(st.hosts[0].id, "h");
        assert!(!serde_json::to_string(&st).unwrap().contains("forwards"));
    }
}
