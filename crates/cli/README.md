# rmng-cli

`rmng` — the fleet-management CLI for the RMNG control-server. Uniform **noun → verb**:
`rmng <noun> <verb> [<clone>] [flags]`. Nouns: `clone` (the fleet unit — `ls`, `create`,
`fork`, `rm`, `archive`, `restore`, `rebase`, `ssh`, `exec`, `self`, `select`), `account`
(`ls|swap|rm`), `op` (`ls|wait`), `ledger` (`search|read`), `session` (`ls|tail|send|keys`,
the live agent sessions inside a clone), `board` (`ls|move`), and
`desktop <clone> <verb>` (computer use); `rmng guide` prints the full guide. `clone create`
has one kind for each tab of the web app's "New clone" dialog: `ticket`, `new-ticket`,
`no-ticket`, `template`. The two ticket kinds call `api.linear.app` themselves
([linear.rs](src/linear.rs)), as the web app does. All over the **web API
(port 9000)** via [control-client](../control-client/README.md).

- **Build:** `cargo build -p rmng-cli` (package `rmng-cli`, binary `rmng`).
- **Server resolution:** `--server` flag > `$RMNG_CONTROL_URL` > `http://localhost:9000`. The
  control-server sets `RMNG_CONTROL_URL` in every clone's environment, so a bare `rmng …` inside
  a clone auto-resolves the server — no `--server` needed.
- **In clones:** the control-server injects the binary as `/usr/local/bin/rmng` at clone-create
  time (`provision.rs` `CLONE_BINARIES`; the Dockerfile ships the payload at
  `/usr/local/share/rmng/rmng-cli`), so it's on PATH in every shell.
- **Output:** human tables/prose on stdout; `--json` is honored by **every** command (errors are
  JSON too, on stderr). `rmng clone ls --json` returns one object per clone with `stats`,
  `accounts` and `column` added (what the table shows). Progress and prompts go to stderr.

Full reference — every subcommand + flags, the `--json` contract, exit codes, and
`--wait`/`op wait` semantics: [docs/CLI.md](../../docs/CLI.md).
