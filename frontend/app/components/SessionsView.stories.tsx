import type { Meta, StoryObj } from "@storybook/react-vite";
import { useEffect, useRef, useState } from "react";
import { fn } from "storybook/test";

import { inTabFrame } from "~/desk/control/__fixtures__/frame";
import { type AgentSession, type Rec, type SendPriority, type SentMessage, type SessionStatus, sortSessions } from "~/lib/sessions";

import { inPane } from "./__fixtures__/pane";
import {
  makeRec,
  sessionBusy,
  sessionCodexIdle,
  sessionRecords,
  sessionsList,
  sessionsNow,
  sessionUnknown,
  sessionWaiting,
  useTicker,
} from "./__fixtures__/sessions";
import { Slide } from "./Motion";
import { type SessionsListPlace, SessionsView } from "./SessionsView";
import { SessionView } from "./SessionView";

const meta = {
  title: "Clone/Components/SessionsView",
  component: SessionsView,
  decorators: [inPane, inTabFrame],
  parameters: { layout: "centered" },
  args: {
    sessions: sessionsList,
    error: null,
    archived: false,
    now: sessionsNow,
    onOpen: fn(),
  },
} satisfies Meta<typeof SessionsView>;

export default meta;
type Story = StoryObj<typeof meta>;

/** A clone with five sessions: one waiting on a permission prompt, one working, an idle Codex,
 *  Cursor's read-only agent, and a VS Code session with no status reading. */
export const Populated: Story = {};

/** The first list has not arrived. */
export const Loading: Story = { args: { sessions: null } };

/** The clone runs no agent session. */
export const Empty: Story = { args: { sessions: [] } };

/** An archived clone runs nothing, so the list is not asked for. */
export const Archived: Story = { args: { sessions: null, archived: true } };

/** A poll failed. The list from the last good one stays under the error. */
export const WithError: Story = {
  args: { error: "clone 'pega-we-142' is not running" },
};

/** The first poll failed: only the error. */
export const ErrorNoList: Story = {
  args: { sessions: null, error: "unknown clone 'pega-we-142'" },
};

/** The wide control panel's side panel: wider, flat on the columns' blur. */
export const Wide: Story = { parameters: { frameWidth: 460 } };

/** The status changes this story plays, in turn: after the eighth, each session is back where
 *  it started. */
const REORDER: [string, SessionStatus][] = [
  [sessionCodexIdle.id, "busy"],
  [sessionUnknown.id, "busy"],
  [sessionBusy.id, "waiting"],
  [sessionWaiting.id, "idle"],
  [sessionCodexIdle.id, "idle"],
  [sessionUnknown.id, "unknown"],
  [sessionBusy.id, "busy"],
  [sessionWaiting.id, "waiting"],
];

/** Motion: statuses change every 2 s, as the poll brings them. Each change reorders the list
 *  (busy and waiting first, the newest change first), and the rows glide to their places; the
 *  row that changed washes once in its new color and its dot pops. A busy row's line sweeps. */
export const LiveReorder: Story = {
  render: function Render(args) {
    const [list, setList] = useState<AgentSession[]>(sessionsList);
    const [now, setNow] = useState(sessionsNow);
    useTicker(2_000, (i) => {
      const [id, status] = REORDER[i % REORDER.length];
      const at = sessionsNow + (i + 1) * 2_000;
      setNow(at + 1_000);
      setList((l) =>
        sortSessions(
          l.map((s) =>
            s.id !== id
              ? s
              : {
                  ...s,
                  status,
                  since: status === "unknown" ? undefined : at,
                  waitingFor: status === "waiting" ? "permission prompt" : undefined,
                  pending: status === "waiting" ? { tool: "Bash", input: "git push origin HEAD" } : undefined,
                  tool: status === "busy" ? { name: "Bash", input: "bun test", runningForSeconds: 1 } : undefined,
                },
          ),
        ),
      );
    });
    return <SessionsView {...args} sessions={list} now={now} />;
  },
};

/** Motion: the first list arrives (every 3 s, played again): the rows come in one after
 *  another. */
export const FirstLoad: Story = {
  render: function Render(args) {
    const [run, setRun] = useState(0);
    const [list, setList] = useState<AgentSession[] | null>(null);
    useTicker(3_000, () => {
      setList(null);
      setRun((r) => r + 1);
    });
    useEffect(() => {
      const t = window.setTimeout(() => setList(sessionsList), 700);
      return () => window.clearTimeout(t);
    }, [run]);
    return <SessionsView key={run} {...args} sessions={list} />;
  },
};

/** The list and a session, wired to local state: a row opens its transcript (it slides in
 *  from the right), a message lands as sent and the agent answers after a beat, Back slides the
 *  list back in. */
export const Interactive: Story = {
  render: function Render(args) {
    const [openId, setOpenId] = useState<string | null>(null);
    const [place, setPlace] = useState<SessionsListPlace | null>(null);
    const [records, setRecords] = useState<Rec[]>(sessionRecords);
    const [sent, setSent] = useState<SentMessage[]>([]);
    const [input, setInput] = useState("");
    const [full, setFull] = useState(false);
    const moved = useRef(false);
    const timers = useRef<ReturnType<typeof setTimeout>[]>([]);
    useEffect(() => () => timers.current.forEach(clearTimeout), []);
    const session = args.sessions?.find((s) => s.id === openId) ?? null;

    if (!session) {
      return (
        <Slide key="list" from="left" appear={moved.current}>
          <SessionsView
            {...args}
            back={place}
            onOpen={(id, at) => {
              args.onOpen(id, at);
              moved.current = true;
              setPlace(at);
              setOpenId(id);
            }}
          />
        </Slide>
      );
    }
    const send = (priority: SendPriority) => {
      const text = input.trim();
      const id = `sent-${Date.now()}`;
      setInput("");
      setSent((s) => [...s, { id, text, at: sessionsNow, priority, sending: true }]);
      timers.current.push(
        setTimeout(() => {
          setSent((s) => s.map((m) => (m.id === id ? { ...m, sending: false, via: session.send ?? undefined } : m)));
        }, 500),
        setTimeout(() => {
          setRecords((r) => [...r, makeRec({ k: "user", op: true, t: Math.floor(sessionsNow / 1000) + 2, x: text })]);
        }, 1_200),
        setTimeout(() => {
          setRecords((r) => [...r, makeRec({ t: Math.floor(sessionsNow / 1000) + 5, x: "Got it. Checking the hash as well." })]);
        }, 2_000),
      );
    };
    return (
      <Slide key={`session:${session.id}`} from="right" appear>
        <SessionView
          session={session}
          records={session.id === sessionCodexIdle.id ? [] : records}
          sent={sent}
          full={full}
          onFullChange={setFull}
          input={input}
          onInputChange={setInput}
          sending={sent.some((m) => m.sending) ? "next" : null}
          onSend={send}
          onKey={fn()}
          onBack={() => {
            moved.current = true;
            setOpenId(null);
          }}
          autoFocus
          now={args.now}
          locale="en-GB"
        />
      </Slide>
    );
  },
};
