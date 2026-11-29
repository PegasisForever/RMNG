import type { Meta, StoryObj } from "@storybook/react-vite";
import { useState } from "react";
import { fn } from "storybook/test";

import { chatLocale, chatMessages, chatNow } from "~/components/__fixtures__/chat";
import { cloneIdle, cloneWorking } from "~/components/__fixtures__/clones";
import { sessionsList, sessionsNow, useTicker } from "~/components/__fixtures__/sessions";
import { ChatView } from "~/components/ChatView";
import { SessionsView } from "~/components/SessionsView";

import { inTabFrame } from "./__fixtures__/frame";
import { type AssistantMode, NotesView } from "./NotesView";

const meta = {
  title: "Desk/Control panel/NotesView",
  component: NotesView,
  decorators: [inTabFrame],
  parameters: { layout: "centered" },
  args: {
    clone: cloneWorking,
    pane: "notes",
    notesLabel: "Notes",
    notes: (
      <div className="space-y-2 px-4 text-sm text-neutral-700 dark:text-neutral-300">
        <p>The notes editor goes here (it loads in the browser only).</p>
        <p>Plan: normalize the sidebar CPU to a percent of the allowance.</p>
      </div>
    ),
    chat: null,
  },
} satisfies Meta<typeof NotesView>;

export default meta;
type Story = StoryObj<typeof meta>;

/** The clone's notes. */
export const Notes: Story = {};

const chatPane = (
  <ChatView
    messages={chatMessages}
    input=""
    onInputChange={fn()}
    scheduleAt=""
    onScheduleAtChange={fn()}
    onSend={fn()}
    onSchedule={fn()}
    onStop={fn()}
    onCancelScheduled={fn()}
    now={chatNow}
    locale={chatLocale}
  />
);

/** The assistant chat, under the switch to the clone's agent sessions. */
export const Assistant: Story = {
  args: { pane: "chat", chat: chatPane, assistantMode: "assistant", onAssistantMode: fn() },
};

/** The switch on Sessions: the agent sessions running in the clone. */
export const Sessions: Story = {
  args: {
    pane: "chat",
    chat: chatPane,
    sessions: <SessionsView sessions={sessionsList} now={sessionsNow} onOpen={fn()} />,
    assistantMode: "sessions",
    onAssistantMode: fn(),
  },
};

/** Two of the clone's sessions wait on the operator: a count on Sessions, seen from the
 *  assistant's side. */
export const SessionsWaiting: Story = {
  args: { ...Sessions.args, assistantMode: "assistant", sessionsWaiting: 2 },
};

/** The switch wired to local state: the lit piece slides to the side that is on, and the
 *  panes slide with it. */
export const AssistantSwitching: Story = {
  args: { ...Sessions.args, assistantMode: "assistant" },
  render: function Render(args) {
    const [mode, setMode] = useState(args.assistantMode ?? "assistant");
    return <NotesView {...args} assistantMode={mode} onAssistantMode={setMode} />;
  },
};

/** Motion: the switch flips every 1.8 s by itself, and the waiting count on Sessions comes,
 *  grows and goes (it pops in on each change). */
export const SwitchMotion: Story = {
  args: { ...Sessions.args, assistantMode: "assistant" },
  render: function Render(args) {
    const [i, setI] = useState(0);
    useTicker(1_800, () => setI((n) => n + 1));
    const mode: AssistantMode = i % 2 ? "sessions" : "assistant";
    return <NotesView {...args} assistantMode={mode} onAssistantMode={fn()} sessionsWaiting={[0, 1, 2, 2][i % 4]} />;
  },
};

/** The assistant chat alone, where there is no switch. */
export const AssistantNoSwitch: Story = { args: { pane: "chat", chat: chatPane } };

/** An archived clone's notes, opened from Clones: the way back to the clone on the screen. */
export const ArchivedClone: Story = {
  args: { clone: { ...cloneIdle, archived: true }, onBackToScreen: fn() },
};

/** No clone is selected. */
export const NoClone: Story = { args: { clone: null } };
