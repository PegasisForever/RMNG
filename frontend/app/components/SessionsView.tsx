// The Sessions pane's list: the agent sessions running in the clone (Claude Code, Codex,
// Cursor), one row each. A row has the agent's logo, the session's title, its status dot and
// word, the tool in flight or the call that waits on the operator, and the last thing the agent
// said. A press opens the session's transcript (`SessionView`).
//
// Motion (DESIGN.md, "Web app sessions view"): when a status change reorders the list, or a
// card grows or shrinks (it gains its tool line), the rows glide to their new places
// (`FlipList`); the row that changed washes once in its new state's color from its dot, and the
// dot pops. A busy row has a 1 px blue line under its title with a light that sweeps along it.
// A waiting dot breathes. The sweeps and the breaths keep the page's clock (`syncLoops`): they
// are in step, and a row that moves does not start its own over.
//
// Pure: SessionsContainer polls the list and hands it in. Flat content on the panel's glass
// (`~/desk/GLASS.md`): the rows are the board's cards.
import { Lock, MousePointer2 } from "lucide-react";
import { useLayoutEffect, useRef, useState } from "react";

import chatgptLogo from "~/assets/chatgpt.svg";
import claudeLogo from "~/assets/claude.svg";
import { NO_READING_DOT, STATUS_DOT } from "~/components/CloneStatus";
import { FlipList, SweepLine } from "~/components/Motion";
import { CARD_BOX, CARD_LIST, EmptyLine, ErrorLine, PRESS, TEXT, TEXT_2, TEXT_3 } from "~/desk/control/ui";
import { animate, EASE_OUT, reducedMotion, spring, SPRINGS, syncLoops } from "~/lib/motion";
import {
  AGENT_NAME,
  type AgentSession,
  readOnlyReason,
  type SessionAgent,
  type SessionStatus,
  sessionLabel,
  statusLine,
  statusWord,
  toolLine,
} from "~/lib/sessions";

/** Each status's dot: blue busy, amber waiting, grey idle, the hollow ring with no reading. */
export const SESSION_DOT: Record<SessionStatus, string> = {
  busy: STATUS_DOT.working.dot,
  shell: STATUS_DOT.working.dot,
  waiting: "bg-amber-500",
  idle: STATUS_DOT.idle.dot,
  unknown: NO_READING_DOT,
};

/** The wash a row gives when it changes to each status: the dot's color, faint. */
const WASH: Record<SessionStatus, string> = {
  busy: "bg-blue-500/15",
  shell: "bg-blue-500/15",
  waiting: "bg-amber-500/20",
  idle: "bg-neutral-500/10",
  unknown: "bg-amber-500/10",
};

/** A note (a warning), as `~/desk/GLASS.md` has it. */
export const NOTE_TEXT = "text-amber-700 dark:text-amber-300";

/** Busy and shell sessions are at work: their rows carry the sweeping line. */
export const atWork = (status: SessionStatus) => status === "busy" || status === "shell";

/** The status dot. Flat, with no glow. A waiting one breathes; a change of status pops it. */
export function SessionDot({ session }: { session: Pick<AgentSession, "status" | "waitingFor"> }) {
  const word = statusWord(session);
  const dot = useRef<HTMLSpanElement>(null);
  const was = useRef(session.status);
  useLayoutEffect(() => {
    // A waiting dot breathes on the page's clock (`syncLoops`), in step with the others
    syncLoops(dot.current, false);
    if (was.current === session.status) return;
    was.current = session.status;
    if (reducedMotion()) return;
    animate(dot.current, [{ transform: "scale(1.7)" }, { transform: "none" }], spring(SPRINGS.bouncy));
  }, [session.status]);
  return (
    <span
      ref={dot}
      aria-label={word}
      data-tip={word}
      className={`flex size-2.5 shrink-0 rounded-full ${SESSION_DOT[session.status]} ${session.status === "waiting" ? "rmng-breathe" : ""}`}
    />
  );
}

/** The agent's mark. The ChatGPT mark has no fill of its own and paints black, so it is
 *  inverted on dark. Cursor has no logo in the app, so a pointer stands for it. */
export function AgentLogo({ agent, className = "size-4" }: { agent: SessionAgent; className?: string }) {
  if (agent === "cursor")
    return <MousePointer2 aria-label={AGENT_NAME.cursor} className={`${className} shrink-0 ${TEXT_2}`} strokeWidth={2} />;
  return (
    <img
      src={agent === "codex" ? chatgptLogo : claudeLogo}
      alt={AGENT_NAME[agent]}
      data-tip={AGENT_NAME[agent]}
      className={`${className} shrink-0 ${agent === "codex" ? "dark:invert" : ""}`}
    />
  );
}

export function SessionRow({
  session,
  now,
  onOpen,
}: {
  session: AgentSession;
  /** Epoch ms treated as now, for "4 min". */
  now: number;
  onOpen: (id: string) => void;
}) {
  const readOnly = readOnlyReason(session);
  // A change of status washes the card once in the new color, from the dot outward
  const wash = useRef<HTMLSpanElement>(null);
  const was = useRef(session.status);
  useLayoutEffect(() => {
    if (was.current === session.status) return;
    was.current = session.status;
    if (reducedMotion()) return;
    animate(
      wash.current,
      [
        { opacity: 0, transform: "scaleX(0)" },
        { opacity: 1, transform: "scaleX(1)", offset: 0.45 },
        { opacity: 0, transform: "scaleX(1)" },
      ],
      { duration: 560, easing: EASE_OUT },
    );
  }, [session.status]);
  return (
    <li data-flip={session.id} className="relative">
      <button
        type="button"
        onClick={() => onOpen(session.id)}
        className={`rmng-press relative flex w-full flex-col gap-1 overflow-hidden px-2.5 py-2 text-left ${CARD_BOX} ${PRESS}`}
      >
        <span
          ref={wash}
          aria-hidden
          className={`pointer-events-none absolute inset-0 origin-[14px_50%] opacity-0 ${WASH[session.status]}`}
        />
        <span className="relative flex w-full min-w-0 items-center gap-2">
          <AgentLogo agent={session.agent} />
          <span className={`min-w-0 flex-1 truncate text-sm font-medium ${TEXT}`}>{sessionLabel(session)}</span>
          {readOnly ? (
            <Lock aria-label="Read only" data-tip={readOnly} className={`size-3.5 shrink-0 ${TEXT_3}`} />
          ) : null}
          {atWork(session.status) ? <SweepLine className="absolute -bottom-[3px] left-6 right-0" /> : null}
        </span>
        <span
          className={`relative flex w-full min-w-0 items-center gap-1.5 text-xs ${session.status === "waiting" ? NOTE_TEXT : TEXT_2}`}
        >
          <SessionDot session={session} />
          <span className="min-w-0 truncate">{statusLine(session, now)}</span>
        </span>
        {session.pending ? (
          <span className={`relative w-full truncate font-mono text-[11px] ${NOTE_TEXT}`}>
            Asks: {toolLine({ name: session.pending.tool, input: session.pending.input })}
          </span>
        ) : session.tool ? (
          <span className={`relative w-full truncate font-mono text-[11px] ${TEXT_3}`}>⚙ {toolLine(session.tool)}</span>
        ) : null}
        {session.lastSaid ? (
          <span className={`relative line-clamp-2 w-full break-words text-xs leading-snug ${TEXT_2}`}>{session.lastSaid}</span>
        ) : null}
      </button>
    </li>
  );
}

/** Where the list was when a session was opened from it. */
export interface SessionsListPlace {
  /** The session whose row was pressed. */
  id: string;
  scrollTop: number;
}

export interface SessionsViewProps {
  /** The sessions, in the order to draw. Null until the first list arrives. */
  sessions: AgentSession[] | null;
  /** The last poll failed: the server's sentence. The list on screen stays. */
  error?: string | null;
  /** An archived clone runs no sessions, so the list is not asked for. */
  archived?: boolean;
  /** Epoch ms treated as now. Required: the container reads the clock, never this. */
  now: number;
  /** A row was pressed: its session, and where the list was (`back`). */
  onOpen: (id: string, place: SessionsListPlace) => void;
  /** The list comes back from a session: it opens scrolled where it was, with the focus on
   *  that session's row (on none, if the session has ended). */
  back?: SessionsListPlace | null;
}

export function SessionsView({ sessions, error = null, archived = false, now, onOpen, back = null }: SessionsViewProps) {
  // The rows come in one after another when the first list arrives, not when the list comes
  // back from a session
  const [firstLoad] = useState(sessions === null);
  const box = useRef<HTMLDivElement>(null);
  useLayoutEffect(() => {
    const el = box.current;
    if (!back || !el) return;
    el.scrollTop = back.scrollTop;
    const row = [...el.querySelectorAll<HTMLElement>("[data-flip]")].find((r) => r.dataset.flip === back.id);
    row?.querySelector("button")?.focus({ preventScroll: true });
    // Once, when the list comes back
  }, []);
  const open = (id: string) => onOpen(id, { id, scrollTop: box.current?.scrollTop ?? 0 });
  return (
    <div className="flex min-h-0 flex-1 flex-col">
      {error ? <ErrorLine message={error} /> : null}
      <div ref={box} className="min-h-0 flex-1 overflow-y-auto overscroll-y-contain pt-1.5">
        {archived ? (
          <EmptyLine>This clone is archived. It runs no sessions.</EmptyLine>
        ) : sessions === null ? (
          error ? null : <EmptyLine>Loading sessions…</EmptyLine>
        ) : sessions.length === 0 ? (
          <EmptyLine>No agent session runs in this clone.</EmptyLine>
        ) : (
          <FlipList aria-label="Sessions" ids={sessions.map((s) => s.id)} appear={firstLoad} className={CARD_LIST}>
            {sessions.map((s) => (
              <SessionRow key={s.id} session={s} now={now} onOpen={open} />
            ))}
          </FlipList>
        )}
      </div>
    </div>
  );
}
