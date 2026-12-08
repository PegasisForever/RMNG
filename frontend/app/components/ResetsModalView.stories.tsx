import type { Meta, StoryObj } from "@storybook/react-vite";
import { fn } from "storybook/test";

import { FakeDesktop } from "~/desk/__fixtures__/desktop";

import { accountsNow, makeClaudeAccounts } from "./__fixtures__/accounts";
import { makeClaudeResets, makeCodexResets } from "./__fixtures__/resets";
import { ResetsModalView } from "./ResetsModalView";

const claude = () => makeClaudeAccounts(accountsNow)[0];
const codex = () => makeClaudeAccounts(accountsNow)[2];

const meta = {
  title: "Desk/Control panel/ResetsModalView",
  component: ResetsModalView,
  parameters: { layout: "fullscreen" },
  // Over a clone's screen, as the dialog opens from the usage rail
  decorators: [
    (Story) => (
      <div className="relative h-screen w-screen overflow-hidden bg-black">
        <FakeDesktop />
        <Story />
      </div>
    ),
  ],
  args: {
    account: claude(),
    resets: makeClaudeResets(),
    error: null,
    result: null,
    pending: null,
    now: accountsNow,
    onUse: fn(),
    onClose: fn(),
  },
} satisfies Meta<typeof ResetsModalView>;

export default meta;
type Story = StoryObj<typeof meta>;

/** A Claude account: the monthly full reset is spent, the Fable-only one can be used. */
export const Default: Story = {};

/** The list is being read from the provider. */
export const Loading: Story = { args: { resets: null } };

/** An account with no reset grants. */
export const NoResets: Story = { args: { resets: [] } };

/** A use is on its way: every Use button waits. */
export const Using: Story = { args: { pending: "launch-2610-fable" } };

/** The provider reset the limit. */
export const Done: Story = { args: { result: { ok: true, text: "Done: the limit was reset." } } };

/** The provider refused the use. */
export const Refused: Story = {
  args: { result: { ok: false, text: "Not used: the account is not at its limit." } },
};

/** The provider could not be read. */
export const Failed: Story = {
  args: { resets: null, error: "refresh 400: invalid_grant (Refresh token expired)" },
};

/** A Codex account: one entry, its reset credits, not usable while under the limit. */
export const Codex: Story = { args: { account: codex(), resets: makeCodexResets() } };
