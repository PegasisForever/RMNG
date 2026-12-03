//! `AppConfig` — every setting, edited via the Settings UI (no hand-edited files).
//!
//! The preset Linear keys live in the server's `config.json` (0600) and **are** handed to
//! the browser. That is deliberate. The browser lists Linear issues itself, so it needs a
//! key of its own, and this server answers only on a Tailscale-only network. The server
//! still holds the same keys for its own calls, and injects each one into its preset's
//! clones. `GET /api/config` returns [`AppConfigRedacted`], which carries
//! each key verbatim; `PUT /api/config` still takes them as write-only fields, where a
//! blank value means "keep the stored one". Keys stay out of `ControlState`, which is a
//! separate document with its own file and its own broadcast. The Docker backend has no
//! secret (local unix socket), so [`DockerConfig`] passes through the redacted view intact.

use serde::{Deserialize, Serialize};
use ts_rs::TS;

use crate::control::Provider;

/// Hardcoded control-server ports and paths (formerly the Settings "Advanced" pane).
/// Nothing here is user-serviceable: changing a port would desync the clones that bake
/// these values in at provision, and the directories are baked into volume mounts — so
/// they live in code, not in `config.json` (old files still carrying the keys load fine;
/// serde drops unknown fields).
pub const PORT_WEB: u16 = 9000;
/// The clone-daemon's in-clone HTTP MCP port. The control-server proxies desktop/window
/// tools (`POST /api/hosts/:id/mcp`) to `http://{clone}:{PORT_DAEMON_MCP}`; each
/// clone-daemon listens here (set via `RMNG_DAEMON_MCP_PORT`). Same value for every clone.
pub const PORT_DAEMON_MCP: u16 = 9004;
/// The bastion `sshd` port (jump host into clones).
pub const PORT_BASTION: u16 = 2222;
/// Data directory (state.json, chats, uploads, hosts mounts, secrets). Fixed at `/data`
/// in the container (the mounted volume).
pub const DATA_DIR: &str = "data";
/// Unix socket the clone-daemons connect to (media plane over `SCM_RIGHTS`, not the
/// network). Fixed by the container's shared sock volume.
pub const CLONE_SOCKET: &str = "/srv/rmng-sock/clones.sock";
/// Docker daemon unix socket the control-server drives clones through.
pub const DOCKER_SOCKET: &str = "/var/run/docker.sock";
/// CIDR for the user-defined `rmng` bridge network (`.1` gateway, `.2` control-server,
/// `.10+` clone pool). Baked into the network + every clone's static IP at first-run setup.
pub const DOCKER_SUBNET: &str = "10.99.0.0/24";
/// Registry reference the in-product self-update pulls the control-server image from
/// (and digest-compares against for update-available detection).
pub const SERVER_IMAGE: &str = "pegasis0/rmng:latest";
/// Images + cache size for that build infra.
pub const REGISTRY_IMAGE: &str = "registry:2.8.3";
pub const BUILDKIT_IMAGE: &str = "moby/buildkit:v0.17.2";
pub const BUILDKIT_CACHE_GB: u32 = 40;
/// Usage poll intervals (seconds, floored at 15 by the pollers). Nobody changes these.
pub const CLAUDE_POLL_SECS: u64 = 600;
pub const CODEX_POLL_SECS: u64 = 600;

/// SSH access settings. The control-server always runs a jump-only bastion `sshd`
/// (no enable/disable toggle — same as the SMB share); these keys are installed on the
/// bastion AND every clone. An empty `authorized_keys` means no keys get pasted in.
/// Public keys are NOT secret — the whole struct passes through [`AppConfigRedacted`].
#[derive(Debug, Clone, PartialEq, Eq, Default, Serialize, Deserialize, TS)]
#[serde(rename_all = "camelCase")]
#[ts(export, export_to = "../../../frontend/app/lib/wire/")]
pub struct SshConfig {
    /// Authorized SSH public keys, one full line each (`ssh-ed25519 AAAA… comment`).
    #[serde(default)]
    pub authorized_keys: Vec<String>,
}

/// One environment variable in a preset.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default, TS)]
#[serde(rename_all = "camelCase")]
#[ts(export, export_to = "../../../frontend/app/lib/wire/")]
pub struct EnvVar {
    pub key: String,
    #[serde(default)]
    pub value: String,
}

/// A clone preset: a Linear identity (API key + the ticket-id prefixes that auto-select
/// this preset when cloning from a ticket) plus a named set of environment variables,
/// applied to a clone's session at creation (written to `/etc/environment`; the Linear key is additionally
/// injected as `LINEAR_API_KEY`, which auths the clone's `linear` MCP). Vars that must
/// ALWAYS be present (e.g. `XDG_CURRENT_DESKTOP`) are NOT presets — they're baked into the
/// template's base session env by `template/setup/30-user.sh` at template build, inherited by
/// every clone.
/// NOT TS-exported: the browser reads [`PresetRedacted`], which carries the same
/// `linear_key` verbatim and differs only in what a `PUT` may write back.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Preset {
    pub name: String,
    /// Ticket-id prefixes (Linear team keys, e.g. `DEV`) that auto-select this preset,
    /// matched case-insensitively against the ticket's prefix (`DEV-196` → `dev`); first
    /// matching preset in config order wins. Named `labels` for config back-compat.
    #[serde(default)]
    pub labels: Vec<String>,
    /// Linear personal API key. A credential, but not one this server keeps to itself: it is
    /// injected into clones as `LINEAR_API_KEY` and handed to the browser through
    /// [`PresetRedacted`], because the browser lists its own issues.
    #[serde(default)]
    pub linear_key: String,
    /// Default account pool for clones of this preset: a pool name, or `"none"` for any
    /// group (rmng picks whichever account is free in any pool). Clones draw BOTH providers'
    /// accounts from this one pool (each side's rotator only sees its own provider's
    /// members); an explicit per-clone email or `auto` in the clone dialog overrides it
    /// for that side only. Always set: saves fill a blank with the first pool.
    #[serde(default)]
    pub group: String,
    /// Default fork source for the clone modal's fork tabs: a clone id, or empty for the
    /// newest live clone. When the modal resolves a preset it auto-selects this source
    /// (where it still exists and is forkable); the operator can always pick another.
    /// Non-secret.
    #[serde(default)]
    pub default_fork_clone: String,
    /// Environment variables every clone of this preset gets, delivered by the server rather
    /// than baked into the image.
    ///
    /// They land in the clone's `/etc/environment`, which is the one carrier that reaches
    /// every way into a clone: `pam_env` loads it for SSH logins AND for the lingering user
    /// manager (so the GNOME session and every unit under it inherit it), and the exec that
    /// starts the agent sources it explicitly because `docker exec` does not run PAM. A
    /// Dockerfile `ENV` reaches only `docker exec`, which is why this is a preset field and
    /// not Dockerfile text.
    ///
    /// Rewritten on create and on every per-clone resync, so an edit here reaches a running
    /// fleet without a rebuild or a rebase; `clone_reconcile` restarts the agent when the
    /// file actually changes. May hold secrets: `/etc/environment` is 0644 inside the clone,
    /// which the operator already owns.
    ///
    /// `PATH` is NOT special-cased. It used to be, with shell-rc drop-ins per shell, purely
    /// so fish would find a node installed by nvm inside the home; clones take node from the
    /// image now.
    #[serde(default)]
    pub vars: Vec<EnvVar>,
    /// Optional per-preset text appended (after `"\n\n"`) to the global agent playbook for
    /// clones of this preset. Empty ⇒ no append. Non-secret. (Layer **d**: node-agent extra,
    /// this preset only.)
    #[serde(default)]
    pub agent_playbook: String,
    /// Optional per-preset text appended (after `"\n\n"`) to the global agent prompt for clones
    /// of this preset — written to EVERY agent's global rules file (CLAUDE.md / AGENTS.md).
    /// Empty ⇒ no append. Non-secret. (Layer **c**: global prompt, all agents, this preset only.)
    #[serde(default)]
    pub global_prompt: String,
    /// Optional per-preset startup script, edited in Settings. Runs as the clone user as
    /// the last step of create/fork when the caller opts in (frontend defaults on, CLI
    /// defaults off). Empty ⇒ nothing to run. Non-secret.
    #[serde(default)]
    pub startup_script: String,
    /// The FULL Dockerfile this preset's clones build from, edited in Settings by
    /// anyone (single user, trusted network, no auth). Defaults to
    /// `FROM pegasis0/rmng-template:latest`. May hold secrets (ENV lines) — accepted:
    /// baked layers are readable by anyone with daemon access. The Linear key stays
    /// OUT: it remains a preset field, injected at runtime as `LINEAR_API_KEY`.
    #[serde(default = "default_preset_dockerfile")]
    pub dockerfile: String,
}

impl Default for Preset {
    // A preset without Dockerfile text builds the base template: the default is the
    // base Dockerfile, not an empty string (an empty Dockerfile cannot build).
    fn default() -> Self {
        Self {
            name: String::new(),
            labels: Vec::new(),
            linear_key: String::new(),
            group: String::new(),
            default_fork_clone: String::new(),
            vars: Vec::new(),
            agent_playbook: String::new(),
            global_prompt: String::new(),
            startup_script: String::new(),
            dockerfile: default_preset_dockerfile(),
        }
    }
}

impl Preset {
    pub fn redacted(&self) -> PresetRedacted {
        PresetRedacted {
            name: self.name.clone(),
            labels: self.labels.clone(),
            linear_key: self.linear_key.clone(),
            group: self.group.clone(),
            default_fork_clone: self.default_fork_clone.clone(),
            vars: self.vars.clone(),
            agent_playbook: self.agent_playbook.clone(),
            global_prompt: self.global_prompt.clone(),
            startup_script: self.startup_script.clone(),
            dockerfile: self.dockerfile.clone(),
        }
    }
}

/// A preset as shown to the browser: every field of [`Preset`], Linear key included.
///
/// The name is a leftover from when this view withheld the key. It withholds nothing now,
/// because the browser queries Linear itself and needs a key to do it, and nothing about the
/// round trip is one-directional either: `merge_presets` stores whatever `linearKey` the
/// editor sends, blank included, so a blank submission CLEARS the stored key. This doc used
/// to claim the opposite — that a blank kept it — which is the more dangerous way to be wrong
/// about a secret, so read `merge_presets`, not this name, for the rule.
///
/// The same applies to every other field here: a row is rebuilt from the JSON it arrives in
/// and the stored row is not consulted, so a partial row resets what it omits.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, TS)]
#[serde(rename_all = "camelCase")]
#[ts(export, export_to = "../../../frontend/app/lib/wire/")]
pub struct PresetRedacted {
    pub name: String,
    pub labels: Vec<String>,
    /// The preset's Linear personal API key, verbatim. Empty when none is configured, which
    /// is the whole test the settings panel runs to decide whether its write-only key input
    /// reads as already set.
    pub linear_key: String,
    /// Default account pool: a pool name, or `"none"` for any group (rmng picks whichever
    /// account is free in any pool) — not secret, shown verbatim.
    pub group: String,
    /// Default fork source: a clone id, or empty for the newest live clone.
    pub default_fork_clone: String,
    /// The preset's environment variables, verbatim. The editor is the only way to set them,
    /// so it has to read back what is stored — same reasoning as `linear_key`.
    pub vars: Vec<EnvVar>,
    pub agent_playbook: String,
    pub global_prompt: String,
    pub startup_script: String,
    pub dockerfile: String,
}

/// One member of an account pool: an email plus which provider it serves.
///
/// `provider` is `None` for an untagged member, which serves both sides — that is
/// also how every pre-tag member deserializes (a bare `"a@x"` string reads as an
/// untagged member), so old configs keep working with unchanged behavior. Tagging
/// matters when one email names two accounts: a Claude account and a Codex
/// account can share an address, and without a tag one group entry claims both.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, TS)]
#[serde(rename_all = "camelCase")]
#[ts(export, export_to = "../../../frontend/app/lib/wire/")]
pub struct GroupMember {
    pub email: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[ts(optional)]
    pub provider: Option<Provider>,
}

impl<'de> Deserialize<'de> for GroupMember {
    fn deserialize<D>(d: D) -> Result<Self, D::Error>
    where
        D: serde::Deserializer<'de>,
    {
        #[derive(Deserialize)]
        #[serde(untagged)]
        enum Wire {
            Bare(String),
            Tagged(GroupMemberWire),
        }
        #[derive(Deserialize)]
        #[serde(rename_all = "camelCase")]
        struct GroupMemberWire {
            email: String,
            #[serde(default)]
            provider: Option<Provider>,
        }
        match Wire::deserialize(d)? {
            Wire::Bare(email) => Ok(GroupMember { email, provider: None }),
            Wire::Tagged(w) => Ok(GroupMember { email: w.email, provider: w.provider }),
        }
    }
}

impl GroupMember {
    /// Whether this member can serve `provider`: untagged members serve both sides.
    pub fn allows(&self, provider: Provider) -> bool {
        self.provider.is_none_or(|p| p == provider)
    }
}

/// A bare email reads as an untagged member (both sides): every pre-tag config and
/// every fixture written as a string keeps working with unchanged meaning.
impl From<&str> for GroupMember {
    fn from(email: &str) -> Self {
        GroupMember { email: email.to_string(), provider: None }
    }
}

impl From<String> for GroupMember {
    fn from(email: String) -> Self {
        GroupMember { email, provider: None }
    }
}

/// A named pool of clone accounts. A clone bound to a group sticks to its
/// account until that account exceeds the 5h usage cap (or leaves the group), then
/// moves to the group's least-loaded / least-used member — sticky, because an account
/// switch cold-starts the clone's prompt cache. Carries no secrets — just a name +
/// member emails — so it's TS-exported and shown verbatim in the redacted config.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default, TS)]
#[serde(rename_all = "camelCase")]
#[ts(export, export_to = "../../../frontend/app/lib/wire/")]
pub struct CloneGroup {
    pub name: String,
    #[serde(default)]
    pub accounts: Vec<GroupMember>,
}

/// Docker backend settings for the clone fleet. No secrets — the local daemon is
/// reached over the unix socket, so (unlike the retired Proxmox SSH target) there is
/// nothing to redact; the whole struct passes through into [`AppConfigRedacted`].
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, TS)]
#[serde(rename_all = "camelCase")]
#[ts(export, export_to = "../../../frontend/app/lib/wire/")]
pub struct DockerConfig {
    /// Prefix for derived clone hostnames/names, e.g. `pega-` → `pega-dev-123`. Sanitized
    /// to DNS-label-safe chars at use; blank in the UI keeps the stored value. Immediate
    /// (carried from the retired `proxmox.hostname_prefix`).
    #[serde(default = "default_hostname_prefix")]
    pub hostname_prefix: String,
    /// CPU limit per clone (`nano_cpus` = `clone_cpus * 1e9`), matching LXC parity.
    #[serde(default = "default_clone_cpus")]
    pub clone_cpus: u32,
    /// Memory limit per clone in MiB (+8 GiB swap), matching LXC parity.
    #[serde(default = "default_clone_memory_mb")]
    pub clone_memory_mb: u32,
    /// REMOVED `profile_lines`: presets carry their own full Dockerfile now.
    /// REMOVED `seed_snapshot`: every modal create forks a live source, so the source
    /// snapshot covers starting content.
    /// Parent ZFS dataset for all gen-2 clone homes (`<this>/<clone-id>`), mounted
    /// into the outer CT once at `/srv/rmng-homes`. Per-machine: the pool name differs
    /// per host (e.g. `tank/rmng/homes` vs `rpool/rmng/homes`). Immediate-apply (read
    /// fresh per zfs call); changing it does not move existing datasets.
    #[serde(default = "default_homes_parent")]
    pub homes_parent: String,
}

fn default_hostname_prefix() -> String {
    "pega-".into()
}
fn default_clone_cpus() -> u32 {
    16
}
fn default_clone_memory_mb() -> u32 {
    32768
}
fn default_homes_parent() -> String {
    "tank/rmng/homes".into()
}

fn default_preset_dockerfile() -> String {
    "FROM pegasis0/rmng-template:latest".into()
}

impl Default for DockerConfig {
    fn default() -> Self {
        Self {
            hostname_prefix: default_hostname_prefix(),
            clone_cpus: default_clone_cpus(),
            clone_memory_mb: default_clone_memory_mb(),
            homes_parent: default_homes_parent(),
        }
    }
}

/// FNV-1a 64 over bytes (stable across restarts, no new deps for `wire`).
fn fnv1a64(bytes: &[u8]) -> u64 {
    let mut h: u64 = 0xcbf29ce484222325;
    for b in bytes {
        h ^= *b as u64;
        h = h.wrapping_mul(0x100000001b3);
    }
    h
}

/// Derived-image tag for gen-2 clones: `rmng-p-<16 hex>` over the preset's FULL
/// Dockerfile text. Same text twice means one build; same text NEVER rebuilds — a
/// base release under the same tag does not invalidate it. Refresh is manual: edit
/// the Dockerfile (any text change re-tags) or hit the preset's rebuild button.
/// Old tags purge when unused, never picked.
pub fn dockerfile_tag(dockerfile: &str) -> String {
    // Canonicalize so trivial formatting edits don't rebuild: trim trailing blank lines.
    format!("rmng-p-{:016x}", fnv1a64(dockerfile.trim_end().as_bytes()))
}

/// The Claude side's one knob. An old config file's empty `claude` object still parses.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize, TS)]
#[serde(rename_all = "camelCase")]
#[ts(export, export_to = "../../../frontend/app/lib/wire/")]
pub struct ClaudeConfig {
    /// When true, auto-use one Claude usage reset (a grant that clears the weekly limit)
    /// once every managed Claude account is over the weekly cap with no 7d reset within
    /// 24h: the same gate as [`CodexConfig::auto_reset`] (see `claude_reset.rs`).
    #[serde(default)]
    pub auto_reset: bool,
}

/// Which backend settles the clones the file checks cannot.
///
/// `codex` asks GPT on the best imported Codex account's ChatGPT plan.
/// `gemini` asks Gemini with the stored API key.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize, TS)]
#[serde(rename_all = "lowercase")]
#[ts(export, export_to = "../../../frontend/app/lib/wire/")]
pub enum JudgeProvider {
    #[default]
    Codex,
    Gemini,
}

/// What settles the clones the file checks cannot.
///
/// Two backends. `codex` bills the best imported Codex account. `gemini` uses the stored
/// API key. The key passes through redaction verbatim, like preset Linear keys.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, TS)]
#[serde(rename_all = "camelCase")]
#[ts(export, export_to = "../../../frontend/app/lib/wire/")]
pub struct JudgeConfig {
    #[serde(default)]
    pub provider: JudgeProvider,
    /// Gemini API key, verbatim. Empty means unset.
    #[serde(default)]
    pub gemini_key: String,
}

impl Default for JudgeConfig {
    fn default() -> Self {
        Self {
            provider: JudgeProvider::Codex,
            gemini_key: String::new(),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, TS)]
#[serde(rename_all = "camelCase")]
#[ts(export, export_to = "../../../frontend/app/lib/wire/")]
#[derive(Default)]
pub struct CodexConfig {
    /// When true, auto-spend one banked reset credit once every managed Codex account
    /// is over the weekly cap with no 7d reset within 24h (see `codex.rs` fleet gate).
    #[serde(default)]
    pub auto_reset: bool,
}

/// Talk: real-time voice conversations with Gemini Live on Vertex AI from the watch
/// (`POST /api/voice/session`). The Google Cloud credential is in [`VertexConfig`]. Nothing in
/// this struct is secret, so it passes through the redacted view.
///
/// `PUT /api/config` keeps a stored string when it gets an empty one, so `liveModel`, `voice`
/// and `languageCode` read `default` (and `languageCode` also `auto`) as unset. Those words are
/// how Settings clears them.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, TS)]
#[serde(rename_all = "camelCase")]
#[ts(export, export_to = "../../../frontend/app/lib/wire/")]
pub struct VoiceConfig {
    /// Off: `POST /api/voice/session` answers 409.
    #[serde(default = "default_true")]
    pub enabled: bool,
    /// The Vertex AI Live model id, such as `gemini-3.8-live`. Empty or `default`:
    /// [`DEFAULT_LIVE_MODEL`]. A full `publishers/google/models/<id>` name reads as its id.
    #[serde(default)]
    pub live_model: String,
    /// A preset voice name, such as `Kore`. Empty or `default` leaves the model's own voice.
    #[serde(default)]
    pub voice: String,
    /// A BCP-47 code, such as `en-US`, for the spoken language. Empty or `auto` lets the model
    /// choose.
    #[serde(default)]
    pub language_code: String,
    /// On (the default): an action on a session whose permission prompt runs a clearly
    /// destructive command (`rm`, `sudo`, a force push and the like) takes a tap or double
    /// pinch on the watch, never a spoken yes. A spoken refusal still works. Off: a spoken yes
    /// and the countdown run it, and Gemini names the danger before it asks.
    #[serde(default = "default_true")]
    pub tap_only_destructive: bool,
    /// On: text Talk sends to a session or the host agent starts with "(spoken on the watch)",
    /// so the agent reads odd words as misheard speech.
    #[serde(default = "default_true")]
    pub spoken_marker: bool,
}

/// The Vertex AI Live model Talk uses unless the config names another: Google's recommended,
/// generally available Live model on Vertex AI (read 2026-12-03).
pub const DEFAULT_LIVE_MODEL: &str = "gemini-3.8-live";

fn default_true() -> bool {
    true
}

impl Default for VoiceConfig {
    fn default() -> Self {
        Self {
            enabled: true,
            live_model: String::new(),
            voice: String::new(),
            language_code: String::new(),
            tap_only_destructive: true,
            spoken_marker: true,
        }
    }
}

impl VoiceConfig {
    /// The preset voice to ask for, or `None` for the model's own.
    pub fn voice_name(&self) -> Option<&str> {
        let v = self.voice.trim();
        (!v.is_empty() && !v.eq_ignore_ascii_case("default")).then_some(v)
    }

    /// The language to ask for, or `None` to let the model choose.
    pub fn language(&self) -> Option<&str> {
        let v = self.language_code.trim();
        (!v.is_empty() && !v.eq_ignore_ascii_case("auto")).then_some(v)
    }

    /// The model id to use: the configured one, else [`DEFAULT_LIVE_MODEL`].
    pub fn model(&self) -> &str {
        let m = self.live_model.trim();
        let m = m.rsplit_once("/models/").map_or(m, |(_, id)| id);
        let m = m.trim_start_matches("models/");
        if m.is_empty() || m.eq_ignore_ascii_case("default") {
            DEFAULT_LIVE_MODEL
        } else {
            m
        }
    }
}

/// The Google Cloud project Talk reaches Vertex AI through.
///
/// Vertex AI has no ephemeral tokens, and a Vertex AI API key never expires, so the server keeps
/// a service account key and gives the watch only short-lived OAuth 2 access tokens made from
/// it. The key is secret: the redacted view leaves it out and shows its account and project
/// instead ([`VertexConfigRedacted`]). `PUT /api/config` keeps the stored key when it gets an
/// empty string, and removes it when it gets `none`. `project` and `location` read `default`
/// as unset.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct VertexConfig {
    /// The service account key: the JSON file Google Cloud gives for a key, verbatim.
    #[serde(default)]
    pub service_account: String,
    /// The project to bill. Empty or `default`: the key's own `project_id`.
    #[serde(default)]
    pub project: String,
    /// The Vertex AI location, such as `us-central1`, or the multi-region `us` or `eu`. Empty
    /// or `default`: [`DEFAULT_VERTEX_LOCATION`].
    #[serde(default)]
    pub location: String,
}

/// The location Talk uses unless the config names another. Gemini Live models run there.
pub const DEFAULT_VERTEX_LOCATION: &str = "us-central1";

/// The few fields of a service account key that the server reads.
#[derive(Debug, Clone, PartialEq, Eq, Deserialize)]
pub struct ServiceAccountKey {
    #[serde(rename = "type", default)]
    pub kind: String,
    #[serde(default)]
    pub project_id: String,
    #[serde(default)]
    pub private_key_id: String,
    pub private_key: String,
    pub client_email: String,
    #[serde(default)]
    pub token_uri: String,
}

fn unset(v: &str) -> Option<&str> {
    let v = v.trim();
    (!v.is_empty() && !v.eq_ignore_ascii_case("default")).then_some(v)
}

impl VertexConfig {
    /// The stored key text, or `None` when none is set (empty, or the clearing word `none`).
    pub fn key_text(&self) -> Option<&str> {
        let v = self.service_account.trim();
        (!v.is_empty() && !v.eq_ignore_ascii_case("none")).then_some(v)
    }

    /// The parsed key. `None` when none is set, `Some(Err)` when it does not parse.
    pub fn key(&self) -> Option<Result<ServiceAccountKey, String>> {
        self.key_text().map(parse_service_account)
    }

    /// The project: the configured one, else the key's.
    pub fn project_for(&self, key: &ServiceAccountKey) -> String {
        unset(&self.project)
            .unwrap_or(key.project_id.trim())
            .to_string()
    }

    /// The location: the configured one, else [`DEFAULT_VERTEX_LOCATION`].
    pub fn location(&self) -> &str {
        unset(&self.location).unwrap_or(DEFAULT_VERTEX_LOCATION)
    }

    /// The redacted view: the key's account and project in place of the key.
    pub fn redacted(&self) -> VertexConfigRedacted {
        let key = self.key().and_then(Result::ok);
        VertexConfigRedacted {
            service_account: String::new(),
            service_account_email: key
                .as_ref()
                .map(|k| k.client_email.clone())
                .unwrap_or_default(),
            service_account_project: key.map(|k| k.project_id).unwrap_or_default(),
            service_account_set: self.key_text().is_some(),
            project: self.project.clone(),
            location: self.location.clone(),
        }
    }
}

/// A service account key's text as the server reads it. Errors name what is wrong in words an
/// operator can act on, and never quote the key.
pub fn parse_service_account(text: &str) -> Result<ServiceAccountKey, String> {
    let k: ServiceAccountKey = serde_json::from_str(text.trim()).map_err(|_| {
        "the service account key is not a Google Cloud JSON key file \
         (it needs client_email and private_key)"
            .to_string()
    })?;
    if !k.kind.is_empty() && k.kind != "service_account" {
        return Err(format!(
            "the key file is of type '{}', not 'service_account'",
            k.kind
        ));
    }
    if k.client_email.trim().is_empty() || !k.private_key.contains("PRIVATE KEY") {
        return Err("the service account key has no client_email or private_key".to_string());
    }
    Ok(k)
}

/// [`VertexConfig`] as `GET /api/config` shows it: no key, only what it names.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, TS)]
#[serde(rename_all = "camelCase")]
#[ts(export, export_to = "../../../frontend/app/lib/wire/")]
pub struct VertexConfigRedacted {
    /// Always empty: the key is write-only. Settings sends a new key here, `none` to remove the
    /// stored one, and an empty string to keep it.
    pub service_account: String,
    /// The stored key's `client_email`. Empty when none is set or it does not parse.
    pub service_account_email: String,
    /// The stored key's `project_id`.
    pub service_account_project: String,
    /// A key is stored, whether it parses or not.
    pub service_account_set: bool,
    pub project: String,
    pub location: String,
}

/// The chat panel's assistant: a pi-web server that RMNG talks to over its HTTP API. Each clone
/// gets one chat there, created on its first message. Both fields are plain addresses, so they
/// pass through redaction verbatim. An empty `url` means no assistant: the chat panel refuses to
/// send and says so.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, TS, Default)]
#[serde(rename_all = "camelCase")]
#[ts(export, export_to = "../../../frontend/app/lib/wire/")]
pub struct AssistantConfig {
    /// The pi-web origin, e.g. `http://10.0.0.12:9999`.
    #[serde(default)]
    pub url: String,
    /// This RMNG's web API origin as the assistant reaches it, e.g. `http://10.0.0.129:9000`.
    /// Written into each new chat's first message, so the assistant knows which server to pass
    /// to `rmng --server`. The control-server cannot work this out itself: it runs on a Docker
    /// bridge and does not know the address other machines use for it.
    #[serde(default)]
    pub server_url: String,
}

/// Full server config (with secrets). Loaded from `config.json`; serialized back
/// atomically at 0600. Not exported to TS — the browser only sees the redacted view.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AppConfig {
    /// Latched `true` by the first-run setup wizard once setup is complete; gates the
    /// frontend until then. The Proxmox-era grandfather rule is gone: an old `config.json`
    /// re-runs the wizard (new machine, no network / base image), so this stays `false`
    /// unless the wizard set it.
    #[serde(default)]
    pub setup_complete: bool,
    #[serde(default)]
    pub docker: DockerConfig,
    #[serde(default)]
    pub claude: ClaudeConfig,
    #[serde(default)]
    pub codex: CodexConfig,
    /// Named account pools a clone can be bound to for rotation. One list for both
    /// providers — members are emails of imported accounts (Claude and Codex mixed);
    /// each side's rotator only sees its own provider's members. A clone binds at most
    /// one group (see `RmngClone::group`), which feeds both sides.
    #[serde(default)]
    pub groups: Vec<CloneGroup>,
    /// Clone presets (env vars + Linear key + auto-select ticket labels). Auto-selected
    /// by ticket label when cloning from a ticket; required pick otherwise.
    #[serde(default)]
    pub presets: Vec<Preset>,
    /// SSH bastion access settings (jump host into clones). Non-secret — public keys pass
    /// through [`AppConfigRedacted`] intact.
    #[serde(default)]
    pub ssh: SshConfig,
    /// The assistant's base playbook (how to drive a clone + the ticket procedure). Written,
    /// with the preset's append, into the first message of each new assistant chat. Seeded with
    /// the shipped default ([`default_agent_playbook`]); edited in Settings. (Layer **b**:
    /// assistant extra, all presets.)
    #[serde(default = "default_agent_playbook")]
    pub agent_playbook: String,
    /// The global agent prompt every coding agent reads as its native operating memory
    /// (written to CLAUDE.md / `~/.codex/AGENTS.md`, and read
    /// by the node-agent via `settingSources:["user"]`). Seeded with the shipped default; edited
    /// in Settings. Kept in sync into existing clones by the reconciler. (Layer **a**: global
    /// prompt, all agents, all presets.) Keep desktop/Cursor procedure OUT of this — that belongs
    /// in [`agent_playbook`] (the inner Cursor Claude Code reads CLAUDE.md and would recurse).
    #[serde(default = "default_global_prompt")]
    pub global_prompt: String,
    /// Which GPT the stuck detector asks, and which Codex account pays for it.
    #[serde(default)]
    pub judge: JudgeConfig,
    /// The chat panel's assistant (pi-web) and this server's address as it sees it.
    #[serde(default)]
    pub assistant: AssistantConfig,
    /// Talk on the watch: the Live model, its voice and language.
    #[serde(default)]
    pub voice: VoiceConfig,
    /// The Google Cloud project and service account Talk reaches Vertex AI with.
    #[serde(default)]
    pub vertex: VertexConfig,
}

impl Default for AppConfig {
    fn default() -> Self {
        Self {
            setup_complete: false,
            docker: DockerConfig::default(),
            claude: ClaudeConfig::default(),
            codex: CodexConfig::default(),
            groups: Vec::new(),
            presets: Vec::new(),
            ssh: SshConfig::default(),
            agent_playbook: default_agent_playbook(),
            global_prompt: default_global_prompt(),
            judge: JudgeConfig::default(),
            assistant: AssistantConfig::default(),
            voice: VoiceConfig::default(),
            vertex: VertexConfig::default(),
        }
    }
}

/// The shipped assistant playbook, embedded so the control-server can seed the setting
/// without a runtime file dependency.
fn default_agent_playbook() -> String {
    include_str!("agent-playbook.md").to_string()
}
/// The shipped global agent prompt (layer **a** default): the shared "operating memory" every
/// coding agent reads as its native global rules. General engineering guidance only — the
/// desktop/Cursor ticket procedure lives in the node-agent playbook, never here. This is the
/// single source of truth for the body the control-server writes to CLAUDE.md / AGENTS.md.
pub fn default_global_prompt() -> String {
    "# Working in this clone\n\nThis machine is a **disposable, single-purpose dev sandbox** that belongs to you,\nwith **passwordless `sudo`**. Install packages, toolchains, and global CLIs freely\nand reconfigure the system as needed — the machine itself is throwaway and there is\nno other user to disturb. Optimize for getting the task done.\n\n## When you're blocked\n\nIf you're genuinely stuck — missing access or credentials, an ambiguous\nrequirement, or a call that's the human's to make — **stop and ask** rather than\nguessing or thrashing. A precise question beats a confident wrong turn.\n".to_string()
}

impl AppConfig {
    /// Produce the redacted view for `GET /api/config`. Each preset's Linear key passes
    /// through verbatim; what the redaction still does is make it write-only on the way back.
    pub fn redacted(&self) -> AppConfigRedacted {
        AppConfigRedacted {
            setup_complete: self.setup_complete,
            docker: self.docker.clone(),
            claude: self.claude,
            codex: self.codex.clone(),
            groups: self.groups.clone(),
            presets: self.presets.iter().map(Preset::redacted).collect(),
            ssh: self.ssh.clone(),
            agent_playbook: self.agent_playbook.clone(),
            global_prompt: self.global_prompt.clone(),
            judge: self.judge.clone(),
            assistant: self.assistant.clone(),
            voice: self.voice.clone(),
            vertex: self.vertex.redacted(),
        }
    }
}

/// The shape `GET /api/config` returns: the same structure as [`AppConfig`], each preset's
/// Linear key included verbatim, because the browser needs a key to query Linear with. For
/// those keys the redaction is a direction rather than a mask, and `PUT /api/config` takes
/// each one as write-only. Powers the Settings UI.
///
/// One thing is withheld: the Vertex AI service account key, which only the server uses
/// ([`VertexConfigRedacted`]). Every other credential the server holds is either a preset's
/// Linear key, which the browser needs, the judge's Gemini key, or an account token that lives
/// in its own store rather than in the config.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, TS)]
#[serde(rename_all = "camelCase")]
#[ts(export, export_to = "../../../frontend/app/lib/wire/")]
pub struct AppConfigRedacted {
    pub setup_complete: bool,
    pub docker: DockerConfig,
    pub claude: ClaudeConfig,
    pub codex: CodexConfig,
    pub groups: Vec<CloneGroup>,
    pub presets: Vec<PresetRedacted>,
    pub ssh: SshConfig,
    pub agent_playbook: String,
    pub global_prompt: String,
    /// Which GPT the stuck detector asks, and which Codex account pays for it.
    pub judge: JudgeConfig,
    pub assistant: AssistantConfig,
    pub voice: VoiceConfig,
    /// The service account key is left out: only its account and project show.
    pub vertex: VertexConfigRedacted,
}

/// Response body for `PUT /api/config`: the redacted config after the merge.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, TS)]
#[serde(rename_all = "camelCase")]
#[ts(export, export_to = "../../../frontend/app/lib/wire/")]
pub struct ConfigPutResponse {
    pub config: AppConfigRedacted,
    /// Set when the save finished setup but the `rmng` network could not be ensured. The
    /// config is saved all the same; the network is ensured again on the first clone.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[ts(optional)]
    pub network_warning: Option<String>,
}

/// One row of the setup wizard's environment preflight (`GET /api/setup/env`): a named
/// check (Docker socket reachable, kernel features, etc.) with its pass/fail verdict.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, TS)]
#[serde(rename_all = "camelCase")]
#[ts(export, export_to = "../../../frontend/app/lib/wire/")]
pub struct EnvCheckRow {
    /// Stable machine id for the check (e.g. `dockerSocket`).
    pub id: String,
    /// Human-readable label shown in the wizard.
    pub label: String,
    /// Whether the check passed.
    pub ok: bool,
    /// Detail / diagnostic line shown under the label (empty when nothing to add).
    pub detail: String,
    /// Whether a failure blocks setup (vs. an advisory warning).
    pub required: bool,
}

/// Response body for `GET /api/setup/env`: the environment preflight rows.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, TS)]
#[serde(rename_all = "camelCase")]
#[ts(export, export_to = "../../../frontend/app/lib/wire/")]
pub struct SetupEnv {
    pub rows: Vec<EnvCheckRow>,
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn dockerfile_tag_shape() {
        let tag = dockerfile_tag("FROM x:latest");
        assert!(tag.starts_with("rmng-p-"), "{tag}");
        assert_ne!(tag, dockerfile_tag("FROM x:latest\nRUN foo"));
        // Trailing blank lines do not re-tag.
        assert_eq!(tag, dockerfile_tag("FROM x:latest\n\n"));
    }

    #[test]
    fn defaults_are_sane() {
        // Missing keys fall back to the same defaults (older config.json stays valid).
        let d: AppConfig = serde_json::from_str("{}").unwrap();
        // Retired Advanced-pane keys in an old file are dropped, never an error.
        // So are the native viewer's settings: its ports and the 4:4:4 `chroma` mode.
        let old: AppConfig = serde_json::from_str(
            r#"{"listen":{"web":9000,"video":9001,"forward":9005},"agentPort":4096,"dataDir":"data","staticDir":"","cloneSocket":"/srv/rmng-sock/clones.sock","chroma":"yuv444"}"#,
        )
        .unwrap();
        assert!(!old.setup_complete);
        assert!(!d.setup_complete);
        assert_eq!(DOCKER_SOCKET, "/var/run/docker.sock");
        assert_eq!(DOCKER_SUBNET, "10.99.0.0/24");
        assert_eq!(SERVER_IMAGE, "pegasis0/rmng:latest");
        assert_eq!(REGISTRY_IMAGE, "registry:2.8.3");
        assert_eq!(BUILDKIT_IMAGE, "moby/buildkit:v0.17.2");
        assert_eq!(BUILDKIT_CACHE_GB, 40);
        assert_eq!(CLAUDE_POLL_SECS, 600);
        assert_eq!(CODEX_POLL_SECS, 600);
        let mons = crate::control::default_monitors();
        assert_eq!(mons.len(), 2);
        assert_eq!(
            (mons[0].width, mons[0].height, mons[0].x),
            (2560, 1440, 2560)
        );
        assert!(mons[0].primary);
        assert_eq!(mons[1].x, 0);
        assert!(!mons[1].primary);
    }

    #[test]
    fn docker_config_ignores_retired_keys() {
        // A config.json written before the hardcoding still loads: the retired keys
        // (socket, subnet, images, poll intervals, public host) are dropped, never an error.
        let json = r#"{
            "socket": "/var/run/docker.sock",
            "subnet": "10.99.0.0/24",
            "hostnamePrefix": "pega-",
            "cloneCpus": 16,
            "cloneMemoryMb": 32768,
            "templateReference": "pegasis0/rmng-template:latest",
            "serverImage": "pegasis0/rmng:latest",
            "buildInfraEnabled": false,
            "registryImage": "other",
            "buildkitImage": "other",
            "buildkitCacheGb": 1
        }"#;
        let cfg: DockerConfig = serde_json::from_str(json).unwrap();
        assert_eq!(cfg.hostname_prefix, "pega-");
        assert_eq!(cfg.clone_cpus, 16);
    }

    #[test]
    fn preset_parses_with_serde_defaults() {
        // A minimal preset still parses; labels/linearKey/dockerfile default empty.
        // Retired keys (`vars`, `image`, `profileLines`) are ignored, so old files load.
        let c: AppConfig = serde_json::from_str(
            r#"{ "presets": [
                { "name": "min", "vars": [{ "key": "A", "value": "1" }] },
                { "name": "full", "labels": ["Frontend"], "linearKey": "K1", "dockerfile": "FROM x:y" }
            ] }"#,
        )
        .unwrap();
        assert_eq!(c.presets.len(), 2);
        assert!(c.presets[0].labels.is_empty() && c.presets[0].linear_key.is_empty());
        assert_eq!(
            c.presets[0].dockerfile,
            "FROM pegasis0/rmng-template:latest"
        );
        assert_eq!(c.presets[1].labels, vec!["Frontend"]);
        assert_eq!(c.presets[1].linear_key, "K1");
        // Round-trips as camelCase.
        let v = serde_json::to_value(&c.presets[1]).unwrap();
        assert_eq!(v["linearKey"], "K1");
        // Missing field → empty list.
        let c: AppConfig = serde_json::from_str("{}").unwrap();
        assert!(c.presets.is_empty());
    }

    #[test]
    fn codex_config_defaults_and_passthrough() {
        // Defaults: no auto-reset. Retired poll/pinned keys in JSON are dropped.
        let c = AppConfig::default();
        assert!(!c.codex.auto_reset, "auto_reset defaults to false");
        let off: AppConfig = serde_json::from_str(
            r#"{ "codex": { "pollSecs": 300, "usagePolling": false, "autoReset": true } }"#,
        )
        .unwrap();
        assert!(off.codex.auto_reset, "autoReset parses from camelCase JSON");
        // Redaction passes codex through (non-secret).
        let r = AppConfig {
            codex: CodexConfig {
                auto_reset: true,
                ..Default::default()
            },
            ..Default::default()
        }
        .redacted();
        assert!(r.codex.auto_reset);
        // Round-trips as camelCase.
        let v = serde_json::to_value(&CodexConfig::default()).unwrap();
        assert!(v.get("autoReset").is_some());
    }

    /// The redacted view vends the Linear key rather than hiding it: the browser calls Linear
    /// itself, so `GET /api/config` is where it gets a key.
    #[test]
    fn redaction_vends_the_linear_key() {
        let c = AppConfig {
            setup_complete: true,
            docker: DockerConfig {
                hostname_prefix: "dev-".into(),
                ..Default::default()
            },
            presets: vec![
                Preset {
                    name: "med".into(),
                    labels: vec!["Backend".into()],
                    linear_key: "lin_api_secret".into(),
                    group: "pooled".into(),
                    default_fork_clone: String::new(),
                    vars: Vec::new(),
                    agent_playbook: String::new(),
                    global_prompt: String::new(),
                    startup_script: String::new(),
                    dockerfile: "FROM x:latest".into(),
                },
                Preset {
                    name: "bare".into(),
                    ..Default::default()
                },
            ],
            ..Default::default()
        };
        let r = c.redacted();
        let json = serde_json::to_string(&r).unwrap();
        assert!(!json.contains("10.0.0.100"));
        assert!(json.contains("lin_api_secret"), "the key is vended: {json}");
        assert_eq!(r.presets.len(), 2);
        assert_eq!(r.presets[0].linear_key, "lin_api_secret");
        assert_eq!(r.presets[0].name, "med");
        assert_eq!(r.presets[0].labels, vec!["Backend"]); // labels pass through
        assert_eq!(r.presets[0].dockerfile, "FROM x:latest");
        // The pool default is not secret — it passes through the redaction verbatim.
        assert_eq!(r.presets[0].group, "pooled");
        // A preset with no key configured reads back empty, which is what the settings
        // panel's write-only key input tests to show itself as unset.
        assert_eq!(r.presets[1].linear_key, "");
        // Non-secret fields pass through verbatim; the Docker backend has no secret.
        assert!(r.setup_complete);
        assert_eq!(r.docker.hostname_prefix, "dev-");
    }

    /// Which provider answers is a choice rather than a credential, so it passes through
    /// whole. A config written before the setting existed reads back as OpenRouter, which is
    /// what those rigs were already doing.
    #[test]
    fn the_judge_choice_survives_the_redaction() {
        let c: AppConfig = serde_json::from_str("{}").unwrap();
        assert_eq!(c.judge.provider, JudgeProvider::Codex);
        assert_eq!(c.judge.gemini_key, "");

        // Old files with the retired codex keys still load; they map to defaults.
        let old: AppConfig = serde_json::from_str(
            r#"{"judge":{"codexModel":"gpt-5.6-luna","codexEmail":"alex@example.com"}}"#,
        )
        .unwrap();
        assert_eq!(old.judge.provider, JudgeProvider::Codex);

        let c = AppConfig {
            judge: JudgeConfig {
                provider: JudgeProvider::Gemini,
                gemini_key: "K".into(),
            },
            ..Default::default()
        };
        let r = c.redacted();
        assert_eq!(r.judge.provider, JudgeProvider::Gemini);
        assert_eq!(r.judge.gemini_key, "K");
        let v = serde_json::to_value(&r.judge).unwrap();
        assert!(
            v.get("geminiKey").is_some(),
            "round-trips as camelCase: {v}"
        );
    }

    /// A config written before Talk existed reads the defaults, and the clearing words read
    /// as unset in any case.
    #[test]
    fn the_voice_block_defaults_and_reads_its_clearing_words() {
        let c: AppConfig = serde_json::from_str("{}").unwrap();
        assert!(c.voice.enabled);
        assert_eq!(c.voice.model(), DEFAULT_LIVE_MODEL);
        assert_eq!(c.voice.voice_name(), None);
        assert_eq!(c.voice.language(), None);

        let v = VoiceConfig {
            enabled: false,
            live_model: "models/gemini-live-2.5-flash-native-audio".into(),
            voice: "Default".into(),
            language_code: "AUTO".into(),
            ..VoiceConfig::default()
        };
        assert_eq!(v.model(), "gemini-live-2.5-flash-native-audio");
        assert_eq!(v.voice_name(), None);
        assert_eq!(v.language(), None);
        let v = VoiceConfig {
            voice: " Kore ".into(),
            language_code: "en-US".into(),
            live_model: "projects/p/locations/us-central1/publishers/google/models/m1".into(),
            ..VoiceConfig::default()
        };
        assert_eq!(v.voice_name(), Some("Kore"));
        assert_eq!(v.language(), Some("en-US"));
        assert_eq!(v.model(), "m1");
        for clear in ["", " DEFAULT "] {
            let v = VoiceConfig {
                live_model: clear.into(),
                ..VoiceConfig::default()
            };
            assert_eq!(v.model(), DEFAULT_LIVE_MODEL);
        }

        // A config saved before Talk moved to Vertex AI still loads with its model kept.
        let old: AppConfig = serde_json::from_str(
            r#"{"voice":{"enabled":true,"liveModel":"gemini-4-live","voice":"","languageCode":"",
            "tapOnlyDestructive":true,"spokenMarker":true}}"#,
        )
        .unwrap();
        assert_eq!(old.voice.model(), "gemini-4-live");
        assert_eq!(old.vertex, VertexConfig::default());

        let r = AppConfig::default().redacted();
        assert_eq!(
            serde_json::to_value(&r.voice).unwrap(),
            serde_json::json!({
                "enabled": true, "liveModel": "", "voice": "", "languageCode": "",
                "tapOnlyDestructive": true, "spokenMarker": true
            })
        );
    }

    const KEY: &str = r#"{"type":"service_account","project_id":"proj-1","private_key_id":"k1",
        "private_key":"-----BEGIN PRIVATE KEY-----\nSECRET\n-----END PRIVATE KEY-----\n",
        "client_email":"talk@proj-1.iam.gserviceaccount.com",
        "token_uri":"https://oauth2.googleapis.com/token"}"#;

    /// The key never reaches the browser: the redacted view names its account and project.
    #[test]
    fn the_service_account_key_is_redacted() {
        let c = AppConfig {
            vertex: VertexConfig {
                service_account: KEY.into(),
                project: String::new(),
                location: "europe-west4".into(),
            },
            ..Default::default()
        };
        let r = c.redacted();
        let v = serde_json::to_value(&r).unwrap();
        assert!(!v.to_string().contains("SECRET"), "{v}");
        assert_eq!(
            v["vertex"],
            serde_json::json!({
                "serviceAccount": "", "serviceAccountEmail": "talk@proj-1.iam.gserviceaccount.com",
                "serviceAccountProject": "proj-1", "serviceAccountSet": true,
                "project": "", "location": "europe-west4"
            })
        );
        let key = c.vertex.key().unwrap().unwrap();
        assert_eq!(c.vertex.project_for(&key), "proj-1");
        assert_eq!(c.vertex.location(), "europe-west4");
        let other = VertexConfig {
            project: "billing-2".into(),
            location: "default".into(),
            ..c.vertex.clone()
        };
        assert_eq!(other.project_for(&key), "billing-2");
        assert_eq!(other.location(), DEFAULT_VERTEX_LOCATION);
        // An unparsable key still reads as set, so Settings can say it is broken.
        let bad = VertexConfig {
            service_account: "AQ.Ab8-not-json".into(),
            ..Default::default()
        };
        assert!(bad.key().unwrap().is_err());
        assert!(bad.redacted().service_account_set);
        assert!(!bad.redacted().service_account_email.contains("AQ"));
        // `none` removes it.
        let gone = VertexConfig {
            service_account: " None ".into(),
            ..Default::default()
        };
        assert!(gone.key().is_none());
        assert!(!gone.redacted().service_account_set);
    }

    #[test]
    fn a_key_file_of_another_kind_is_refused_without_quoting_it() {
        let err =
            parse_service_account(&KEY.replace("service_account", "authorized_user")).unwrap_err();
        assert!(err.contains("authorized_user"), "{err}");
        let err = parse_service_account("AQ.Ab8SECRET").unwrap_err();
        assert!(!err.contains("SECRET"), "{err}");
    }

    #[test]
    fn agent_playbook_defaults_to_embedded_file() {
        // Missing key ⇒ the shipped default (the merged wrapper instructions), non-empty.
        let c: AppConfig = serde_json::from_str("{}").unwrap();
        assert!(!c.agent_playbook.is_empty());
        assert_eq!(c.agent_playbook, default_agent_playbook());
        // A preset's playbook defaults to empty (optional append).
        let p: Preset = serde_json::from_str(r#"{ "name": "x" }"#).unwrap();
        assert!(p.agent_playbook.is_empty());
    }

    #[test]
    fn global_prompt_defaults_to_shipped_body() {
        // Missing key ⇒ the shipped shared operating-memory body (non-empty).
        let c: AppConfig = serde_json::from_str("{}").unwrap();
        assert!(!c.global_prompt.is_empty());
        assert_eq!(c.global_prompt, default_global_prompt());
        assert!(c.global_prompt.contains("disposable"));
        // A preset's global prompt defaults to empty (optional append, layer c).
        let p: Preset = serde_json::from_str(r#"{ "name": "x" }"#).unwrap();
        assert!(p.global_prompt.is_empty());
    }

    #[test]
    fn agent_playbook_passes_through_redaction() {
        let c = AppConfig {
            agent_playbook: "GLOBAL NOTES".into(),
            global_prompt: "GLOBAL PROMPT".into(),
            presets: vec![Preset {
                name: "p".into(),
                agent_playbook: "PRESET APPEND".into(),
                global_prompt: "PRESET PROMPT".into(),
                ..Default::default()
            }],
            ..Default::default()
        };
        let r = c.redacted();
        assert_eq!(r.agent_playbook, "GLOBAL NOTES");
        assert_eq!(r.global_prompt, "GLOBAL PROMPT");
        assert_eq!(r.presets[0].agent_playbook, "PRESET APPEND");
        assert_eq!(r.presets[0].global_prompt, "PRESET PROMPT");
    }

    /// A config file of a build that kept a layout list still loads; the list is dropped.
    #[test]
    fn an_old_config_with_layout_presets_still_loads() {
        let c: AppConfig = serde_json::from_str(
            r#"{"layoutPresets":[{"name":"A","monitors":[{"width":1920,"height":1080}]}],"activeLayout":"A"}"#,
        )
        .unwrap();
        assert!(!serde_json::to_string(&c).unwrap().contains("layoutPresets"));
    }

    /// The default monitors: two, monitor 0 the primary one, in sizes the encoder takes.
    #[test]
    fn the_default_monitors_are_two_with_monitor_0_primary() {
        let m = crate::control::default_monitors();
        assert_eq!((m.len(), m[0].primary, m[1].primary), (2, true, false));
        assert!(m.iter().all(|m| m.width % 2 == 0 && m.height % 2 == 0));
    }

    #[test]
    fn app_config_ssh_round_trips_camel_case() {
        let mut c = AppConfig::default();
        c.ssh = SshConfig {
            authorized_keys: vec!["ssh-ed25519 AAAA me@laptop".into()],
        };
        let json = serde_json::to_string(&c).unwrap();
        assert!(
            json.contains("\"authorizedKeys\""),
            "camelCase key missing: {json}"
        );
        // A retired publicHost key in an old file is dropped, never an error.
        let back: AppConfig =
            serde_json::from_str(r#"{"ssh":{"publicHost":"rmng.example.com"}}"#).unwrap();
        assert!(back.ssh.authorized_keys.is_empty());
    }

    #[test]
    fn redacted_carries_ssh_keys_unredacted() {
        // Public keys are not secret — they must survive redaction (the UI needs them).
        let mut c = AppConfig::default();
        c.ssh.authorized_keys = vec!["ssh-ed25519 AAAA me@laptop".into()];
        let r = c.redacted();
        assert_eq!(r.ssh.authorized_keys, c.ssh.authorized_keys);
    }
}

#[cfg(test)]
mod port_tests {
    use super::*;

    #[test]
    fn hardcoded_ports_match_the_old_defaults() {
        assert_eq!(PORT_WEB, 9000);
        assert_eq!(PORT_DAEMON_MCP, 9004);
        assert_eq!(PORT_BASTION, 2222);
        assert_eq!(DATA_DIR, "data");
        assert_eq!(CLONE_SOCKET, "/srv/rmng-sock/clones.sock");
    }
}
