// The agent sessions inside one clone (Claude Code, Codex, Cursor): their wire shapes, the
// calls that read and reach them, and the pure rules the Sessions pane draws by.
//
// The types are written by hand, as the chat API's are (`ChatSnapshot` in ChatContainer). They
// mirror the serde structs in `crates/wire/src/session.rs`, which the server, the CLI and the
// watch share. Timestamps are plain numbers (epoch ms, except `Rec.t` in epoch seconds), the
// shape `JSON.parse` gives.
import { serverErrorText } from "~/lib/serverError";

/** Which agent runs the session. */
export type SessionAgent = "claude" | "codex" | "cursor";

/** What the session is doing. `shell` is one of the statuses Claude Code's registry writes.
 *  `unknown`: the server has no reading (an entrypoint that never writes a status). */
export type SessionStatus = "busy" | "idle" | "waiting" | "shell" | "unknown";

/** How `POST .../message` delivers: typed into the session's tmux pane, written to Claude
 *  Code's messaging socket, or not at all (null: the session is read only). */
export type SessionSend = "socket" | "tmux" | null;

/** The tool call in flight. */
export interface SessionTool {
  name: string;
  /** The input as the hook saw it, at most 400 characters. */
  input?: string;
  runningForSeconds: number;
}

/** A tool call that waits on the operator (an unanswered permission prompt, an
 *  AskUserQuestion menu). */
export interface SessionPending {
  tool: string;
  input?: string;
}

/** One live session, as `GET /api/hosts/:id/sessions` lists it. */
export interface AgentSession {
  /** Claude Code's sessionId, the Codex rollout's uuid, or Cursor's conversation id. */
  id: string;
  agent: SessionAgent;
  /** The registry's name ("rmng-d5"). */
  name?: string;
  /** The newest title in the transcript. */
  title?: string;
  cwd?: string;
  /** "cli", "claude-vscode", ... */
  entrypoint?: string;
  status: SessionStatus;
  /** "permission prompt", "input needed" or "dialog open". */
  waitingFor?: string;
  /** Epoch ms of the last status change. */
  since?: number;
  /** Epoch ms. */
  startedAt?: number;
  /** The last thing the agent said, at most 700 characters. */
  lastSaid?: string;
  tool?: SessionTool;
  pending?: SessionPending;
  /** "bypassPermissions", "default", "auto", ... */
  permissionMode?: string;
  send: SessionSend;
  /** A tmux pane is known: `POST .../keys` works. */
  keys: boolean;
  /** "main:@0.%0". */
  tmux?: string;
}

/** The kind of a transcript record. */
export type RecKind = "user" | "assistant" | "tool" | "result" | "title" | "compact";

/** One transcript record, distilled by the server. */
export interface Rec {
  k: RecKind;
  /** Epoch seconds. */
  t: number;
  /** The text: 280 characters at most unless the stream was asked for `full=1` (then 4000),
   *  ending in "…" when cut. A result's is its first line plus " (+N bytes)". */
  x: string;
  /** The tool's name, for `k: "tool"`. */
  tool?: string;
  /** On a sidechain (a subagent's). */
  sc?: boolean;
  /** The subagent's label ("read:api"). */
  a?: string;
  /** A prompt the operator typed. */
  op?: boolean;
}

/** `GET /api/hosts/:id/sessions`. */
export interface SessionsResponse {
  sessions: AgentSession[];
}

/** `GET /api/hosts/:id/sessions/:sid`, and the first event of its `/events` stream. */
export interface SessionSnapshot {
  session: AgentSession;
  records: Rec[];
}

/** "next": the session reads it when its current step is done. "now": it interrupts the
 *  turn in flight first. */
export type SendPriority = "next" | "now";

/** `POST /api/hosts/:id/sessions/:sid/message`. */
export interface SendResult {
  ok: true;
  via: "socket" | "tmux";
}

// ---- the calls ----

const base = (cloneId: string) => `/api/hosts/${encodeURIComponent(cloneId)}/sessions`;
const one = (cloneId: string, sid: string) => `${base(cloneId)}/${encodeURIComponent(sid)}`;

/** How many records the transcript asks for when it opens. */
export const TAIL = 80;

/** The live transcript stream: a snapshot, then `record`, `session` and `gone` events. */
export function sessionEventsUrl(cloneId: string, sid: string, opts: { tail?: number; full?: boolean } = {}): string {
  return `${one(cloneId, sid)}/events?tail=${opts.tail ?? TAIL}&full=${opts.full ? 1 : 0}`;
}

/** A failed call, with the server's sentence and the status code. */
export class SessionsError extends Error {
  constructor(
    message: string,
    readonly status: number,
  ) {
    super(message);
  }
}

async function call(url: string, init: RequestInit | undefined, fallback: string): Promise<string> {
  const res = await fetch(url, init);
  const body = await res.text().catch(() => "");
  if (!res.ok) throw new SessionsError(serverErrorText(body, fallback), res.status);
  return body;
}

function post(body: unknown): RequestInit {
  return { method: "POST", headers: { "content-type": "application/json" }, body: JSON.stringify(body) };
}

/** The clone's live sessions. 404: no such clone. 409: it is archived. */
export async function fetchSessions(cloneId: string, signal?: AbortSignal): Promise<AgentSession[]> {
  const body = await call(base(cloneId), { signal }, "could not list the sessions");
  const parsed = JSON.parse(body) as Partial<SessionsResponse>;
  return Array.isArray(parsed.sessions) ? parsed.sessions : [];
}

/** Send `text` into the session as a turn. Answers how it went in. */
export async function sendToSession(
  cloneId: string,
  sid: string,
  text: string,
  priority: SendPriority,
): Promise<SendResult["via"] | null> {
  const body = await call(`${one(cloneId, sid)}/message`, post({ text, priority }), "send failed");
  try {
    const via = (JSON.parse(body) as Partial<SendResult>).via;
    return via === "socket" || via === "tmux" ? via : null;
  } catch {
    return null;
  }
}

/** Press tmux keys in the session's pane ("1", "Escape", "Enter"). */
export async function sendSessionKeys(cloneId: string, sid: string, keys: string[]): Promise<void> {
  await call(`${one(cloneId, sid)}/keys`, post({ keys }), "the keys were not sent");
}

// ---- the rules the pane draws by ----

/** Busy and waiting first, then the newest status change first, as the server sorts them. A
 *  session with no `since` goes after those with one. The id breaks ties, so the rows keep
 *  their places between two polls. `shell` counts as busy. */
export function sortSessions(list: readonly AgentSession[]): AgentSession[] {
  const rank = (s: AgentSession) => (s.status === "busy" || s.status === "waiting" || s.status === "shell" ? 0 : 1);
  return [...list].sort(
    (a, b) =>
      rank(a) - rank(b) ||
      (b.since ?? -Infinity) - (a.since ?? -Infinity) ||
      (a.id < b.id ? -1 : a.id > b.id ? 1 : 0),
  );
}

/** What a row is called: its title, else its registry name, else the start of its id. */
export function sessionLabel(s: AgentSession): string {
  return s.title?.trim() || s.name?.trim() || s.id.slice(0, 8);
}

/** The agent's name, for a tooltip or a screen reader. */
export const AGENT_NAME: Record<SessionAgent, string> = { claude: "Claude Code", codex: "Codex", cursor: "Cursor" };

/** A status's word. */
export function statusWord(s: Pick<AgentSession, "status" | "waitingFor">): string {
  switch (s.status) {
    case "busy":
      return "working";
    case "shell":
      return "shell";
    case "waiting":
      return s.waitingFor ? `waiting: ${s.waitingFor}` : "waiting";
    case "idle":
      return "idle";
    default:
      return "no reading";
  }
}

/** Why the composer is not there, or null when the session takes messages. */
export function readOnlyReason(s: AgentSession): string | null {
  if (s.send) return null;
  switch (s.agent) {
    case "cursor":
      return "Cursor's own agent takes no messages from RMNG. Answer it in Cursor on the clone's screen.";
    case "codex":
      return "This Codex session does not run in tmux, so RMNG cannot type into it. Answer it on the clone's screen.";
    default:
      return "This session has no messaging socket and no tmux pane, so RMNG cannot reach it. Answer it on the clone's screen.";
  }
}

/** A line over the composer about what a message can and cannot do now, or null. The
 *  messaging socket queues a message behind an open prompt: it cannot answer one. */
export function composerNotice(s: AgentSession): string | null {
  if (s.status !== "waiting" || !s.send || s.keys) return null;
  if (s.waitingFor === "permission prompt" || s.waitingFor === "dialog open")
    return "A message waits behind the open prompt. Answer the prompt on the clone's screen.";
  return null;
}

/** "12 s", "4 min", "3 h", "2 d": how long ago, or how long for. */
export function shortDuration(ms: number): string {
  const s = Math.max(0, Math.round(ms / 1000));
  if (s < 60) return `${s} s`;
  const m = Math.floor(s / 60);
  if (m < 60) return `${m} min`;
  const h = Math.floor(m / 60);
  if (h < 48) return `${h} h`;
  return `${Math.floor(h / 24)} d`;
}

/** "working · 4 min": the status's word and how long it has held. */
export function statusLine(s: AgentSession, now: number): string {
  const word = statusWord(s);
  return s.since !== undefined ? `${word} · ${shortDuration(now - s.since)}` : word;
}

/** The tool line: "Bash: cargo test · 12 s", or without the time for a call that waits. */
export function toolLine(tool: { name: string; input?: string; runningForSeconds?: number }): string {
  const input = tool.input?.replace(/\s+/g, " ").trim();
  const head = input ? `${tool.name}: ${input}` : tool.name;
  return tool.runningForSeconds !== undefined ? `${head} · ${shortDuration(tool.runningForSeconds * 1000)}` : head;
}

/** The tmux keys the key row offers, with their labels. */
export const SESSION_KEYS: { key: string; label: string }[] = [
  { key: "1", label: "1" },
  { key: "2", label: "2" },
  { key: "3", label: "3" },
  { key: "4", label: "4" },
  { key: "Escape", label: "Esc" },
  { key: "Enter", label: "Enter" },
];

// ---- the transcript ----

/** How a record draws.
 *  - `operator`: a prompt the operator typed, the operator's green bubble. Claude Code marks
 *    those itself (`op`). Codex and Cursor mark none, and their main thread has no other
 *    author: each prompt there is the operator's.
 *  - `prompt`: a prompt in the main thread from anyone else, a neutral bubble on the right.
 *  - `task`: a subagent's prompt (from the agent that started it), one quiet line.
 *  - `assistant`: the agent's text, a bubble on the left.
 *  - `tool`, `result`: one dim monospace line each, which a press opens in full.
 *  - `marker`: a line across the thread (a new title, a compaction). */
export type RecLook = "operator" | "prompt" | "task" | "assistant" | "tool" | "result" | "marker";

export function recLook(r: Rec, agent: SessionAgent = "claude"): RecLook {
  switch (r.k) {
    case "user":
      if (r.op) return "operator";
      if (r.sc) return "task";
      return agent === "claude" ? "prompt" : "operator";
    case "assistant":
      return "assistant";
    case "tool":
      return "tool";
    case "result":
      return "result";
    default:
      return "marker";
  }
}

/** A prompt's text as the operator wrote it: a message sent through the messaging socket
 *  comes back in the wrapper RMNG put round it (`<cross-session-message ...>` and
 *  "[From the operator, via RMNG]"), which is left out. */
export function promptText(x: string): string {
  return x
    .replace(/^\s*<cross-session-message\b[^>]*>\s*/, "")
    .replace(/\s*<\/cross-session-message>\s*$/, "")
    .replace(/^\[From the operator, via RMNG\]\s*/, "");
}

/** The text of a marker line. */
export function markerText(r: Rec): string {
  return r.k === "compact" ? "Context compacted" : `Title: ${r.x}`;
}

/** The subagent's label over a run of its records: on the first of a run, null on the rest. */
export function sidechainLabel(records: readonly Rec[], i: number): string | null {
  const r = records[i];
  if (!r?.sc) return null;
  const prev = records[i - 1];
  if (prev?.sc && prev.a === r.a) return null;
  return r.a || "subagent";
}

/** A React key for each record that stays the same as records come and the oldest go:
 *  records have no id, so it is made of the time, the kind and the start of the text, with a
 *  count for a record that repeats all three. */
export function recordKeys(records: readonly Rec[]): string[] {
  const seen = new Map<string, number>();
  return records.map((r) => {
    const base = `${r.t}:${r.k}:${r.sc ? (r.a ?? "sc") : ""}:${r.x.slice(0, 32)}`;
    const n = seen.get(base) ?? 0;
    seen.set(base, n + 1);
    return n ? `${base}#${n}` : base;
  });
}

/** Most records the transcript keeps. The oldest go first. */
export const RECORDS_MAX = 400;

/** The records with `more` after them, the oldest cut past `max`. */
export function appendRecords(records: readonly Rec[], more: readonly Rec[], max = RECORDS_MAX): Rec[] {
  const all = records.concat(more);
  return all.length > max ? all.slice(all.length - max) : all;
}

/** Most item keys a transcript view remembers drawing. */
export const SEEN_MAX = 4 * RECORDS_MAX;

/** `seen` (the item keys drawn so far, oldest first) with `keys` (what a draw shows) added. The
 *  keys shown move to the newest end, and past `max` the oldest of the rest go, so a view left
 *  open for days keeps no more than `max`. Changes `seen` and returns it. */
export function rememberKeys(seen: Set<string>, keys: readonly string[], max = SEEN_MAX): Set<string> {
  for (const k of keys) {
    seen.delete(k);
    seen.add(k);
  }
  for (const k of seen) {
    if (seen.size <= max) break;
    seen.delete(k);
  }
  return seen;
}

function sameRec(a: Rec, b: Rec): boolean {
  return a.t === b.t && a.k === b.k && a.x === b.x && a.tool === b.tool && !a.sc === !b.sc && a.a === b.a && !a.op === !b.op;
}

/** The transcript after a new snapshot of the same stream (a reconnect, the pane back on the
 *  screen): the snapshot is the newest `TAIL` records only, so the records the transcript
 *  already holds stay, and the snapshot's records after the last of them follow, the oldest
 *  cut past `max`.
 *
 *  The snapshot's place is where its first record is in the transcript and the rest of the
 *  transcript's main thread from there is the start of the snapshot (a record can repeat).
 *  Subagent records and title records are loose there:
 *  - A subagent's record in the transcript that the snapshot lacks is passed over. A fresh
 *    backfill reads the main transcript only, and one from a running stream has the subagent
 *    records since that stream began only.
 *  - A title record on either side that the other lacks is passed over, and the snapshot's is
 *    dropped. A fresh backfill starts with no title, so the first `ai-title` line of its window
 *    is a title record that the running stream never sent, and the one an earlier backfill
 *    made can be missing from a later one.
 *
 *  With no such place (more came while the stream was away than a snapshot holds), the
 *  snapshot alone, as there would be a gap. A known limit: a Cursor session takes this path
 *  after a fresh backfill (the pane back on the screen after its stream stopped). Cursor
 *  stamps no line, so each record's time is the time the server read it, and a new read
 *  matches none. */
export function mergeSnapshot(records: readonly Rec[], snap: readonly Rec[], max = RECORDS_MAX): Rec[] {
  if (!snap.length) return [];
  const loose = (r: Rec) => !!r.sc || r.k === "title";
  for (let p = 0; p < records.length; p++) {
    let j = 0;
    while (j < snap.length && snap[j].k === "title" && !sameRec(records[p], snap[j])) j++;
    if (j === snap.length || !sameRec(records[p], snap[j])) continue;
    let i = p;
    while (i < records.length && j < snap.length) {
      if (sameRec(records[i], snap[j])) {
        i++;
        j++;
      } else if (loose(records[i])) i++;
      else if (snap[j].k === "title") j++;
      else break;
    }
    // The snapshot ends with the newest record, so no main record of the transcript is after it
    while (i < records.length && loose(records[i])) i++;
    if (i === records.length) return appendRecords(records, snap.slice(j), max);
  }
  return appendRecords([], snap, max);
}

// ---- tool calls ----

/** Where a tool call is, as its row's glyph shows it.
 *  - `running`: no result yet, and the session is still at it.
 *  - `asks`: no result yet, and the session waits on the operator (a permission prompt for it).
 *  - `done`, `failed`: its result came (`failed`: the result reads as an error).
 *  - `stopped`: no result came, and the thread went on past it (an interrupt). */
export type ToolState = "running" | "asks" | "done" | "failed" | "stopped";

/** A result that reads as an error: Claude Code starts a failed command's result with "Exit
 *  code N" and a refused call's with `<tool_use_error>`. */
export function resultFailed(x: string): boolean {
  return /^(Exit code [1-9]\d*|<tool_use_error>)/.test(x.trimStart());
}

/** Each record's tool state: one for each `tool` record, null for the others.
 *
 *  Records carry no call id, so a result pairs with the oldest call of its thread (the main
 *  thread, or one subagent's) that has none yet: the order Claude Code writes them in, also for
 *  calls made together. A call with no result is in flight while the session is live and its
 *  thread has said nothing since. A subagent's call also stops when the main thread speaks
 *  again. */
export function toolStates(records: readonly Rec[], status: SessionStatus | "ended"): (ToolState | null)[] {
  const out: (ToolState | null)[] = records.map(() => null);
  const open = new Map<string, number[]>();
  /** The last record of each thread that is not a call or a result. */
  const lastWord = new Map<string, number>();
  const thread = (r: Rec) => (r.sc ? `sc:${r.a ?? ""}` : "main");
  records.forEach((r, i) => {
    const t = thread(r);
    if (r.k === "tool") {
      out[i] = "stopped";
      const q = open.get(t);
      if (q) q.push(i);
      else open.set(t, [i]);
    } else if (r.k === "result") {
      const j = open.get(t)?.shift();
      if (j !== undefined) out[j] = resultFailed(r.x) ? "failed" : "done";
    } else if (r.k === "user" || r.k === "assistant") {
      lastWord.set(t, i);
    }
  });
  if (status !== "busy" && status !== "shell" && status !== "waiting") return out;
  const mainSpoke = lastWord.get("main") ?? -1;
  for (const [t, q] of open) {
    for (const j of q) {
      if ((lastWord.get(t) ?? -1) > j) continue;
      if (t !== "main" && mainSpoke > j) continue;
      out[j] = status === "waiting" && t === "main" ? "asks" : "running";
    }
  }
  return out;
}

// ---- sent messages ----

/** A message the operator sent from this page. The pane shows it itself until its record
 *  arrives: what tmux typed is a user turn of the transcript, and what went through the
 *  messaging socket comes back as an operator record too (`op`, the server takes RMNG's wrapper
 *  off), both some time after the POST. A message sent to a busy session waits until the
 *  session reads it, so its record can be minutes late. */
export interface SentMessage {
  id: string;
  text: string;
  /** Epoch ms of the send. */
  at: number;
  priority: SendPriority;
  /** The POST is in flight. */
  sending: boolean;
  /** How it went in, once the server said. */
  via?: SendResult["via"];
  /** The keys (`recordKeys`) of the records already in the transcript at the send that hold
   *  the same words: an earlier message, which cannot be this one's record. */
  prior?: string[];
}

/** The line under a sent message: where it is, and how it went in. */
export function sentCaption(m: SentMessage): string {
  if (m.sending) return m.priority === "now" ? "Interrupting…" : "Sending…";
  const how = m.via === "tmux" ? "typed into the tmux pane" : m.via === "socket" ? "sent through the messaging socket" : "sent";
  return m.priority === "now" ? `Interrupted, then ${how}` : how.charAt(0).toUpperCase() + how.slice(1);
}

/** The send in flight among a session's sent messages, by its priority, or null. One at a time
 *  per session: another session's send does not hold this one up. */
export function sendingOf(sent: readonly SentMessage[] | undefined): SendPriority | null {
  for (let i = (sent?.length ?? 0) - 1; i >= 0; i--) if (sent![i].sending) return sent![i].priority;
  return null;
}

/** What the transcript draws, in order. A record that stands for a message sent from this page
 *  carries that message (`sent`), so it can take the message's place on the screen. */
export type TranscriptItem =
  | { kind: "rec"; rec: Rec; index: number; sent?: SentMessage }
  | { kind: "sent"; sent: SentMessage };

/** A record's text, compared with a sent message's: one line, without the "…" of a cut. */
function plain(text: string): string {
  return text.replace(/…$/, "").replace(/\s+/g, " ").trim();
}

/** How many leading characters of a sent message a record must hold to be its record: enough
 *  to tell two messages apart, few enough to survive the server's 280-character cut after a
 *  wrapper such as the socket's `<cross-session-message ...>`. */
const MATCH_HEAD = 40;

/** A record this long before the send cannot be its record (the clock of the clone and of
 *  this page may differ by a little). */
const MATCH_SLACK_MS = 10_000;

/** Whether `r` holds the words of `text`: a user record of the main thread with its start.
 *  White space is compared as one space, so a message of several lines, which tmux pastes in
 *  one piece, matches its record too. */
function holdsText(r: Rec, text: string): boolean {
  if (r.k !== "user" || r.sc) return false;
  const head = plain(text).slice(0, MATCH_HEAD);
  return head !== "" && plain(r.x).includes(head);
}

/** Whether `r` is the transcript's record of `m`. */
export function recordOfSent(r: Rec, m: SentMessage): boolean {
  if (r.t * 1000 < m.at - MATCH_SLACK_MS) return false;
  return holdsText(r, m.text);
}

/** The keys of the records that already hold `text`, for a message about to be sent
 *  (`SentMessage.prior`). */
export function priorKeys(records: readonly Rec[], text: string): string[] {
  const keys = recordKeys(records);
  return records.flatMap((r, i) => (holdsText(r, text) ? [keys[i]] : []));
}

/** The records, each with the sent message it stands for, and then the sent messages that have
 *  no record yet, oldest first. Those go last: until the session has read one, it is the newest
 *  thing in the thread, and its record lands there. One record stands for one message at most,
 *  and never one from before the send (`prior`). */
export function transcriptItems(records: readonly Rec[], sent: readonly SentMessage[]): TranscriptItem[] {
  const keys = sent.some((m) => m.prior?.length) ? recordKeys(records) : null;
  const of = new Map<number, SentMessage>();
  const waiting = [...sent]
    .sort((a, b) => a.at - b.at)
    .filter((m) => {
      const prior = m.prior?.length ? new Set(m.prior) : null;
      const i = records.findIndex((r, j) => !of.has(j) && !(prior && keys && prior.has(keys[j])) && recordOfSent(r, m));
      if (i < 0) return true;
      of.set(i, m);
      return false;
    });
  const items: TranscriptItem[] = records.map((rec, index) => {
    const m = of.get(index);
    return m ? { kind: "rec", rec, index, sent: m } : { kind: "rec", rec, index };
  });
  for (const m of waiting) items.push({ kind: "sent", sent: m });
  return items;
}

/** The sent messages a record now stands for are dropped, so the list does not grow. */
export function unmatchedSent(records: readonly Rec[], sent: readonly SentMessage[]): SentMessage[] {
  return transcriptItems(records, sent).flatMap((i) => (i.kind === "sent" ? [i.sent] : []));
}

/** How long a sent message with no record stays, from the send or from when its session went
 *  quiet, whichever is later. */
export const SENT_KEEP_MS = 30_000;

/** The sent messages still worth showing. One whose record has not come 30 s after the send is
 *  dropped, unless its session is still at work or waits on a prompt: then the message is most
 *  likely queued behind the current step, and its 30 s start when the session goes quiet (its
 *  `since`). A session the list no longer has counts from the send. */
export function keepSent(
  sent: readonly SentMessage[],
  session: Pick<AgentSession, "status" | "since"> | null,
  now: number,
): SentMessage[] {
  const atWork = session !== null && (session.status === "busy" || session.status === "shell" || session.status === "waiting");
  return sent.filter((m) => m.sending || atWork || now - Math.max(m.at, session?.since ?? 0) < SENT_KEEP_MS);
}

/** The line under a sent message once its record is in the transcript: the session has it. */
export function deliveredCaption(m: Pick<SentMessage, "via">): string {
  return m.via === "tmux" ? "Delivered · typed into the tmux pane" : m.via === "socket" ? "Delivered · through the messaging socket" : "Delivered";
}
