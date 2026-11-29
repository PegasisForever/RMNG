//! `rmng` — fleet management for the RMNG control-server over the web API (port 9000).
//!
//! Exit codes: 0 ok · 1 API/transport error · 2 usage (clap) · 3 operation ended in
//! Error · 4 `--wait`/`wait` timeout · 141 stdout's reader left. `exec` instead passes
//! through the executed command's own exit code (125 when docker reports no code).

mod args;
mod commands;
mod create;
mod linear;
mod output;
mod session;
mod space;
mod wait;

use args::{Cli, CloneCmd, Cmd, OpCmd, resolve_server};
use clap::Parser;
use control_client::Client;

/// A reader that leaves early (`rmng session tail -f | head -2`) ends rmng quietly with exit 141,
/// the code a shell reports for a tool SIGPIPE ended. Rust ignores SIGPIPE, so the next print
/// to the closed pipe panics, and this hook turns that one panic into the exit. SIGPIPE stays
/// ignored on purpose: the HTTP client writes request bodies with `writev`, which raises it on
/// a connection the server reset, and the server's error must still reach stderr.
#[cfg(unix)]
fn exit_quietly_on_closed_stdout() {
    let default = std::panic::take_hook();
    std::panic::set_hook(Box::new(move |info| {
        let payload = info.payload();
        let msg = payload
            .downcast_ref::<String>()
            .map(String::as_str)
            .or_else(|| payload.downcast_ref::<&str>().copied())
            .unwrap_or_default();
        let epipe = format!("(os error {})", libc::EPIPE);
        if msg.starts_with("failed printing to stdout") && msg.ends_with(&epipe) {
            std::process::exit(141);
        }
        default(info);
    }));
}

#[tokio::main(flavor = "current_thread")]
async fn main() {
    #[cfg(unix)]
    exit_quietly_on_closed_stdout();
    let cli = Cli::parse();
    let base = resolve_server(cli.server.clone(), std::env::var("RMNG_CONTROL_URL").ok());
    let client = Client::new(&base);
    let code = match run(&cli, &client).await {
        Ok(code) => code,
        Err(e) => {
            let transport = control_client::is_transport_error(&e);
            if cli.json {
                // Under --json, errors are JSON too (on stderr) so an agent parses one shape for
                // success and failure. Exit code is unchanged (1 for a transport/API error).
                let hint = if transport {
                    format!(
                        "set --server or $RMNG_CONTROL_URL (server: {})",
                        client.base()
                    )
                } else {
                    String::new()
                };
                eprintln!(
                    "{}",
                    serde_json::json!({ "error": { "message": format!("{e:#}"), "hint": hint } })
                );
            } else if transport {
                // Only nudge toward `--server`/env when the server was actually unreachable;
                // an API error (e.g. 404 "no clone 'x'") from a reachable server should not.
                eprintln!("error: {}", commands::connect_hint(client.base(), &e));
            } else {
                eprintln!("error: {e:#}");
            }
            1
        }
    };
    std::process::exit(code as i32);
}

async fn run(cli: &Cli, client: &Client) -> anyhow::Result<u8> {
    let json = cli.json;
    match &cli.cmd {
        Cmd::Clone(cmd) => match cmd {
            CloneCmd::Ls => commands::clone_ls(client, json).await,
            CloneCmd::Create(cmd) => create::create(client, cmd, json).await,
            CloneCmd::Rm { clone, yes, wait } => {
                commands::clone_rm(client, clone, *yes, wait, json).await
            }
            CloneCmd::Archive { clone, wait } => commands::archive(client, clone, wait, json).await,
            CloneCmd::Restore { clone, wait } => commands::restore(client, clone, wait, json).await,
            CloneCmd::Fork {
                source,
                parent,
                preset,
                message,
                message_file,
                common,
            } => {
                create::fork(
                    client,
                    source.as_ref(),
                    parent.as_ref(),
                    preset.as_ref(),
                    message.as_ref(),
                    message_file.as_ref(),
                    common,
                    json,
                )
                .await
            }
            CloneCmd::Rebase {
                clone,
                preset,
                rebuild,
                wait,
            } => commands::rebase(client, clone, preset, *rebuild, wait, json).await,
            CloneCmd::Ssh { clone } => commands::clone_ssh(client, clone, json).await,
            CloneCmd::Exec {
                clone,
                user,
                workdir,
                env,
                detach,
                cmd,
            } => {
                commands::exec(
                    client,
                    clone,
                    user.as_deref(),
                    workdir.as_deref(),
                    env,
                    cmd,
                    *detach,
                    json,
                )
                .await
            }
            CloneCmd::Myself => commands::clone_self(client, json).await,
            CloneCmd::Select { clone, none } => {
                commands::select(client, clone.as_deref(), *none, json).await
            }
        },
        Cmd::Account(cmd) => commands::account(client, cmd, json).await,
        Cmd::Op(cmd) => match cmd {
            OpCmd::Ls => commands::op_ls(client, json).await,
            OpCmd::Wait { op_id, timeout } => {
                commands::wait_cmd(client, op_id, *timeout, json).await
            }
        },
        Cmd::Ledger(cmd) => commands::ledger(client, cmd, json).await,
        Cmd::Session(cmd) => session::run(client, cmd, json).await,
        Cmd::Board(cmd) => commands::board(client, cmd, json).await,
        Cmd::Desktop { clone, cmd } => commands::desktop(client, clone, cmd, json).await,
        Cmd::Guide => {
            print!("{}", include_str!("../../../docs/CLI.md"));
            Ok(0)
        }
    }
}
