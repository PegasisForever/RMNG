// Usage resets as `GET /api/{claude,codex}/resets` lists them. Builders, so no two stories share
// one array.
import type { UsageReset } from "~/lib/wire/UsageReset";

/** A reset with every field set; override what the story is about. */
export function makeReset(overrides: Partial<UsageReset> = {}): UsageReset {
  return {
    id: "full-reset-2607",
    label: "One full limit reset (July 2026)",
    scope: "all",
    left: 1n,
    total: 1n,
    endsAt: "2026-07-30T22:00:00+00:00",
    clears: ["seven_day", "seven_day_overage_included"],
    usableNow: true,
    unavailableReason: null,
    ...overrides,
  };
}

/** A Claude account's grants as Anthropic sent them on 2026-12-08: the monthly full reset,
 *  spent, and the launch Fable reset, usable. */
export function makeClaudeResets(): UsageReset[] {
  return [
    makeReset({ left: 0n, usableNow: false, unavailableReason: "none_left" }),
    makeReset({
      id: "launch-2610-fable",
      label: "New model launch: one Fable reset for Max, Team Premium and Enterprise Premium",
      scope: "fable",
      endsAt: "2026-10-09T07:59:00+00:00",
      clears: ["seven_day_overage_included"],
    }),
  ];
}

/** A Codex account's reset credits: one entry, not usable while the account is under its limit. */
export function makeCodexResets(): UsageReset[] {
  return [
    makeReset({
      id: "credit",
      label: "Rate-limit reset credit",
      total: null,
      endsAt: null,
      clears: ["seven_day"],
      usableNow: false,
      unavailableReason: "not_applicable",
    }),
  ];
}
