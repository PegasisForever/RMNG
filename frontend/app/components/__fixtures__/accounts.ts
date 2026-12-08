// Per-account usage (display-only) and the pools accounts are drawn from.
//
// One flat list carries BOTH providers' rows, tagged by `provider`, which is the shape of
// `ControlState.claudeAccounts`. Account ids are per-provider, not pool-scoped.
//
// Everything here is a builder. There are no shared module-level lists: the pickers and the
// usage panel are handed these arrays as props and several of the components downstream copy
// them into state, so one array behind every story is how an edit in one story shows up in
// the next. Call the builder per story and the graphs stay separate.

import type { ClaudeUsage } from "~/lib/types";
import type { CloneGroup } from "~/lib/wire/CloneGroup";

/** An imported account with no usage windows yet, which is how one looks before the poller
 *  has reached it. The id is derived from provider and email the way the server derives it,
 *  so overriding either keeps the row internally consistent. */
export function makeUsage(overrides: Partial<ClaudeUsage> = {}): ClaudeUsage {
  const email = overrides.email ?? "alex@example.com";
  const provider = overrides.provider ?? "claude";
  return {
    id: `${provider}|${email}`,
    email,
    provider,
    active: true,
    assignable: true,
    lastUpdated: 1_700_000_000_000,
    ...overrides,
  };
}

const MINUTE = 60_000;
const HOUR = 60 * MINUTE;

/** The instant every account fixture is anchored to, and the one a story hands
 *  the usage view as its `now`.
 *
 *  The two have to be the same number. A reset instant only means something against the
 *  clock the bars are drawn with: pin the fixture and let the panel read the wall clock, and
 *  every window is months in the past by the time anyone opens the story, so every bar draws
 *  its pace marker at 100% with a "Reset …" tooltip. Pass this to both and the bars are
 *  reproducible on every machine and every day. */
export const accountsNow: number = Date.parse("2026-07-01T12:00:00Z");

/** Both providers' rows, freshly built.
 *
 *  `now` anchors the reset instants, and they are relative to it rather than fixed so that a
 *  caller can decide what "now" means. It is required, not defaulted: a default of
 *  `Date.now()` is exactly the drift this parameter exists to remove, and one that nobody
 *  passes removes nothing. Pass `accountsNow`, and give the panel the same value.
 *
 *  One window is deliberately left with `resetsAt: null`, because that is what every row
 *  looks like before the poller has filled it in: no marker and no tooltip. */
export function makeClaudeAccounts(now: number): ClaudeUsage[] {
  const at = (ms: number) => new Date(now + ms).toISOString();
  return [
    makeUsage({
      email: "alex@example.com",
      provider: "claude",
      fiveHour: { pct: 42, resetsAt: at(2 * HOUR + 15 * MINUTE) },
      sevenDay: { pct: 61, resetsAt: at(76 * HOUR) },
      fable: { pct: 8, resetsAt: at(76 * HOUR) },
      // A Claude account with reset grants: the all-models count, the Fable-only count, and one
      // tooltip line per grant.
      resetCredits: 1n,
      fableResetCredits: 1n,
      resetDetail:
        "One full limit reset (July 2026): 1 of 1 left, until 2026-07-30\nNew model launch: one Fable reset: 1 of 1 left, until 2026-10-09",
    }),
    makeUsage({
      email: "sam@example.com",
      provider: "claude",
      active: false,
      // Nearly through its 5h window and spending faster than uniform, so the fill sits just
      // past the pace marker.
      fiveHour: { pct: 88, resetsAt: at(40 * MINUTE) },
      sevenDay: { pct: 73, resetsAt: null },
    }),
    makeUsage({
      email: "alex@openai.com",
      provider: "codex",
      assignable: false,
      // Codex exposes only a weekly (7d) limit now: the 5h window was removed upstream.
      sevenDay: { pct: 40, resetsAt: at(120 * HOUR) },
      resetCredits: 3n,
    }),
  ];
}

/** A named pool of accounts. */
export function makeCloneGroup(overrides: Partial<CloneGroup> = {}): CloneGroup {
  return { name: "pooled", accounts: [{ email: "alex@example.com" }], ...overrides };
}

/** The configured Claude pools, freshly built, down to each pool's member array. */
/** The configured pools (one list, Claude and Codex members mixed), freshly built. */
export function makeGroups(): CloneGroup[] {
  return [
    makeCloneGroup({
      name: "pooled",
      accounts: [{ email: "alex@example.com" }, { email: "sam@example.com" }],
    }),
    makeCloneGroup({ name: "solo", accounts: [{ email: "alex@example.com" }] }),
    makeCloneGroup({
      name: "team",
      accounts: [
        { email: "alex@openai.com", provider: "codex" },
        { email: "sam@example.com" },
      ],
    }),
  ];
}
