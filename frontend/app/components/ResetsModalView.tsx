// The usage resets one account holds, and a button to use each one. It renders from props
// alone (no fetch, no POST), so every state it can be in is a story. ResetsModalContainer
// reads the list from the provider, asks before a use, and hands the results down.
//
// A Claude account holds one reset per grant. Some grants clear the all-models weekly limit
// (and Fable with it), and some clear only the Fable limit: the scope chip says which. A Codex
// account holds at most one, its pool of reset credits.
import { ModalShell } from "~/components/ModalShell";
import { BUTTON, DONE_BUTTON, ErrorLine, LINE, R_PIECE, TEXT, TEXT_2, TEXT_3 } from "~/desk/control/ui";
import { until } from "~/lib/format";
import type { ClaudeUsage } from "~/lib/types";
import type { UsageReset } from "~/lib/wire/UsageReset";

export interface ResetsModalViewProps {
  /** The account whose resets these are; its weekly numbers show at the top. */
  account: ClaudeUsage;
  /** Its resets; null while they load. */
  resets: UsageReset[] | null;
  /** The list could not be read, or a use could not be sent. */
  error: string | null;
  /** What the provider said to the last use. */
  result: { ok: boolean; text: string } | null;
  /** The id of the reset being used now; every Use button waits while one is. */
  pending: string | null;
  /** Wall-clock ms for "ends in"; null before the clock ticked. */
  now: number | null;
  onUse: (reset: UsageReset) => void;
  /** The dialog is finished: unmount it. */
  onClose: () => void;
}

/** Why a reset cannot be used now, in words. */
export function reasonText(reason: string): string {
  switch (reason) {
    case "none_left":
      return "None left";
    case "not_applicable":
      return "Not usable now";
    case "needs_limit":
      return "Only when the account is at its limit";
    case "cooldown":
      return "Waiting for a cooldown";
    case "paused":
      return "Paused";
    case "blocked_seven_day":
      return "Blocked by the weekly limit";
    case "unavailable":
      return "Not available now";
    default:
      return reason.replace(/_/g, " ");
  }
}

export function ResetsModalView({ account, resets, error, result, pending, now, onUse, onClose }: ResetsModalViewProps) {
  const codex = account.provider === "codex";
  const numbers = [
    account.sevenDay ? `Weekly ${Math.round(account.sevenDay.pct)}%` : null,
    account.fable ? `Fable ${Math.round(account.fable.pct)}%` : null,
  ].filter(Boolean);
  return (
    <ModalShell size="md" onExited={onClose}>
      {(close) => (
        <>
          <h3 className={`shrink-0 text-[15px] font-semibold tracking-tight ${TEXT}`}>Usage resets</h3>
          <p className={`mt-1 shrink-0 truncate text-xs ${TEXT_2}`}>
            {codex ? "ChatGPT" : "Claude"} · {account.email}
            {numbers.length ? ` · ${numbers.join(" · ")}` : ""}
          </p>

          <div className="mt-3 space-y-1.5">
            {resets === null && !error ? <p className={`text-xs ${TEXT_3}`}>Reading the resets…</p> : null}
            {resets !== null && resets.length === 0 ? (
              <p className={`text-xs ${TEXT_3}`}>This account has no usage resets.</p>
            ) : null}
            {resets?.map((r) => (
              <ResetRow key={r.id} r={r} now={now} pending={pending} onUse={onUse} />
            ))}
          </div>

          {result ? (
            <p
              role="status"
              className={`mt-3 text-xs ${result.ok ? "text-emerald-700 dark:text-emerald-400" : "text-rose-600 dark:text-rose-400"}`}
            >
              {result.text}
            </p>
          ) : null}
          {error ? (
            <div className={`mt-3 shrink-0 overflow-hidden ${R_PIECE}`}>
              <ErrorLine message={error} />
            </div>
          ) : null}

          <div className="mt-4 flex shrink-0 justify-end gap-2">
            <button type="button" onClick={() => close()} className={`${BUTTON} px-3 py-1.5 text-sm`}>
              Close
            </button>
          </div>
        </>
      )}
    </ModalShell>
  );
}

/** One reset: what it is, what it clears, how many are left, until when, and its Use button. */
function ResetRow({
  r,
  now,
  pending,
  onUse,
}: {
  r: UsageReset;
  now: number | null;
  pending: string | null;
  onUse: (reset: UsageReset) => void;
}) {
  const left = Number(r.left);
  const total = r.total == null ? null : Number(r.total);
  const ends = r.endsAt ? Date.parse(r.endsAt) : NaN;
  const endsText = Number.isNaN(ends)
    ? null
    : now != null && ends > now
      ? `ends in ${until(ends - now)}`
      : `until ${r.endsAt?.slice(0, 10)}`;
  const fable = r.scope === "fable";
  return (
    <div className={`flex items-center gap-2 ${R_PIECE} border ${LINE} px-2.5 py-2`}>
      <div className="min-w-0 flex-1">
        <div className="flex items-center gap-1.5">
          <span
            className={`shrink-0 rounded px-1 py-px text-[10px] font-medium ${
              fable
                ? "bg-violet-500/15 text-violet-700 dark:text-violet-300"
                : "bg-emerald-500/15 text-emerald-700 dark:text-emerald-300"
            }`}
          >
            {fable ? "Fable only" : "All models"}
          </span>
          <span className={`min-w-0 truncate text-xs font-medium ${TEXT}`} title={r.label}>
            {r.label}
          </span>
        </div>
        <p className={`mt-0.5 text-[11px] tabular-nums ${TEXT_2}`}>
          {total != null ? `${left} of ${total} left` : `${left} left`}
          {endsText ? ` · ${endsText}` : ""}
          {r.unavailableReason ? ` · ${reasonText(r.unavailableReason)}` : ""}
        </p>
        {r.clears.length ? (
          <p className={`mt-0.5 truncate font-mono text-[10px] ${TEXT_3}`} title={r.clears.join(", ")}>
            clears {r.clears.join(", ")}
          </p>
        ) : null}
      </div>
      <button
        type="button"
        disabled={!r.usableNow || pending !== null}
        onClick={() => onUse(r)}
        className={`${DONE_BUTTON} shrink-0 px-3 py-1 text-xs font-medium`}
      >
        {pending === r.id ? "Using…" : "Use"}
      </button>
    </div>
  );
}
