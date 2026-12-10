// Drag and drop on the control panel (the arrangement is `~/lib/boardDrag.ts`'s): a clone moves within its column or to another one, and a ticket
// moves within the tickets' column or, dropped on a clone column, asks for a clone. Narrow, the
// Clones tab's sections are the columns, and the Tickets tab is the tickets' column.
//
// A mouse drags after 5 px, so a click still selects; a finger drags after a 250 ms press, so a
// swipe still scrolls. What follows the pointer is the views' own card (`overlays`), portalled
// to the body: the control panel's box moves (`translateY`), and fixed things in it would be off.
import {
  closestCenter,
  closestCorners,
  type CollisionDetection,
  DndContext,
  type DragEndEvent,
  type DragMoveEvent,
  type DragOverEvent,
  DragOverlay,
  type DragStartEvent,
  MouseSensor,
  pointerWithin,
  rectIntersection,
  TouchSensor,
  useDroppable,
  useSensor,
  useSensors,
} from "@dnd-kit/core";
import { arrayMove, SortableContext, useSortable, verticalListSortingStrategy } from "@dnd-kit/sortable";
import { CSS, getEventCoordinates } from "@dnd-kit/utilities";
import {
  createContext,
  type CSSProperties,
  type MutableRefObject,
  type ReactNode,
  useContext,
  useEffect,
  useRef,
  useState,
} from "react";
import { createPortal } from "react-dom";

import { useModalSurface } from "~/components/ModalShell";
import { arrange, type Lane, laneOf, REARRANGE_MIN_TRAVEL, settle } from "~/lib/boardDrag";
import { TICKET_COLUMN_ID, ticketIdFromDrag } from "~/lib/tickets";

import { FLOAT_SOLID, ON_GLASS, R_PIECE } from "./ui";

/** The card a view draws for a dragged clone or ticket. */
type Overlays = { clone?: (id: string) => ReactNode; ticket?: (id: string) => ReactNode };

type Dnd = {
  /** The columns as they are while a card is in the air, or null. */
  lanes: Lane[] | null;
  /** The tickets' order while one is in the air, or null. */
  ticketOrder: string[] | null;
  overlays: MutableRefObject<Overlays>;
};

const DndCtx = createContext<Dnd | null>(null);

type Point = { x: number; y: number };

/** Calls `onMove` with the pointer's place on each move of the drag that `start` began (a mouse
 *  or a finger), in the window it began in (a pinned column's window is not this one). Returns
 *  the function that stops it. Capture: before dnd-kit's own listeners see the move. */
function trackPointer(start: Event | null, onMove: (at: Point) => void): () => void {
  const view = (start?.target as Node | null)?.ownerDocument?.defaultView ?? window;
  const move = (e: Event) => {
    const at = getEventCoordinates(e);
    if (at) onMove(at);
  };
  const opts = { capture: true, passive: true };
  view.addEventListener("mousemove", move, opts);
  view.addEventListener("touchmove", move, opts);
  return () => {
    view.removeEventListener("mousemove", move, opts);
    view.removeEventListener("touchmove", move, opts);
  };
}

/** The drag in progress, when the view is in a `BoardDnd`. */
export const useBoardDnd = () => useContext(DndCtx);

/** What the card is being dropped on: what is under the pointer; in a column but between its
 *  cards, the nearest card. A column's cards are those inside it both ways, so it holds for the
 *  narrow tab's sections, which are stacked, as for the wide columns, which are side by side. */
const collisionDetection: CollisionDetection = (args) => {
  const pointer = pointerWithin(args);
  const at = args.pointerCoordinates;
  const column = pointer.length === 1 ? args.droppableRects.get(pointer[0].id) : undefined;
  if (at && column) {
    const cards = args.droppableContainers.filter((c) => {
      const r = args.droppableRects.get(c.id);
      return (
        c.data.current?.sortable &&
        r &&
        r.left >= column.left &&
        r.right <= column.right &&
        r.top >= column.top &&
        r.bottom <= column.bottom
      );
    });
    const isCard = cards.some((c) => c.id === pointer[0].id);
    const belowAll = cards.every((c) => args.droppableRects.get(c.id)!.bottom <= at.y);
    if (!isCard && !belowAll && cards.length) return closestCenter({ ...args, droppableContainers: cards });
  }
  if (pointer.length > 0) return pointer;
  const intersecting = rectIntersection(args);
  return intersecting.length > 0 ? intersecting : closestCorners(args);
};

export function BoardDnd({
  lanes,
  tickets,
  onMoveCard,
  onReorderTickets,
  onTicketToColumn,
  children,
}: {
  /** The clone columns, each with its clones' ids in order; absent: no clones here. */
  lanes?: Lane[];
  /** The tickets' ids in order; absent: no tickets here. */
  tickets?: string[];
  /** Where a clone was let go: its column, and its place in it. */
  onMoveCard?: (cloneId: string, columnId: string, index: number) => void;
  onReorderTickets?: (ticketIds: string[]) => void;
  /** A ticket was let go on a clone column: make a clone for it there. */
  onTicketToColumn?: (ticketId: string, columnId: string) => void;
  children: ReactNode;
}) {
  const [dragId, setDragId] = useState<string | null>(null);
  const surface = useModalSurface();
  const [preview, setPreview] = useState<Lane[] | null>(null);
  const [ticketPreview, setTicketPreview] = useState<string[] | null>(null);
  /** Where the pointer was at the last rearrangement, and where it is now (`trackPointer`). */
  const arrangedAt = useRef<Point | null>(null);
  const pointer = useRef<Point | null>(null);
  const stopTracking = useRef<(() => void) | null>(null);
  const overlays = useRef<Overlays>({});
  const base = lanes ?? [];
  const ticketIds = tickets ?? [];

  const sensors = useSensors(
    useSensor(MouseSensor, { activationConstraint: { distance: 5 } }),
    useSensor(TouchSensor, { activationConstraint: { delay: 250, tolerance: 8 } }),
  );

  // A drag that outlives the board (a tab change, the control panel closing) stops listening
  useEffect(() => () => stopTracking.current?.(), []);

  const end = () => {
    stopTracking.current?.();
    stopTracking.current = null;
    arrangedAt.current = null;
    pointer.current = null;
    setPreview(null);
    setTicketPreview(null);
    setDragId(null);
  };

  const onDragStart = (e: DragStartEvent) => {
    stopTracking.current?.();
    arrangedAt.current = null;
    pointer.current = getEventCoordinates(e.activatorEvent);
    stopTracking.current = trackPointer(e.activatorEvent, (at) => (pointer.current = at));
    setDragId(String(e.active.id));
    navigator.vibrate?.(10);
  };

  /** True when the pointer itself moved since the last rearrangement (see `REARRANGE_MIN_TRAVEL`).
   *  Not dnd-kit's `delta`: it adds the scroll of the target's scrolling column, so it jumps by
   *  that much when the target changes between a card and its scrolled column, with the pointer
   *  still. A rearrangement moves the cards under a still pointer, the target changes, and
   *  without this the next one moves them back, until React stops with "Maximum update depth
   *  exceeded". */
  const pointerMoved = () => {
    const since = arrangedAt.current;
    const at = pointer.current;
    return !since || !at || Math.hypot(at.x - since.x, at.y - since.y) >= REARRANGE_MIN_TRAVEL;
  };

  /** The cards as they would be with the dragged one dropped where it is now. On a change of
   *  target, and on a move too: one the guard held back is made when the pointer moves on. */
  const rearrange = (e: DragOverEvent | DragMoveEvent) => {
    if (!e.over) return;
    const activeId = String(e.active.id);
    const overId = String(e.over.id);
    const activeTicket = ticketIdFromDrag(activeId);
    if (activeTicket) {
      // Over a clone column it stays where it was: the drop there makes a clone
      const overTicket = ticketIdFromDrag(overId);
      if (!overTicket && overId !== TICKET_COLUMN_ID) return;
      const current = ticketPreview ?? ticketIds;
      const from = current.indexOf(activeTicket);
      const to = overTicket ? current.indexOf(overTicket) : current.length - 1;
      if (from < 0 || to < 0 || from === to || !pointerMoved()) return;
      arrangedAt.current = pointer.current;
      setTicketPreview(arrayMove(current, from, to));
      return;
    }
    const from = preview ?? base;
    const next = settle(from, arrange(from, activeId, overId));
    if (next === from || !pointerMoved()) return;
    arrangedAt.current = pointer.current;
    setPreview(next);
  };

  const onDragEnd = (e: DragEndEvent) => {
    const activeId = String(e.active.id);
    const overId = e.over ? String(e.over.id) : null;
    const ticketId = ticketIdFromDrag(activeId);
    if (ticketId) {
      const order = ticketPreview ?? ticketIds;
      end();
      if (overId && (ticketIdFromDrag(overId) || overId === TICKET_COLUMN_ID)) {
        if (order.join("\u0000") !== ticketIds.join("\u0000")) onReorderTickets?.(order);
        return;
      }
      const column = overId ? laneOf(base, overId) : undefined;
      if (column) onTicketToColumn?.(ticketId, column.id);
      return;
    }
    const settled = overId ? arrange(preview ?? base, activeId, overId) : (preview ?? base);
    end();
    const landed = settled.find((l) => l.cloneIds.includes(activeId));
    if (!landed) return;
    const index = landed.cloneIds.indexOf(activeId);
    const started = base.find((l) => l.cloneIds.includes(activeId));
    if (started?.id === landed.id && started.cloneIds.indexOf(activeId) === index) return;
    onMoveCard?.(activeId, landed.id, index);
  };

  const overlay = dragId
    ? (ticketIdFromDrag(dragId) ? overlays.current.ticket?.(ticketIdFromDrag(dragId)!) : overlays.current.clone?.(dragId)) ?? null
    : null;

  return (
    <DndCtx.Provider value={{ lanes: preview, ticketOrder: ticketPreview, overlays }}>
      <DndContext
        sensors={sensors}
        collisionDetection={collisionDetection}
        onDragStart={onDragStart}
        onDragOver={rearrange}
        onDragMove={rearrange}
        onDragEnd={onDragEnd}
        onDragCancel={end}
      >
        {children}
        {typeof document === "undefined"
          ? null
          : createPortal(
              <DragOverlay>
                {overlay ? (
                  // Lifted off the tab: a piece of thick glass with its long shadow, the card's own
                  // corners (`../GLASS.md`), on the body so it is not glass inside a column's glass;
                  // solid in the control panel's own window
                  <div className={`overflow-hidden ${R_PIECE} ${ON_GLASS} ${surface === "solid" ? FLOAT_SOLID : "glass glass-thick"}`}>
                    {overlay}
                  </div>
                ) : null}
              </DragOverlay>,
              document.body,
            )}
      </DndContext>
    </DndCtx.Provider>
  );
}

/** A column that takes drops: `id` is its column's (or `TICKET_COLUMN_ID`), `items` its cards'
 *  drag ids in order. Without a `BoardDnd` round it, a plain element. */
export function DropColumn({
  id,
  items,
  as: Tag = "ul",
  className,
  children,
}: {
  id: string;
  items: string[];
  as?: "ul" | "section" | "div";
  className?: string;
  children: ReactNode;
}) {
  const dnd = useBoardDnd();
  if (!dnd) return <Tag className={className}>{children}</Tag>;
  return (
    <Droppable id={id} as={Tag} className={className}>
      <SortableContext items={items} strategy={verticalListSortingStrategy}>
        {children}
      </SortableContext>
    </Droppable>
  );
}

function Droppable({ id, as: Tag, className, children }: { id: string; as: "ul" | "section" | "div"; className?: string; children: ReactNode }) {
  const { setNodeRef } = useDroppable({ id });
  return (
    <Tag ref={setNodeRef} className={className}>
      {children}
    </Tag>
  );
}

/** A card that drags: the whole card is the handle (`children` takes its listeners, to spread
 *  where the card wants them). Without a `BoardDnd`, a plain item. */
export function DragItem({
  id,
  disabled = false,
  className,
  children,
}: {
  id: string;
  disabled?: boolean;
  className?: string;
  children: (listeners: Record<string, unknown> | undefined) => ReactNode;
}) {
  const dnd = useBoardDnd();
  if (!dnd) return <li className={className}>{children(undefined)}</li>;
  return (
    <Sortable id={id} disabled={disabled} className={className}>
      {children}
    </Sortable>
  );
}

function Sortable({
  id,
  disabled,
  className,
  children,
}: {
  id: string;
  disabled: boolean;
  className?: string;
  children: (listeners: Record<string, unknown> | undefined) => ReactNode;
}) {
  const { setNodeRef, listeners, transform, transition, isDragging } = useSortable({ id, disabled });
  // Pointer drag only: no keyboard lift on a Space or an Enter meant for a button in the card
  const { onKeyDown: _lift, ...drag } = listeners ?? {};
  const style: CSSProperties = {
    transform: CSS.Translate.toString(transform),
    transition,
    // The card keeps its place as a hole while its copy follows the pointer
    opacity: isDragging ? 0 : 1,
  };
  return (
    // No callout or selection on a long press: it is the start of a drag
    <li ref={setNodeRef} style={style} className={`[-webkit-touch-callout:none] ${className ?? ""}`}>
      {children(disabled ? undefined : drag)}
    </li>
  );
}
