//! The clap command tree. Fleet management only — driving the agents *inside*
//! clones is the desktop MCP's job (computer use), and code moves via git.
//!
//! Structure is uniform **noun → verb**: `rmng <noun> <verb> [<clone>] [flags]`. The nouns are
//! `clone` (the fleet unit), `account`, `op`, `ledger`, `session`, `board`, and `desktop`. One list verb (`ls`), one
//! destroy verb (`rm`); the target is always a positional `<clone>`.

use std::path::PathBuf;

use clap::{Args, Parser, Subcommand, ValueEnum};

use crate::space::Space;

/// Default seconds to wait on an operation before giving up (shared by every `--wait`/`op wait`).
const DEFAULT_TIMEOUT: u64 = 600;

#[derive(Parser, Debug)]
#[command(
    name = "rmng",
    version,
    about = "Fleet management for the RMNG control-server",
    long_about = "Fleet management for the RMNG control-server.\n\n\
                  Inside a clone the server is auto-resolved from $RMNG_CONTROL_URL, so bare \
                  `rmng …` just works. Otherwise: --server > $RMNG_CONTROL_URL > \
                  http://localhost:9000."
)]
pub struct Cli {
    /// Control-server web-API origin (e.g. http://rmng-control:9000)
    #[arg(long, global = true, value_name = "URL")]
    pub server: Option<String>,
    /// Emit machine-readable JSON instead of a table (honored by every command)
    #[arg(long, global = true)]
    pub json: bool,
    #[command(subcommand)]
    pub cmd: Cmd,
}

// Parsed once per run, so the size of the biggest variant costs nothing.
#[allow(clippy::large_enum_variant)]
#[derive(Subcommand, Debug)]
pub enum Cmd {
    /// Manage clones (the fleet unit): ls / create / fork / rm / archive / restore / ssh / exec / …
    #[command(subcommand)]
    Clone(CloneCmd),
    /// Imported-account operations
    #[command(subcommand)]
    Account(AccountCmd),
    /// Operation (clone / delete / archive / restore / fork / rebase / prebuild / update) inspection
    #[command(subcommand)]
    Op(OpCmd),
    /// Search the distilled transcripts of every clone, retired clones included
    #[command(subcommand)]
    Ledger(LedgerCmd),
    /// The live agent sessions inside a clone (Claude Code, Codex, Cursor): list them, read
    /// one's transcript as it is written, and send it text or keys
    #[command(subcommand)]
    Session(SessionCmd),
    /// The board (the web app's Clones tab): which column each clone sits in
    #[command(subcommand)]
    Board(BoardCmd),
    /// Drive a clone's desktop via its daemon MCP (screenshot-on-every-action)
    Desktop {
        /// Clone id
        clone: String,
        #[command(subcommand)]
        cmd: DesktopCmd,
    },
    /// Print the full guide to this CLI (markdown), for an agent learning to use it
    Guide,
}

/// Flags every clone-creating verb takes: the lower half of the web app's "New clone"
/// dialog. The server names the clone and fills in what is left out from the preset.
#[derive(Args, Debug)]
pub struct CreateArgs {
    /// Account pool both providers draw from, or `none` for every pool. Omitted: the
    /// preset's pool
    #[arg(long, value_name = "POOL")]
    pub group: Option<String>,
    /// Claude account: an email (pin), `auto`, or `none` (no token). Omitted: a fresh pick
    /// in the pool
    #[arg(long, value_name = "ACCOUNT")]
    pub claude_account: Option<String>,
    /// Codex account, same forms as --claude-account
    #[arg(long, value_name = "ACCOUNT")]
    pub codex_account: Option<String>,
    /// No desktop, only a terminal: lighter and faster to boot, but `rmng desktop` does not
    /// work on it
    #[arg(long)]
    pub headless: bool,
    /// Build the preset's image again, with a fresh base pull, even when it exists
    #[arg(long)]
    pub rebuild: bool,
    /// Do not run the preset's startup script (it runs as the clone user by default)
    #[arg(long)]
    pub no_startup_script: bool,
    /// Board column to file the new clone in, by title (`"In Progress"`) or id. It goes to
    /// the TOP of that column. Omitted: its home column
    #[arg(long)]
    pub column: Option<String>,
    /// Check the command and print the request it would send, as JSON. Nothing is created:
    /// no clone, no ticket, no move to In Progress (a ticket is still looked up)
    #[arg(long)]
    pub dry_run: bool,
    #[command(flatten)]
    pub wait: WaitArgs,
}

/// The clone a fork copies, for the three verbs that fork one.
#[derive(Args, Debug, Default)]
pub struct SourceArgs {
    /// Clone whose home is copied. Omitted: the one the web app picks: the preset's default
    /// fork clone, else the newest live clone
    #[arg(long, value_name = "CLONE")]
    pub source: Option<String>,
    /// Record this clone as the new clone's parent (cosmetic: the web app draws the new
    /// clone under the parent's card)
    #[arg(long, value_name = "CLONE")]
    pub parent: Option<String>,
}

/// What the assistant is sent once a clone made for a ticket is up.
#[derive(Args, Debug, Default)]
pub struct KickoffArgs {
    /// Do not send the ticket to the assistant. By default it is sent as the first message
    #[arg(long)]
    pub no_kickoff: bool,
    /// Extra instructions for the assistant, sent with the ticket. They take precedence over
    /// its own procedure where the two conflict
    #[arg(long, value_name = "TEXT", conflicts_with = "no_kickoff")]
    pub agent_instructions: Option<String>,
    /// Extra instructions the assistant adds to what it tells Claude Code
    #[arg(long, value_name = "TEXT", conflicts_with = "no_kickoff")]
    pub claude_instructions: Option<String>,
}

/// An optional first message to the assistant, for the verbs with no ticket.
#[derive(Args, Debug, Default)]
pub struct MessageArgs {
    /// First message sent to the assistant once the clone is up. Omitted: nothing is sent
    #[arg(long)]
    pub message: Option<String>,
    /// Read the first message from a file (`-` for stdin)
    #[arg(long, value_name = "PATH", conflicts_with = "message")]
    pub message_file: Option<PathBuf>,
}

/// Linear's priority scale.
#[derive(ValueEnum, Debug, Clone, Copy, PartialEq, Eq)]
pub enum Priority {
    Urgent,
    High,
    Medium,
    Low,
}

impl Priority {
    /// Linear's own number: 1 urgent through 4 low.
    pub fn linear(self) -> u8 {
        match self {
            Priority::Urgent => 1,
            Priority::High => 2,
            Priority::Medium => 3,
            Priority::Low => 4,
        }
    }
}

/// `rmng clone create <kind>`: the four tabs of the web app's "New clone" dialog.
#[derive(Subcommand, Debug)]
pub enum CreateCmd {
    /// Existing ticket: fork a clone for a Linear ticket, move the ticket to In Progress, and
    /// send it to the assistant. The clone is named after the ticket (`WE-142` →
    /// `<prefix>we-142`)
    Ticket {
        /// The ticket: an id like `WE-142`, or a Linear link
        ticket: String,
        /// Preset. Omitted: the preset whose label is the ticket's team (`WE`)
        #[arg(long)]
        preset: Option<String>,
        #[command(flatten)]
        source: SourceArgs,
        #[command(flatten)]
        kickoff: KickoffArgs,
        #[command(flatten)]
        common: CreateArgs,
    },
    /// New ticket: open a Linear ticket, then do what `create ticket` does with it
    NewTicket {
        /// Ticket title. It also names the clone's card
        #[arg(long)]
        title: String,
        /// Linear team key (`WE`). Omitted: the only team the presets name, if there is one
        #[arg(long)]
        team: Option<String>,
        /// Ticket description, in markdown
        #[arg(long)]
        description: Option<String>,
        /// Read the description from a file (`-` for stdin)
        #[arg(long, value_name = "PATH", conflicts_with = "description")]
        description_file: Option<PathBuf>,
        /// Ticket priority. Omitted: no priority
        #[arg(long, value_enum)]
        priority: Option<Priority>,
        /// Who gets the ticket: a team member's email or name, or `me`. Omitted: the owner of
        /// the team's Linear key
        #[arg(long, value_name = "PERSON")]
        assignee: Option<String>,
        /// Preset. Omitted: the preset whose label is the team
        #[arg(long)]
        preset: Option<String>,
        #[command(flatten)]
        source: SourceArgs,
        #[command(flatten)]
        kickoff: KickoffArgs,
        #[command(flatten)]
        common: CreateArgs,
    },
    /// No ticket: fork a clone under a title of your own
    NoTicket {
        /// Clone title. The clone id is made from it (`'Fix login'` → `<prefix>fix-login`)
        #[arg(long)]
        title: String,
        /// Preset. Omitted: the first preset, as in the web app's No ticket tab
        #[arg(long)]
        preset: Option<String>,
        #[command(flatten)]
        message: MessageArgs,
        #[command(flatten)]
        source: SourceArgs,
        #[command(flatten)]
        common: CreateArgs,
    },
    /// From template: build a clone from a preset's image onto an empty home (no fork)
    Template {
        /// Clone title. The clone id is made from it (`'Fix login'` → `<prefix>fix-login`)
        #[arg(long)]
        title: String,
        /// Preset whose Dockerfile builds the image. Omitted: the first preset, as in the
        /// web app's From template tab
        #[arg(long)]
        preset: Option<String>,
        #[command(flatten)]
        message: MessageArgs,
        #[command(flatten)]
        common: CreateArgs,
    },
}

/// Read `--description` / `--description-file` into one markdown string. The file form
/// exists because a markdown body with newlines and images is painful to pass as an argv
/// word; `-` reads stdin, so a heredoc or a pipe works.
pub fn read_text(inline: Option<&String>, file: Option<&PathBuf>) -> std::io::Result<String> {
    match (inline, file) {
        (Some(s), _) => Ok(s.clone()),
        (None, Some(p)) if p.as_os_str() == "-" => std::io::read_to_string(std::io::stdin()),
        (None, Some(p)) => std::fs::read_to_string(p),
        (None, None) => Ok(String::new()),
    }
}

/// `rmng clone <verb>` — everything that acts on the fleet unit.
#[derive(Subcommand, Debug)]
pub enum CloneCmd {
    /// List clones with live CPU, RAM, activity, and each provider's bound account
    Ls,
    /// Create a clone, the four ways the web app's "New clone" dialog does:
    /// `ticket`, `new-ticket`, `no-ticket`, `template`
    #[command(subcommand)]
    Create(CreateCmd),
    /// Destroy a clone (container + volumes). Non-interactive callers must pass -y.
    Rm {
        /// Clone id
        clone: String,
        /// Skip the confirmation prompt (required when not attached to a terminal)
        #[arg(short = 'y', long)]
        yes: bool,
        #[command(flatten)]
        wait: WaitArgs,
    },
    /// Stop a clone but retain its container, volumes, notes, and chat
    Archive {
        /// Clone id
        clone: String,
        #[command(flatten)]
        wait: WaitArgs,
    },
    /// Restart a retained archived clone
    Restore {
        /// Clone id
        clone: String,
        #[command(flatten)]
        wait: WaitArgs,
    },
    /// Copy a clone as it is: the copy keeps the source's ticket and is named after the
    /// source (`pega-dev-123` → `pega-dev-123a`). For a copy with a title of its own, use
    /// `create no-ticket --source <clone>`
    Fork {
        /// Clone to copy. Omitted: the --preset's default fork clone, else the newest live
        /// clone, as the web app picks it
        source: Option<String>,
        /// Record this clone as the copy's parent (cosmetic: the web app draws the copy
        /// under the parent's card)
        #[arg(long, value_name = "CLONE")]
        parent: Option<String>,
        /// Preset. Omitted: the source's preset
        #[arg(long)]
        preset: Option<String>,
        /// First message sent to the assistant once the copy is up. When the copy has a
        /// ticket, the ticket link is sent instead. Omitted: nothing is sent
        #[arg(long)]
        message: Option<String>,
        /// Read the first message from a file (`-` for stdin)
        #[arg(long, value_name = "PATH", conflicts_with = "message")]
        message_file: Option<PathBuf>,
        #[command(flatten)]
        common: CreateArgs,
    },
    /// Rebase a gen-2 clone onto a preset's image, keeping its dataset and id
    /// (`rmng clone rebase <clone> --preset <name> [--rebuild]`).
    Rebase {
        /// Clone id
        clone: String,
        /// Target preset: the clone's system image becomes this preset's image
        #[arg(long)]
        preset: String,
        /// Rebuild the preset image even when its tag exists
        #[arg(long)]
        rebuild: bool,
        #[command(flatten)]
        wait: WaitArgs,
    },
    /// Print the ready-to-paste `ssh` command for a clone
    Ssh {
        /// Clone id
        clone: String,
    },
    /// Run a single non-interactive command inside a clone (docker-exec-style)
    Exec {
        /// Clone id
        clone: String,
        /// Run-as user (uid or name); defaults to the clone's agent user server-side
        #[arg(short = 'u', long)]
        user: Option<String>,
        /// Working directory inside the container
        #[arg(short = 'w', long)]
        workdir: Option<String>,
        /// Extra environment `KEY=VAL` (repeatable)
        #[arg(short = 'e', long)]
        env: Vec<String>,
        /// Launch detached (fire-and-forget): return immediately with no captured output —
        /// for GUI apps on the clone desktop (`rmng clone exec -d c -- gnome-text-editor`)
        #[arg(short = 'd', long)]
        detach: bool,
        /// The command argv, after `--` (e.g. `rmng clone exec c -- ls -la`)
        #[arg(last = true, required = true)]
        cmd: Vec<String>,
    },
    /// Print the calling clone's own record (fails outside a clone)
    #[command(name = "self")]
    Myself,
    /// Put a clone on the operator's screen in the web app (operator-only; no effect on command targeting)
    Select {
        /// Clone id (omit and pass --none to clear the selection)
        clone: Option<String>,
        /// Clear the selection
        #[arg(long, conflicts_with = "clone")]
        none: bool,
    },
}

/// `rmng board <verb>` — the board's columns, and which clone is in which.
#[derive(Subcommand, Debug)]
pub enum BoardCmd {
    /// List the board's columns, left to right, with the clones in each
    Ls,
    /// Move a clone to the TOP of a column, by column title or id
    Move {
        /// Clone id
        clone: String,
        /// Destination column, as its title (`"In Progress"`) or its id
        column: String,
        #[command(flatten)]
        wait: WaitArgs,
    },
}

/// Account provider filter for `rmng account ls --provider <p>`.
#[derive(ValueEnum, Debug, Clone, Copy, PartialEq, Eq)]
#[value(rename_all = "lower")]
pub enum Provider {
    Claude,
    Codex,
}

#[derive(Subcommand, Debug)]
pub enum AccountCmd {
    /// List imported accounts with usage windows (all providers by default)
    Ls {
        /// Only show accounts for this provider
        #[arg(long)]
        provider: Option<Provider>,
    },
    /// Hot-swap a clone's account for one provider (no restart — the credential file is
    /// rewritten and the agent re-reads it on its next request)
    Swap {
        /// Clone id
        clone: String,
        /// An email, `auto`, `none`, or `group:<pool>`
        account: String,
        /// Swap the Codex account instead of the Claude one
        #[arg(long)]
        codex: bool,
    },
    /// Delete an imported account by email, moving any clones running it
    Rm {
        /// Account email
        account: String,
        /// Remove a Codex account instead of a Claude one
        #[arg(long)]
        codex: bool,
    },
    /// List one account's usage resets, read live from its provider (the ID column is what
    /// `use-reset` takes)
    Resets {
        /// Account email
        account: String,
        /// A Codex account instead of a Claude one
        #[arg(long)]
        codex: bool,
    },
    /// Use one usage reset on one account. A used reset does not come back
    UseReset {
        /// Account email
        account: String,
        /// The reset's id, from `rmng account resets` (`credit` for a Codex account)
        id: String,
        /// A Codex account instead of a Claude one
        #[arg(long)]
        codex: bool,
    },
}

#[derive(Subcommand, Debug)]
pub enum OpCmd {
    /// List operations (clone / delete / archive / restore / fork / rebase / prebuild / update)
    Ls,
    /// Wait for an operation to reach a terminal state
    Wait {
        /// Operation id (as printed by clone/image commands)
        op_id: String,
        /// Give up after this many seconds
        #[arg(long, default_value_t = DEFAULT_TIMEOUT)]
        timeout: u64,
    },
}

/// The transcript ledger: what every clone's agent actually did, kept after the clone is gone.
///
/// The server holds the corpus and runs the search, so both verbs return matches rather than
/// transcripts. `search` finds the lines; `read` gives the conversation around one of them.
#[derive(Subcommand, Debug)]
pub enum LedgerCmd {
    /// Find ledger lines matching a pattern
    Search {
        /// Case-insensitive substring, matched against the whole ledger line, so it reaches
        /// the text, the tool name and the kind alike
        pattern: String,
        /// Only this clone (default: every clone the ledger knows, retired ones included)
        #[arg(long)]
        clone: Option<String>,
        /// Oldest record to return: a duration ago (`90m`, `6h`, `2d`, `3w`) or epoch millis
        #[arg(long, value_name = "WHEN")]
        since: Option<String>,
        /// Newest record to return, same forms as `--since`
        #[arg(long, value_name = "WHEN")]
        until: Option<String>,
        /// Only subagent turns, which is the delegated work rather than the conversation
        #[arg(long, conflicts_with = "no_sidechain")]
        sidechain: bool,
        /// Only the conversation, hiding every subagent turn
        #[arg(long)]
        no_sidechain: bool,
        /// Only this subagent, by the id a hit reports as `agentId`
        #[arg(long, value_name = "ID")]
        agent: Option<String>,
        /// Most hits to return (server caps this at 500)
        #[arg(long, default_value_t = 50)]
        limit: usize,
    },
    /// Print a byte range of one session's ledger, as NDJSON
    Read {
        /// Clone id, as `search` reports it
        clone: String,
        /// Session id, as `search` reports it
        session: String,
        /// Where to start. Pass a hit's offset, or less to read what led up to it
        #[arg(long, default_value_t = 0)]
        offset: u64,
        /// How many bytes to read (server caps this at 1 MiB)
        #[arg(long, default_value_t = 64 * 1024)]
        len: u64,
    },
}

/// `rmng session <verb>`: the agent sessions running inside one clone.
///
/// A session is named by its id or a unique prefix of at least 4 characters of it, as the `ID`
/// column of `session ls` shows it.
#[derive(Subcommand, Debug)]
pub enum SessionCmd {
    /// List a clone's live agent sessions, busy and waiting ones first
    Ls {
        /// Clone id
        clone: String,
    },
    /// Print a session's newest transcript records, and with --follow each new one as it is
    /// written
    Tail {
        /// Clone id
        clone: String,
        /// Session id, or a unique prefix of at least 4 characters of it
        session: String,
        /// Keep printing new records until the session ends (Ctrl-C stops)
        #[arg(short = 'f', long)]
        follow: bool,
        /// How many of the newest records to print first. Omitted: the server's 40. The
        /// server gives at most 400
        #[arg(long, value_name = "N")]
        tail: Option<usize>,
        /// Cut each record at 4000 characters instead of 280, and print a tool result's later
        /// lines too. A long result is what the server keeps of it: its first 2000 and last 500
        /// characters
        #[arg(long)]
        full: bool,
    },
    /// Send text to a session as its next message: typed into its tmux pane, else through
    /// Claude Code's messaging socket
    Send {
        /// Clone id
        clone: String,
        /// Session id, or a unique prefix of at least 4 characters of it
        session: String,
        /// The text. Several words are joined with spaces. `-` reads the text from stdin.
        /// Every word from the first one on is text, so `--now` goes before it
        #[arg(required = true, trailing_var_arg = true, allow_hyphen_values = true)]
        text: Vec<String>,
        /// Interrupt the session's running turn first. Without it the turn is not interrupted.
        /// Only before the text
        #[arg(long)]
        now: bool,
    },
    /// Press keys in a session's tmux pane, to answer a permission prompt or an
    /// AskUserQuestion menu
    Keys {
        /// Clone id
        clone: String,
        /// Session id, or a unique prefix of at least 4 characters of it
        session: String,
        /// tmux key names, pressed in order: `1`, `2`, `Escape`, `Enter`, `Up`, `Down`
        #[arg(required = true)]
        keys: Vec<String>,
    },
}

/// `--wait [--timeout N]` shared by the operation-starting commands.
#[derive(Args, Debug)]
pub struct WaitArgs {
    /// Block until the operation finishes (rides the /events SSE stream)
    #[arg(long)]
    pub wait: bool,
    /// Seconds to wait before giving up (with --wait)
    #[arg(long, default_value_t = DEFAULT_TIMEOUT)]
    pub timeout: u64,
}

/// `--resolution` for every desktop verb that returns a screenshot. See [`crate::space`].
#[derive(Args, Debug, Clone)]
pub struct ResolutionArgs {
    /// Screenshot size: `<W>x<H>` or `native`. A larger screen is scaled down, keeping its
    /// shape, until it fits inside W×H; a smaller one is not scaled. Always prefer
    /// `1920x1080` (1080p) unless you have a special reason
    #[arg(long, value_name = "WxH|native", required = true)]
    pub resolution: Space,
}

/// `--resolution` and `--cursor-coordinate-space`, for the verbs that take X and Y.
#[derive(Args, Debug, Clone)]
pub struct PointerArgs {
    #[command(flatten)]
    pub resolution: ResolutionArgs,
    /// The units X and Y are in: `native` is pixels of the screenshot (the one --resolution
    /// gives), and `<W>x<H>` is a W×H grid over the whole screenshot. If you are Medi GPT,
    /// use `999x999`; otherwise use `native`
    #[arg(long, value_name = "WxH|native", required = true)]
    pub cursor_coordinate_space: Space,
}

/// The `rmng desktop <clone> …` verbs. Each maps 1:1 to a daemon-MCP tool; action
/// verbs guarantee a post-action screenshot (see `commands::desktop`).
#[derive(Subcommand, Debug)]
pub enum DesktopCmd {
    /// Capture a screenshot (→ `screenshot`)
    Screenshot {
        #[arg(long)]
        monitor: Option<u32>,
        #[arg(long)]
        out: Option<PathBuf>,
        #[command(flatten)]
        resolution: ResolutionArgs,
    },
    /// List monitors (→ `list_monitors`)
    Monitors,
    /// List windows (→ `list_windows`)
    Windows,
    /// Move the mouse to X Y (→ `mouse_move`)
    Move {
        x: i32,
        y: i32,
        #[arg(long)]
        monitor: Option<u32>,
        #[arg(long)]
        out: Option<PathBuf>,
        #[command(flatten)]
        space: PointerArgs,
    },
    /// Left click, optionally at X Y (→ `left_click`)
    Click {
        x: Option<i32>,
        y: Option<i32>,
        #[arg(long)]
        monitor: Option<u32>,
        #[arg(long)]
        out: Option<PathBuf>,
        #[command(flatten)]
        space: PointerArgs,
    },
    /// Right click, optionally at X Y (→ `right_click`)
    RightClick {
        x: Option<i32>,
        y: Option<i32>,
        #[arg(long)]
        monitor: Option<u32>,
        #[arg(long)]
        out: Option<PathBuf>,
        #[command(flatten)]
        space: PointerArgs,
    },
    /// Middle click, optionally at X Y (→ `middle_click`)
    MiddleClick {
        x: Option<i32>,
        y: Option<i32>,
        #[arg(long)]
        monitor: Option<u32>,
        #[arg(long)]
        out: Option<PathBuf>,
        #[command(flatten)]
        space: PointerArgs,
    },
    /// Left double click, optionally at X Y (→ `left_double_click`)
    DoubleClick {
        x: Option<i32>,
        y: Option<i32>,
        #[arg(long)]
        monitor: Option<u32>,
        #[arg(long)]
        out: Option<PathBuf>,
        #[command(flatten)]
        space: PointerArgs,
    },
    /// Scroll by AMOUNT, optionally at X Y (→ `scroll`)
    Scroll {
        amount: i32,
        x: Option<i32>,
        y: Option<i32>,
        #[arg(long)]
        monitor: Option<u32>,
        #[arg(long)]
        out: Option<PathBuf>,
        #[command(flatten)]
        space: PointerArgs,
    },
    /// Press a key chord, e.g. `ctrl+c` (→ `key`)
    Key {
        /// Key chord (e.g. `ctrl+c`, `Return`)
        keys: String,
        #[arg(long)]
        out: Option<PathBuf>,
        #[command(flatten)]
        resolution: ResolutionArgs,
    },
    /// Type literal text (→ `type`)
    Type {
        /// The text to type
        text: String,
        #[arg(long)]
        out: Option<PathBuf>,
        #[command(flatten)]
        resolution: ResolutionArgs,
    },
    /// Move/arrange a window by id (→ `move_window`)
    MoveWindow {
        /// Window id, as `windows` reports it (an integer)
        id: u64,
        #[arg(long)]
        monitor: Option<u32>,
        /// Placement mode, e.g. `maximize` / `center-half`
        #[arg(long)]
        mode: Option<String>,
    },
}

/// `--server` > `$RMNG_CONTROL_URL` > localhost default.
pub fn resolve_server(flag: Option<String>, env: Option<String>) -> String {
    flag.filter(|s| !s.trim().is_empty())
        .or(env.filter(|s| !s.trim().is_empty()))
        .unwrap_or_else(|| "http://localhost:9000".to_string())
        .trim_end_matches('/')
        .to_string()
}

#[cfg(test)]
mod tests {
    use super::*;
    #[allow(unused_imports)]
    use crate::args::BoardCmd;
    use clap::Parser;

    #[test]
    fn global_flags_work_after_subcommand() {
        let cli = Cli::parse_from(["rmng", "clone", "ls", "--json", "--server", "http://x:9000"]);
        assert!(cli.json);
        assert_eq!(cli.server.as_deref(), Some("http://x:9000"));
    }

    /// `create template` is the dialog's "From template" tab: a title and a preset, and a
    /// message only when one is given.
    #[test]
    fn create_template_takes_title_message_and_preset() {
        let cli = Cli::parse_from([
            "rmng",
            "clone",
            "create",
            "template",
            "--title",
            "scratch",
            "--preset",
            "p1",
            "--headless",
            "--rebuild",
            "--group",
            "gpt",
            "--column",
            "Done",
        ]);
        match cli.cmd {
            Cmd::Clone(CloneCmd::Create(CreateCmd::Template {
                title,
                preset,
                message,
                common,
            })) => {
                assert_eq!(title, "scratch");
                assert_eq!(preset.as_deref(), Some("p1"));
                assert_eq!(message.message, None);
                assert!(common.headless && common.rebuild);
                assert_eq!(common.group.as_deref(), Some("gpt"));
                assert_eq!(common.column.as_deref(), Some("Done"));
            }
            other => panic!("wrong cmd: {other:?}"),
        }
        // A template build forks nothing, so it takes no source.
        assert!(
            Cli::try_parse_from([
                "rmng", "clone", "create", "template", "--title", "t", "--source", "x"
            ])
            .is_err()
        );
    }

    /// The two ticket tabs: the ticket goes to the assistant unless `--no-kickoff`, and the
    /// instructions only ride a ticket that is sent.
    #[test]
    fn create_ticket_and_new_ticket_parse() {
        let cli = Cli::parse_from([
            "rmng",
            "clone",
            "create",
            "ticket",
            "https://linear.app/x/issue/WE-142/a",
            "--source",
            "pega-we-1",
            "--agent-instructions",
            "be brief",
        ]);
        match cli.cmd {
            Cmd::Clone(CloneCmd::Create(CreateCmd::Ticket {
                ticket,
                source,
                kickoff,
                ..
            })) => {
                assert!(ticket.ends_with("WE-142/a"));
                assert_eq!(source.source.as_deref(), Some("pega-we-1"));
                assert!(!kickoff.no_kickoff);
                assert_eq!(kickoff.agent_instructions.as_deref(), Some("be brief"));
            }
            other => panic!("wrong cmd: {other:?}"),
        }
        assert!(
            Cli::try_parse_from([
                "rmng",
                "clone",
                "create",
                "ticket",
                "WE-1",
                "--no-kickoff",
                "--claude-instructions",
                "x",
            ])
            .is_err()
        );
        let cli = Cli::parse_from([
            "rmng",
            "clone",
            "create",
            "new-ticket",
            "--team",
            "we",
            "--title",
            "Fix login",
            "--priority",
            "high",
            "--assignee",
            "me",
        ]);
        match cli.cmd {
            Cmd::Clone(CloneCmd::Create(CreateCmd::NewTicket {
                title,
                team,
                priority,
                assignee,
                ..
            })) => {
                assert_eq!(title, "Fix login");
                assert_eq!(team.as_deref(), Some("we"));
                assert_eq!(priority.map(Priority::linear), Some(2));
                assert_eq!(assignee.as_deref(), Some("me"));
            }
            other => panic!("wrong cmd: {other:?}"),
        }
        // A new ticket needs a title.
        assert!(Cli::try_parse_from(["rmng", "clone", "create", "new-ticket"]).is_err());
    }

    #[test]
    fn create_no_ticket_forks_under_a_title() {
        let cli = Cli::parse_from([
            "rmng",
            "clone",
            "create",
            "no-ticket",
            "--title",
            "ng 0c3e2998",
            "--source",
            "pega-we-1",
            "--parent",
            "pega-we-0",
            "--message",
            "hi",
        ]);
        match cli.cmd {
            Cmd::Clone(CloneCmd::Create(CreateCmd::NoTicket {
                title,
                message,
                source,
                ..
            })) => {
                assert_eq!(title, "ng 0c3e2998");
                assert_eq!(message.message.as_deref(), Some("hi"));
                assert_eq!(source.source.as_deref(), Some("pega-we-1"));
                assert_eq!(source.parent.as_deref(), Some("pega-we-0"));
            }
            other => panic!("wrong cmd: {other:?}"),
        }
    }

    /// The retired create verbs stay retired, and `fork --title` moved to `create no-ticket`.
    #[test]
    fn old_create_spellings_do_not_parse() {
        for old in [
            vec!["rmng", "clone", "create-plain", "--title", "t"],
            vec!["rmng", "clone", "create-from-ticket", "WE-142"],
            vec![
                "rmng",
                "clone",
                "create-with-new-ticket",
                "--team",
                "we",
                "--title",
                "t",
            ],
            vec!["rmng", "clone", "plain", "--title", "t"],
            vec!["rmng", "clone", "fork", "pega-we-1", "--title", "t"],
        ] {
            assert!(
                Cli::try_parse_from(&old).is_err(),
                "`{}` should not parse",
                old.join(" ")
            );
        }
    }

    #[test]
    fn clone_fork_takes_source_parent_and_headless() {
        let cli = Cli::parse_from([
            "rmng",
            "clone",
            "fork",
            "pega-we-1",
            "--parent",
            "pega-we-0",
            "--headless",
        ]);
        match cli.cmd {
            Cmd::Clone(CloneCmd::Fork {
                source,
                parent,
                common,
                ..
            }) => {
                assert_eq!(source.as_deref(), Some("pega-we-1"));
                assert_eq!(parent.as_deref(), Some("pega-we-0"));
                assert!(common.headless);
            }
            other => panic!("wrong cmd: {other:?}"),
        }
        // Omitted parent means top-level.
        let cli = Cli::parse_from(["rmng", "clone", "fork", "pega-we-1"]);
        match cli.cmd {
            Cmd::Clone(CloneCmd::Fork { parent, .. }) => assert_eq!(parent, None),
            other => panic!("wrong cmd: {other:?}"),
        }
    }

    #[test]
    fn read_text_prefers_inline_over_file() {
        let inline = "inline body".to_string();
        let missing = PathBuf::from("/nonexistent/rmng-test");
        assert_eq!(
            read_text(Some(&inline), Some(&missing)).unwrap(),
            "inline body"
        );
        assert_eq!(read_text(None, None).unwrap(), "");
        // A real file is read verbatim, newlines and all — the whole point of the flag.
        let path = std::env::temp_dir().join("rmng-read-text-test.md");
        std::fs::write(&path, "# title\n\nbody\n").unwrap();
        assert_eq!(read_text(None, Some(&path)).unwrap(), "# title\n\nbody\n");
        std::fs::remove_file(&path).ok();
    }

    #[test]
    fn clone_create_mutually_exclusive_flags() {
        // --message ⊕ --message-file, --description ⊕ --description-file.
        for args in [
            vec![
                "template",
                "--title",
                "t",
                "--message",
                "a",
                "--message-file",
                "b",
            ],
            vec![
                "no-ticket",
                "--title",
                "t",
                "--message",
                "a",
                "--message-file",
                "b",
            ],
            vec![
                "new-ticket",
                "--title",
                "t",
                "--description",
                "a",
                "--description-file",
                "b",
            ],
        ] {
            let argv = ["rmng", "clone", "create"].into_iter().chain(args.clone());
            assert!(
                Cli::try_parse_from(argv).is_err(),
                "{args:?} should not parse"
            );
        }
    }

    #[test]
    fn ledger_search_needs_a_pattern_and_takes_its_filters() {
        assert!(Cli::try_parse_from(["rmng", "ledger", "search"]).is_err());
        let cli = Cli::parse_from([
            "rmng",
            "ledger",
            "search",
            "va-api",
            "--clone",
            "pega-we-142",
            "--since",
            "2d",
            "--limit",
            "5",
        ]);
        assert!(matches!(
            cli.cmd,
            Cmd::Ledger(LedgerCmd::Search {
                ref pattern, ref clone, ref since, until: None, limit: 5, ..
            }) if pattern == "va-api"
                && clone.as_deref() == Some("pega-we-142")
                && since.as_deref() == Some("2d")
        ));
        // Bare search: every clone, both halves of every session, 50 hits.
        let bare = Cli::parse_from(["rmng", "ledger", "search", "encoder"]);
        assert!(matches!(
            bare.cmd,
            Cmd::Ledger(LedgerCmd::Search {
                clone: None,
                since: None,
                limit: 50,
                sidechain: false,
                no_sidechain: false,
                ..
            })
        ));

        // One subagent's run, and the conversation without any of them.
        let one = Cli::parse_from([
            "rmng",
            "ledger",
            "search",
            "x",
            "--agent",
            "a7",
            "--sidechain",
        ]);
        assert!(matches!(
            one.cmd,
            Cmd::Ledger(LedgerCmd::Search { ref agent, sidechain: true, .. })
                if agent.as_deref() == Some("a7")
        ));
        let main_only = Cli::parse_from(["rmng", "ledger", "search", "x", "--no-sidechain"]);
        assert!(matches!(
            main_only.cmd,
            Cmd::Ledger(LedgerCmd::Search {
                no_sidechain: true,
                sidechain: false,
                ..
            })
        ));
        // The two are opposites, so asking for both is an error rather than a silent winner.
        assert!(
            Cli::try_parse_from([
                "rmng",
                "ledger",
                "search",
                "x",
                "--sidechain",
                "--no-sidechain"
            ])
            .is_err()
        );
    }

    #[test]
    fn ledger_read_takes_a_clone_a_session_and_a_range() {
        assert!(Cli::try_parse_from(["rmng", "ledger", "read", "pega-we-142"]).is_err());
        let cli = Cli::parse_from([
            "rmng",
            "ledger",
            "read",
            "pega-we-142",
            "sess-1",
            "--offset",
            "4096",
        ]);
        assert!(matches!(
            cli.cmd,
            Cmd::Ledger(LedgerCmd::Read { ref clone, ref session, offset: 4096, len: 65536 })
                if clone == "pega-we-142" && session == "sess-1"
        ));
    }

    /// `session tail` takes its flags anywhere, and the defaults are left to the server.
    #[test]
    fn session_tail_takes_follow_tail_and_full() {
        let cli = Cli::parse_from(["rmng", "session", "tail", "c1", "49a5", "-f", "--tail", "5"]);
        assert!(matches!(
            cli.cmd,
            Cmd::Session(SessionCmd::Tail { ref clone, ref session, follow: true, tail: Some(5), full: false })
                if clone == "c1" && session == "49a5"
        ));
        let cli = Cli::parse_from(["rmng", "session", "tail", "c1", "49a5", "--full"]);
        assert!(matches!(
            cli.cmd,
            Cmd::Session(SessionCmd::Tail {
                follow: false,
                tail: None,
                full: true,
                ..
            })
        ));
        assert!(Cli::try_parse_from(["rmng", "session", "tail", "c1"]).is_err());
        assert!(Cli::try_parse_from(["rmng", "session", "ls"]).is_err());
    }

    /// The text is every word after the session. A word in it that is spelled like a flag is
    /// text, so `--now` and the global flags count only before the text.
    #[test]
    fn session_send_takes_every_word_from_the_text_on_as_text() {
        let send = |words: &[&str]| {
            let cli = Cli::try_parse_from(words).unwrap();
            match cli.cmd {
                Cmd::Session(SessionCmd::Send { text, now, .. }) => {
                    (text, now, cli.server, cli.json)
                }
                other => panic!("wrong cmd: {other:?}"),
            }
        };
        let (text, now, _, _) = send(&[
            "rmng", "session", "send", "c1", "49a5", "--now", "yes,", "go", "ahead",
        ]);
        assert_eq!(text, ["yes,", "go", "ahead"]);
        assert!(now);
        let (text, now, server, json) = send(&[
            "rmng", "session", "send", "c1", "49a5", "add", "the", "--now", "flag", "and", "retry",
            "with", "--server", "foo", "--json",
        ]);
        assert_eq!(
            text,
            [
                "add", "the", "--now", "flag", "and", "retry", "with", "--server", "foo", "--json"
            ]
        );
        assert!(!now, "a flag word inside the text interrupts nothing");
        assert_eq!((server, json), (None, false));
        // A text that starts with a dash needs no `--`, and `--` still works.
        let (text, now, _, _) = send(&["rmng", "session", "send", "c1", "49a5", "-x", "--now"]);
        assert_eq!(
            (text, now),
            (vec!["-x".to_string(), "--now".to_string()], false)
        );
        let (text, _, _, _) = send(&["rmng", "session", "send", "c1", "49a5", "--", "-x", "--now"]);
        assert_eq!(text, ["-x", "--now"]);
        assert!(Cli::try_parse_from(["rmng", "session", "send", "c1", "49a5"]).is_err());
        assert!(Cli::try_parse_from(["rmng", "session", "keys", "c1", "49a5"]).is_err());
        let cli = Cli::parse_from([
            "rmng", "session", "keys", "c1", "49a5", "2", "Enter", "--json",
        ]);
        assert!(cli.json);
        assert!(matches!(
            cli.cmd,
            Cmd::Session(SessionCmd::Keys { ref keys, .. }) if keys == &["2", "Enter"]
        ));
    }

    #[test]
    fn clone_archive_and_restore_parse_with_wait() {
        let archive = Cli::parse_from(["rmng", "clone", "archive", "w-cp", "--wait"]);
        assert!(matches!(
            archive.cmd,
            Cmd::Clone(CloneCmd::Archive { ref clone, ref wait }) if clone == "w-cp" && wait.wait
        ));
        let restore = Cli::parse_from(["rmng", "clone", "restore", "w-cp"]);
        assert!(matches!(
            restore.cmd,
            Cmd::Clone(CloneCmd::Restore { ref clone, .. }) if clone == "w-cp"
        ));
    }

    #[test]
    fn clone_self_is_spelled_self_not_myself() {
        assert!(matches!(
            Cli::parse_from(["rmng", "clone", "self"]).cmd,
            Cmd::Clone(CloneCmd::Myself)
        ));
        assert!(Cli::try_parse_from(["rmng", "clone", "myself"]).is_err());
    }

    #[test]
    fn clone_exec_separates_command_after_dashes() {
        let cli = Cli::parse_from([
            "rmng", "clone", "exec", "c", "-u", "root", "-w", "/srv", "-e", "A=1", "-e", "B=2",
            "-d", "--", "env",
        ]);
        match cli.cmd {
            Cmd::Clone(CloneCmd::Exec {
                clone,
                user,
                workdir,
                env,
                detach,
                cmd,
            }) => {
                assert_eq!(clone, "c");
                assert_eq!(user.as_deref(), Some("root"));
                assert_eq!(workdir.as_deref(), Some("/srv"));
                assert_eq!(env, vec!["A=1".to_string(), "B=2".to_string()]);
                assert!(detach, "-d should set detach");
                assert_eq!(cmd, vec!["env".to_string()]);
            }
            other => panic!("wrong cmd: {other:?}"),
        }
        assert!(Cli::try_parse_from(["rmng", "clone", "exec", "c"]).is_err());
    }

    #[test]
    fn desktop_click_parses_verb_and_coords() {
        let cli = Cli::parse_from([
            "rmng",
            "desktop",
            "w-cp",
            "click",
            "10",
            "20",
            "--resolution",
            "1920x1080",
            "--cursor-coordinate-space",
            "native",
        ]);
        match cli.cmd {
            Cmd::Desktop {
                clone,
                cmd:
                    DesktopCmd::Click {
                        x, y, monitor, out, ..
                    },
            } => {
                assert_eq!(clone, "w-cp");
                assert_eq!((x, y), (Some(10), Some(20)));
                assert_eq!(monitor, None);
                assert_eq!(out, None);
            }
            other => panic!("wrong cmd: {other:?}"),
        }
    }

    #[test]
    fn desktop_renamed_verbs_use_kebab_case() {
        // Old cryptic names no longer parse.
        for old in ["rclick", "mclick", "dclick", "movewin"] {
            assert!(
                Cli::try_parse_from(["rmng", "desktop", "w-cp", old]).is_err(),
                "old verb `{old}` should no longer parse"
            );
        }
        // New spelled-out names resolve to their variants.
        let cli = Cli::parse_from([
            "rmng",
            "desktop",
            "w-cp",
            "right-click",
            "5",
            "6",
            "--resolution",
            "1920x1080",
            "--cursor-coordinate-space",
            "native",
        ]);
        assert!(matches!(
            cli.cmd,
            Cmd::Desktop {
                cmd: DesktopCmd::RightClick {
                    x: Some(5),
                    y: Some(6),
                    ..
                },
                ..
            }
        ));
        assert!(matches!(
            Cli::parse_from([
                "rmng",
                "desktop",
                "w-cp",
                "middle-click",
                "--resolution",
                "1920x1080",
                "--cursor-coordinate-space",
                "native"
            ])
            .cmd,
            Cmd::Desktop {
                cmd: DesktopCmd::MiddleClick { .. },
                ..
            }
        ));
        assert!(matches!(
            Cli::parse_from([
                "rmng",
                "desktop",
                "w-cp",
                "double-click",
                "--resolution",
                "1920x1080",
                "--cursor-coordinate-space",
                "native"
            ])
            .cmd,
            Cmd::Desktop {
                cmd: DesktopCmd::DoubleClick { .. },
                ..
            }
        ));
        let cli = Cli::parse_from([
            "rmng",
            "desktop",
            "w-cp",
            "move-window",
            "2946527525",
            "--mode",
            "maximize",
        ]);
        assert!(matches!(
            cli.cmd,
            Cmd::Desktop {
                cmd: DesktopCmd::MoveWindow { id: 2946527525, .. },
                ..
            }
        ));
    }

    /// Both spaces are required on the verbs that take X and Y, and `--resolution` on every
    /// verb that returns a screenshot.
    #[test]
    fn desktop_spaces_are_required() {
        let cli = Cli::parse_from([
            "rmng",
            "desktop",
            "w-cp",
            "click",
            "500",
            "250",
            "--resolution",
            "1920x1080",
            "--cursor-coordinate-space",
            "999x999",
        ]);
        match cli.cmd {
            Cmd::Desktop {
                cmd: DesktopCmd::Click { x, y, space, .. },
                ..
            } => {
                assert_eq!((x, y), (Some(500), Some(250)));
                assert_eq!(space.resolution.resolution, Space::Size(1920, 1080));
                assert_eq!(space.cursor_coordinate_space, Space::Size(999, 999));
            }
            other => panic!("wrong cmd: {other:?}"),
        }
        let cli = Cli::parse_from([
            "rmng",
            "desktop",
            "w-cp",
            "screenshot",
            "--resolution",
            "native",
        ]);
        assert!(matches!(
            cli.cmd,
            Cmd::Desktop {
                cmd: DesktopCmd::Screenshot {
                    resolution: ResolutionArgs {
                        resolution: Space::Native
                    },
                    ..
                },
                ..
            }
        ));
        for argv in [
            vec!["click", "1", "2", "--resolution", "1920x1080"],
            vec!["click", "1", "2", "--cursor-coordinate-space", "native"],
            vec!["scroll", "3", "--resolution", "1920x1080"],
            vec!["screenshot"],
            vec!["key", "Return"],
            vec!["type", "hi"],
            // --native is gone; `--resolution native` replaces it.
            vec!["screenshot", "--native"],
            vec!["screenshot", "--resolution", "1080p"],
        ] {
            let full = ["rmng", "desktop", "w-cp"].into_iter().chain(argv.clone());
            assert!(
                Cli::try_parse_from(full).is_err(),
                "{argv:?} should not parse"
            );
        }
        // Screenshot, key and type take no cursor space: they have no X or Y.
        assert!(
            Cli::try_parse_from([
                "rmng",
                "desktop",
                "w-cp",
                "key",
                "Return",
                "--resolution",
                "1920x1080",
            ])
            .is_ok()
        );
    }

    #[test]
    fn server_resolution_precedence() {
        assert_eq!(
            resolve_server(Some("http://flag:1/".into()), Some("http://env:2".into())),
            "http://flag:1"
        );
        assert_eq!(
            resolve_server(None, Some("http://env:2".into())),
            "http://env:2"
        );
        assert_eq!(resolve_server(None, None), "http://localhost:9000");
        assert_eq!(
            resolve_server(Some("  ".into()), None),
            "http://localhost:9000"
        );
    }
}
