// The resets dialog, network half: it reads the account's resets from the provider (through
// the server), asks the operator before a use, sends the use, and reads the list again. The
// account's new numbers come back on the next state frame, as the server puts them on screen
// at once. The markup is ResetsModalView.
import { useCallback, useEffect, useState } from "react";

import { ask } from "~/components/ConfirmLayer";
import { ResetsModalView } from "~/components/ResetsModalView";
import { applyReset, listResets } from "~/lib/api";
import type { ClaudeUsage } from "~/lib/types";
import type { UsageReset } from "~/lib/wire/UsageReset";

/** The provider's answer to a use, in words. */
function resultText(ok: boolean, result: string, reason: string | null): string {
  if (ok) return "Done: the limit was reset.";
  const why = reason ? ` (${reason.replace(/_/g, " ")})` : "";
  switch (result) {
    case "not_limited":
    case "nothingToReset":
      return `Not used: the account is not at its limit${why}.`;
    case "already_used":
    case "alreadyRedeemed":
      return `Not used: this reset was already used${why}.`;
    case "noCredit":
      return "Not used: no reset credit is left.";
    case "cooldown":
      return `Not used: wait for the cooldown to end${why}.`;
    default:
      return `Not used: the provider said "${result}"${why}.`;
  }
}

export function ResetsModalContainer({
  account,
  now,
  onClose,
}: {
  /** The account whose resets to show. */
  account: ClaudeUsage;
  now: number | null;
  onClose: () => void;
}) {
  const provider = account.provider === "codex" ? "codex" : "claude";
  const [resets, setResets] = useState<UsageReset[] | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [result, setResult] = useState<{ ok: boolean; text: string } | null>(null);
  const [pending, setPending] = useState<string | null>(null);

  const load = useCallback(
    () =>
      listResets(provider, account.email)
        .then((r) => {
          setResets(r.resets);
          setError(null);
        })
        .catch((e: Error) => setError(e.message)),
    [provider, account.email],
  );

  useEffect(() => {
    void load();
  }, [load]);

  const use = async (r: UsageReset) => {
    const scope = r.scope === "fable" ? "the Fable limit" : "the all-models limit";
    const yes = await ask({
      title: `Use "${r.label}"?`,
      body: `This uses one reset on ${account.email} and clears ${scope}. A used reset does not come back.`,
      ok: "Use reset",
    });
    if (!yes) return;
    setPending(r.id);
    setResult(null);
    try {
      const reply = await applyReset(provider, account.email, r.id);
      setResult({ ok: reply.ok, text: resultText(reply.ok, reply.result, reply.reason) });
      setError(null);
    } catch (e) {
      setError((e as Error).message);
    } finally {
      setPending(null);
      void load();
    }
  };

  return (
    <ResetsModalView
      account={account}
      resets={resets}
      error={error}
      result={result}
      pending={pending}
      now={now}
      onUse={(r) => void use(r)}
      onClose={onClose}
    />
  );
}
