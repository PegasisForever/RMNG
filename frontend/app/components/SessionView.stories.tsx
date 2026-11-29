import type { Meta, StoryObj } from "@storybook/react-vite";
import { useEffect, useRef, useState } from "react";
import { fn } from "storybook/test";

import { inTabFrame } from "~/desk/control/__fixtures__/frame";
import { type AgentSession, type Rec, type SendPriority, type SentMessage } from "~/lib/sessions";

import { inPane } from "./__fixtures__/pane";
import {
  liveFeed,
  makeRec,
  makeSent,
  makeSession,
  sessionBusy,
  sessionCursor,
  sessionDraft,
  sessionRecords,
  sessionSendError,
  sessionsNow,
  sessionWaiting,
  toolStateRecords,
  useTicker,
} from "./__fixtures__/sessions";
import { SessionView } from "./SessionView";

const nowS = Math.floor(sessionsNow / 1000);

const meta = {
  title: "Clone/Components/SessionView",
  component: SessionView,
  decorators: [inPane, inTabFrame],
  parameters: { layout: "centered" },
  args: {
    session: sessionBusy,
    records: sessionRecords,
    sent: [],
    snapshot: 1,
    loading: false,
    gone: false,
    full: false,
    onFullChange: fn(),
    error: null,
    onDismissError: fn(),
    input: "",
    onInputChange: fn(),
    sending: null,
    onSend: fn(),
    onKey: fn(),
    onBack: fn(),
    now: sessionsNow,
    locale: "en-GB",
  },
} satisfies Meta<typeof SessionView>;

export default meta;
type Story = StoryObj<typeof meta>;

/** A Claude Code session at work, reached through its messaging socket: the operator's prompt,
 *  the agent's text, its tool calls with their states and results, a subagent's run indented
 *  under its label. The line under the status sweeps while it works. No key row: the session
 *  runs in no tmux pane. */
export const Working: Story = {};

/** A session in tmux waiting on a permission prompt. The call it asks about is under the
 *  status, its row's glyph breathes amber, and the key row answers the prompt (1 is Yes). */
export const WaitingInTmux: Story = {
  args: {
    session: sessionWaiting,
    records: [
      makeRec({ k: "user", t: nowS - 120, op: true, x: "Free some disk on this clone, the build cache is huge." }),
      makeRec({ k: "assistant", t: nowS - 60, x: "The incremental cache is 14 GB. I will remove it so the next build starts clean." }),
      makeRec({ k: "tool", t: nowS - 50, tool: "Bash", x: "rm -rf target/debug/incremental" }),
    ],
  },
};

/** A key that went in: a check draws itself over its label for a moment. While a key is on
 *  its way the row takes no other key, so a second "1" cannot answer the next prompt too. */
export const KeyWentIn: Story = {
  args: { ...WaitingInTmux.args, keyPress: { key: "1", state: "done" } },
};

/** At work in a tmux pane: Esc would interrupt the turn, so it acts only after a 600 ms press,
 *  as "Interrupt and send" does. The other keys press at once. */
export const WorkingInTmux: Story = {
  args: { session: makeSession({ send: "tmux", keys: true, tmux: "main:@0.%0" }) },
};

/** Waiting on a prompt, reached only through the socket: a message would wait behind the
 *  prompt, and the composer says so. */
export const PromptBehindSocket: Story = {
  args: {
    session: makeSession({
      status: "waiting",
      waitingFor: "permission prompt",
      since: sessionsNow - 30_000,
      tool: undefined,
      pending: { tool: "Bash", input: "git push --force-with-lease origin feat/watch-sessions" },
      permissionMode: "default",
    }),
  },
};

/** Each tool row's state: a failed test run (red cross), a read (green check), a search the
 *  operator interrupted (no result, a hollow ring), and the edit in flight (the turning arc). */
export const ToolStates: Story = { args: { records: toolStateRecords } };

/** The same calls in a session that waits on the operator: the open edit asks (amber). */
export const ToolAsks: Story = {
  args: {
    records: toolStateRecords,
    session: makeSession({ ...sessionWaiting, pending: { tool: "Edit", input: "frontend/app/routes/auth.callback.tsx" } }),
  },
};

/** Messages sent from the page that have no record yet: they wait at the end of the thread.
 *  One went through the socket, one interrupts the turn and is still on its way. */
export const WithSent: Story = {
  args: {
    sent: [
      makeSent(),
      makeSent({ id: "sent-2", text: "Stop and run the whole suite first.", at: sessionsNow - 2_000, priority: "now", sending: true, via: undefined }),
    ],
    sending: "now",
  },
};

/** A sent message whose record came: the record took its place, with "Delivered" under it. */
export const Delivered: Story = {
  args: {
    records: [
      ...sessionRecords,
      makeRec({ k: "user", t: nowS - 15, op: true, x: "Also check that the redirect keeps the hash." }),
    ],
    sent: [makeSent()],
  },
};

/** A send the server refused. Its text is back in the box. */
export const WithError: Story = {
  args: { error: sessionSendError, input: sessionDraft },
};

/** Cursor's own agent: the transcript reads, the composer is a note that says why not. */
export const ReadOnly: Story = {
  args: {
    session: sessionCursor,
    records: [
      makeRec({ k: "user", t: nowS - 3 * 3600, x: "Explain what useBoard does." }),
      makeRec({ k: "assistant", t: nowS - 3 * 3600 + 20, x: "useBoard holds the board's columns, the ticket order and the mutes, and writes each change back to the server." }),
    ],
  },
};

/** The session ended while it was open. */
export const Gone: Story = { args: { gone: true } };

/** The stream's snapshot has not arrived. */
export const Loading: Story = { args: { records: [], loading: true } };

/** A new session with nothing in its transcript yet. */
export const Empty: Story = { args: { records: [] } };

/** Full on: each record up to 4000 characters. A press on the result opens all its lines. */
export const Full: Story = {
  args: {
    full: true,
    records: [
      ...sessionRecords.slice(0, 2),
      makeRec({
        k: "assistant",
        t: nowS - 200,
        x:
          "Here is the plan.\n\n1. Keep the query string and the hash in the callback's redirect.\n2. Add a test that signs in from /board?view=wide#ticket-142 and lands back there.\n3. Check the server's allowlist for the redirect target: it compares the path only, so a query string passes.\n\nI will start with the test so it fails first.",
      }),
      makeRec({
        k: "result",
        t: nowS - 190,
        x: "error: expected '/board?view=wide#ticket-142', received '/board'\n    at auth.test.ts:58:22\n    at processTicksAndRejections (node:internal/process/task_queues:105:5)",
      }),
    ],
  },
};

/** The wide control panel's side panel. */
export const Wide: Story = {
  args: { session: sessionWaiting },
  parameters: { frameWidth: 460 },
};

// ---- motion ----

/** Plays a turn as the stream brings it, one step a second, again and again. */
function useLiveFeed(base: AgentSession, start: Rec[]) {
  const steps = useRef(liveFeed());
  const [session, setSession] = useState(base);
  const [records, setRecords] = useState(start);
  const [snapshot, setSnapshot] = useState(1);
  const [now, setNow] = useState(sessionsNow);
  useTicker(1_100, (i) => {
    const n = i % (steps.current.length + 1);
    if (n === steps.current.length) {
      // From the top, as a new snapshot: drawn with no motion
      setSession(base);
      setRecords(start);
      setSnapshot((s) => s + 1);
      return;
    }
    const step = steps.current[n];
    if (step.rec) setRecords((r) => [...r, step.rec!]);
    if (step.session) setSession((s) => ({ ...s, ...step.session, since: sessionsNow + i * 1_100 }));
    setNow(sessionsNow + i * 1_100 + 400);
  });
  return { session, records, snapshot, now };
}

/** Motion: a live turn. Each record comes up into place while the thread glides to make room;
 *  the agent's words come in one after another; a tool's arc turns until its result comes, then
 *  draws a check (or a cross); the status line sweeps blue while it works, breathes amber while
 *  it waits on the Edit (the key row rises to answer it), and fades out when it is idle. */
export const LiveFeed: Story = {
  args: { session: makeSession({ ...sessionWaiting, status: "idle", pending: undefined, waitingFor: undefined }) },
  render: function Render(args) {
    const start = sessionRecords.slice(0, 2);
    const live = useLiveFeed(args.session, start);
    return <SessionView {...args} session={live.session} records={live.records} snapshot={live.snapshot} now={live.now} />;
  },
};

/** Motion: the thread is scrolled up while records come. It stays where it is, and a pill
 *  counts what came; a press on it goes to the end. */
export const NewWhileScrolledUp: Story = {
  args: { session: makeSession({ ...sessionWaiting, status: "idle", pending: undefined, waitingFor: undefined }) },
  render: function Render(args) {
    const live = useLiveFeed(args.session, sessionRecords);
    const box = useRef<HTMLDivElement>(null);
    useEffect(() => {
      const t = window.setTimeout(() => box.current?.querySelector("[data-transcript]")?.scrollTo({ top: 0 }), 300);
      return () => window.clearTimeout(t);
    }, [live.snapshot]);
    return (
      <div ref={box} className="contents">
        <SessionView {...args} session={live.session} records={live.records} snapshot={live.snapshot} now={live.now} />
      </div>
    );
  },
};

/** Motion: a message sent to a session at work waits at the end of the thread for the session
 *  to read it. The turn goes on: each record comes in above the message while the thread
 *  glides up to make room, and the message stays where it is. */
export const QueuedBehindTurn: Story = {
  render: function Render(args) {
    const start = sessionRecords.slice(0, 4);
    const steps = useRef(liveFeed().flatMap((step) => (step.rec && step.rec.k !== "user" ? [step.rec] : [])));
    const [records, setRecords] = useState(start);
    const [snapshot, setSnapshot] = useState(1);
    const [sent] = useState(() => [makeSent({ text: "When this turn is done, run the e2e suite too.", at: sessionsNow, via: "socket" })]);
    useTicker(1_100, (i) => {
      const n = i % (steps.current.length + 1);
      if (n === steps.current.length) {
        // From the top, as a new snapshot: drawn with no motion
        setRecords(start);
        setSnapshot((s) => s + 1);
        return;
      }
      setRecords((r) => [...r, steps.current[n]]);
    });
    return <SessionView {...args} records={records} snapshot={snapshot} sent={sent} />;
  },
};

const LANDING_TEXT = "Also keep the hash when the link opens in a new tab.";

/** Motion: a send, played. The text is typed, Send sinks and its arrow goes out, the message
 *  lifts out of the field and lands at the end of the thread as green glass ("Sending…", then
 *  how it went in). When its record arrives it takes the message's place with "Delivered", and
 *  the agent's answer comes in word by word. */
export const SendAndLand: Story = {
  render: function Render(args) {
    const start = sessionRecords.slice(0, 11);
    const box = useRef<HTMLDivElement>(null);
    const [input, setInput] = useState("");
    const [records, setRecords] = useState(start);
    const [sent, setSent] = useState<SentMessage[]>([]);
    const [snapshot, setSnapshot] = useState(1);
    const timers = useRef<number[]>([]);
    const later = (ms: number, f: () => void) => timers.current.push(window.setTimeout(f, ms));
    useEffect(() => () => timers.current.forEach((t) => window.clearTimeout(t)), []);
    // One run every 7 s: type, send, the record, the answer
    useTicker(
      7_000,
      () => {
        setRecords(start);
        setSent([]);
        setSnapshot((s) => s + 1);
        [...LANDING_TEXT].forEach((_, i) => later(i * 22, () => setInput(LANDING_TEXT.slice(0, i + 1))));
        later(LANDING_TEXT.length * 22 + 500, () => box.current?.querySelector<HTMLFormElement>("form[data-composer]")?.requestSubmit());
      },
      600,
    );
    const send = (priority: SendPriority) => {
      const text = input.trim();
      const id = `sent-${Date.now()}`;
      setInput("");
      setSent((s) => [...s, makeSent({ id, text, priority, at: sessionsNow, sending: true, via: undefined })]);
      later(450, () => setSent((s) => s.map((m) => (m.id === id ? { ...m, sending: false, via: "socket" } : m))));
      later(1_700, () => setRecords((r) => [...r, makeRec({ k: "user", op: true, t: nowS + 2, x: text })]));
      later(2_600, () =>
        setRecords((r) => [
          ...r,
          makeRec({ t: nowS + 4, x: "Good catch. A new tab loses `location.hash` too, so I will carry it in the `next` parameter and add a case to the test." }),
        ]),
      );
      args.onSend(priority);
    };
    return (
      <div ref={box} className="contents">
        <SessionView
          {...args}
          records={records}
          sent={sent}
          snapshot={snapshot}
          input={input}
          onInputChange={setInput}
          sending={sent.some((m) => m.sending) ? "next" : null}
          onSend={send}
        />
      </div>
    );
  },
};

/** Motion: "Interrupt and send" acts only after a 600 ms press. Played: a short press lets go
 *  and the ring goes back, then a full press fills the ring and sends. Press and hold it
 *  yourself too (Space or Enter held works the same). */
export const HoldToInterrupt: Story = {
  args: { input: "Stop and run the whole suite first." },
  render: function Render(args) {
    const box = useRef<HTMLDivElement>(null);
    const [input, setInput] = useState(args.input);
    const [sent, setSent] = useState<SentMessage[]>([]);
    const press = (type: "pointerdown" | "pointerup") => {
      const button = [...(box.current?.querySelectorAll("button") ?? [])].find((b) => b.textContent?.includes("Interrupt and send"));
      button?.dispatchEvent(new PointerEvent(type, { bubbles: true, button: 0, pointerId: 1, isPrimary: true }));
    };
    const timers = useRef<number[]>([]);
    useEffect(() => () => timers.current.forEach((t) => window.clearTimeout(t)), []);
    useTicker(
      4_200,
      () => {
        setInput(args.input);
        setSent([]);
        const at = (ms: number, f: () => void) => timers.current.push(window.setTimeout(f, ms));
        at(0, () => press("pointerdown"));
        at(330, () => press("pointerup"));
        at(1_300, () => press("pointerdown"));
        at(2_100, () => press("pointerup"));
      },
      700,
    );
    return (
      <div ref={box} className="contents">
        <SessionView
          {...args}
          input={input}
          onInputChange={setInput}
          sent={sent}
          onSend={(priority) => {
            setSent([makeSent({ id: `sent-${Date.now()}`, text: input.trim(), priority, at: sessionsNow, via: "socket" })]);
            setInput("");
            args.onSend(priority);
          }}
        />
      </div>
    );
  },
};

/** The composer wired to local state: a send flies into the thread and its record takes its
 *  place, then the agent's answer comes. Hold "Interrupt and send" to send with `now`. Full
 *  flips. */
export const Interactive: Story = {
  args: { session: sessionWaiting },
  render: function Render(args) {
    const [input, setInput] = useState("");
    const [sent, setSent] = useState<SentMessage[]>([]);
    const [records, setRecords] = useState(args.records);
    const [full, setFull] = useState(false);
    const timers = useRef<number[]>([]);
    useEffect(() => () => timers.current.forEach((t) => window.clearTimeout(t)), []);
    const send = (priority: SendPriority) => {
      const text = input.trim();
      const id = `sent-${Date.now()}`;
      setInput("");
      setSent((s) => [...s, makeSent({ id, text, priority, at: sessionsNow, sending: true, via: undefined })]);
      const at = (ms: number, f: () => void) => timers.current.push(window.setTimeout(f, ms));
      at(400, () => setSent((s) => s.map((m) => (m.id === id ? { ...m, sending: false, via: "tmux" } : m))));
      at(1_200, () => setRecords((r) => [...r, makeRec({ k: "user", op: true, t: nowS + 2 + r.length, x: text })]));
      at(2_000, () => setRecords((r) => [...r, makeRec({ t: nowS + 3 + r.length, x: `On it: ${text}` })]));
      args.onSend(priority);
    };
    return (
      <SessionView
        {...args}
        records={records}
        sent={sent}
        input={input}
        onInputChange={setInput}
        full={full}
        onFullChange={setFull}
        sending={sent.some((m) => m.sending) ? "next" : null}
        onSend={send}
      />
    );
  },
};
