// Shared types for the control plane.
//
// In-progress clones are kept OUT of `hosts` until they are fully provisioned, so the
// screen never tries to show a half-built container.

import type { BoardColumn } from "~/lib/wire/BoardColumn";
import type { ClientLayout } from "~/lib/wire/ClientLayout";
import type { CloneGroup } from "~/lib/wire/CloneGroup";
import type { CloneTokens } from "~/lib/wire/CloneTokens";
import type { OperationKind } from "~/lib/wire/OperationKind";

export interface Clone {
 /** Stable id; equals the Docker container name for a managed clone. */
 id: string;
 /** The container name (== `id`) for a managed clone; display-only. */
 host: string;
 /**
  * True for a managed clone: a Docker container whose *name equals this clone's
  * id* backs it (no container id is stored anywhere). False/absent is a plain
  * unmanaged row (deletable in the UI). Old `state.json` rows carrying the
  * retired `ctid`/`container` keys load unmanaged — serde drops the stale keys.
  */
 managed?: boolean;
 /** True for a retained managed clone that is intentionally stopped. Unlike `offline`,
  *  this is an operator-controlled state and the clone can be started again. */
 archived?: boolean;
 /** The preset image tag this clone was built from (`rmng-p-<hash>`), or its fork source. */
 source?: string;
 /** Email of the imported Claude account whose access token the server has installed into
  *  this clone's `~/.claude/.credentials.json`. Absent when no account is assigned. */
 claudeAccountEmail?: string;
 /** Name of the Claude account pool this clone is balanced within (sticky — it moves only
  *  when its account exhausts). Absent when pinned to one fixed account. */
 claudeGroup?: string;
 /** The operator's Claude selection verbatim: `auto` or an email (a pin; also inside a
  *  pool), or a legacy `group:<pool>`. Distinguishes an auto-managed clone from a pinned
  *  one — `claudeAccountEmail` alone cannot tell those apart. `~/lib/accountBinding` reads
  *  it with the fields around it. */
 claudeSelection?: string;
 /** The Codex twins of the three above. Independent — a clone can hold both providers. */
 codexAccountEmail?: string;
 codexGroup?: string;
 codexSelection?: string;
 /** Name of the single account pool this clone draws both providers' accounts from.
  *  Absent means no pool: `auto` sides rotate fleet-wide. */
 group?: string;
 /** Linear workspace name this clone's ticket belongs to (selects the card color). */
 linearWorkspace?: string;
 /** Linear ticket identifier, e.g. "WE-142". */
 linearTicket?: string;
 /** Full Linear ticket URL. */
 linearTicketUrl?: string;
 /** Linear's suggested git branch for the ticket. */
 linearBranch?: string;
 /** Ticket title — shown as the card's display name (falls back to `id`). */
 displayName?: string;
 /** The operator renamed it: `displayName` is their name, shown over the ticket's title
  *  (`~/lib/cloneTitle.ts`). */
 named?: boolean;
 /** First Linear label on the ticket, if any. */
 linearLabel?: string;
 /**
  * Server-owned lifecycle state: Docker supplies liveness and passive proxy token activity
  * distinguishes working from idle.
  */
 monitorState?: "working" | "idle" | "offline";
 /** Set when the activity judge could not be reached and the files could not settle this
  *  clone on their own. `monitorState` reads `idle` alongside it — which is what every client
  *  showed in that situation before this existed — so this is what lets the UI say "no
  *  reading" rather than assert the agent stopped. A flagged clone may well be working. */
 activityUnknown?: boolean;
 /** Set when an unselected clone transitions from working to idle/offline. */
 unread?: boolean;
 /** Headless clone: no desktop (display + capture units disabled at create). Selecting it
  *  shows its tmux sessions as terminal tabs instead of a video stream. Same template as a regular clone. */
 headless?: boolean;
 /** Parent clone id when this is a sub clone (one level deep only). Undefined/null = top-level.
  *  Cosmetic grouping in the clone list and `ps`; a sub clone is otherwise an ordinary managed clone. */
 parent?: string | null;
 /** Preset binding recorded at create/fork (server `preset_name`). Preselects the rebase
  *  dialog's target — rebase itself never changes this binding. */
 presetName?: string | null;
}

// The kind list is generated from the Rust `OperationKind` enum. Re-exported rather than
// re-typed here, so the hand-maintained `Operation` below can never list a different set
// of kinds than the server can file.
export type { OperationKind };
export type OperationStatus = "running" | "done" | "error";

export interface Operation {
 id: string;
 kind: OperationKind;
 /**
  * What the op acts on: clone id (clone/delete) or image name (pull/prebuild).
  */
 target: string;
 /** The preset image tag a create built from, or the fork's source clone id. Omitted
  *  entirely when absent (the wire type skips a `None`), so accept both. */
 source?: string | null;
 status: OperationStatus;
 /** Current step key (maps to a coarse percentage in the UI). */
 step: string;
 /** 0–100. */
 pct: number;
 message: string;
 /** Rolling log lines for the operation. */
 log: string[];
 startedAt: number;
 finishedAt?: number;
}

// --- Claude account usage (display-only) ---
//
// A non-secret per-account view derived by the usage poller and broadcast in
// `ControlState`. The OAuth tokens themselves live ONLY in the server-side
// secret store (data/claude-accounts.json) and never enter this struct, so they
// never ride the SSE frame to the web UI.

export interface ClaudeUsageWindow {
 /** 0–100 utilization percent for the rolling window. */
 pct: number;
 /** ISO timestamp when the window resets, or null if unknown. */
 resetsAt: string | null;
}

export interface ClaudeSpend {
 /** Extra-usage credits spent this period, in cents. */
 usedCents: number;
 /** Monthly extra-usage limit in cents, or null if uncapped. */
 limitCents: number | null;
 /** 0–100 of the monthly limit. */
 pct: number;
 currency: string;
 resetsAt: string | null;
}

export interface ClaudeUsage {
 /** Stable account id: claude `${email}|${organizationUuid}`, codex `codex:<id>`. */
 id: string;
 email: string;
 /** Which provider this account belongs to (default treated as "claude"). */
 provider?: "claude" | "codex";
 /** True for the account claude-swap had active at import time. */
 active: boolean;
 /** True if this account can be picked when creating a clone — every imported
  *  Claude account (the server owns its token lifecycle). Codex accounts never. */
 assignable?: boolean;
 /** Set only when usage has NEVER been successfully fetched (no data to show). */
 error?: string;
 /** True when showing last-known-good data because the latest refresh failed
  *  (e.g. a transient 429). The window values are real but `lastUpdated` old. */
 stale?: boolean;
 /** ms epoch of the last SUCCESSFUL refresh (not the last attempt). */
 lastUpdated: number;
 fiveHour?: ClaudeUsageWindow;
 sevenDay?: ClaudeUsageWindow;
 /** Claude only: the model-scoped weekly (7d) limit for the Fable model family.
  *  Display-only — it never affects account rotation. Absent for Codex accounts and
  *  when the account has no such scoped limit. */
 fable?: ClaudeUsageWindow;
 spend?: ClaudeSpend;
 /** Usage resets left on the account that clear the all-models limit: Codex's banked reset
  *  credits, or the resets on a Claude account's grants that clear its weekly window (absent
  *  while it holds no such grant). Absent/null when usage is unavailable. Wire type is
  *  `bigint | null` — callers must `Number(...)` it before numeric comparison. */
 resetCredits?: bigint | null;
 /** Claude only: the resets left on its grants that clear only the Fable limit (absent with
  *  no such grant). They do not free an account at its all-models cap. */
 fableResetCredits?: bigint | null;
 /** Claude only: one line per reset grant (what it clears, how many are left, until when),
  *  for the count's tooltip. */
 resetDetail?: string | null;
}

export interface ControlState {
 selected: string | null;
 hosts: Clone[];
 operations: Operation[];
 /** Per-account usage view (no tokens). Despite the name it carries BOTH providers' rows,
  *  tagged by `ClaudeUsage.provider`. Refreshed by the two account pollers. */
 claudeAccounts: ClaudeUsage[];
 /** The monitor layout in force: the last one a client sent (`~/lib/clientLayout.ts`); null
  *  until one did. */
 layout?: ClientLayout | null;
 /** The single configured account-pool list, mirrored from config over the live
  *  state — the usage list groups by this, so pool edits regroup the live
  *  accounts on the next frame with no page reload. */
 groups: CloneGroup[];
 /** All-time per-clone token totals, keyed by clone id. Persisted server-side (the agent
  *  logs it is derived from get pruned), so it arrives with the ordinary state snapshot
  *  rather than on a volatile bus like `stats`. */
 cloneTokens: Record<string, CloneTokens>;
 /** The board's columns, left to right. Empty until the operator makes one. */
 boardColumns: BoardColumn[];
 /** The operator's own arrangement of the ticket column, top to bottom, stored server-side
  *  so it survives a reload. Ids are lowercased, which is how `orderTickets` compares them;
  *  an id whose ticket is gone is ignored rather than pruned. */
 ticketOrder: string[];
 /** Clones the operator has silenced. Purely a notification filter: a muted clone runs and
  *  flags itself unread exactly as before, and only its desktop notification is suppressed.
  *  A mute covers the clone's sub clones, which `isMuted` resolves at the point of use. */
 mutedClones: string[];
}

export function emptyState(): ControlState {
 return {
  selected: null,
  hosts: [],
  operations: [],
  claudeAccounts: [],
  layout: null,
  groups: [],
  cloneTokens: {},
  boardColumns: [],
  ticketOrder: [],
  mutedClones: [],
 };
}

// --- per-clone chat (stored separately at data/chats/<id>.json, not in state) ---

export interface ChatMessage {
 id: string;
 role: "user" | "assistant";
 text: string;
 ts: number;
}
