import type { Meta, StoryObj } from "@storybook/react-vite";
import { useState } from "react";
import { fn } from "storybook/test";

import { FakeDesktop } from "~/desk/__fixtures__/desktop";
import { ChangeAccountModalView } from "./ChangeAccountModalView";
import {
  accountsNow,
  makeClaudeAccounts,
  makeGroups,
} from "./__fixtures__/accounts";
import { makeCloneDualProvider, makeCloneWorking } from "./__fixtures__/clones";

/** The two lists the pickers take, split out of the flat both-provider list the way the page
 *  splits it. */
function makeAccountLists() {
  const accounts = makeClaudeAccounts(accountsNow);
  return {
    accounts: accounts.filter((a) => a.provider !== "codex"),
    codexAccounts: accounts.filter((a) => a.provider === "codex"),
    groups: makeGroups(),
  };
}

const meta = {
  title: "Clone/Components/ChangeAccountModalView",
  component: ChangeAccountModalView,
  parameters: { layout: "fullscreen" },
  // Over a clone's screen, as the dialog opens
  decorators: [
    (Story) => (
      <div className="relative h-screen w-screen overflow-hidden bg-black">
        <FakeDesktop />
        <Story />
      </div>
    ),
  ],
  args: {
    cloneName: makeCloneWorking().displayName ?? makeCloneWorking().id,
    ...makeAccountLists(),
    groupValue: null,
    claudeValue: "alex@example.com",
    codexValue: "auto",
    busy: false,
    error: null,
    onGroupChange: fn(),
    onClaudeValueChange: fn(),
    onCodexValueChange: fn(),
    onClose: fn(),
    onSubmit: fn(),
  },
} satisfies Meta<typeof ChangeAccountModalView>;

export default meta;
type Story = StoryObj<typeof meta>;

/** A clone pinned to one Claude account, with Codex configured on the rig — so both pickers
 *  show and the heading says "Accounts" rather than naming one provider. */
export const BothProviders: Story = { args: { ...makeAccountLists() } };

/** A clone bound to a pool instead of an account. The server keeps each side on one member
 *  until that member exhausts, then moves it to the least-used one of its own provider. */
export const BoundToPool: Story = {
  args: { ...makeAccountLists(), groupValue: "team", claudeValue: "auto", codexValue: "auto" },
};

/** No Codex accounts and no Codex pools configured. The second picker disappears and the
 *  heading narrows to the one provider this rig actually has. */
export const ClaudeOnly: Story = {
  args: { ...makeAccountLists(), codexAccounts: [], groups: [], codexValue: "auto" },
};

/** A clone holding both providers at once, which is what the sub-clone helpers usually look
 *  like. */
export const DualProvider: Story = {
  args: {
    ...makeAccountLists(),
    cloneName: makeCloneDualProvider().displayName ?? makeCloneDualProvider().id,
    claudeValue: "alex@example.com",
    codexValue: "auto",
    groupValue: "team",
  },
};

/** The swap is in flight. Apply holds its label and takes no second click. Close and Escape
 *  still close: the swap goes on, and the control panel says if it is refused. */
export const Applying: Story = {
  args: { ...makeAccountLists(), busy: true },
};

/** The swap was refused: "auto" in a pool whose accounts all have expired tokens. The
 *  dialog stays open and in view with the server's words in it, so the operator can pick
 *  again or cancel; nothing under it is left blocked by a dialog that faded out. */
export const Refused: Story = {
  args: {
    ...makeAccountLists(),
    groupValue: "team",
    claudeValue: "auto",
    codexValue: "auto",
    error: "no Claude account can take this clone: none is imported, or every one that could has a token that expired and cannot be refreshed",
  },
};

/** The dialog wired to local state: both pickers really change, and Apply locks for a beat
 *  the way the swap call does, then is refused, so the error shows in the dialog. Apply
 *  again to see it clear and come back. */
export const Interactive: Story = {
  args: { ...makeAccountLists() },
  render: function Render(args) {
    const [claudeValue, setClaudeValue] = useState(args.claudeValue);
    const [codexValue, setCodexValue] = useState(args.codexValue);
    const [groupValue, setGroupValue] = useState(args.groupValue);
    const [busy, setBusy] = useState(false);
    const [error, setError] = useState<string | null>(null);
    return (
      <ChangeAccountModalView
        {...args}
        groupValue={groupValue}
        claudeValue={claudeValue}
        codexValue={codexValue}
        busy={busy}
        error={error}
        onGroupChange={(next) => {
          setGroupValue(next);
          args.onGroupChange(next);
        }}
        onClaudeValueChange={(next) => {
          setClaudeValue(next);
          args.onClaudeValueChange(next);
        }}
        onCodexValueChange={(next) => {
          setCodexValue(next);
          args.onCodexValueChange(next);
        }}
        onSubmit={() => {
          setBusy(true);
          setError(null);
          args.onSubmit();
          window.setTimeout(() => {
            setBusy(false);
            setError(
              "no Claude account can take this clone: none is imported, or every one that could has a token that expired and cannot be refreshed",
            );
          }, 1200);
        }}
      />
    );
  },
};

/** More Claude accounts than the open list shows at once: the list scrolls (on a phone, with a
 *  finger, which picks nothing until the finger lifts without having moved). */
export const ManyAccounts: Story = {
  args: (() => {
    const lists = makeAccountLists();
    const base = lists.accounts[0];
    const accounts = Array.from({ length: 14 }, (_, i) => ({ ...base, email: `account${i + 1}@example.com` }));
    return { ...lists, accounts, claudeValue: "account1@example.com" };
  })(),
  render: function Render(args) {
    const [claudeValue, setClaudeValue] = useState(args.claudeValue);
    return (
      <ChangeAccountModalView
        {...args}
        claudeValue={claudeValue}
        onClaudeValueChange={(next) => {
          setClaudeValue(next);
          args.onClaudeValueChange(next);
        }}
      />
    );
  },
};
