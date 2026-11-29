// The rules the Sessions pane draws by: the list's order, what a row and the composer say,
// how each record draws, and how a message sent from the page finds its record.
import { describe, expect, test } from "bun:test";

import {
  type AgentSession,
  appendRecords,
  composerNotice,
  deliveredCaption,
  keepSent,
  markerText,
  mergeSnapshot,
  promptText,
  priorKeys,
  readOnlyReason,
  type Rec,
  recLook,
  recordKeys,
  recordOfSent,
  rememberKeys,
  resultFailed,
  SEEN_MAX,
  SENT_KEEP_MS,
  sendingOf,
  sentCaption,
  type SentMessage,
  sessionEventsUrl,
  sessionLabel,
  shortDuration,
  sidechainLabel,
  sortSessions,
  statusLine,
  statusWord,
  toolLine,
  toolStates,
  transcriptItems,
  unmatchedSent,
} from "./sessions";

const session = (o: Partial<AgentSession> = {}): AgentSession => ({
  id: "s",
  agent: "claude",
  status: "idle",
  send: "socket",
  keys: false,
  ...o,
});
const rec = (o: Partial<Rec> = {}): Rec => ({ k: "assistant", t: 1_000, x: "text", ...o });
const sent = (o: Partial<SentMessage> = {}): SentMessage => ({
  id: "m",
  text: "keep the query string",
  at: 1_000_000,
  priority: "next",
  sending: false,
  ...o,
});

describe("sortSessions", () => {
  test("busy and waiting come first, then the newest status change", () => {
    const list = [
      session({ id: "idle-new", status: "idle", since: 900 }),
      session({ id: "busy-old", status: "busy", since: 100 }),
      session({ id: "waiting-new", status: "waiting", since: 800 }),
      session({ id: "unknown", status: "unknown" }),
      session({ id: "idle-old", status: "idle", since: 200 }),
    ];
    expect(sortSessions(list).map((s) => s.id)).toEqual(["waiting-new", "busy-old", "idle-new", "idle-old", "unknown"]);
  });

  test("a session with no since goes after the others in its group, and ties keep the id order", () => {
    const list = [session({ id: "b", status: "busy" }), session({ id: "a", status: "busy" }), session({ id: "c", status: "busy", since: 1 })];
    expect(sortSessions(list).map((s) => s.id)).toEqual(["c", "a", "b"]);
  });

  test("shell counts as busy, and the input is left as it was", () => {
    const list = [session({ id: "idle", since: 9 }), session({ id: "shell", status: "shell", since: 1 })];
    expect(sortSessions(list).map((s) => s.id)).toEqual(["shell", "idle"]);
    expect(list[0].id).toBe("idle");
  });
});

describe("row text", () => {
  test("the label is the title, else the name, else the start of the id", () => {
    expect(sessionLabel(session({ title: "Fix login", name: "rmng-d5" }))).toBe("Fix login");
    expect(sessionLabel(session({ title: "  ", name: "rmng-d5" }))).toBe("rmng-d5");
    expect(sessionLabel(session({ id: "49a5c2e1-7d0b-4f3e" }))).toBe("49a5c2e1");
  });

  test("a waiting session says what it waits for", () => {
    expect(statusWord({ status: "waiting", waitingFor: "permission prompt" })).toBe("waiting: permission prompt");
    expect(statusWord({ status: "waiting" })).toBe("waiting");
    expect(statusWord({ status: "busy" })).toBe("working");
    expect(statusWord({ status: "unknown" })).toBe("no reading");
  });

  test("the status line adds how long the status has held", () => {
    expect(statusLine(session({ status: "busy", since: 0 }), 4 * 60_000)).toBe("working · 4 min");
    expect(statusLine(session({ status: "idle" }), 4 * 60_000)).toBe("idle");
  });

  test("durations round to the largest unit that fits", () => {
    expect(shortDuration(12_400)).toBe("12 s");
    expect(shortDuration(-5)).toBe("0 s");
    expect(shortDuration(61_000)).toBe("1 min");
    expect(shortDuration(3 * 3600_000)).toBe("3 h");
    expect(shortDuration(50 * 3600_000)).toBe("2 d");
  });

  test("the tool line puts the input on one line and adds the time it has run", () => {
    expect(toolLine({ name: "Bash", input: "cargo test\n  -p wire", runningForSeconds: 12 })).toBe("Bash: cargo test -p wire · 12 s");
    expect(toolLine({ name: "Read" })).toBe("Read");
  });
});

describe("the composer", () => {
  test("a session that takes messages has no read-only reason", () => {
    expect(readOnlyReason(session({ send: "tmux" }))).toBeNull();
    expect(readOnlyReason(session({ send: "socket" }))).toBeNull();
  });

  test("each agent says why it is read only", () => {
    expect(readOnlyReason(session({ agent: "cursor", send: null }))).toContain("Cursor");
    expect(readOnlyReason(session({ agent: "codex", send: null }))).toContain("tmux");
    expect(readOnlyReason(session({ agent: "claude", send: null }))).toContain("messaging socket");
  });

  test("an open prompt the socket cannot answer gets a notice, unless keys can answer it", () => {
    const prompt = session({ status: "waiting", waitingFor: "permission prompt" });
    expect(composerNotice(prompt)).not.toBeNull();
    expect(composerNotice({ ...prompt, keys: true, send: "tmux" })).toBeNull();
    expect(composerNotice({ ...prompt, waitingFor: "input needed" })).toBeNull();
    expect(composerNotice({ ...prompt, status: "busy" })).toBeNull();
    expect(composerNotice({ ...prompt, send: null })).toBeNull();
  });

  test("a sent message says how it went in", () => {
    expect(sentCaption(sent({ sending: true }))).toBe("Sending…");
    expect(sentCaption(sent({ sending: true, priority: "now" }))).toBe("Interrupting…");
    expect(sentCaption(sent({ via: "socket" }))).toBe("Sent through the messaging socket");
    expect(sentCaption(sent({ via: "tmux", priority: "now" }))).toBe("Interrupted, then typed into the tmux pane");
    expect(sentCaption(sent({ via: undefined }))).toBe("Sent");
  });

  test("the stream's address carries the tail and full", () => {
    expect(sessionEventsUrl("pega-we-142", "49a5", { tail: 40, full: true })).toBe("/api/hosts/pega-we-142/sessions/49a5/events?tail=40&full=1");
    expect(sessionEventsUrl("a b", "c/d")).toBe("/api/hosts/a%20b/sessions/c%2Fd/events?tail=80&full=0");
  });
});

describe("records", () => {
  test("each kind has its look", () => {
    expect(recLook(rec({ k: "user", op: true }))).toBe("operator");
    expect(recLook(rec({ k: "user" }))).toBe("prompt");
    expect(recLook(rec({ k: "user", sc: true }))).toBe("task");
    expect(recLook(rec({ k: "user", sc: true, op: true }))).toBe("operator");
    expect(recLook(rec({ k: "assistant" }))).toBe("assistant");
    expect(recLook(rec({ k: "tool" }))).toBe("tool");
    expect(recLook(rec({ k: "result" }))).toBe("result");
    expect(recLook(rec({ k: "title" }))).toBe("marker");
    expect(recLook(rec({ k: "compact" }))).toBe("marker");
  });

  test("Codex and Cursor mark no prompt as the operator's, and each in their main thread is", () => {
    for (const agent of ["codex", "cursor"] as const) {
      expect(recLook(rec({ k: "user" }), agent)).toBe("operator");
      expect(recLook(rec({ k: "user", sc: true }), agent)).toBe("task");
      expect(recLook(rec({ k: "assistant" }), agent)).toBe("assistant");
    }
    expect(recLook(rec({ k: "user" }), "claude")).toBe("prompt");
  });

  test("a prompt sent through the socket reads without RMNG's wrapper", () => {
    const wrapped =
      '<cross-session-message from="rmng" from-mode="bypass">\n[From the operator, via RMNG] keep the hash\n</cross-session-message>';
    expect(promptText(wrapped)).toBe("keep the hash");
    expect(promptText('<cross-session-message from-mode="prompting">\n[From the operator, via RMNG] a long one…')).toBe("a long one…");
    expect(promptText("fix the <b> tag")).toBe("fix the <b> tag");
  });

  test("markers say what happened", () => {
    expect(markerText(rec({ k: "title", x: "Fix login" }))).toBe("Title: Fix login");
    expect(markerText(rec({ k: "compact", x: "" }))).toBe("Context compacted");
  });

  test("a subagent's label shows on the first record of each run", () => {
    const records = [
      rec(),
      rec({ sc: true, a: "read:api" }),
      rec({ sc: true, a: "read:api" }),
      rec({ sc: true, a: "write:docs" }),
      rec(),
      rec({ sc: true, a: "write:docs" }),
      rec({ sc: true }),
    ];
    expect(records.map((_, i) => sidechainLabel(records, i))).toEqual([null, "read:api", null, "write:docs", null, "write:docs", "subagent"]);
  });

  test("appending keeps the newest records past the cap", () => {
    const records = [rec({ t: 1 }), rec({ t: 2 })];
    expect(appendRecords(records, [rec({ t: 3 })], 2).map((r) => r.t)).toEqual([2, 3]);
    expect(appendRecords(records, [], 5)).toHaveLength(2);
  });

  test("a new snapshot keeps the older records in front of it", () => {
    const old = Array.from({ length: 120 }, (_, i) => rec({ t: i, x: `r${i}` }));
    // The newest 80 of what the transcript has, and 3 that came while the stream was away
    const snap = [...old.slice(40), rec({ t: 120, x: "r120" }), rec({ t: 121, x: "r121" }), rec({ t: 122, x: "r122" })].slice(-80);
    const merged = mergeSnapshot(old, snap);
    expect(merged.map((r) => r.t)).toEqual(Array.from({ length: 123 }, (_, i) => i));
    // The cap holds
    expect(mergeSnapshot(old, snap, 100).map((r) => r.t)).toEqual(Array.from({ length: 100 }, (_, i) => i + 23));
  });

  test("a snapshot's first record that repeats is placed by what follows it", () => {
    const a = rec({ t: 5, k: "tool", x: "cargo test" });
    const b = rec({ t: 5, k: "result", x: "ok" });
    const c = rec({ t: 6, x: "done" });
    expect(mergeSnapshot([rec({ t: 1 }), a, b, a, b], [a, b, c])).toEqual([rec({ t: 1 }), a, b, a, b, c]);
  });

  test("a snapshot with no place in the transcript (a gap) stands alone", () => {
    expect(mergeSnapshot([rec({ t: 1 }), rec({ t: 2 })], [rec({ t: 9 })])).toEqual([rec({ t: 9 })]);
    expect(mergeSnapshot([rec({ t: 1 })], [])).toEqual([]);
  });

  test("a snapshot that the transcript holds in full, before its last records, places at the end", () => {
    const [a, b, c] = [rec({ t: 5, x: "a" }), rec({ t: 6, x: "b" }), rec({ t: 7, x: "c" })];
    expect(mergeSnapshot([rec({ t: 1 }), a, b, a, b], [a, b])).toEqual([rec({ t: 1 }), a, b, a, b]);
    // A record that came meanwhile follows the last a, b, not the first
    expect(mergeSnapshot([a, b, c, a, b], [a, b, c])).toEqual([a, b, c, a, b, c]);
  });

  test("a snapshot with no subagent records keeps the transcript's", () => {
    const main = (i: number) => rec({ t: i, x: `m${i}` });
    const sub = (i: number) => rec({ t: 1_000 + i, x: `s${i}`, sc: true, a: "read:api" });
    const mains = (from: number, to: number) => Array.from({ length: to - from }, (_, i) => main(from + i));
    // A subagent's run after the newest main record
    const after = [...mains(0, 80), sub(1), sub(2), sub(3)];
    expect(mergeSnapshot(after, mains(0, 80))).toEqual(after);
    // One among the newest 80 main records: everything older stays too
    const among = [...mains(0, 150), sub(1), sub(2), main(150), main(151)];
    expect(mergeSnapshot(among, mains(72, 152))).toEqual(among);
    // And the main records that came while the stream was away follow
    expect(mergeSnapshot(among, mains(75, 155))).toEqual([...among, main(152), main(153), main(154)]);
  });

  test("a snapshot from a running stream, with its own subagent records, keeps the older ones it lacks", () => {
    const m = (i: number) => rec({ t: i, x: `m${i}` });
    const s = (i: number) => rec({ t: 1_000 + i, x: `s${i}`, sc: true });
    // s1 came on an earlier stream, s2 on the running one, and m4 while the stream was away
    const records = [m(0), m(1), s(1), m(2), s(2), m(3)];
    expect(mergeSnapshot(records, [m(1), m(2), s(2), m(3), m(4)])).toEqual([...records, m(4)]);
    // A main record the snapshot lacks is a different thread: the snapshot stands alone
    expect(mergeSnapshot([m(0), m(1), m(9), m(2)], [m(1), m(2)])).toEqual([m(1), m(2)]);
  });

  test("a fresh backfill's title records that the transcript lacks are dropped, and the older records stay", () => {
    const m = (i: number) => rec({ t: i, x: `m${i}` });
    const title = (t: number, x: string) => rec({ k: "title", t, x });
    const mains = (from: number, to: number) => Array.from({ length: to - from }, (_, i) => m(from + i));
    const records = mains(0, 120);
    // The first ai-title line of the window is a title record, the snapshot's first
    const first = [title(40, "Fix the build"), ...mains(40, 120), m(120), m(121)];
    expect(mergeSnapshot(records, first)).toEqual([...records, m(120), m(121)]);
    // Or one inside the overlap
    const inside = [...mains(40, 60), title(60, "Fix the build"), ...mains(60, 120), m(120)];
    expect(mergeSnapshot(records, inside)).toEqual([...records, m(120)]);
    // A title among the records that came while the stream was away is new, and stays
    const after = [...mains(40, 120), title(120, "Fix the build"), m(120)];
    expect(mergeSnapshot(records, after)).toEqual([...records, title(120, "Fix the build"), m(120)]);
  });

  test("the transcript's title records that a fresh backfill lacks are passed over", () => {
    const m = (i: number) => rec({ t: i, x: `m${i}` });
    const title = (t: number, x: string) => rec({ k: "title", t, x });
    // An earlier backfill made the title at m50, and the later window starts past it. The one at the end is passed over too
    const records = [m(0), m(49), title(50, "Fix the build"), m(50), m(51), title(52, "Fix the CI build")];
    expect(mergeSnapshot(records, [m(49), m(50), m(51), m(53)])).toEqual([...records, m(53)]);
    // The same title on both sides, its time read apart, is kept once
    expect(mergeSnapshot(records, [m(49), title(9_999, "Fix the build"), m(50), m(51), m(53)])).toEqual([...records, m(53)]);
    // A main record the snapshot lacks still means a different thread
    expect(mergeSnapshot([m(0), title(1, "T"), m(9), m(2)], [m(0), m(2)])).toEqual([m(0), m(2)]);
  });

  test("the keys drawn are remembered up to a cap, the oldest not shown going first", () => {
    const seen = new Set<string>();
    rememberKeys(seen, ["a", "b", "c"], 4);
    rememberKeys(seen, ["c", "d"], 4);
    expect([...seen]).toEqual(["a", "b", "c", "d"]);
    // "a" is shown again, so "b" is the oldest of the rest
    rememberKeys(seen, ["a", "e"], 4);
    expect([...seen]).toEqual(["c", "d", "a", "e"]);
    // A transcript that streams for days keeps no more than the cap
    for (let i = 0; i < 10_000; i++) rememberKeys(seen, [`r${i}`, `r${i + 1}`]);
    expect(seen.size).toBe(SEEN_MAX);
    expect(seen.has("r10000")).toBe(true);
  });

  test("record keys stay the same as the oldest records go, and repeats get a count", () => {
    const a = rec({ t: 1, x: "a" });
    const b = rec({ t: 2, k: "tool", x: "cargo test" });
    const keys = recordKeys([a, b, b]);
    expect(new Set(keys).size).toBe(3);
    expect(recordKeys([b, b])).toEqual(keys.slice(1));
  });
});

describe("sent messages", () => {
  test("a user record that holds the message's start, from after the send, is its record", () => {
    const m = sent({ at: 1_000_000 });
    expect(recordOfSent(rec({ k: "user", t: 1_001, x: "keep the query string" }), m)).toBe(true);
    // The socket's wrapper around it, cut by the server
    expect(
      recordOfSent(
        rec({ k: "user", t: 1_001, x: '<cross-session-message from="rmng">\n[From the operator, via RMNG] keep the query string…' }),
        m,
      ),
    ).toBe(true);
    expect(recordOfSent(rec({ k: "assistant", t: 1_001, x: "keep the query string" }), m)).toBe(false);
    expect(recordOfSent(rec({ k: "user", sc: true, t: 1_001, x: "keep the query string" }), m)).toBe(false);
    // Long before the send: an earlier prompt with the same words
    expect(recordOfSent(rec({ k: "user", t: 900, x: "keep the query string" }), m)).toBe(false);
  });

  test("a long message matches a record the server cut", () => {
    const long = "x".repeat(30) + " and then a great deal more that the server cuts off at its limit";
    expect(recordOfSent(rec({ k: "user", t: 1_001, x: `${long.slice(0, 45)}…` }), sent({ text: long }))).toBe(true);
  });

  test("sent messages with no record go last, oldest first, and a record stands for one message only", () => {
    const records = [rec({ t: 990, x: "before" }), rec({ k: "user", t: 1_002, x: "again" }), rec({ t: 1_010, x: "after" })];
    const first = sent({ id: "1", text: "again", at: 1_000_000 });
    const second = sent({ id: "2", text: "again", at: 1_003_000 });
    const items = transcriptItems(records, [second, first]);
    expect(items.map((i) => (i.kind === "rec" ? i.rec.x : `sent:${i.sent.id}`))).toEqual(["before", "again", "after", "sent:2"]);
    // The record carries the message it stands for, so it can take its place on the screen
    expect(items[1]).toMatchObject({ kind: "rec", sent: { id: "1" } });
    expect(unmatchedSent(records, [first, second]).map((m) => m.id)).toEqual(["2"]);
  });

  test("a message sent after every record goes last", () => {
    const items = transcriptItems([rec({ t: 1 })], [sent({ at: 5_000 })]);
    expect(items.map((i) => i.kind)).toEqual(["rec", "sent"]);
  });

  test("a record already in the transcript at the send is an earlier message's, not this one's", () => {
    const earlier = rec({ k: "user", op: true, t: 1_000, x: "yes" });
    const records = [earlier, rec({ t: 1_001, x: "ok" })];
    const prior = priorKeys(records, "yes");
    expect(prior).toEqual([recordKeys(records)[0]]);
    const m = sent({ text: "yes", at: 1_002_000, prior });
    expect(transcriptItems(records, [m]).at(-1)).toMatchObject({ kind: "sent" });
    // Its own record, when it comes, is
    const later = [...records, rec({ k: "user", op: true, t: 1_003, x: "yes" })];
    expect(transcriptItems(later, [m]).at(-1)).toMatchObject({ kind: "rec", sent: { id: m.id } });
  });

  test("a message of several lines matches its record, which tmux pastes in one piece", () => {
    const m = sent({ text: "Two lines follow.\nReply with exactly: OK", at: 1_000_000 });
    expect(recordOfSent(rec({ k: "user", op: true, t: 1_001, x: "Two lines follow.\r\nReply with exactly: OK" }), m)).toBe(true);
  });

  test("the send in flight is the session's own", () => {
    expect(sendingOf(undefined)).toBeNull();
    expect(sendingOf([sent()])).toBeNull();
    expect(sendingOf([sent(), sent({ id: "2", sending: true, priority: "now" })])).toBe("now");
  });

  test("a message whose record does not come goes 30 s after the send, or after its session went quiet", () => {
    const m = sent({ at: 1_000_000 });
    const idle = { status: "idle" as const, since: 900_000 };
    expect(keepSent([m], idle, 1_000_000 + SENT_KEEP_MS - 1)).toHaveLength(1);
    expect(keepSent([m], idle, 1_000_000 + SENT_KEEP_MS)).toHaveLength(0);
    // Still at work, or waiting on a prompt: most likely queued, so it stays
    expect(keepSent([m], { status: "busy", since: 900_000 }, 5_000_000)).toHaveLength(1);
    expect(keepSent([m], { status: "waiting", since: 900_000 }, 5_000_000)).toHaveLength(1);
    // Quiet since later than the send: the 30 s start then
    expect(keepSent([m], { status: "idle", since: 1_100_000 }, 1_100_000 + SENT_KEEP_MS - 1)).toHaveLength(1);
    // A session gone from the list counts from the send; a send in flight always stays
    expect(keepSent([m], null, 1_000_000 + SENT_KEEP_MS)).toHaveLength(0);
    expect(keepSent([sent({ sending: true })], null, 9e12)).toHaveLength(1);
  });

  test("a delivered message says how it went in", () => {
    expect(deliveredCaption({ via: "tmux" })).toBe("Delivered · typed into the tmux pane");
    expect(deliveredCaption({ via: "socket" })).toBe("Delivered · through the messaging socket");
    expect(deliveredCaption({})).toBe("Delivered");
  });
});

describe("tool calls", () => {
  const tool = (o: Partial<Rec> = {}) => rec({ k: "tool", tool: "Bash", x: "ls", ...o });
  const result = (o: Partial<Rec> = {}) => rec({ k: "result", x: "ok (+10 bytes)", ...o });

  test("a result pairs with the oldest open call of its thread", () => {
    const records = [tool(), tool({ x: "pwd" }), result(), result({ x: "Exit code 1 (+80 bytes)" }), tool({ x: "date" })];
    expect(toolStates(records, "busy")).toEqual(["done", "failed", null, null, "running"]);
  });

  test("a subagent's result pairs with its own call, not the main thread's", () => {
    const records = [tool({ tool: "Task" }), tool({ sc: true, a: "read" }), result({ sc: true, a: "read" })];
    expect(toolStates(records, "busy")).toEqual(["running", "done", null]);
  });

  test("a call with no result stops once its thread speaks, or the session is idle", () => {
    const records = [tool(), rec({ k: "assistant", x: "Interrupted, moving on" }), tool({ x: "pwd" })];
    expect(toolStates(records, "busy")).toEqual(["stopped", null, "running"]);
    expect(toolStates(records, "idle")).toEqual(["stopped", null, "stopped"]);
    expect(toolStates(records, "ended")).toEqual(["stopped", null, "stopped"]);
  });

  test("a waiting session's open call asks the operator; a subagent's call stops when the main thread goes on", () => {
    expect(toolStates([tool()], "waiting")).toEqual(["asks"]);
    const records = [tool({ sc: true, a: "read" }), rec({ k: "assistant", x: "The subagent is done." })];
    expect(toolStates(records, "busy")).toEqual(["stopped", null]);
  });

  test("a failed result is one Claude Code marks as an error", () => {
    expect(resultFailed("Exit code 1 (+234 bytes)")).toBe(true);
    expect(resultFailed("<tool_use_error>File has not been read yet</tool_use_error>")).toBe(true);
    expect(resultFailed("Exit code 0")).toBe(false);
    expect(resultFailed("12 pass (+310 bytes)")).toBe(false);
  });
});
