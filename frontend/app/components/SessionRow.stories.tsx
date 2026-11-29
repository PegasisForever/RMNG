import type { Meta, StoryObj } from "@storybook/react-vite";
import { useState } from "react";
import { fn } from "storybook/test";

import { inTabFrame } from "~/desk/control/__fixtures__/frame";
import { CARD_LIST } from "~/desk/control/ui";
import type { SessionStatus } from "~/lib/sessions";

import {
  makeSession,
  sessionBusy,
  sessionCodexIdle,
  sessionCursor,
  sessionsNow,
  sessionUnknown,
  sessionWaiting,
  useTicker,
} from "./__fixtures__/sessions";
import { SessionRow } from "./SessionsView";

const meta = {
  title: "Clone/Components/SessionRow",
  component: SessionRow,
  decorators: [inTabFrame],
  parameters: { layout: "centered" },
  args: { session: sessionBusy, now: sessionsNow, onOpen: fn() },
  render: (args) => (
    <ul className={`${CARD_LIST} pt-1.5`}>
      <SessionRow {...args} />
    </ul>
  ),
} satisfies Meta<typeof SessionRow>;

export default meta;
type Story = StoryObj<typeof meta>;

/** Working: the blue dot, the tool in flight and how long it has run. */
export const Working: Story = {};

/** Waiting on a permission prompt: amber, with the call it asks about. */
export const Waiting: Story = { args: { session: sessionWaiting } };

/** Codex, idle: the ChatGPT mark. */
export const CodexIdle: Story = { args: { session: sessionCodexIdle } };

/** Cursor's own agent: a pointer for its mark, the lock of a read-only session, no title, so
 *  the start of its id. */
export const CursorReadOnly: Story = { args: { session: sessionCursor } };

/** No status reading: the hollow ring. */
export const NoReading: Story = { args: { session: sessionUnknown } };

/** A long title and a long last message: the title is cut, the message is two lines. */
export const LongText: Story = {
  args: {
    session: makeSession({
      title: "Normalize the sidebar CPU figure to a percent of the clone's allowance and show it on the card",
      lastSaid:
        "I changed the sidebar to divide by the allowance from the clone's cgroup instead of the host's core count. The card now reads 42% for a clone using 1.7 of its 4 cores. The tests in format.test.ts cover the zero-allowance case. Next I will check the dark theme and the narrow layout before committing.",
    }),
  },
};

const CYCLE: SessionStatus[] = ["busy", "waiting", "idle", "unknown"];

/** Motion: the row's status changes every 1.6 s (working, waiting, idle, no reading). Each
 *  change washes the card once in the new color, from the dot outward, and pops the dot. The
 *  line under the title sweeps while it works; the waiting dot breathes. */
export const StatusChange: Story = {
  render: function Render(args) {
    const [i, setI] = useState(0);
    useTicker(1_600, () => setI((n) => n + 1));
    const status = CYCLE[i % CYCLE.length];
    const session = {
      ...args.session,
      status,
      since: status === "unknown" ? undefined : sessionsNow - 2_000,
      waitingFor: status === "waiting" ? "permission prompt" : undefined,
      pending: status === "waiting" ? { tool: "Bash", input: "rm -rf target/debug/incremental" } : undefined,
      tool: status === "busy" ? args.session.tool : undefined,
    };
    return (
      <ul className={`${CARD_LIST} pt-1.5`}>
        <SessionRow {...args} session={session} />
      </ul>
    );
  },
};
