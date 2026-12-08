# HTTP API reference — web port (default `:9000`)

The control-server's web port serves the React web app (a static SPA served from
disk; `/` is its shell, `/app` the app), the JSON control API, two SSE streams, and the browser viewer's WebSocket. It binds `0.0.0.0:9000`.

- **No auth.** All endpoints are open; the server is meant to sit behind a tailnet /
  firewall. Path params that hit the filesystem (`notes`, `uploads`) are validated as
  DNS labels / `<hex>.<ext>` to prevent traversal.
- **Source files:** routes + handlers in [crates/control-server/src/web.rs](../crates/control-server/src/web.rs);
  chat handlers in [chat.rs](../crates/control-server/src/chat.rs); persisted shapes in
  [files.rs](../crates/control-server/src/files.rs); wire types in
  [crates/wire/src/control.rs](../crates/wire/src/control.rs) and [config.rs](../crates/wire/src/config.rs).
- All request/response bodies are JSON unless noted (`/api/upload` is `multipart/form-data`).
- **Caller identity** (`GET /api/self`) is the
  address the request arrived on. A clone reaches the server container-to-container over the
  rmng bridge, so the peer address is the one Docker gave that container, and it is matched
  against each clone's `localIp` (refreshed by the monitor poller every 4 s). Nothing inside a
  clone chooses that address, which is what makes it the answer.
- Two headers are the **fallback**, for a caller whose address names no clone (the CLI run on
  the operator's box, a proxy in front, dev mode). `X-RMNG-Proxy-Key` is the clone's bearer from
  `RMNG_PROXY_KEY` and says whether the caller is in the fleet at all; `X-RMNG-Clone` is the
  caller's container hostname and says which clone. The hostname outranks the key, because the
  key can be inherited from a committed image, and was.
- The frontend talks to this port using ts-rs-generated types in `frontend/app/lib/wire/`,
  kept byte-compatible with the Rust `wire` types.

## Endpoint summary

| Method | Path | Purpose | Success |
| --- | --- | --- | --- |
| GET | `/events` | Global state SSE plus named `stats`, `lxcStats`, and `version` events | 200 SSE `ControlState` |
| GET | `/api/state` | Single-shot persisted `ControlState` snapshot | 200 `ControlState` |
| GET | `/api/stats` | One-shot volatile per-clone `ContainerStats` map (same shape as SSE `stats`) | 200 `{hostId: ContainerStats}` |
| POST | `/api/activate` | Select the clone shown in the viewer | 200 `ControlState` |
| GET | `/api/viewer?monitor=<id>` | The browser viewer's WebSocket for one monitor (protocol in [PROTOCOL.md](PROTOCOL.md)) | 101 WebSocket |
| POST | `/api/viewer/upload?name=<file>` | Write a file dropped on a clone's screen in the web app into the selected clone's home (`~/`); raw body | 200 `{name}` |
| PUT | `/api/board` | Replace the board's columns | 200 `ControlState` |
| PUT | `/api/tickets/order` | Replace the ticket column's arrangement | 200 `ControlState` |
| PUT | `/api/clones/muted` | Replace the set of clones whose notifications are silenced | 200 `ControlState` |
| POST | `/api/clone` | Start a clone from a preset's image (one `CloneRequest`; name derives server-side) | 200 `{ok, op}` |
| POST | `/api/fork` | The same request, copying a live gen-2 clone's home instead | 200 `{ok, op}` |
| POST | `/api/hosts/:id/rebase` | Swap a clone's system image to a preset's image (dataset + id kept) | 200 `{ok, op}` |
| POST | `/api/delete` | Destroy a clone / unregister an unmanaged clone | 200 `Operation` |
| POST | `/api/hosts/:id/archive` | Stop and retain a managed clone | 200 `Operation` |
| POST | `/api/hosts/:id/unarchive` | Restart a retained archived clone | 200 `Operation` |
| GET | `/api/self` | The calling clone's own record, by the address it called from | 200 `Clone` / 404 |
| POST | `/api/layout/claim` | Put the sending client's own monitor layout in force; live-apply it to the selected clone | 200 `{ok,changed}` |
| POST | `/api/images/prebuild` | Warm a preset image without creating (build posted Dockerfile on miss) | 200 `{ok,op}` |
| GET/PUT | `/api/notes/:id` | Fetch or save a clone's rich-text notes | 200 `[block]` / 204 |
| POST | `/api/upload` | Upload an image (multipart) | 200 `{url}` |
| GET | `/uploads/:file` | Serve an uploaded image | 200 binary |
| GET | `/api/ledger/search?q=` | Grep every clone's distilled transcripts, retired clones included | 200 `{hits,scannedBytes,truncated}` |
| GET | `/api/ledger/read?clone=&session=` | Read a byte range of one session's ledger | 200 `{clone,session,offset,len,size,text}` |
| POST | `/api/linear/upload-relay` | Replay one PUT to a Linear-signed bucket URL (multipart) | 200 `{ok,status}` |
| GET | `/api/linear/asset?url=` | Read one Linear-hosted image with a preset's key | 200 binary |
| GET/PUT | `/api/config` | Read redacted config or merge a partial update | 200 `AppConfigRedacted` / `{config,networkWarning?}` |
| POST | `/api/config/test` | Test a setting (`"docker"`, `"judge"`, `"voice"`) | 200 `{ok,message}` |
| GET | `/api/setup/env` | Setup wizard environment preflight rows | 200 `SetupEnv` |
| POST | `/api/login/begin` | Start an account sign-in and get the URL to open | 200 `{url}` |
| POST | `/api/login/complete` | Redeem the pasted callback URL, store the account, join a pool | 200 `{ok,email}` |
| POST | `/api/{claude,codex}/refresh` | Force one usage poll (+ rotation pass) now | 200 `{ok,rateLimited,rotated}` |
| POST | `/api/{claude,codex}/swap` | Change a clone's account selection, hot | 200 `{ok,account,group,selection}` |
| POST | `/api/{claude,codex}/delete` | Remove an imported account by email | 200 `{ok,moved}` |
| POST | `/api/{claude,codex}/rotate` | Run one pool-rotation pass immediately | 200 `{ok}` |
| GET/POST | `/api/chat/:id` | Fetch chat snapshot (`?tail=N` keeps the last N messages) or send a message to the clone's agent | 200 / 202 |
| GET | `/api/chat/:id/events` | Per-clone chat SSE (`?tail=N` as above) | 200 SSE `ChatSnapshot` |
| POST | `/api/chat/:id/abort` | Abort the in-flight agent turn | 204 |
| GET | `/api/hosts/:id/sessions` | A clone's live agent sessions (Claude Code, Codex, Cursor) | 200 `{sessions}` |
| GET | `/api/hosts/:id/sessions/:sid` | One session and its newest transcript records | 200 `{session,records}` |
| GET | `/api/hosts/:id/sessions/:sid/events` | One session's live transcript | 200 SSE |
| POST | `/api/hosts/:id/sessions/:sid/message` | Send text straight into one session | 200 `{ok,via}` |
| POST | `/api/hosts/:id/sessions/:sid/keys` | Press keys in a session's tmux pane | 204 |
| GET | `/api/watch` | The fleet summary for a watch | 200 `WatchSummary` |
| GET | `/api/watch/events` | The summary on change, plus named `attention` and `brief` events | 200 SSE |
| POST | `/api/hosts/:id/seen` | Clear a clone's unread flag without selecting it | 204 |
| POST | `/api/clones/:id/mute` | Mute or unmute one clone | 204 |
| POST | `/api/voice/session` | A Vertex AI Live setup for one session and a short-lived access token, for Talk on the watch | 200 `VoiceSession` |
| POST | `/api/voice/read` | A Talk read tool's answer, as text for the model | 200 `{text,state}` |
| GET | `/api/voice/events?clone=&sid=` | Notes for the model while a Talk call lasts | 200 SSE |
| GET | `/api/hosts/:id/screenshot.jpg` | One monitor as a JPEG fitted to a box | 200 `image/jpeg` |
| GET | `/api/server/version` | Check the running image and remote update status | 200 `UpdateStatus` |
| POST | `/api/server/update` | Update the control-server image | 200 `Operation` |
| POST | `/api/server/restart` | Restart the control server | 200 `{ok}` |
| GET | `/*` | SPA fallback (embedded frontend) | 200 asset / `index.html` |

Error statuses: `400` validation, `404` unknown id/file, `409` chat not ready / image still in
use, `500` server (I/O), `502` the Docker daemon is unreachable. Error bodies
are a plain string or `{error}`.

---

## State & SSE

### `GET /events`

Subscribe to all control-state changes. Emits a full `ControlState` JSON snapshot
immediately, then a fresh snapshot on every `store.mutate()`; a named `ping` event every 5 s
lets the page see that the connection is alive (with nothing for 12 s it opens a new one; at a
sign of a wake, such as the laptop waking up or the network coming back, it opens a new one at
once), and a `ping` comment every 20 s keeps proxies from closing it. This is what
the web app subscribes to.

One named `version` event rides every connection, once, right after the snapshot:

```
event: version
data: {"buildId":"2ae7f50"}
```

`buildId` is the running image's git revision, read from its
`org.opencontainers.image.revision` label at startup. A server with no self container or no
label (a dev run, or an image built without `GIT_SHA`) reports a per-boot id instead, so the
value is always present and always changes across a restart onto a different build.

The web app remembers the first one it sees and reloads the page when a later connection
reports a different one. An upgrade drops every SSE connection, so one frame per connection
is enough; there is nothing to poll. This is what keeps a long-open tab from talking to a
server its bundle was not built against.

### `GET /api/state`

The current `ControlState` as a single-shot JSON snapshot — the same document as the first
default `/events` frame, without opening an SSE stream. For one-off readers (the `rmng` CLI's
`ps`/`ops`/`account ls`, scripts).

`ControlState` ([control.rs](../crates/wire/src/control.rs)):

| Field | Type | Notes |
| --- | --- | --- |
| `selected` | `string?` | clone id shown in the viewer |
| `layout` | `ClientLayout \| null` | the monitor layout in force: the last one a client sent with `POST /api/layout/claim` (`{client, label, monitors, scrollMode, scrollSpeed}`); null until one did (the clones then have two 2560×1440 monitors) |
| `hosts` | `Clone[]` | all registered clones (managed + unmanaged) |
| `boardColumns` | `BoardColumn[]` | the board's columns, left to right — see [below](#boardcolumns) |
| `operations` | `Operation[]` | in-flight + recent clone/delete/archive/unarchive/pull/commit/update jobs |
| `claudeAccounts` | `ClaudeUsage[]` | every imported account's token-free usage view — **both** providers in one flat list, tagged by `provider` |
| `codexResetMarks` | `CodexResetMark[]` | which Codex accounts have already spent a rate-limit reset this 7d window (cooldown bookkeeping) |
| `claudeResetMarks` | `CodexResetMark[]` | the same for Claude's auto-used usage resets |
| `cloneTokens` | `{ [cloneId]: CloneTokens }` | all-time per-clone token totals + the transient Fable flag — see [below](#clonetokens) |

Despite its name `claudeAccounts` is provider-agnostic: the Claude and Codex pollers each
replace only their own rows (`clone_ops::replace_provider_views`), so a reader filters on
`provider` rather than assuming a list is one provider's. A row written before that field
existed has none, which means Claude. `ClaudeUsage` carries no tokens, only `email`, `active`,
`assignable` (whether the account can run a clone right now, see
[Accounts](#accounts-claude--codex)), the `fiveHour`/`sevenDay` windows, Claude's model-scoped
`fable` window, `spend`, `resetCredits`: the usage resets left that clear the all-models limit
(Codex's reset credits, or the resets on a Claude account's grants that clear its weekly window),
and Claude's `fableResetCredits`: the resets left that clear only the Fable limit. `resetDetail`
holds one line per Claude grant. Since 2026-10-30 Claude Ultra (the old Max 20x) reports no
five-hour window, and Codex Pro has not since July 2026: `fiveHour` is then absent, and the
rotator gates and ranks that account by `sevenDay` alone.

`Clone` carries its `id` and `host`, the `managed` flag
(true = a Docker container named after the clone id backs it; false = a plain unmanaged
row), `archived` (a retained, intentionally stopped managed clone), the `source` image
reference, the six account-binding fields (`claudeAccountEmail`/`claudeGroup`/`claudeSelection`
and the Codex twins — see [Accounts](#accounts-claude--codex)), Linear metadata (`linearWorkspace`,
`linearTicket`, `linearBranch`, …), the server-owned `monitorState` (`working`/`idle`/`offline`),
and the `unread` transition marker. An old `state.json` that still carries retired keys
(a clone's `forwards`, `port`, `username`, `password`, `domain` or `gdm_*`, or the top-level
`monitors`) loads; those keys are ignored and dropped on the next save.
`Operation` carries `id`, `kind` (clone/delete/archive/unarchive/pull/commit/update — a persisted
legacy `"bootstrap"` op still loads, aliased onto `pull`), `target`, `source`, `status`, `step`,
`pct`, a rolling `log`, and timestamps.

### `stats` event and `GET /api/stats`

The same `/events` connection multiplexes a second, named SSE event: `stats`, a live
`{ <hostId>: ContainerStats }` map for running **managed** clones only (a stopped or
unmanaged clone contributes no entry). `GET /api/stats` returns the exact latest snapshot for
one-off clients such as `rmng clone ls`; it does not wait for a monitor tick. `ContainerStats`
([control.rs](../crates/wire/src/control.rs)):
`cpuPct` (percentage of total host CPU capacity — 100 == every available core busy), plus
`memUsed`/`memLimit` in bytes. `memUsed` is RAM with reclaimable file cache excluded, plus
swap; tmpfs and shared-memory charges remain included. `memLimit` is the clone's RAM plus
swap limit, or `0` when a cgroup limit is unbounded or unavailable. Disk is intentionally not
part of this live event. Sampled by the Docker monitor poller
([monitor.rs](../crates/control-server/src/monitor.rs)); a new subscriber gets the latest map
immediately, then one push per tick — but only when the map actually changed (deduped by value,
not serialization, so an idle fleet doesn't wake subscribers). Deliberately kept out of
`ControlState`/`state.json`: these numbers move every tick, and every `ControlState` mutation
persists the file, so folding stats in would rewrite it on every poll.

### `lxcStats` event

The same connection also sends a named `lxcStats` event for the complete LXC container that
hosts RMNG, independent of the clone-only `stats` map. Its `LxcStats` payload has `cpuPct`, `memUsed`,
`memLimit`, and `diskUsed`. CPU is measured from the CT-root cgroup’s `cpu.stat` over the monitor
interval: `100` means the container's whole enforced CPU capacity was busy. `memUsed` uses the
same RAM-plus-swap policy as clone stats but includes the control-server, Docker daemon, registry,
caches, and every other CT process. `diskUsed` is physical usage from CT-root `statvfs` of the
root filesystem plus every ZFS dataset of the homes tree (one per clone), which on ZFS is
compression-aware; the `.merged` overlay views are excluded so no clone is counted twice.
There is intentionally no logical/pre-compression
disk value because it is not observable from the unprivileged LXC. `cpuPct` is `null` until a
second CPU sample establishes a rate; `diskUsed` is `null` when the stat is unavailable.
Like `stats`, this event is SSE-only and never writes `state.json`.

<a id="clonetokens"></a>

### `boardColumns` — the board's columns

Each column is `{ id, title, cloneIds }`, and the array order is the board's left-to-right
order. The operator makes, renames, reorders and deletes columns in Settings; dragging a card
rewrites `cloneIds`. Both paths write the whole list back through `PUT /api/board`.

Three rules keep the stored list from ever hiding a clone:

- A clone that no column claims is drawn in the **first** column. A newly created clone is
  therefore visible immediately, with nothing written here first.
- The **archived** column is not stored. Its contents come from each clone's `archived`
  flag, so dropping a card there calls `POST /api/hosts/:id/archive` and dragging one out
  calls the unarchive route; the card follows the server's answer, not the drag.
- An id whose clone no longer exists is ignored on render, and the next write drops it.

An empty list is legal and means the operator deleted every column. The frontend then draws
one default column, so a fresh install still shows its clones.

### `cloneTokens` — per-clone token accounting

`{ inputTokens, outputTokens, fableActive }` per clone id, accumulated by
[agentlog.rs](../crates/control-server/src/agentlog.rs) from the agent CLIs' own session
transcripts: `~/.claude/projects/<cwd-slug>/<uuid>.jsonl`,
`~/.claude/projects/<cwd-slug>/<uuid>/subagents/agent-*.jsonl`,
`~/.claude/projects/<cwd-slug>/<uuid>/subagents/workflows/<run>/agent-*.jsonl`, and
`~/.codex/sessions/YYYY/MM/DD/rollout-*.jsonl`. Every agent writes these regardless of who
launched it, which is why a hand-run `claude` is counted too.

**Subagents are the bulk of a busy clone's traffic**, not a footnote: 1,943 of one production
clone's 1,974 Claude transcripts are subagent logs, and on another 624 of 1,038 were a workflow's.
A subagent spawned by a subagent writes into the same flat `subagents/` directory as its parent,
so every generation lands one walk deep; a workflow instead gets a directory per run, two levels
below that, which is why the walk goes five deep and not three. Each provider gets its own file
budget, and a clone holding more logs than the budget has its most recently modified files read,
so the sessions actually being written are never the ones dropped.

The server reads them with **no `docker exec`**: [homes.rs](../crates/control-server/src/homes.rs)
already symlinks `<data_dir>/hosts/<clone-id>` → the clone's merged home view (`<homes>/.merged/<id>`)
for every managed clone, so a 15 s timer does plain file reads, consuming only the bytes appended
since the last pass. The home is a dataset outside the container, so the link resolves for a
stopped or archived clone too — no PID chasing, nothing to repoint across a restart.

Three properties worth knowing before reading the numbers:

- **Both providers are summed.** One `↑`/`↓` pair per clone, Claude + Codex together. It answers
  *which clone is expensive*, not *what did this account spend* — for the latter use the
  per-account `fiveHour`/`sevenDay` windows on `claudeAccounts`.
- **Cache reads are excluded** from `inputTokens`; cache *creation* is included. One sampled
  response carried 210,735 cache-read tokens against a single real input token, so counting reads
  would drown the figure. Codex's `cachedInputTokens` is netted out for the same reason, and its
  reasoning tokens are added to output.
- **Responses are counted, not lines.** Claude writes one line per content block (a `thinking`
  line, a `text` line, one per `tool_use`), and every one of them repeats its response's whole
  `usage` object, with `output_tokens` climbing to the real figure only on the last. The scanner
  keys on `message.id` and credits each response its running maximum, so a response contributes
  once however many lines carry it. Summing lines instead inflated input by 2.4x on main sessions
  and 3.0x on subagent logs.
- **Cumulative since the clone's first scan, and persisted.** Both CLIs prune old sessions, so a
  figure re-derived from surviving logs would silently shrink over time. A clone's first pass
  adopts its existing logs *without* counting them (an arbitrary retained window is not a
  meaningful starting total), and the count climbs from zero with real traffic. Archiving a clone
  retains its total; deleting one drops it.

`fableActive` is a derived recency flag (5 min, matching the activity window), re-projected each
scan so it decays on its own. Claude-only — Codex records its model in `turn_context` rather than
in the usage event, and Fable is a Claude family regardless.

<a id="monitorstate"></a>

### `Clone.monitorState` — where `working` vs `idle` comes from

Docker liveness supplies `offline`. The other two answer one question about the clone's agent:
**will it get any further without a person?** A clone that finished its task reads `idle`, and so
does one that asked a question, one whose only running command never returns, and one wedged
inside a command that has hung. All four need the same thing, which is you.

**The unit of judgement is one agent session, not one clone.** A clone runs as many sessions as
its operator opened, they are independent, and the clone is `working` when any single one of them
is. Each session is decided on its own evidence alone, and no session ever sees another's. Pooling
them is what let one abandoned permission dialog mark a busy clone idle, and one interrupted tool
call mark it hung for hours.

Most sessions are settled from files alone, with no model involved. Claude Code keeps a live
registry at `~/.claude/sessions/<pid>.json`, and the server reads it through the symlink
[homes.rs](../crates/control-server/src/homes.rs) already maintains:

| what the registry says about a session | verdict |
| --- | --- |
| no live session in the clone at all | `idle` for the clone — nothing could wake it |
| this session `waiting` | this session is stuck — a dialog is up |
| this session `idle` | this session is stuck — sitting at its prompt |
| anything else | ask (below) |

The `idle` shortcut is exact rather than a guess: Claude Code publishes `shell`, not `idle`, the
moment a background task, dialog or queued request exists. A session record stores its pid as the
*container* numbers it, so liveness is checked against the container's own `/proc`, and
`procStart` guards a reused pid.

Every fold over the probe's event log is scoped to an owner, `(session, agent)`, and one rule
retires all of them. A turn boundary on a session (`Stop`, `UserPromptSubmit`, `SessionEnd`) ends
that session's main-agent evidence, and `SubagentStop` or `StopFailure` ends that subagent's. A
matching `PostToolUse` is not the only thing that ends a tool call: interrupting one fires no hook
at all, and only the next turn boundary says it is over.

An operator who presses escape and then types nothing reaches no boundary, so the event log alone
holds those calls open forever. The last record of the owner's transcript is read for that one
case: a user record starting with `[Request interrupted by user` retires every call that owner
was inside. It is the only place a transcript's contents are read, and it is read from the end,
so a large transcript costs the same as a small one. Measured on clone `pega-dev-351` on
2026-08-07: two `Agent` calls interrupted at 08:52:40 still read as in flight 24 minutes later,
and the clone reported `working` on every four-second tick over two subagents already dead.

**Codex feeds the same table, out of its own transcript.** It fires no hooks and publishes no
registry, but it writes everything the probe would have: one JSONL "rollout" per session under
`~/.codex/sessions/<yyyy>/<mm>/<dd>/rollout-<start>-<session>.jsonl`. Four record types map onto
the four folds above, measured against Codex CLI 0.144.4:

| Claude Code hook | Codex rollout record |
| --- | --- |
| `UserPromptSubmit` | `event_msg` / `user_message` |
| `PreToolUse` | `response_item` / `custom_tool_call`, `function_call`, `local_shell_call` |
| `PostToolUse` | the matching `…_call_output`, paired on `call_id` |
| `Stop` + `last_assistant_message` | `event_msg` / `task_complete` + `last_agent_message` |

A turn still open reads `busy` and a closed one `idle`, decided by which boundary came last in the
file rather than by which carries the later stamp. Codex sitting on its "Would you like to run the
following command?" prompt writes the call and no output, which is the same shape as a `PreToolUse`
nobody posted, so it lands in the in-flight set with no special case.

Codex publishes no `waiting` status the way Claude Code does, so an approval prompt is not flagged
outright. It does not need to be: the request travels inside the call's own input, as
`"sandbox_permissions":"require_escalated"` plus a `"justification"` string, and the judge reads it
there. Measured on clone `claude-test2` on 2026-08-08, on a real prompt awaiting approval: held at
`working` by the one-minute floor with the model already answering "the agent is waiting for human
approval of the escalated command, so the echo will not proceed autonomously", then `idle` at 61
seconds for the same reason. What this does not cover is an approval prompt on a command that
would legitimately run for minutes, where nothing separates waiting from working.

**Liveness comes from the file descriptor.** Codex holds its own rollout open for append for as
long as the session lives, so `/proc/<pid>/fd` is an exact map from process to session. A rollout
no live `codex` holds is over, whatever its last record says, which is what keeps one killed
mid-turn from reading as working. The two alternatives are both worse: mtime cannot tell a
finished session from a killed one, and `cwd` cannot separate two sessions started in the same
directory. `argv[0]`'s basename is matched whole, because a clone named `w-s4-codex-rev` runs an
`avahi-daemon [w-s4-codex-rev.local]` that a substring match reads as a live agent.

**Cursor feeds the same table.** It publishes no registry, so a conversation is rebuilt from the
probe's own event stream instead: a turn that has ended reads `idle`, and one still open reads
`busy`. Two details are load-bearing. A Cursor subagent runs under its own conversation id, never
receives a prompt and never fires its own stop, so only a conversation that has received a
`beforeSubmitPrompt` counts as a session. And `~/.config/Cursor/code.lock` names the running
Cursor and is rewritten at every start, so its mtime dates events to the process that produced
them: without that cut, a Cursor killed mid-turn would read as working until the log rolled.

**The remaining clones get one model call.** The question is narrow enough to be mostly a property
of a command: `cargo build` returns, `npm run dev` does not, and reading a pipe returns only if a
machine and not a person is going to write it. The evidence comes from an activity probe the
reconciler installs in every clone (`~/.rmng/hook.py`), which records turn boundaries, subagent
starts and stops, the outstanding background-task set, and every tool call. An unmatched
`PreToolUse` is what tells a clone sitting inside a command from one that has finished. See
[stuck.rs](../crates/control-server/src/stuck.rs).

The probe is registered twice, under `.hooks` in `~/.claude/settings.json` and again in
`~/.cursor/hooks.json`. Cursor reads the Claude file too and converts it, but the converter has no
name for `postToolUseFailure` and drops it, and that is the only event Cursor fires when a tool
call fails: through the converter alone every failed tool call would stay unmatched forever and
the clone would read as blocked inside a command that had already finished. The Claude entries
also spell out `"matcher": "*"` rather than leaving it implicit, because Cursor's converter calls
`.split()` on the matcher without checking for one and registers nothing at all when it throws.
Cursor fires both registrations, so most events arrive twice and duplicates are dropped on read.

Answers are cached on the view with elapsed times bucketed, so a clone in one state is asked about
once rather than once per four-second tick. On a 32-clone fleet that was 381 calls over six hours.

**With no Codex account imported, no clone is ever reported `working`.** The file checks only
ever produce `idle` or "ask", and nothing answers the ask. That is deliberate: a guess in either
direction is worse than an honest "not working". Per-clone [`cloneTokens`](#clonetokens) accounting
is separate and unaffected. Import an account under Settings → Codex.

GPT answers, on an imported Codex account's ChatGPT plan (`gpt-5.6-luna` at medium reasoning
effort, both settable under Settings → Agents). There is no key to configure: the server already
holds that account's token to run the clones, and the judge spends the same weekly allowance they
do, so a fleet near its cap will feel it. `judge.codexEmail` names the account, and unset means
the first imported one. An account that gets deleted stops the judge rather than moving the spend
onto whoever sorts first.

The calls go to the Codex CLI's own endpoint, `POST https://chatgpt.com/backend-api/codex/responses`.
Three things about it are load-bearing and were measured against it: `stream: false` is refused with
`400 Stream must be set to true`, `store` must be false, and the `response.completed` event carries
an empty `output` array, so the answer is read off `response.output_item.done` instead. Median call
1.8s. `POST /api/config/test` with `{"what":"judge"}` puts one real question to the model and reports
what came back.

Two paragraphs of the prompt are worth 4.9 points on their own, one forbidding a hung verdict
inside a command's first minute and one requiring a worker the agent names to appear somewhere in
the view. Higher reasoning effort was measured instead and bought 0.4 points, so the wording
carries this, not thinking time.

Measured against a replay oracle over two runs on a live 32-clone fleet (2955 scorable samples, 25
real stalls), against the 5-minute token-idle rule this replaced:

| | accuracy | missed a stuck clone | false alarm | median lag | worst lag |
| --- | --- | --- | --- | --- | --- |
| token idle | 90.9% | 250 | 20 | 331s | 1487s |
| this | 96.7% | 44 | 54 | 31s | 92s |

Deciding per session was measured against pooling a clone's sessions into one view, on 2303
samples rebuilt from those same runs, with truth taken per session and a clone's truth the OR:

| | accuracy | missed a stuck clone | false alarm |
| --- | --- | --- | --- |
| pooled into one view per clone | 97.8% | 12 | 38 |
| one view per session | 98.2% | 14 | 27 |

They disagree on 15 samples and per-session is right on 12 (sign test p=0.035). It costs nothing:
the same number of calls, over 467 distinct questions rather than 517, because a view carries no
session id and is therefore shared by every session in the same state.

**A command in its first minute is never hung, and that one is enforced rather than asked.** The
prompt has said so since the first pilot, where it was worth 24 of 43 false alarms, and the model
breaks it anyway: across the decision logs, 13 idle verdicts rest on a `Bash` between 1 and 39
seconds old, seven of them on one clone whose operator was working the whole time. Under a minute
nothing separates a slow command from a stuck one, so an `idle` answer is overruled to `working`
whenever the main agent sits inside a machine-answered call younger than 60 seconds. It never
covers `AskUserQuestion` or `ExitPlanMode`, since being inside those is the definition of stuck.
It only ever lifts `idle`, and only where a model answered, so a rig with no judge still reports
nothing as working. Those lines read `decidedBy: "floor"` in the decision log.

The same failure had a second half in the prompt, above the 60-second floor. The rule that a
writer the agent names must appear somewhere in the view was being applied to commands the agent
was currently inside, so a poll waiting on a build running on another machine read as waiting on
nobody. Saying the check covers `agent_last_said` and nothing else did not fix it: reproduced
against a real interactive `claude` blocked in `until [ -f /tmp/rmng-marker ]; do sleep 2; done`,
the verdict was still `idle` at 61 and 120 seconds. Naming the blind spot did fix it. The prompt
now tells the judge it is shown one clone and nothing else, and that for a command in
`in_flight_tool_calls`, "I cannot see what would satisfy this" is never a reason to answer false.
The same reproduction then read `working` at 4, 30, 63 and 122 seconds, with its reasoning
changed from "no process shown that will create it" to "will return when the machine-created
marker appears".

**A slide out of `working` is debounced by one minute, outside all of the above.** After the
per-session verdicts, the model, the first-minute floor, the blind-home hold and the sub-clone
lift have all run, a `working → idle` change is held back until it has stood for 60 seconds
([monitor.rs](../crates/control-server/src/monitor.rs) `debounce`). A slide that reverses inside
that window is never published at all, so it raises no notification and writes no state. On a
recent 15.5 hours across CT 105 and CT 106, 36% of changes reversed inside 30 seconds.

One direction only. A clone that starts working shows it on the next tick, so a turn shorter than
a minute is still visible. `offline` is never held in either direction, since that is about
whether the container exists rather than what an agent is doing, and neither is a clone's first
reading.

**A home that cannot be read is not a clone with nothing running.** `read_link` answers from the
symlink rather than from what it points at, so `<data_dir>/hosts/<id>` keeps resolving after the
pid it names has exited. [homes.rs](../crates/control-server/src/homes.rs) links an ordinary
uid-1000 pid inside the clone and repoints every 15 seconds, so an exited process blinds every
read under that root for a few ticks. That window used to read as a clone with no agent session,
which is a confident verdict rather than an absent one: over 15.5 hours on CT 105 and CT 106 it
closed 523 sessions that were still running, 53 of them last seen `working`, and produced 75
`working` to `idle` and back round trips inside a minute. Two clones spent 91% and 81% of their
decision log on the churn.

`clone_root` now proves the home is readable before returning it, and a clone it cannot reach
holds its last real answer for six ticks, about 24 seconds against a 15-second repoint, before
falling back to `idle`. The bound is short on purpose, since holding a stale `working` is the one
thing this must never do.

**A subagent's tool call ends when the parent stops reporting it.** `SubagentStop` cannot be
relied on to say a subagent finished: on `haoran-dev-329` over two days, 112 of about 119
subagents ended without ever firing it. A subagent that dies mid-call therefore leaves its
`PreToolUse` in flight with nothing able to retire it, because a subagent is deliberately exempt
from the parent's turn boundary. One such call read as a `Bash` running for 40 hours, and the
judge kept calling the whole session hung while its other subagents worked. Across CT 106 that
poisoned 5,829 views on four clones, 1,858 of which came back `idle`.

Every `Stop` carries what the agent still has running, and that list is exact: measured over the
same log, all 112 subagents a `Stop` named went on to fire again, and all 112 it left out never
fired again. So a `Stop` naming what is still running also retires any subagent of that session
it omits. A `Stop` carrying no list at all retires nobody, since that says nothing rather than
nothing-is-running.

The known gap is a loop that ends when an external system reaches a state it never reaches. The
prompt now names that shape and the view carries `turn_over_for_seconds`, which is how long the
agent has been parked since its turn ended, so a polling wait still outstanding hours later reads
as false. This narrows the gap rather than closing it, because the model still judges.

That passage came from one recorded failure rather than from the corpus, which holds no case of
the kind. On 2026-08-05 clone `pega-rmng-development-3` sat on three shells of the form
`until ! pgrep -f "publish-server.sh"; do sleep 20; done`. `pgrep -f` matches the whole command
line, so each loop matched the shell running it and was waiting for itself to exit. All three had
produced zero bytes for between 3.9 and 5.1 hours. The model saw the evidence and split on it,
answering "only self-matching pgrep wait loops remain, so they will not finish" and, minutes
later on the same view, "background watcher tasks are still running and will wake the agent".
The answer cache then pinned whichever came up.

Counted from the two decision logs, over every decision taken while a dead loop was outstanding:
21 decisions before the change, 3 of them `working`, against 7 decisions after, none `working`.
The second arm is a reproduction rather than a found case, driven through a real interactive
`claude` in a tmux pane. Seven samples is small.

**A dev server is not progress.** The prompt used to say both that a dev server wakes nobody and
that `producing_output` being true means true. A dev server emits request logs forever, so both
rules applied and the model picked one at random. Over a day on CT 105, across 4,877 views whose
only live thing was an emitting background task, it answered `working` 3,457 times and `idle`
1,420, with 3,295 reasons naming both rules in one sentence. Two thirds of every state change
that day reversed inside 30 seconds. `producing_output` now reads as "this task is alive", never
as "the agent is going to be woken", and only a task that ends wakes anyone.

**A parent clone is only `idle` when its sub clones are too.** State is decided per clone, so a
parent that handed work to a sub clone and is waiting on it looks quiet, and would read `idle`
while the work it started is still running. After each tick's states are computed, a working sub
clone lifts its parent's `idle` back to `working`
([monitor.rs](../crates/control-server/src/monitor.rs) `lift_sub_clone_activity`). `offline` is
never lifted, since that state is about the container. A sub clone the tick could not reach keeps
holding its parent by the state it is still displayed with. Parentage is one level deep
(`Clone.parent`), so a single pass carries everything.

**Every verdict is written down, so a wrong one can be scored later.** The decision itself is
recomputed each tick and kept nowhere, and the transcript ledger records what a session went on to
do without recording what the server believed while it did it. Those two halves together are what
it takes to call a verdict wrong, so
[stucklog.rs](../crates/control-server/src/stucklog.rs) appends one NDJSON line per decision to
`<data_dir>/stuck/<date>.ndjson`. There is no endpoint: these are files on the server, kept 30
days.

A line is written only when the decision is news, meaning the session's state changed, the session
went away, or the model was called for it. A fleet holding still writes nothing.

| field | what it says |
| --- | --- |
| `ts`, `clone`, `session` | this SERVER's clock, and who the line is about |
| `state`, `was` | `working`, `idle`, or `gone`, and what it replaced (`new` on a first sighting) |
| `decidedBy`, `why` | `files`, `model`, `cache`, `floor`, `no-judge`, or `ask-failed`, and the reason |
| `status`, `waitingFor` | the registry status the verdict was read from |
| `promptAgeSeconds` | the CLONE's clock: how long since this session's last `UserPromptSubmit` |
| `view` | the exact JSON the model was asked, when it was asked anything |
| `asked` | present and `true` only when a model call was made and answered for this line. `decidedBy` cannot answer that on its own: the tool-age floor relabels an answered call `floor`, which otherwise reads exactly like a free `cache` hit |
| `usage` | what that call cost, as the provider reported it: `inputTokens`, `outputTokens`, and `cachedInputTokens` / `reasoningOutputTokens` when it breaks them out. Absent on every line no call produced, and on a call whose stream carried no usage record |

To score a verdict, find the line where a session went `idle` and then the next line for that same
session. If it says `working`, the session resumed, and `promptAgeSeconds` on that line is how long
it had gone without a human prompt at the moment it came back. An age larger than the gap between
the two lines means nobody typed anything in between, so the earlier `idle` was wrong, and `view`
on the same line is the question to replay against a changed prompt.

The two clocks are never mixed. `ts` is the server's and every `*Seconds` field is the clone's,
which is why the comparison above is stated as a gap against an age rather than as two instants.

---

## Clone selection & the board

### `POST /api/activate` — body `{ "id": string | null }`

Set `selected` (or clear with `null`). Returns the updated `ControlState`. The media plane
sends every open monitor window the newly selected clone (a fresh `ViewSpec` and keyframe).

A clone coming on screen also gets a `ServerMsg::SetMonitors` carrying the layout in force,
which is where a layout claimed while the operator was elsewhere reaches it. The clone's
session holder ignores a layout equal to the one it already holds, so a clone already on that
layout does not move a window. Deleting or archiving the selected clone moves
the selection on its own, and pushes the layout to the clone it lands on the same way.

### `PUT /api/board` — body `{ "columns": BoardColumn[] }`

Replace `boardColumns` wholesale. Returns the updated `ControlState`.

A column is `{ id, title, cloneIds }`. Two things are deliberately not stored. The archived
column is derived from each clone's `archived` flag, so a clone dropped there is archived
through `/api/hosts/:id/archive` and never appears in a stored column. A clone that no
column claims is drawn in the first one, which is how a newly created clone reaches the
board. Ids of deleted clones are ignored on render and dropped by the next write.

### `PUT /api/clones/muted` — body `{ "cloneIds": string[] }`

Replace the muted-clone set wholesale, the same bargain as the two above. Answers the new
`ControlState`, whose `mutedClones` is the set sorted and deduplicated.

Muting is a notification filter and nothing else. A muted clone runs, reports, and flags itself
`unread` exactly as before. Two things skip it: the desktop notification the frontend raises when
the clone stops working, and the clone's place in the watch summary's `attention` list and its
`attention` events (see [Watch](#watch)), which the phone turns into notifications. The server
holds the set and broadcasts it, so one mute covers every open tab, the phone and the watch.
`POST /api/clones/:id/mute` changes one clone's entry without replacing the set.

A muted clone's sub clones are silent too. Two places apply that rule rather than the stored set:
`frontend/app/lib/mute.ts` for the web app, and `is_muted` in
[watch.rs](../crates/control-server/src/watch.rs) for the watch summary. A change to the rule has
to go in both. Unmuting a parent restores its children with no second write. Ids for clones that
no longer exist are kept, not pruned.

### `PUT /api/tickets/order` (body `{ "ticketIds": string[] }`)

Replace `ticketOrder` wholesale. Returns the updated `ControlState`.

This is the operator's own arrangement of the ticket column, top to bottom, and it is the
only thing the server stores about tickets. Identifiers are lowercased on write, which is how
the browser compares them. An identifier no longer in Linear is ignored rather than pruned,
so a stale entry costs nothing. A ticket the stored order has never seen is drawn on top,
because new work should land where somebody looks rather than at the bottom of a queue.

---

## Clone lifecycle

### `POST /api/clone` and `POST /api/fork`

Start a clone. `/api/clone` builds it from a preset's image onto a fresh home; `/api/fork`
copies a live clone's home instead, leaving the source running. Both take the same body, a
[`wire::CloneRequest`](../crates/wire/src/control.rs), and both run async — they return an
`Operation` at once and progress flows over `/events`. When the request sets `kickoff`, the
server sends the agent its first message after the clone is up
([chat::kickoff_agent](../crates/control-server/src/chat.rs)): the ticket URL, else
`firstMessage`, with both instruction fields appended. A fork that sends a `firstMessage`
gets that message, not the ticket URL: it already has its source's work. Without `kickoff` nothing is sent, not
even for a ticket a fork inherited.

The server makes no Linear calls here. A client that starts a clone for a ticket looks the
ticket up (or opens it) and moves it to In Progress itself, with the preset keys from
`GET /api/config`, then sends Linear's answer as `linear`. The web app's "New clone" dialog
and `rmng clone create ticket|new-ticket` ([linear.rs](../crates/cli/src/linear.rs)) both
do this.

```jsonc
{
  "source": "pega-we-1",      // fork only; omitted = the preset's default fork clone
                              // where it is still forkable, else the newest live one.
  "preset": "<name>",         // required while any presets exist; a fork without one
                              // keeps its source's preset.
  "linear": {                 // the ticket this clone is for
    "workspace": "we",        // lowercase team key
    "ticket": "WE-142",       // names the clone when present
    "ticketUrl": "https://…",
    "branch": "…",
    "displayName": "…",       // the clone's title; names it when there is no ticket
    "label": "…"
  },
  "claudeAccount": "<email|auto|none>",  // per-side account; a legacy "group:<pool>"
  "codexAccount": "<email|auto|none>",   // binds that pool
  "group": "<pool|none>",     // the pool both sides draw from; omitted takes the named
                              // preset's pool, else (a fork) the source's.
  "firstMessage": "do X",
  "agentInstructions": "…",   // appended to the agent's defaults
  "claudeInstructions": "…",
  "kickoff": true,            // send the first message; omitted = false, nothing is sent
  "headless": false,          // no desktop: the viewer shows tmux instead
  "runStartupScript": true,   // the preset's startup script, as the clone user
  "rebuild": false            // build the image fresh, with a fresh base pull
}
```

Whatever the request leaves open is decided in one place server-side
([clone_plan](../crates/control-server/src/clone_plan.rs)), including the clone's name: a
slug of the ticket or title, plus the first free letter (`pega-we-142a`, titled `… (a)`),
because a free name needs the live clone list. The preset's vars are written into the clone's
`/etc/environment`, plus `LINEAR_API_KEY=<preset key>` (auths the clone's `linear` MCP).

Unknown fields are refused. Returns `{ "ok": true, "op": Operation }`, or `400` with the
reason (an unknown preset, pool or source, a missing title, a source that is not a gen-2
clone, or one already in an operation).

Every clone also receives Codex parity files: `~/.codex/AGENTS.md` with the same
disposable-sandbox guidance as Claude's shared `CLAUDE.md`, and the managed MCP tables **merged
into** `~/.codex/config.toml` (never overwriting it — see the note below) with the
local desktop MCP and the Linear MCP. Codex authenticates from `~/.codex/auth.json`, which the
server writes — there is no provider block in that config.

**RMNG only owns the MCP tables in `~/.codex/config.toml`.** That file is the operator's:
`model`, `approval_policy`, `sandbox_*`, `[profiles.*]`, and any `[mcp_servers.*]` of their own
are read and rewritten by nothing. The reconciler replaces exactly the `[mcp_servers.desktop]`
and `[mcp_servers.linear]` tables it manages and appends them, leaving every other line intact —
the same courtesy `~/.claude.json` already got (jq-merged, because Claude Code accumulates
project state there). A hand-edit to any other setting survives every reconcile pass.

**Cursor gets the same two servers** through `~/.cursor/mcp.json`, its user-level MCP config,
also jq-merged so the operator's own servers stay. Two differences from the files above follow
from what Cursor reads. It expands no environment reference there, so the Linear bearer is
resolved into the file (`0600`, owned by the clone user) instead of being written as
`${LINEAR_API_KEY}`, and a clone whose preset carries no Linear key gets no `linear` server at
all rather than one that cannot authenticate. Cursor watches the file, so servers connect
without a restart.

> There is no `/api/clone/redeploy` endpoint any more. Clone binaries (`clone-daemon`,
> the `rmng` CLI) are installed by the control-server at create time, before
> the container boots, and refreshed on running managed clones by the clone reconciler after
> server upgrades. The reconciler also refreshes the Codex parity files above on old running
> clones. See [DEPLOY.md#upgrades](DEPLOY.md#upgrades).

#### Nothing is still pending when the operation reaches 100%

A clone appears in `hosts` only at the instant its operation is marked `done`, and that presence
is the client's "ready to connect" signal. Everything a clone needs is therefore applied before
that write, not left to a reconcile loop.

Seven things used to arrive late. Each has a loop that owns it, each loop reads `hosts`, and a
clone reaches `hosts` only at the end of its create job, so the wait started exactly when the
operator opened the clone.

| What | Was late by | Symptom |
| --- | --- | --- |
| `~/shared`, the shared folder | up to 15 s | the folder is missing, then appears |
| `data/hosts/<id>`, the home symlink | up to 15 s | no SMB browse, no file API, no token counts, no activity signal |
| The bastion's `PermitOpen` entry | up to 10 s | `ssh -J` to the clone is refused |
| The `~/.codex/config.toml` MCP tables | up to 30 s | Codex starts with no managed servers |
| The `tmp.mount` mask, the polkit `sudo` rule | up to 30 s | only on a clone from a template older than those two steps |

The Codex MCP merge, the `tmp.mount` mask and the polkit rule are container-local and run during
`inject`, each writing the same stamp the reconciler reads, so its first pass finds them done.
The last two are no-ops on a current template, which already carries both.

The rest run in a `settle` step at 97%, after the clone is up: `provision::seed_wrapper_env`,
then `shared::ensure_now`, `homes::ensure_now` and `ssh::allow_clone_now`. The wrapper drop-in
is there rather than in `inject` because its script drives `systemctl --user`, and a container
that started a second ago has no user manager to talk to.

Three details are load-bearing, all of them consequences of the clone not being in the store
yet. The bastion allowlist is rendered from `hosts` plus the id being created, because
`PermitOpen` is matched literally against the clone id. The home reconciler deletes links for
ids the store cannot account for, so a linked-but-unregistered clone is held back from one prune
pass. And the home symlink needs a process running as the clone user, so `homes::ensure_now`
waits up to 10 seconds for one. A clone whose daemon has registered already has one and answers
on the first probe.

Nothing here is fatal. A step that fails is logged, left unstamped, and picked up by its loop,
which is what the loops were for.

### `POST /api/layout/claim` — body `ClientLayout`

`{ "client": string, "label": string, "monitors": MonitorSpec[], "scrollMode": "auto" | "trackpad" | "mouse", "scrollSpeed": number }`

The server keeps no list of layouts. Each client keeps its own layout in its browser storage
(a desktop browser: up to 8 monitors, one window each; a phone or a tablet: one monitor, its
screen; edited in the Edit layout dialog, which opens on a long press of the Fullscreen or the
Fit button) and sends it on each real action of the operator in it (a touch, a
click, a key, a wheel, the mouse moving in a window that has the focus, the window opening or
coming to the front), only while its window is in the foreground. The last layout sent is in force: it is stored as
`ControlState.layout` and its scroll settings go to every monitor window (`scroll`). `client` is
a random id the client keeps; `label` says what it is (`desktop`, `phone`).

The layout is made sane first: 1 to 8 monitors, each side even and in 320–8192, monitor 0 the
only primary one, the scroll speed in −1000–1000. `400` with no monitor or no client id.

When the monitors change, the selected clone's daemon gets `ServerMsg::SetMonitors` (a
make-before-break session swap, so running apps never close). Every other clone keeps the
layout it was last viewed with and takes the new one on the switch to it, through
`POST /api/activate`. Returns `{ "ok": true, "changed": bool }`: whether the monitors changed.

On the first boot after the upgrade that dropped the layout list, the old config's active
preset becomes the layout in force, labelled `desktop`, and the first desktop browser takes it
as its own.

### `POST /api/delete` — body `{ "id": string }`

Destroy a managed clone (stops it with `SIGRTMIN+3`, removes the container and its
`rmng-dind-<id>` inner-Docker volume) or unregister an unmanaged clone. Returns the `Operation`;
progress over `/events`.

### `POST /api/hosts/:id/archive`

Gracefully stop a managed clone while retaining its container, volumes, notes, and chat history.
Returns an `archive` `Operation`. Unknown, unmanaged, already-archived, or concurrently-operated
clones return `400`.

### `POST /api/hosts/:id/unarchive`

Restart a retained archived clone. Returns an `unarchive` `Operation`; the clone's account
selections are retained, and the reconcile pass re-pushes its tokens once it is up.

Restarting rebuilds the container's mount table and gives it a new pid, so `/dev/shm`, the
shared folder and the home symlink are all gone even though the clone itself is intact. The
operation re-applies those three plus the bastion allowlist entry before it finishes, the same
set the create job settles (see
[Nothing is still pending](#nothing-is-still-pending-when-the-operation-reaches-100)).

### `POST /api/hosts/:id/rebase`

Rebase a gen-2 clone onto a preset's image: the old container is replaced (name == id)
while the dataset, the id, and the clone's own preset bindings stay. Env and playbook stay
on the clone's bindings — rebase swaps the image only, never the preset. On failure the
old tag auto-recreates. An archived clone stays archived (its container is stopped again
after the swap). Runs async — returns `{ "ok": true, "op": Operation }`; build progress
streams over `/events`.

Body: `{ "preset": "<name>" }` (required, must name an existing preset),
`{ "rebuild": true }` forces a fresh image build even when the tag exists. Unknown,
unmanaged, non-gen-2, or concurrently-operated clones return `400`.

---

## Setup

There is no image-management API. A clone's system image is a **preset image**: the preset's
own Dockerfile text, built and tagged by hash on first use
([Clone lifecycle](#clone-lifecycle) → `POST /api/clones`, and `POST /api/clones/{id}/rebase`). Nothing lists,
pulls, or deletes images over HTTP — unused tags are reclaimed by the server itself.

One endpoint survives from the retired images API:

### `POST /api/images/prebuild` → `{ ok, op }`

Warm a preset image without creating a clone. Body: `{ "dockerfile": "<full text>" }`
(required, non-empty) — the preset card's rebuild button posts the editor's **current** text,
which may be unsaved. It always rebuilds with a fresh base pull, even when the tag already
exists, which is the only way to pick up a new `FROM` release under an unchanged tag. Returns
the driving `Operation` (kind `prebuild`); progress streams over `/events`.

### `GET /api/setup/env` → `SetupEnv`

The setup wizard's environment preflight: `{ rows: EnvCheckRow[] }`, each row `{ id, label,
ok, detail, required }`. Rows, in order: **Docker daemon** reachable (`dockerDaemon`,
required), **control-server container** detected (`selfContainer`, info — absence = dev mode),
**clone media socket mount** at `/srv/rmng-sock` (`sockMount`, required), **GPU render node**
`/dev/dri/renderD128` (`renderNode`, required), and **LXCFS** on the Docker host (`lxcfs`,
advisory — without it clones see host-wide `/proc` values). Cached from the Docker self-setup probe
(refreshed at startup and by `POST /api/config/test {docker}`).

---

## Notes & uploads

### `GET /api/notes/:id` → `[block]` &nbsp;·&nbsp; `POST /api/notes/:id` (204)

Per-clone rich-text notes (BlockNote block array), stored at `data/notes/{id}.json`. `:id`
must be a DNS label. GET returns `[]` if none.

### `POST /api/upload` (multipart `file`) → `{ "url": "/uploads/<hex>.<ext>" }`

Image upload (png/jpeg/gif/webp/svg/avif/bmp, ≤15 MB) → `data/uploads/`.

### `GET /uploads/:file`

Serve an uploaded image by its generated `<16-hex>.<ext>` name, with the right Content-Type.

### `POST /api/linear/upload-relay` (multipart `url`, `headers`, `file`) → `{ "ok": true, "status": 200 }`

Replay one PUT at the Google-signed URL Linear's `fileUpload` mutation handed the browser. The
page cannot send it itself: the bucket answers the preflight with `vary: Origin` and no
`access-control-allow-origin`. This route holds no key and never calls Linear's GraphQL.

`url` is the `uploadUrl`, `headers` is Linear's `headers[]` as JSON with the declared
`content-type` in front, and `file` is the bytes. Every header is forwarded verbatim, because
the signature covers them, minus `host`, `content-length`, `transfer-encoding`, and
`connection`. The PUT goes to whatever `url` names. The whole body is capped at 64 MB by
`DefaultBodyLimit`.

The hop gives up at 45 seconds, inside the signed URL's 60-second `X-Goog-Expires` window.

### `GET /api/linear/asset?url=<assetUrl>` → the image bytes

Read one Linear-hosted image and serve it same-origin. An `assetUrl` answers an unauthenticated
GET with 401, and `uploads.linear.app` leaves `authorization` out of its CORS allow-list, so
neither an `<img>` nor a `fetch` in the page can read one. This route fetches it with a
preset's Linear key, trying each configured key until one is allowed to. It GETs whatever `url`
names.

The `Content-Type` is whatever the upstream declared, forwarded as it arrived: Linear stores the
`contentType` its uploader sent and hands the same string back. The answer also carries
`Cache-Control: private, max-age=3600`, because an `assetUrl` addresses one immutable file.

The bytes are streamed through rather than collected, capped at 32 MB by a declared
`content-length` or by a running count without one. One 20-second deadline covers the whole
request, every key attempt and the body together, and a request past it is a 504.

Issue bodies keep the original `uploads.linear.app` URL. The browser rewrites IMAGE
destinations to this route when it renders and rewrites back before it saves, so nothing stored
in Linear points here. A link destination and a bare URL keep pointing at Linear, where they
stay readable and already load without a key.

---

## Transcript ledger

A distilled copy of every clone's Claude Code, Cursor and Codex transcripts, kept after the clone
is gone. The server tails `data/hosts/<id>/.claude/projects/<slug>/<session>.jsonl` every 30
seconds through the symlinks the clone-home reconciler maintains, and writes one NDJSON record per
event to `data/ledger/<clone>/<session>.ndjson`. Nothing runs inside a clone and no model runs here.

**Codex writes a different shape and lands in the same records.** Its transcript is one JSONL
"rollout" per session under `~/.codex/sessions/<yyyy>/<mm>/<dd>/rollout-<start>-<session>.jsonl`,
and every record is wrapped in a `{type, timestamp, payload}` envelope. A rollout says the same
turn twice, once as an `event_msg` (what the operator saw) and once as a `response_item` (what the
model was sent, plus the developer preamble and a workspace dump). So the words come from
`event_msg` / `user_message` and `agent_message`, the tool calls from `response_item` /
`custom_tool_call`, `function_call` and `local_shell_call`, and their results from the matching
`…_call_output` paired on `call_id`. Dropped for the same reason their Claude Code counterparts
are: `reasoning`, which is the model's scratch work and arrives as encrypted bytes, and
`world_state`, `turn_context` and `token_count`, which describe the request rather than the work.
Measured on one probe session: 76,275 raw bytes in 37 records distil to 2,801 bytes in 11.

Codex has no `subagents/` directory. A thread it spawns gets a rollout of its own beside every
other, and which thread spawned it is recorded only in `~/.codex/state_5.sqlite`, in neither file,
so a spawned thread is filed as its own session rather than under a parent that cannot be seen
from the transcript.

One more pass runs at the start of a delete and an archive. The `hosts/<id>` symlink disappears
the moment the container stops, so anything not captured while the clone runs is unrecoverable.

**Subagents are tailed too**, from `<session>/subagents/agent-<id>.jsonl` beside the transcript
that spawned them, from `<session>/subagents/workflows/<run>/agent-<id>.jsonl` for a workflow's
agents, and from `agent-transcripts/<conversation>/subagents/` for Cursor. On four measured
clones those files held between 16.6 and 96.7 percent of all transcript bytes, because a session
running a review loop or a judge panel puts almost everything there. Their records land in the
spawning session's ledger file, carry `sidechain: true` and name their `agentId`, so a session
reads as one story and either half can be asked for on its own.

A first pass over a clone with a large backlog drains 64 MB per tick, which is about eleven ticks
for the 645 MB clone measured. A pass reads every agent's main transcripts (Claude Code, Cursor
and Codex) before any subagent one, so the conversation an operator had is never the part left
waiting.

Both endpoints have a CLI front end: `rmng ledger search` and `rmng ledger read`
(see [CLI.md](CLI.md)). The record shapes are `wire::ledger`, so the on-disk NDJSON line and
what the CLI parses are one definition.

**Record shape.** Every line names its clone, session, timestamp and kind first, so a grep hit
reads without needing its file header.

```json
{"clone":"pega-we-142","session":"49a5…","ts":"2026-08-01T10:00:00.000Z","kind":"user","text":"implement PER-26"}
{"clone":"pega-we-142","session":"49a5…","ts":"…","kind":"toolUse","tool":"Bash","toolId":"toolu_1","text":"{\"command\":\"cargo test\"}"}
{"clone":"pega-we-142","session":"49a5…","ts":"…","kind":"toolResult","toolId":"toolu_1","text":"412 passed"}
{"clone":"pega-we-142","session":"49a5…","ts":"…","kind":"assistant","agentId":"a18ea28…","sidechain":true,"text":"# Independent review …"}
```

`kind` is one of `user`, `assistant`, `toolUse`, `toolResult`, `title` (the CLI's own session
title, written only when it changes) or `compact` (a compaction boundary, which the CLI appends
in place rather than rewriting the file). `sidechain: true` marks a subagent's turn and `agentId`
says which subagent, so one delegated task reads back on its own. Both come from the file the
record was distilled out of, not from what the line claims about itself.

What never reaches a record: base64 image data, replaced by `[image/jpeg, 373332 base64 bytes
dropped]`, and the model's thinking. Tool inputs are clipped at 800 characters and message text
at 100000, each with the dropped byte count spelled out.

A tool result keeps its first 2000 characters, the dropped byte count, and then its last 500.
A result is long exactly when something happened, and what happened is usually last: the counts
a test runner prints after its log, the error a build finishes on. Over 38,396 tool results on
one clone, 13,149 ran past the head cap, and the tail brings an outcome word into 992 more of
them at no cost to what the head already held.

Measured on one three-day session: 132,486,201 raw bytes distil to 2,875,456, which is 2.2
percent, in 3,879 records.

**Names are spent for good.** A ledger directory outlives its clone, so `data/ledger/` is the
registry of every clone name ever used. A new clone's name skips those names, taking the next
free letter instead. Reusing one would file two unrelated histories in one bucket.

### `GET /api/ledger/search` → `{ hits, scannedBytes, truncated }`

| Param | Meaning |
| --- | --- |
| `q` | Required. A case-insensitive substring, matched against the whole ledger line, so it reaches the text, the tool name and the kind alike |
| `clone` | One clone id. Absent searches every clone the ledger knows, live or retired |
| `since` / `until` | Epoch milliseconds, both inclusive. A record whose timestamp will not parse passes both bounds |
| `sidechain` | `true` keeps only subagent turns, `false` only the conversation. Absent keeps both, which on a delegating session is mostly subagents |
| `agent` | One subagent id, matched against a record's `agentId`. Reads back a single delegated task |
| `limit` | Hits to return. Default 50, capped at 500 |

Each hit is `{clone, session, ts, kind, offset, len, line}`. `offset` and `len` locate the line
inside `<clone>/<session>.ndjson`, which is what the read endpoint takes.

Files are searched newest-modified first, so a limit cuts the oldest sessions rather than the
most recent. `truncated` is true when the search stopped on the hit limit or on its 512 MB byte
budget, meaning there are more matches. Hits come back newest first.

### `GET /api/ledger/read` → `{ clone, session, offset, len, size, text }`

`clone` and `session` are required; `offset` defaults to 0 and `len` to 64 KB, capped at 1 MB.
Pass an offset below a hit's own to read what led up to it.

The range is snapped outward to line boundaries, so `text` is always whole NDJSON lines and
never a fragment of one. `offset` and `len` in the answer are the snapped ones, and `size` is
the whole file, so a caller can tell how much is left on either side. Reading past the end
returns an empty `text` rather than an error. An unknown clone or session is a 400.

---

## Configuration

### `GET /api/config` → `AppConfigRedacted`

The full config, preset Linear keys included as `linearKey: string`. The browser lists Linear
issues itself, so this is where it gets a key; the server answers only on a Tailscale-only
network, which is what makes that acceptable.
Everything else is returned verbatim — the `docker` block
(`socket`/`subnet`/`hostnamePrefix`/`cloneCpus`/`cloneMemoryMb`; no secret — the local daemon
socket needs none), `setupComplete`,
`agentPlaybook` (the person's ticket procedure for the assistant, seeded with the shipped default and written into
the first message of each new assistant chat — non-secret; a preset's optional `agentPlaybook`
append rides along in each `presets` row), `assistant` (`{url, serverUrl}`: the chat panel's
pi-web server and this server's address as that assistant reaches it),
the Claude/Codex poll config, and the single account-pool list `groups` (names +
member emails only — no credentials, so they pass through unredacted). One field is withheld:
`vertex.serviceAccount`, the Vertex AI service account key Talk uses, is always `""`. In its
place `vertex` carries `serviceAccountEmail` and `serviceAccountProject` (the stored key's
`client_email` and `project_id`, empty when it does not parse) and `serviceAccountSet`. An empty pool list
normalizes to one `Default` pool on save. See
[PROTOCOL.md](PROTOCOL.md#config-schema) for the schema.

### `PUT /api/config` (partial merge) → `{ config, networkWarning? }`

Deep-merge a partial config over the stored one, persist to disk at `0600`, apply live.
Returns the redacted config. A wizard-finish
flip (`setupComplete` false → true) materializes the lazy `rmng` network here; a failure is
non-fatal and echoed as `networkWarning`. Merge rules: an **empty string keeps** the stored
value; a non-empty string replaces it; `presets` rows merge by name (blank `linearKey` keeps
the stored one); `vertex.serviceAccount` takes a key file's JSON text, and `none` removes the
stored key; `vertex.project`, `vertex.location` and `voice.liveModel` read `default` as unset; `groups` is replaced **wholesale** (the pool editor always
posts the full list, so an omitted pool is a deletion and `[]` normalizes to one empty
`Default` pool). A save whose patch touches `groups` deletes imported accounts the new list
leaves unclaimed (an account in zero groups is removed; the save fails 400 if a clone pins it).
`setupComplete` is a one-way latch. The data directory, the clone socket and the `rmng`
subnet are constants in `wire::config`, not config fields.

### `POST /api/config/test` (body `{ "what", "value"?, "model"? }`) → `{ ok, message }`

Synchronously test a setting. `value` and `model` carry what the operator has typed but not saved,
so the verdict is about the field they are looking at rather than about the stored one.

| `what` | tests | `value` / `model` |
| --- | --- | --- |
| `docker` | re-runs the Docker self-setup probe and collapses the environment report (daemon reachable, sock mount, render node) into one verdict. The row-by-row breakdown is `GET /api/setup/env` | neither |
| `judge` | puts one real stuck-detection question to GPT, which exercises the account lookup, the token refresh, the endpoint and the model name together | `value` = the account email (blank = the first imported), `model` = the GPT model |
| `voice` | gets an access token from the service account key, then opens one Vertex AI Live session with the saved `vertex.project`, `vertex.location` and `voice.liveModel`. It sends a short fixed instruction, every tool declaration Talk can send, and the fields the watch adds, then waits up to 15 s for `setupComplete` and closes. This exercises the key, the account's role, the project, the location, the model name, the voice settings and the whole setup message together. Nothing is spoken | `value` = an unsaved service account key, as JSON (blank = the stored `vertex.serviceAccount`) |

---

<a id="accounts-claude--codex"></a>

## Accounts (Claude + Codex)

Clone model traffic never touches the control-server: each agent dials its provider directly and
authenticates from a credential file on disk. What the server owns is the **credential**, not the
route. Each imported account's full OAuth pair (access + single-use refresh token) lives only in
`data/claude-accounts.json` / `data/codex-accounts.json` (`0600`), and a clone receives **only the
current short-lived access token**, written into `~/.claude/.credentials.json` /
`~/.codex/auth.json` with an **empty refresh token** and a far-future expiry. That shape is
deliberate: with no refresh token the clone's CLI can never rotate — and thereby invalidate — the
token the server owns, and with a far-future expiry it never decides the token is dead and gives
up. The server re-pushes a fresh token to every clone on the account whenever a refresh rotates it
([claude.rs](../crates/control-server/src/claude.rs) `push_stale_tokens`). Both agents re-read
their credential file per request, so every push is a **hot swap** — no restart, no interrupted
turn.

A clone's binding is its pool plus two optional pins: `group` names one configured pool
(or is absent for any-group scope — the clone draws from every pool), and each side resolves
in scope when `auto`, or stays fixed when pinned to an email (any imported account, even
outside the pool). The row keeps, per provider, the verbatim selection (`claudeSelection` /
`codexSelection`: `auto` or an email), the currently resolved account
(`claudeAccountEmail` / `codexAccountEmail` — whose token is installed right now), and the
sticky pool each side's pick came from (`claudeGroup` / `codexGroup`). A side with no pin
and no provider members in scope runs with no token — there is no explicit tokenless state.

The selection is kept apart from the resolved account because the two answer different questions:
`claudeAccountEmail` alone can't distinguish an auto-managed clone (the server may hot-swap it) from
one pinned to that exact account, and a sub clone inherits the *selection* so a parent on `auto`
doesn't pin its children to whatever it happens to be running.

**Account pools are config, not endpoints.** They are the single `groups` list
(each `{name, accounts: [email]}`, providers mixed), edited **wholesale** through `PUT /api/config` like any other
setting — the editor always sends the full list, so a plain array replace is the merge rule and an
empty array normalizes to one empty `Default` pool. There are no dedicated group endpoints. A clone bound to a pool
sticks to its account (preserving its Anthropic prompt cache, since an account switch cold-starts
it) until that account is exhausted or leaves the pool. The 10-minute rotator then moves it to the
least-loaded member.

**An account leaves the rotation when its token dies.** `ClaudeUsage.assignable` is true while the
token the server holds has not expired, and `expires_at` moves forward only when a refresh
succeeds. So a refresh chain the provider has rejected (a spent single-use token, a revoked grant)
drops the account out once its last access token expires, and every pool, the `auto` pool, and the
recommendation for a new clone skip it from then on. Clones already on it are moved to a surviving
member, stickiness included, because a clone on a dead token has no prompt cache left to protect.
A failed usage poll does not do this: a 429 or a dropped connection leaves a working token behind,
which is why the test is the expiry and not the last error. The account stays imported and stays
pinnable by name, and it becomes assignable again by itself the moment one refresh succeeds. The
transition is logged once in each direction, and the accounts panel marks the account
"sign in again".

### The account endpoints

Symmetric across the two providers — `{claude,codex}` below is a literal path segment, and the two
sets differ only in which store and credential file they touch.

| Endpoint | Body | Returns | Does |
| --- | --- | --- | --- |
| `POST /api/login/begin` | `{provider}` | `{url}` | Mint a PKCE verifier and return the provider's authorize URL. Nothing is stored against an account yet, and the sign-in expires after 15 minutes if its callback never comes back |
| `POST /api/login/complete` | `{provider, pasted, group}` | `{ok, email}` | Redeem the pasted callback, store the account, and add it to `group` (empty for none). Kicks an immediate usage poll |
| `POST /api/{claude,codex}/refresh` | — | `{ok, rateLimited, rotated}` | Force one usage poll now, then a rotation pass. `rateLimited` is true if any account hit a 429 |
| `POST /api/{claude,codex}/swap` | `{host, account, group?}` | `{ok, account, group, selection}` | Change a clone's selection. `account` is `auto` or an email pin; `group` binds (name), unbinds (null), or keeps (absent) the pool; the reply echoes the resolved account + pool + normalized selection |
| `POST /api/{claude,codex}/delete` | `{account}` | `{ok, moved}` | Remove an imported account by email. `moved` is the ids of clones reassigned off it |
| `POST /api/{claude,codex}/rotate` | — | `{ok}` | Run one pool-rotation pass immediately (it otherwise runs every 10 min). Ops/testing |
| `GET /api/{claude,codex}/resets?account=<email>` | — | `AccountResets` | Every usage reset the account holds, read live from the provider (see below) |
| `POST /api/{claude,codex}/resets/use` | `{account, id}` | `UseResetReply` | Use one reset (`id` from the list) on the account. On success the account's usage is read again and put on screen at once |

**Swap** resolves the selection and acts immediately: a pool (or the `group` field) picks a
member — stickily, keeping the incumbent account when it is already an eligible member of the
target pool — and an email pin or `auto` resolves a single account, whose token is pushed before
the row is updated. `400` for an unknown or unmanaged host, an unknown pool, or when
the provider has no imported accounts at all; `502` when the push to the clone fails.

**Delete** refuses with `400` while any clone is **pinned** to that account (the message lists
them) — pinned meaning its selection *is* that email, which nothing but an operator edit can
change. Clones merely *running* it via `auto`/a pool are not blockers: they are reassigned by the
rotation pass the delete triggers, and any that can't be placed (the account was a pool's only
member) have the dangling reference cleared rather than being left pointed at a deleted account.

**Resets.** `AccountResets` is `{email, provider, resets: UsageReset[]}`. A `UsageReset` is
`{id, label, scope, left, total, endsAt, clears, usableNow, unavailableReason}`
([control.rs](../crates/wire/src/control.rs)). A Claude account lists one per reset grant
(Anthropic's `cedar_ember` program, [claude_reset.rs](../crates/control-server/src/claude_reset.rs)).
`clears` is Anthropic's list of the windows one use clears; `scope` is `all` when that list holds
`seven_day` or `five_hour`, else `fable` (seen 2026-12-08: the "New model launch: one Fable reset"
grant clears only `seven_day_overage_included`, the Fable weekly window). A Codex account lists
at most one reset, id `credit`: its pool of reset credits, usable while ChatGPT's
`applicable_available_count` is above 0. `unavailableReason` is the provider's word
(`cooldown`, `needs_limit`, ...) or ours: `none_left`, `paused`, `not_applicable`.

`UseResetReply` is `{ok, result, reason, resetsLeft}`. A refusal by the provider is still `200`,
with `ok: false` and its answer in `result` (Claude `already_used`, `not_limited`, `cooldown`,
`ineligible`, `unavailable`; Codex `nothingToReset`, `noCredit`, `alreadyRedeemed`). A manual use
sets no `claudeResetMarks`/`codexResetMarks` entry: those only stop the automatic gate from
spending twice in one week. `404` for an email with no imported account on that side, `400` for a
Codex id other than `credit`, `502` when the provider could not be asked.

Errors from `login/*`, `delete`, `rotate` and `resets` are `{error}` JSON bodies (what the
frontend's `postJson` reads); `swap` returns a plain string, like the clone-lifecycle routes.

---

## Per-clone assistant chat

The chat panel talks to an outside assistant: a pi-web server whose
origin is `assistant.url` in the config (Settings → Presets → Assistant). RMNG uses only its chat routes:
`POST /api/sessions`, `POST /api/sessions/{id}/message`, `POST /api/sessions/{id}/abort`, and
the `GET /api/sessions/{id}/events` SSE stream. Each clone gets one chat there, created by its
first message; RMNG keeps only the chat id (`data/chats/{id}.json`, with RMNG's own notices).

The first message of a new chat opens with a header, `[From RMNG]`, then `[Message]` and the
operator's text. The panel hides the header. The header holds only what is particular to the
chat: this server (`assistant.serverUrl`), the clone id and title, the ticket, the scope (a
headed clone is worked only through `rmng --server <serverUrl> desktop <clone>`, a headless one
only through `rmng clone exec`), and the person's playbook (global `agentPlaybook` + the
preset's append). How to drive a desktop with `rmng` is the assistant's own knowledge, and the
ticket procedure is the playbook's. See `chat_header` in
[chat.rs](../crates/control-server/src/chat.rs).

The control-server follows each chat's event stream (one connection per clone with a chat,
reconnecting with backoff) and turns it into `ChatSnapshot`. Messages typed into the same chat
elsewhere, such as the assistant's own web page, show up too. Busy follows the assistant's run
(`agent_start` → `agent_end`/`agent_settled`); there is no RMNG watchdog.

| Endpoint | Body | Returns | Does |
| --- | --- | --- | --- |
| `GET /api/chat/:id?tail=N` | — | `ChatSnapshot` | `{busy, activity, messages[], scheduled[]}` snapshot. `tail` keeps only the last N messages |
| `POST /api/chat/:id` | `{text}` | `202` / `409` | Send to the clone's chat (creating it on the first message). While the assistant works, the message steers it: pi-web queues it into the run, and the agent reads it at its next step. `409` when archived, when no assistant / server address is set, or for a second message while the chat's first one is still being created. A send that fails to reach the assistant leaves a `⚠` notice with the text |
| `GET /api/chat/:id/events?tail=N` | — | SSE `ChatSnapshot` | Snapshot + a fresh one on each change. A named `ping` event every 5 s (the page's reconnect watchdog), plus a 20 s keep-alive comment. `tail` cuts every snapshot the same way |
| `POST /api/chat/:id/abort` | — | `204` | Best-effort abort of the assistant's current run |

`ChatMessage` = `{ id, role (user|assistant), text, ts }`. `messages` holds the user messages and
each run's final answer, merged by time with RMNG's notices; tool steps show only as the one-line
`activity` while the run is busy. A message just sent comes last until the assistant's stream
shows it: its id is `queued-<n>` when it was sent while the assistant worked (it waits in pi's
queue for the agent's next step), else `pending-<n>`. Scheduled messages do not steer: each waits
for an idle assistant and starts a turn of its own.

---

## Agent sessions

A clone's live agent sessions, read straight off the clone's own files through its container
root: Claude Code's session registry (`~/.claude/sessions/<pid>.json`), each Codex rollout a live
`codex` process holds open, and Cursor's conversations rebuilt from the hook log. These are the
readers behind `monitorState` (see [above](#clonemonitorstate--where-working-vs-idle-comes-from)).
A clone is read at most once a second, whoever asks. The monitor also refreshes every live
clone's read every 10 s in the background, which is where the watch summary's session counts come
from. A clone whose every session is an idle Claude Code, with its transcript in the project
directory Claude Code names after its cwd, is read without walking its transcript trees. Handlers are in [sessions.rs](../crates/control-server/src/sessions.rs) and the shapes in
[crates/wire/src/session.rs](../crates/wire/src/session.rs).

Every route answers 404 for an unknown clone or session and 409 for an archived clone. `:sid` is a
session id or a unique prefix of at least 4 characters of one. A clone whose container is not
running lists no sessions. Every route answers 503 when the read could not see the clone: Docker
did not answer, the clone's home is not visible yet, or the read failed or took over 10 s. A read
that ran past 10 s keeps its thread, and no other read of that clone starts until it returns, so
the clone answers 503 until then.

### `GET /api/hosts/:id/sessions` → `{ sessions: AgentSession[] }`

Busy, shell and waiting sessions come first, then the newest status change. Each session id is
listed once. When two processes share one, such as a resumed session still open in another pane,
the list keeps the one that sorts first, and every `:sid` route addresses that one.

| Field | Type | Notes |
| --- | --- | --- |
| `id` | string | Claude Code `sessionId`, Codex rollout uuid, or Cursor conversation id |
| `agent` | `claude` \| `codex` \| `cursor` | |
| `name` | string? | Claude Code's registry name, such as `rmng-d5` |
| `title` | string? | the newest `ai-title` in the transcript |
| `cwd`, `entrypoint` | string? | from the registry. `entrypoint` is `cli`, `claude-vscode` or `sdk-ts` |
| `status` | `busy` \| `idle` \| `waiting` \| `shell` \| `unknown` | the registry's status. Codex and Cursor read `busy` or `idle` off their newest turn boundary. A session that publishes no status reads `busy` while its transcript moved in the last minute or a tool call is open, else `unknown` |
| `waitingFor` | string? | `permission prompt`, `input needed` or `dialog open`, while `waiting` |
| `since` | epoch ms? | the last status change |
| `startedAt` | epoch ms? | |
| `lastSaid` | string? | the last turn's final message (the `Stop` hook), else the newest assistant text in the transcript. At most 700 characters |
| `tool` | `{name, input?, runningForSeconds}`? | the main agent's open tool call, from the hook log. Not set while `waiting`. `input` is the call's command, path or pattern, read the way a `tool` record is, else the input JSON as the hook kept it (400 characters) |
| `pending` | `{tool, input?, full?}`? | the open tool call a `waiting` session is asking about, `input` as on `tool`. `full` is the call's whole input JSON, on the single-session GET only (below) |
| `permissionMode` | string? | the newest `permissionMode` in the transcript, which prompt lines and `permission-mode` lines carry, else the mode on the process's command line (`--dangerously-skip-permissions`, `--permission-mode`). The server first reads a transcript's last 2 MB, and searches up to 64 MB further back only when those hold no mode |
| `send` | `socket` \| `tmux` \| null | how `message` delivers. Null means read only. `socket` needs a Claude Code registry record with a `messagingSocketPath` and a `peerProtocol` of 1 or more |
| `keys` | bool | a tmux pane is known, so `keys` works |
| `tmux` | string? | the registry's `<session>:@<window>.%<pane>` |

A pane is known for a terminal Claude Code (`entrypoint` `cli`) that runs in tmux, and for a
Codex with a tmux server among its ancestor processes. The pane id and its tmux server come from
the process environment (`TMUX_PANE`, `TMUX`). Without them, the registry's `tmux` field names the
pane on the default server. The editor panel and Cursor's own agent never get a pane, even when
the editor was started from one.

The environment is inherited, so a pane is taken only from a process that owns it:

1. The process is in the foreground of its terminal. Its `stat` has a terminal (`tty_nr` not 0)
   and its process group is the terminal's foreground group (`pgrp` = `tpgid`). A Claude Code
   suspended with Ctrl+Z gets no pane, and neither does anything run in the background of a
   pane's shell.
2. A Codex runs the interactive UI. `codex exec` (alias `e`), `codex review` and the Codex servers
   get no pane.
3. No other listed session is among its ancestor processes. A `codex exec` or a Claude Code run
   from an agent's shell tool inherits that agent's `TMUX_PANE`, and the pane is the agent's.

### `GET /api/hosts/:id/sessions/:sid?tail=40&full=0` → `{ session, records: Rec[] }`

While the session waits, `session.pending.full` holds the open call's whole input JSON: the
input of the `tool_use` block whose id is the hook's `tool_use_id` for that call, in the last
512 KB of the main transcript, cut to 16 KB with `…`. Without an id it is the newest block of
the pending tool whose command or path starts with `pending.input`. One assistant message can
hold several calls of one tool, and the newest of them is not always the one that asks. For
`AskUserQuestion` that is every question, option and description, which the hook's 400
characters cut off. It is left out when the transcript holds no such block (Codex and Cursor
transcripts have none), or when the read fails or takes over 10 s. The list and the event
stream never carry it.

The newest `tail` records (at most 400). While a tailer runs (any client streams the session),
they come from its shared ring: the records it has read since it started, up to 400, subagent
records included. Otherwise they are read from the last 256 KB of the main transcript, with no
subagent records. 503 when that read fails or takes over 10 s.

| `Rec` field | Notes |
| --- | --- |
| `k` | `user`, `assistant`, `tool`, `result`, `title` or `compact` |
| `t` | epoch seconds. A Cursor line carries no time and gets the moment it was read |
| `x` | the text, cut to 280 characters with `…` (4000 with `full=1`). A `tool` record shows the first of the call's `command`, `file_path`, `pattern`, `path`, `url`, `query`, `description` and `prompt` that it has, read from the whole input, else its input JSON as the ledger keeps it (800 characters). A command given as a list of words is the words joined by spaces. A `result` is its first line plus ` (+N bytes)` unless `full=1`. N counts the bytes of the result after its first line, as the tool returned it. A result longer than 2500 characters is kept as the ledger keeps it, also with `full=1`: its first 2000 and last 500 characters, with `[clipped, +N bytes]` between |
| `tool` | the tool's name, on a `tool` record |
| `sc` | true on a subagent's record |
| `a` | the subagent's label: a workflow agent's `description` from its `agent-<id>.meta.json`, else the first 8 characters of its id |
| `op` | true on a prompt the operator sent: typed into the session (`origin.kind` `human`), or sent through RMNG |

Meta user lines that nobody typed (skill bodies, hook output) are left out. A message that arrived
on the session's socket is kept, as the sender's own text without the header Claude Code wraps it
in.

### `GET /api/hosts/:id/sessions/:sid/events?tail=40&full=0` → SSE

1. A default event `{session, records}`, the same as the GET. The route answers 503 when the
   first subscriber's read of the transcript fails or takes over 10 s.
2. A named `record` event, one `Rec`, for each new record.
3. A named `session` event, an `AgentSession`, whenever the session's view changes by value.
4. A named `ping` event every 5 s, plus a 20 s keep-alive comment.
5. A named `gone` event when the session ends. The stream ends after it.

One tailer per session serves every subscriber and stops when the last one leaves. It reads the
main transcript, `<session>/subagents/*.jsonl` and `<session>/subagents/workflows/*/agent-*.jsonl`
with the ledger's reader. It wakes on inotify and polls once a second. A subagent transcript that
existed when the tailer started is followed from its end, and one created later is read from its
start. A subscriber more than 256 records behind loses the oldest ones it had not read. Every
file read runs on the blocking pool. A read that takes over 10 s keeps its thread, the tailer
starts no other read until it returns, and the tailer still stops when the last subscriber leaves.

The tailer judges the session itself by the clone's read, taking one up to 3 s old. A `session`
event can come up to 3 s after the change. `gone` comes after two reads that saw the clone and did
not list the session, which includes a container that stopped. A read that could not see the
clone (the 503 case above) neither ends the stream nor counts toward `gone`.

### `POST /api/hosts/:id/sessions/:sid/message` → `{ ok: true, via: "socket" | "tmux" }`

Body `{ "text": string, "priority"?: "next" | "now" }`. 400 for empty text, 409 when `send` is
null, 409 when the session has a dialog open that only tmux could reach, or is a Codex with a
tool call open (below), 502 when the delivery itself failed.

Delivery, in this order:

1. **tmux**, when a pane is known. Inside the clone as uid 1000, the server runs
   `tmux copy-mode -q -t <pane>`, which leaves copy mode or any other mode the pane is in, so the
   keys reach the agent rather than running as the mode's commands. It then runs
   `tmux send-keys -t <pane> -l -- <text>` and `tmux send-keys -t <pane> Enter`. Text that ends in
   `;` goes in ending in `\;`, because tmux reads a closing `;` as the end of its command and drops
   it. Text with line breaks goes in as one bracketed paste (`load-buffer`, then
   `paste-buffer -p`), so a line break does not submit early. So does one line over 8 KB, which
   the tmux client would refuse as a `send-keys` argument ("command too long"). `priority: "now"`
   presses `Escape` first and waits 300 ms. This is a real user turn, recorded with `origin.kind`
   `human`.

   A `waiting` session has a dialog open in its pane, and typed text would answer the dialog. On
   Claude Code 2.1.332 a permission prompt drops the letters and takes the Enter as its focused
   "Yes", so the tool call runs and the text is lost. With `priority: "next"`, such a session gets
   the text on its messaging socket when it has one, which queues the message and leaves the
   dialog open. Without a socket the server answers 409 and types nothing: answer the dialog with
   `keys`, or send with `priority: "now"`, whose `Escape` dismisses the dialog as a refusal before
   the text is typed.

   Codex publishes no `waiting`. A Codex sitting on its "Would you like to run the following
   command?" prompt reads `busy` with `tool` set. At that prompt a plain `y`, `a`, `p`, `d`, `n`
   or digit in the text picks an option, and the Enter takes the focused one, "Yes, proceed". So
   with `priority: "next"` a Codex with `tool` set gets 409 and nothing is typed, whether or not
   the call is at its prompt, because Codex has no socket. `priority: "now"` works as above: its
   `Escape` declines the prompt or interrupts the running call.
2. **The messaging socket**, for a Claude Code session whose registry record has a
   `messagingSocketPath` and a `peerProtocol` of 1 or more. The server writes one NDJSON line:

   ```json
   {"type":"user","msg_id":"<uuid>","priority":"next","message":{"role":"user","content":"<cross-session-message from=\"rmng\" from-mode=\"bypass\">\n[From the operator, via RMNG] <text>\n</cross-session-message>"}}
   ```

   `from-mode` is `bypass` when the session's `permissionMode` is `bypassPermissions`, and
   `prompting` otherwise. Claude Code delivers a message whose `from-mode` matches its own mode
   class, and holds any other behind a Deny/Deliver dialog. The server connects through the
   container root (`/proc/<pid>/root<socketPath>`) first. If that fails, it pipes the line in from
   inside the clone with `python3`, else with `socat`. `priority: "now"` interrupts a running turn.
   The session records the message as a meta user line with `origin.kind` `peer`.

Probed on Claude Code 2.1.332 with Haiku in bypass, default and auto mode: the socket message was
delivered rather than held, the model acted on it as a request, and its reply landed in the
transcript. A `from-mode` that did not match was held. `priority: "now"` cut a running generation
short. The wrapper carries no `from-name`, so the model has no session name to answer with
SendMessage.

### `POST /api/hosts/:id/sessions/:sid/keys` → 204

Body `{ "keys": string[] }`: tmux key names such as `1`, `2`, `Escape`, `Enter`, `Up` and `Down`,
pressed in the session's pane by one `send-keys`, after `tmux copy-mode -q` as for a message. This answers permission prompts and
`AskUserQuestion` menus, which a socket message cannot. 400 for an empty list, 409 when no pane is
known.

---

## Watch

A small projection of the fleet for a watch or a phone notification service, plus the per-clone
actions it takes without changing what the desk shows. Handlers are in
[watch.rs](../crates/control-server/src/watch.rs) and the shapes in
[crates/wire/src/watch.rs](../crates/wire/src/watch.rs).

### `GET /api/watch` → `WatchSummary`

```jsonc
{
  "v": 1,
  "selected": "pega-we-142",          // or null
  "attention": ["pega-we-150"],
  "clones": [{
    "id": "pega-we-150", "title": "Fix login redirect",
    "state": "idle",                  // working | idle | offline | unknown
    "unread": true, "muted": false, "parent": null, "headless": false, "ticket": "WE-150",
    "host": { "busy": false, "activity": null },
    "sessions": { "busy": 0, "waiting": 1, "idle": 2 }
  }],
  "accounts": [{ "id": "...", "provider": "claude", "label": "alice", "assignable": true,
                 "d7": 38, "d7ResetsAt": "2026-12-05T15:00:00Z", "h5": null, "fable": 13, "resets": 2 }],
  "ops": [{ "id": "...", "kind": "clone", "target": "pega-we-151", "pct": 40, "status": "running" }]
}
```

- `attention` is every clone that is unread, top level, and not muted, a parent's mute covering
  its sub clones. That is the web app's notification filter.
- `clones` leaves archived clones out. Attention clones come first, then working ones, then the
  rest, each group in fleet order.
- `title` is the display name, else the id, cut to 48 characters.
- `state` is `unknown` when the clone has no reading (`activityUnknown`, or no `monitorState`).
- `muted` covers a parent's mute too. `ticket` is the Linear ticket in upper case.
- `host` is the host agent's chat: `busy` and, while busy, its one-line `activity`.
- `sessions` counts the clone's agent sessions by status (`shell` counts as busy). It is left out
  until the server has read the clone's sessions in the last 60 s.
- `accounts` holds both providers. `label` is the email's local part, `d7`, `h5` and `fable` are
  percent used, and `resets` is the usage resets left.
- `ops` holds running operations only.

### `GET /api/watch/events` → SSE

1. A default event with the summary on connect.
2. The summary again as a default event, only when it changed by value. The server rebuilds it on
   every state change and once a second.
3. A named `attention` event `{ id, title, offline, at, lastSaid? }` when a clone's `unread` goes
   from false to true and it passes the `attention` filter. `at` is epoch ms. `lastSaid` is the
   newest `lastSaid` among the clone's sessions. A clone's first sighting, and the first summary
   after a server start, raise nothing.
4. A named `brief` event `{ id, at, brief }` after an `attention` event whose `lastSaid` is over
   140 characters, the most a watch shows at a glance. `brief` is one sentence of at most 120
   characters that the judge's model writes from `lastSaid` (the Gemini key or Codex account set
   for the stuck judge, the same model that already reads each session's last message). `id` and
   `at` match the attention event. No `brief` follows when no judge is set up or the model fails,
   and a client then shows `lastSaid` itself. A summary is cached by message, so an attention event
   raised again for the same message costs no second call.
5. A named `ping` event every 25 s, plus a 20 s keep-alive comment.

### `POST /api/hosts/:id/seen` → 204

Clears `unread` and marks the clone viewed, which hides a later idle notification for output
already seen. Unlike `POST /api/activate`, it leaves `selected` alone. 404 for an unknown clone.

### `POST /api/clones/:id/mute` → 204

Body `{ "muted": bool }`. Puts one clone in or out of `mutedClones`. Two clients muting different
clones cannot overwrite each other, which two `PUT /api/clones/muted` writes can. 404 for an
unknown clone. 409 for `muted: false` on a sub clone that only its parent's mute silences, which
this write cannot lift: the message names the parent to unmute.

### `GET /api/hosts/:id/screenshot.jpg?monitor=0&w=456&h=456` → `image/jpeg`

One monitor as raw JPEG bytes, through the daemon MCP's `list_monitors` and `screenshot` tools.
`w` and `h` are a bounding box: the image is the largest even size inside it with the monitor's
aspect ratio, never above the native size. Each defaults to the native size. 404 for an unknown
clone or monitor, 409 for a headless or archived clone, 502 when the daemon does not answer. It
does not change `selected`.

---

## Voice (Talk)

Talk is a real-time voice call on the watch with Gemini Live on Vertex AI about one agent
session. The server does all the context work: it reads the session, writes the Live setup
(model, generation config, system instruction and tools), and gets a short-lived Google access
token from its Vertex AI service account. The watch opens the Live WebSocket itself with that
token, sends the setup with its own fields added, streams audio, runs the model's tool calls,
and forwards the server's strings. Handlers are in
[voice.rs](../crates/control-server/src/voice.rs) and Google's side in
[vertex.rs](../crates/control-server/src/vertex.rs). Everything the model reads is written in
[voice_prompt.rs](../crates/control-server/src/voice_prompt.rs), and the shapes are in
[crates/wire/src/voice.rs](../crates/wire/src/voice.rs).

### Vertex AI credentials

Talk does not use `judge.geminiKey` or any API key. Vertex AI has no ephemeral tokens, and an
API key (an AI Studio key, or an Express mode key that starts with `AQ.`) does not expire, so the
server must not give one to the watch. The server keeps a service account key and gives the
watch only access tokens made from it:

| Config field | Notes |
| --- | --- |
| `vertex.serviceAccount` | the JSON key file of a Google Cloud service account, verbatim. Write-only (see `GET /api/config`) |
| `vertex.project` | the project the calls run in and bill to. Empty: the key's `project_id` |
| `vertex.location` | `us-central1` when empty. Also `us` or `eu` (multi-region), or another region where the model runs |
| `voice.liveModel` | the Vertex AI model id. Empty: `gemini-3.8-live` |

Set up the account once, in the Google Cloud project:

1. Enable the Vertex AI API (`aiplatform.googleapis.com`).
2. Create a service account for Talk only, and give it the role Vertex AI User
   (`roles/aiplatform.user`) on the project. Give it no other role: a token that leaks from a
   watch can then do no more than call Vertex AI, until it expires.
3. Create a JSON key for it, and paste the file in Settings, LLM, Talk on the watch. Then press
   Test Talk (`POST /api/config/test` with `what: "voice"`).

The server signs a JWT with the key (RS256, `iss` the key's `client_email`, scope
`https://www.googleapis.com/auth/cloud-platform`) and trades it at the key's `token_uri`
(`https://oauth2.googleapis.com/token`) for an access token, which Google makes for one hour.
It keeps the newest token and hands it out while it has 15 minutes or more left, so the token
service is called about once an hour.

Every route answers 404, 409 and 503 as the session routes do.

### `POST /api/voice/session` → `VoiceSession`

Body `{ "clone": string, "sid": string, "tools": string[] }`. `tools` names the tools the watch
implements.

1. It answers 409 `Talk is turned off in Settings` when `voice.enabled` is false, 409
   `no Vertex AI service account is set` without a key, and 409 `Vertex AI: ...` when the key
   does not parse, names no project and Settings names none, or the location is not a location.
2. It reads the session with its newest 20 records and `pending.full`, the clone row, and the
   host agent's chat.
3. It asks the judge model, at the same time and for at most 3 s each, for one spoken sentence
   about what the session asks, and for a two-sentence summary of the host agent's reply when
   that reply is under an hour old. Without a judge, or past 3 s, the context goes out without
   them.
4. It writes the system instruction: the rules, then a context block of at most 4,000
   characters. The block has the session (current), what it asks with every question and option
   (current), what the agent said last (current), the recent transcript newest first
   (background), and the host agent (background, only while it works or within an hour of its
   last reply). The session's working folder is given by its last part only, and code blocks
   become a note of their length. Tool lines in the transcript keep their command or path, cut
   to 200 characters.
5. It declares the tools the watch named that the server knows and that can work on this
   session: `propose_answer` and `propose_approve` for Claude Code only, `propose_host_task`
   and `get_host_chat` only when `assistant.url` is set. Every tool is `BLOCKING`.
6. It gets an access token, at the same time as the briefs (see
   [Vertex AI credentials](#vertex-ai-credentials)). A refusal answers 502
   `Google refused the service account (<status>): <error>: <description>`, and a network
   failure 502 `Vertex AI unreachable: ...`. A private key that does not load answers 409.

| `VoiceSession` field | Notes |
| --- | --- |
| `token` | a Google OAuth 2 access token of the service account. The watch sends it as `Authorization: Bearer <token>` on the WebSocket upgrade |
| `wsUrl` | `wss://<host>/ws/google.cloud.aiplatform.v1beta1.LlmBidiService/BidiGenerateContent`, with no credential in it. The host is `<location>-aiplatform.googleapis.com`, or `aiplatform.<us\|eu>.rep.googleapis.com` for a multi-region |
| `model` | `projects/<project>/locations/<location>/publishers/google/models/<voice.liveModel>` |
| `expiresAt` | RFC 3339: when the token expires. A connection that is open goes on after it. The watch gets a new session 5 minutes before it and moves to it with its resumption handle |
| `setup` | the server's part of the first message's `setup` object: `model`, `generationConfig` (audio out, the configured voice and language), `systemInstruction` and `tools`. The watch adds `sessionResumption`, `contextWindowCompression`, `inputAudioTranscription`, `outputAudioTranscription` and `realtimeInputConfig`, and sends `{"setup": ...}` |
| `tools` | the declared tools |
| `vocabulary` | titles and option labels, at most 100, for `inputAudioTranscription.customVocabulary` |
| `opening` | the first user turn the watch sends after `setupComplete`, starting with `[watch]` |
| `messagePrefix` | goes before every message Talk sends to the session: `(spoken on the watch) ` while `voice.spokenMarker` is on, else empty |
| `hostTaskPrefix` | goes before every job Talk hands to the host agent: a line naming the session, then the marker |
| `state` | `VoiceState`, below |

The reply is about 20 KB at most (the setup is about 15 KB of it), far under the phone relay's
90,000-byte cap. Each judge brief, including a Codex token refresh, runs within 3 s, and the
token request, when the kept token is too old, within 7 s. The session read
before them has no budget of its own beyond the 10 s of each transcript read, so a slow read
can push the request past the phone relay's 15 s. The watch then shows "Talk did not start"
with Try again.

### `POST /api/voice/read` → `{ text, state: VoiceState }`

Body `{ "clone", "sid", "what": "session" | "transcript" | "host_chat", "count"?,
"includeTools"? }`. The read tools' answers, as text for the model.

| `what` | `text` |
| --- | --- |
| `session` | the session lines, what it asks with every option description whole (6,000 characters), and what the agent said last |
| `transcript` | the newest `count` records (1 to 40, default 10), oldest first, within 8,000 characters. User and agent text up to 1,500 characters each. With `includeTools`, each tool call and each result's first line as one line |
| `host_chat` | whether the host agent works, and its last `count` messages (1 to 10, default 3), within 3,000 characters |

### `VoiceState`

The few facts the watch checks a proposed action against.

| Field | Notes |
| --- | --- |
| `agent`, `status`, `waitingFor`, `send`, `keys` | as on `AgentSession` |
| `pendingTool` | the tool a waiting session asks about |
| `question`, `options` | the first question an `AskUserQuestion` menu shows, and its option labels in menu order. Key `1` picks the first |
| `questionCount` | how many questions the `AskUserQuestion` menu shows, one at a time. 0 for any other dialog, or when the questions do not parse. The watch proposes an answer only when it is 1: a number key answers whichever question is on screen, and the server cannot see which one that is |
| `destructive` | the pending permission prompt runs a clearly destructive command: `rm`, `sudo` or `doas`, `shred`, `dd`, `wipefs`, `mkfs`, `find -delete` or `-exec rm`, `git push` with a force flag, `--delete`, `--mirror` or a `+` or `:` refspec, `git reset --hard`, a forced `git clean`, `git branch -D`, or SQL with `DROP TABLE`, `DROP DATABASE`, `DROP SCHEMA` or `TRUNCATE TABLE`. Read from the call's `command` in `pending.full` and from the hook's own input, and a match in either counts. A command that hides its intent in a script is not caught |
| `tapOnly` | `destructive` while `voice.tapOnlyDestructive` is on, and always while the pending tool is `Agent` or `Task`. A prompt that opens during one of those is a subagent's, and the server cannot see its command, so the model is told that instead of a command. The watch then runs an action only from a tap or double pinch on its Confirm, never from a spoken yes. A spoken refusal still works |
| `key` | changes whenever the status, the pending tool, its input or `since` changes. An action proposed under one key runs only while a fresh read still has it |

### `GET /api/voice/events?clone=&sid=` → SSE

Notes for the model while the call lasts. The server follows the session's tail and the host
chat, and the watch forwards each note as it is.

1. A named `note` event `{ text, speak }` for each change the call cares about. `speak` true
   means the watch sends it as a turn the model answers (`turnComplete: true`) once neither side
   is speaking. False means silent context (`turnComplete: false`).
   - The session starts waiting, or its question changes: spoken, with what it asks now. The
     server first reads `pending.full` as the single-session GET does, for at most 3 s, so a
     long question keeps every option. Past that the note has the hook's 400 characters.
   - The session stops waiting (the question was answered or dismissed, maybe at the keyboard):
     spoken.
   - Any other status change: silent.
   - A new main-agent message: silent, up to 1,500 characters.
   - A new final reply from the host agent, once it is idle: spoken, as
     `[host agent replied]` and the judge's two-sentence summary (8 s at most), else the reply
     cut to 600 characters.
   - The session ended: spoken, then the stream sends `gone` and ends.
2. A named `ping` event every 5 s, plus a 20 s keep-alive comment.

Every note starts with `[update]` or `[host agent replied]`, and the system instruction tells the
model that such turns are never the operator's agreement.

---

## SPA fallback

### `GET /*`

Serves the installed React build from disk; unknown paths fall back to `index.html` for
client-side routing. The bundle is resolved at startup: `/usr/local/share/rmng/static` in the
image, else the repo dev build (`frontend/build/client`). There is no override. If no frontend
resolves anywhere, the route returns a 404 hint and the API stays up.
