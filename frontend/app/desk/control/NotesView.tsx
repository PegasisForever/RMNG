// The Notes and Assistant tabs: the clone's notes (or the ticket it was made from), and its
// assistant chat. A narrow tab is too short for two, so each is a tab of its own (`pane`).
//
// Wide (`only`), it is one of the two side panels (`./WideLayout.tsx`): the clone's name over
// its notes, or its ticket filling the panel; the assistant under a small label.
//
// It is about the clone on the screen above. An archived clone has no screen, so a tap on one
// in the Clones tab opens its notes here, and the header then says so and offers the way
// back to the clone on the screen.
//
// The assistant's place has a switch over it, Assistant | Sessions: the host agent's chat, or
// the agent sessions running in the clone (`~/components/SessionsContainer.tsx`). Both stay
// mounted, so a half-typed message on either side is still there after a switch. The switch's
// lit piece slides to the side it goes to, and the panes slide with it (`PaneStack`). A count
// on Sessions says how many sessions wait on the operator.
//
// Pure: the notes, the ticket, the chat and the sessions come in as slots (the real ones load
// lazily, in the browser only).
import type { ReactNode } from "react";

import { CloneStatusDot, statusLabel } from "~/components/CloneStatus";
import { CountBadge, PaneStack } from "~/components/Motion";
import { cloneTitle } from "~/lib/cloneTitle";
import type { CloneTicket } from "~/lib/tickets";
import type { Clone } from "~/lib/types";

import {
  EmptyLine,
  HeaderButton,
  LIT,
  NO_SCROLLBARS,
  ON_GLASS,
  PRESS,
  R_PIECE,
  TabPanel,
  TabHeader,
  TEXT,
  TEXT_2,
  TEXT_3,
} from "./ui";

/** Which of the two shows. */
export type NotesPane = "notes" | "chat";

/** Which side of the assistant's switch shows: the host agent's chat, or the clone's agent
 *  sessions. */
export type AssistantMode = "assistant" | "sessions";

const MODES: { mode: AssistantMode; label: string; tip: string }[] = [
  { mode: "assistant", label: "Assistant", tip: "The assistant that drives this clone" },
  { mode: "sessions", label: "Sessions", tip: "The agent sessions running in this clone" },
];

/** The switch over the assistant: two pieces, and one lit piece under them that slides to the
 *  one that is on (a spring, `settle`). `waiting`: a count on Sessions, the sessions that wait on
 *  the operator. */
export function AssistantSwitch({
  mode,
  onMode,
  waiting = 0,
}: {
  mode: AssistantMode;
  onMode: (mode: AssistantMode) => void;
  waiting?: number;
}) {
  const on = MODES.findIndex((m) => m.mode === mode);
  return (
    <div role="group" aria-label="Assistant or sessions" className="relative flex shrink-0 gap-1 p-1.5">
      {/* The lit piece: as wide as one button (half the row less the 4 px gap), moved by its
          own width and the gap */}
      <span
        aria-hidden
        className={`rmng-spring-move pointer-events-none absolute bottom-1.5 left-1.5 top-1.5 w-[calc(50%-0.5rem)] ${R_PIECE} ${LIT}`}
        style={{ transform: on > 0 ? "translateX(calc(100% + 0.25rem))" : "none" }}
      />
      {MODES.map((m) => {
        const lit = m.mode === mode;
        return (
          <button
            key={m.mode}
            type="button"
            onClick={() => onMode(m.mode)}
            aria-pressed={lit}
            data-tip={m.tip}
            className={`rmng-press relative flex h-7 flex-1 items-center justify-center gap-1.5 ${R_PIECE} text-xs font-medium transition-colors duration-200 ${
              lit ? "text-white dark:text-neutral-900" : `${TEXT_2} ${PRESS}`
            }`}
          >
            {m.label}
            {m.mode === "sessions" ? (
              <CountBadge n={waiting} label={waiting === 1 ? "1 session waits for you" : `${waiting} sessions wait for you`} />
            ) : null}
          </button>
        );
      })}
    </div>
  );
}

export interface NotesViewProps {
  /** The clone the tab is about; null when no clone is selected. */
  clone: Clone | null;
  ticket?: CloneTicket;
  /** Narrow: which tab this is, the clone's notes or its assistant (each a tab of its own). */
  pane: NotesPane;
  /** "Ticket" for a clone made from a ticket: its ticket is where its notes would be. */
  notesLabel: string;
  notes: ReactNode;
  chat: ReactNode;
  /** The clone's agent sessions, on the other side of the assistant's switch. Mounted while the
   *  switch is on the assistant too, so the switch can count the sessions that wait. */
  sessions?: ReactNode;
  /** Which side of the switch shows. */
  assistantMode?: AssistantMode;
  /** A press on the switch. Absent: no switch, the chat alone. */
  onAssistantMode?: (mode: AssistantMode) => void;
  /** How many of the clone's sessions wait on the operator: a count on the switch. */
  sessionsWaiting?: number;
  /** The tab is on an archived clone, not the one on the screen: the way back to that one. */
  onBackToScreen?: () => void;
  /** This one only, in a panel of its own (wide), with no switch. */
  only?: NotesPane;
  /** Wide: the clone's own ticket, which fills the notes card in place of its name and notes. */
  ticketCard?: ReactNode;
}

export function NotesView({
  clone,
  ticket,
  pane,
  notesLabel,
  notes,
  chat,
  sessions = null,
  assistantMode = "assistant",
  onAssistantMode,
  sessionsWaiting = 0,
  only,
  onBackToScreen,
  ticketCard,
}: NotesViewProps) {
  const mode = onAssistantMode ? assistantMode : "assistant";
  /** The switch, and under it the side it is on. The other side stays mounted, hidden. */
  const assistant = (
    <>
      {onAssistantMode ? <AssistantSwitch mode={mode} onMode={onAssistantMode} waiting={sessionsWaiting} /> : null}
      <PaneStack
        active={sessions ? mode : "assistant"}
        panes={[
          { id: "assistant", node: chat },
          ...(sessions ? [{ id: "sessions", node: sessions }] : []),
        ]}
      />
    </>
  );
  if (!clone) {
    return (
      <TabPanel header={<TabHeader title={(only ?? pane) === "chat" ? "Assistant" : notesLabel} />}>
        <EmptyLine>No clone is selected. Pick one in Clones.</EmptyLine>
      </TabPanel>
    );
  }
  if (only === "chat") {
    return (
      <div className="flex h-full min-h-0 flex-col">
        {onAssistantMode ? null : (
          <h3 className={`shrink-0 px-4 pt-3 text-[11px] font-semibold uppercase tracking-wide ${TEXT_3}`}>Assistant</h3>
        )}
        {assistant}
      </div>
    );
  }
  if (only === "notes") {
    // No name over a ticket: its own header is the card's title
    if (ticketCard && !onBackToScreen) return <div className="flex h-full min-h-0 flex-col">{ticketCard}</div>;
    return (
      <div className="flex h-full min-h-0 flex-col">
        <div className="flex shrink-0 items-center gap-2 px-4 pt-3">
          <h2 className={`min-w-0 flex-1 truncate text-sm font-semibold ${TEXT}`}>{clone.id}</h2>
          {onBackToScreen ? <HeaderButton label="Back to screen" onClick={onBackToScreen} /> : null}
        </div>
        <div className="min-h-0 flex-1 overflow-y-auto overscroll-y-contain py-2">{ticketCard ?? notes}</div>
      </div>
    );
  }
  return (
    // The notes and the chat scroll with no bars. Their parts from `~/components` are flat on the
    // glass (wide, the side panels say so)
    <div className={`h-full ${NO_SCROLLBARS} ${ON_GLASS}`}>
      <TabPanel
        fill
        header={
          <TabHeader
            title={
              <span className="flex items-center gap-1.5">
                <CloneStatusDot clone={clone} />
                <span className="truncate">{cloneTitle(clone, ticket)}</span>
              </span>
            }
            sub={`${clone.id} · ${statusLabel(clone)}`}
          >
            {onBackToScreen ? <HeaderButton label="Back to screen" onClick={onBackToScreen} /> : null}
          </TabHeader>
        }
      >
        {/* The notes are one long scroll; the chat is a column with its composer at the bottom */}
        {pane === "notes" ? (
          <div className="min-h-0 flex-1 overflow-y-auto overscroll-y-contain py-2">{notes}</div>
        ) : (
          assistant
        )}
      </TabPanel>
    </div>
  );
}
