// One agent session, live: its transcript and a composer that types into it.
//
// The header has the way back to the list, the agent's logo and the session's title, and the
// Full switch (each record in full, up to 4000 characters, instead of its first 280). After
// them a button takes the focus past the transcript to the message field: it shows only while
// it has the focus, as the Tab key reaches it before the transcript's lines. Under the header,
// the status, and a line of its own for the tool in flight or the call that waits on the
// operator, there while the session lives so the strip keeps its height (a new call
// crossfades in over the last, `SwapText`). The strip's bottom line is the session's state at
// a glance: a blue light sweeps along it while the session works, it breathes amber while the
// session waits on the operator, and it fades out when the session goes idle.
//
// The transcript is the server's distilled records (`Rec`), oldest first: the operator's
// prompts in green glass on the right, the agent's text in glass on the left, each tool call as
// one line with its state (a spinner that turns into a check or a cross when the result comes)
// and its result under it, a subagent's run indented under its label, one line along its
// side. A message sent from this page shows at the end until its record arrives, and then the
// record takes its place on the screen, with "Delivered" under it (`transcriptItems`). The
// thread is a log a screen reader reads out as it grows, and so is a change of status.
//
// Motion (DESIGN.md, "Web app sessions view"), all of it only for what arrives while the
// transcript is open, never for a snapshot's backfill or a draw again:
// - a new record comes up 8 px and in (180 ms) while the thread glides to make room: each item
//   from where it was on the screen to where it is now (FLIP, the `settle` spring), so an item
//   that stays where it was (a sent message under the new record) does not move;
// - a new message of the agent's shows its words one after another (300 ms in all);
// - the thread follows its end unless the operator scrolled up, and then a "N new" pill comes;
//   it follows when the thread or its box changes size too (a result opened, the field grown);
// - a sent message lifts out of the field and lands in its place as green glass;
// - "Interrupt and send" acts only after a 600 ms press, with a ring that fills around it.
//
// The composer sends (`next`: the session reads it when its current step is done), or
// interrupts the turn in flight and sends (`now`); the field keeps the focus for the next
// message. When the session runs in a tmux pane, a key row presses 1 2 3 4 Esc Enter there,
// which answers a permission prompt or a menu: one key at a time, with a check when it went
// in, and Esc a 600 ms press too while the session works (it interrupts the turn). A session
// RMNG cannot reach shows why in place of the composer.
//
// Pure: SessionsContainer holds the stream, the sends and the draft.
import { ArrowDown, ChevronLeft, Lock, SendHorizontal, Zap } from "lucide-react";
import { Component, type ReactNode, useEffect, useLayoutEffect, useRef, useState } from "react";

import { DrawnCheck, HoldButton, SweepLine, SwapText, ToolGlyph, WordReveal } from "~/components/Motion";
import { AgentLogo, atWork, NOTE_TEXT, SessionDot } from "~/components/SessionsView";
import {
  BUTTON,
  DONE_BUTTON,
  ERROR_TEXT,
  ErrorLine,
  FIELD,
  LINE,
  LIT,
  PRESS,
  R_PIECE,
  TEXT,
  TEXT_2,
  TEXT_3,
} from "~/desk/control/ui";
import {
  animate,
  DURATION,
  EASE_OUT,
  reducedMotion,
  riseIn,
  spring,
  SPRINGS,
  staggerDelay,
} from "~/lib/motion";
import {
  type AgentSession,
  type SessionAgent,
  composerNotice,
  deliveredCaption,
  markerText,
  promptText,
  type Rec,
  readOnlyReason,
  recLook,
  recordKeys,
  rememberKeys,
  resultFailed,
  type SendPriority,
  SESSION_KEYS,
  type SentMessage,
  sentCaption,
  type SessionStatus,
  sessionLabel,
  sidechainLabel,
  statusLine,
  type ToolState,
  toolLine,
  toolStates,
  type TranscriptItem,
  transcriptItems,
} from "~/lib/sessions";

export interface SessionViewProps {
  session: AgentSession;
  /** The transcript, oldest first. */
  records: Rec[];
  /** Messages sent from this page that no record stands for yet. */
  sent: SentMessage[];
  /** How many snapshots the stream has sent. The records a new snapshot brings are backfill:
   *  they draw with no motion. Only records that arrive after it come in moving. */
  snapshot?: number;
  /** No snapshot has arrived from the stream yet. An ended session shows no loading line. */
  loading?: boolean;
  /** The session ended: the transcript stays, the composer goes. */
  gone?: boolean;
  /** Each record in full (the stream's `full=1`). */
  full: boolean;
  onFullChange: (full: boolean) => void;
  error?: string | null;
  onDismissError?: () => void;
  /** Composer text (controlled). */
  input: string;
  onInputChange: (text: string) => void;
  /** This session's send in flight, and its priority. */
  sending?: SendPriority | null;
  onSend: (priority: SendPriority) => void;
  /** Press one tmux key in the session's pane. */
  onKey: (key: string) => void;
  /** The key in flight, or the one that just went in. */
  keyPress?: KeyPress | null;
  onBack: () => void;
  /** Put the focus on the way back when it opens (it was opened from the list). */
  autoFocus?: boolean;
  /** Epoch ms treated as now. Required: the container reads the clock, never this. */
  now: number;
  /** BCP 47 tag the record times format under. Required for the same reason as `now`. */
  locale: string;
}

/** A composer button: the height of the one-line field beside it (34 px). */
const SQUARE = "flex size-[34px] shrink-0 items-center justify-center";
/** A sidechain record: indented under a line, as a reply thread. */
const SIDECHAIN = "ml-2 border-l-2 border-black/10 pl-2 dark:border-white/10";
/** A sidechain record after the first of its run: its line reaches up through the gap to the
 *  record before, so the run has one line (the gap is the thread's `space-y-2`). */
const SIDECHAIN_ON = "-mt-2 pt-2";
/** A note strip over the composer. */
const NOTE = "bg-black/5 dark:bg-white/5";
/** Within this many px of the end, the thread counts as read to the end and follows what comes. */
const FOLLOW_PX = 48;
/** A send's field is where its message flies from, if the message shows within this long. */
const LAUNCH_MS = 2_000;

function timeOf(t: number, locale: string): string {
  return new Date(t * 1000).toLocaleTimeString(locale, { hour: "2-digit", minute: "2-digit" });
}

/** A result: one line, cut, that a press opens in full. A failed one is red. */
function ResultLine({ text, failed, tip }: { text: string; failed: boolean; tip: string }) {
  const [open, setOpen] = useState(false);
  return (
    <button
      type="button"
      onClick={() => setOpen(!open)}
      aria-expanded={open}
      data-tip={open ? undefined : tip}
      className={`block w-full rounded-md py-px pl-[22px] pr-1 text-left font-mono text-[11px] leading-snug ${failed ? ERROR_TEXT : TEXT_3} ${PRESS} ${
        open ? "whitespace-pre-wrap break-all" : "truncate"
      }`}
    >
      ↳ {text}
    </button>
  );
}

/** A tool call: its state's glyph, its name and its input on one line, which a press opens in
 *  full. */
function ToolLine({ rec, state, tip }: { rec: Rec; state: ToolState; tip: string }) {
  const [open, setOpen] = useState(false);
  return (
    <button
      type="button"
      onClick={() => setOpen(!open)}
      aria-expanded={open}
      data-tip={open ? undefined : tip}
      className={`flex w-full items-start gap-1.5 rounded-md px-1 py-px text-left font-mono text-[11px] leading-snug ${TEXT_2} ${PRESS}`}
    >
      <ToolGlyph state={state} className="mt-[1.5px]" />
      <span className={`min-w-0 flex-1 ${open ? "whitespace-pre-wrap break-all" : "truncate"}`}>
        {rec.tool ? <span className={`font-semibold ${TEXT}`}>{rec.tool} </span> : null}
        {rec.x}
      </span>
    </button>
  );
}

/** The operator's message: green glass on the right, with a line under it while it is on its
 *  way and when it has landed. `id` names the bubble a sent message flies into. */
function OperatorBubble({
  id,
  text,
  tip,
  caption,
  delivered = false,
  pending = false,
}: {
  id?: string;
  text: string;
  tip?: string;
  caption?: string;
  delivered?: boolean;
  pending?: boolean;
}) {
  return (
    <div className="flex flex-col items-end">
      <div
        data-bubble={id}
        data-tip={tip}
        className={`glass glass-green max-w-[88%] min-w-0 whitespace-pre-wrap break-words rounded-2xl px-3 py-2 text-sm transition-opacity duration-300 ${
          pending ? "opacity-70" : ""
        }`}
      >
        {text}
      </div>
      {caption ? (
        <span key={caption} className={`rmng-fade-in mt-0.5 flex items-center gap-1 text-xs ${TEXT_3}`}>
          {delivered ? <DrawnCheck className="size-3 text-emerald-600 dark:text-emerald-400" /> : null}
          {caption}
        </span>
      ) : null}
    </div>
  );
}

interface RecordRowProps {
  rec: Rec;
  /** The subagent's label over the first record of its run, null on the rest. */
  label: string | null;
  /** Who runs the session: Codex and Cursor do not mark the operator's prompts (`recLook`). */
  agent?: SessionAgent;
  locale: string;
  /** A new message of the agent's: its words come in one after another. */
  reveal?: boolean;
  /** A tool call's state (`toolStates`). */
  tool?: ToolState | null;
  /** The sent message this record stands for, when it was sent from this page. */
  delivered?: SentMessage;
}

/** A record's markup. A plain function, not a component, so that a sent message and the
 *  record that takes its place are the same element tree (`OperatorBubble` at the top) and
 *  React keeps the bubble on the screen as it is. */
function recordElement({ rec, label, agent, locale, reveal = false, tool = null, delivered }: RecordRowProps) {
  // A record a sent message took the place of is the operator's, whatever it says of itself
  const look = delivered ? "operator" : recLook(rec, agent);
  const at = timeOf(rec.t, locale);
  let body;
  switch (look) {
    case "operator":
      body = (
        <OperatorBubble
          id={delivered?.id}
          text={promptText(rec.x)}
          tip={at}
          caption={delivered ? deliveredCaption(delivered) : undefined}
          delivered={!!delivered}
        />
      );
      break;
    case "prompt":
      body = (
        <div className="flex justify-end">
          <div
            data-tip={at}
            className={`glass max-w-[88%] min-w-0 whitespace-pre-wrap break-words rounded-2xl px-3 py-2 text-sm ${TEXT}`}
          >
            {promptText(rec.x)}
          </div>
        </div>
      );
      break;
    case "task":
      body = <p className={`break-words text-xs italic ${TEXT_3}`}>{rec.x}</p>;
      break;
    case "assistant":
      body = (
        <div className="flex justify-start">
          <div
            data-tip={at}
            className={`max-w-[88%] min-w-0 whitespace-pre-wrap break-words rounded-2xl px-3 py-2 ${rec.sc ? "text-xs" : "text-sm"} glass ${TEXT}`}
          >
            <WordReveal text={rec.x} animate={reveal} />
          </div>
        </div>
      );
      break;
    case "tool":
      body = <ToolLine rec={rec} state={tool ?? "stopped"} tip={at} />;
      break;
    case "result":
      body = <ResultLine text={rec.x} failed={resultFailed(rec.x)} tip={at} />;
      break;
    default:
      body = (
        <div className={`flex items-center gap-2 text-[11px] ${TEXT_3}`}>
          <span className={`h-px flex-1 border-t ${LINE}`} />
          <span className="min-w-0 max-w-[80%] truncate" data-tip={at}>
            {markerText(rec)}
          </span>
          <span className={`h-px flex-1 border-t ${LINE}`} />
        </div>
      );
  }
  if (!rec.sc) return body;
  return (
    <div className={`${SIDECHAIN} ${label ? "" : SIDECHAIN_ON}`}>
      {label ? <p className={`mb-0.5 text-[10px] font-semibold uppercase tracking-wide ${TEXT_3}`}>Subagent {label}</p> : null}
      {body}
    </div>
  );
}

export function RecordRow(props: RecordRowProps) {
  return recordElement(props);
}

/** A message sent from this page that has no record yet. */
function sentElement(sent: SentMessage) {
  return <OperatorBubble id={sent.id} text={sent.text} caption={sentCaption(sent)} pending={sent.sending} />;
}

export function SentRow({ sent }: { sent: SentMessage }) {
  return sentElement(sent);
}

/** The key in flight, or the one that just went in (its check shows for a moment). */
export interface KeyPress {
  key: string;
  state: "sending" | "done";
}

/** A key's label, dim while it is on its way, and a check that draws itself over it once it
 *  went in. Label and check share one cell, so the key keeps its size. */
function KeyFace({ label, press }: { label: string; press: KeyPress["state"] | null }) {
  return (
    <span className="grid place-items-center">
      <span
        className={`transition-opacity duration-150 [grid-area:1/1] ${press === "done" ? "opacity-0" : press === "sending" ? "opacity-40" : ""}`}
      >
        {label}
      </span>
      {press === "done" ? <DrawnCheck className="size-3.5 text-emerald-600 [grid-area:1/1] dark:text-emerald-400" /> : null}
    </span>
  );
}

const KEY = `rmng-sink flex h-[34px] min-w-[34px] items-center justify-center px-2 font-mono text-xs disabled:opacity-40 aria-disabled:cursor-progress ${BUTTON}`;

/** The tmux keys, one button each. `attention` (the session waits on a prompt): when it comes,
 *  the keys rise one after another, to say they answer it. One key at a time: while one is on
 *  its way the others do nothing (they keep the focus). `busy` (the session works): Esc would
 *  interrupt the turn, so it acts only after a 600 ms press, as "Interrupt and send" does. */
export function KeyRow({
  disabled = false,
  attention = false,
  busy = false,
  press = null,
  onKey,
}: {
  disabled?: boolean;
  attention?: boolean;
  busy?: boolean;
  press?: KeyPress | null;
  onKey: (key: string) => void;
}) {
  const group = useRef<HTMLDivElement>(null);
  const was = useRef(attention);
  useLayoutEffect(() => {
    if (was.current === attention) return;
    was.current = attention;
    if (!attention || reducedMotion() || !group.current) return;
    [...group.current.children].forEach((key, i) => riseIn(key, { delay: staggerDelay(i), distance: 6, duration: DURATION.short }));
  }, [attention]);
  const inFlight = press?.state === "sending";
  const hit = (key: string) => {
    if (!inFlight) onKey(key);
  };
  return (
    <div
      ref={group}
      role="group"
      aria-label="Keys for the session's pane"
      aria-busy={inFlight || undefined}
      className="flex flex-wrap items-center gap-1"
    >
      {SESSION_KEYS.map(({ key, label }) => {
        const name = `Press ${label} in the session's pane`;
        const face = <KeyFace label={label} press={press?.key === key ? press.state : null} />;
        if (key === "Escape" && busy)
          return (
            <HoldButton key={key} label={name} hint="Hold to interrupt" disabled={disabled} onHold={() => hit(key)} className={KEY}>
              {face}
            </HoldButton>
          );
        return (
          <button
            key={key}
            type="button"
            disabled={disabled}
            aria-disabled={inFlight || undefined}
            onClick={() => hit(key)}
            aria-label={name}
            data-tip={name}
            className={KEY}
          >
            {face}
          </button>
        );
      })}
    </div>
  );
}

/** The status strip's bottom line: the sweep while the session works, amber breathing while it
 *  waits, and nothing (it fades out, 560 ms) once it is idle. */
function StateLine({ status }: { status: SessionStatus | "ended" }) {
  const tone = status !== "ended" && atWork(status) ? "busy" : status === "waiting" ? "waiting" : null;
  // The line keeps its look while it fades out
  const last = useRef<"busy" | "waiting">(tone ?? "busy");
  if (tone) last.current = tone;
  return (
    <span
      aria-hidden
      className={`pointer-events-none absolute inset-x-0 -bottom-px h-px transition-opacity duration-[560ms] ${
        tone ? "opacity-100" : "rmng-paused opacity-0"
      }`}
    >
      <SweepLine tone={tone ?? last.current} className="absolute inset-0" />
    </span>
  );
}

/** A copy of a bubble flies from the composer's field to where the bubble sits, which is
 *  hidden until it lands (a spring, `settle`). The copy is put on `root`, over the thread's
 *  scroll box, so the box does not clip it on the way. It is frosted glass all the way, as the
 *  bubble is, so nothing changes when one takes the other's place. Answers how to stop it;
 *  `onEnd` runs when it has landed or stopped. */
function fly(root: HTMLElement, bubble: HTMLElement, from: DOMRect, onEnd: () => void): (() => void) | null {
  const to = bubble.getBoundingClientRect();
  const box = root.getBoundingClientRect();
  if (!to.height) return null;
  const ghost = bubble.cloneNode(true) as HTMLElement;
  ghost.removeAttribute("data-bubble");
  ghost.removeAttribute("data-tip");
  ghost.setAttribute("aria-hidden", "true");
  Object.assign(ghost.style, {
    position: "absolute",
    left: `${to.left - box.left}px`,
    top: `${to.top - box.top}px`,
    width: `${to.width}px`,
    height: `${to.height}px`,
    maxWidth: "none",
    margin: "0",
    pointerEvents: "none",
    zIndex: "30",
  });
  root.appendChild(ghost);
  // Hidden at once, and shown at once when the copy lands on it
  bubble.style.transition = "none";
  bubble.style.opacity = "0";
  const dx = from.left - to.left;
  const dy = from.bottom - to.bottom;
  const s = spring(SPRINGS.settle);
  const a = animate(
    ghost,
    [
      { transform: `translate(${dx}px, ${dy}px) scale(0.96)`, opacity: 0.35 },
      { opacity: 1, offset: 0.3 },
      { transform: "none", opacity: 1 },
    ],
    { duration: s.duration + 80, easing: s.easing },
  );
  const land = () => {
    ghost.remove();
    bubble.style.opacity = "";
    requestAnimationFrame(() => {
      bubble.style.transition = "";
    });
  };
  if (!a) {
    land();
    return null;
  }
  a.onfinish = a.oncancel = () => {
    land();
    onEnd();
  };
  return () => a.cancel();
}

/** Runs `onBefore` in a commit that changes `watch`, before React changes the DOM: the last
 *  moment the thread shows what it showed. A class for `getSnapshotBeforeUpdate`, the one hook
 *  that runs then. */
class BeforeChange extends Component<{ watch: string; onBefore: () => void; children: ReactNode }> {
  getSnapshotBeforeUpdate(prev: { watch: string }) {
    if (prev.watch !== this.props.watch) this.props.onBefore();
    return null;
  }

  componentDidUpdate() {}

  render() {
    return this.props.children;
  }
}

/** The scroll that shows the thread's end, read from the layout. `scrollHeight` would count the
 *  glides' transforms, which make the thread look taller than it is while they run. */
function endOf(box: HTMLElement, list: HTMLElement): number {
  const pad = parseFloat(getComputedStyle(box).paddingBottom) || 0;
  const bottom = list.getBoundingClientRect().bottom - box.getBoundingClientRect().top + box.scrollTop + pad;
  return Math.max(0, Math.round(bottom - box.clientHeight));
}

/** How far past the box's edges an item still counts as on the screen, for a glide. */
const GLIDE_MARGIN = 48;

/** Each item glides from where it was on the screen (`dy` px lower) to where it is: the
 *  `settle` spring, added to any glide still running on it, so glides that overlap add up.
 *  Only items on the screen at either end move. */
function glide(box: HTMLElement, moves: readonly (readonly [HTMLElement, number])[]) {
  if (!moves.length) return;
  const s = spring(SPRINGS.settle);
  const top = box.scrollTop;
  const h = box.clientHeight;
  for (const [node, dy] of moves) {
    const at = node.offsetTop - top;
    if (Math.min(at, at + dy) > h + GLIDE_MARGIN || Math.max(at, at + dy) + node.offsetHeight < -GLIDE_MARGIN) continue;
    animate(node, [{ transform: `translateY(${dy}px)` }, { transform: "none" }], { ...s, composite: "add" });
  }
}

export function SessionView({
  session,
  records,
  sent,
  snapshot = 0,
  loading = false,
  gone = false,
  full,
  onFullChange,
  error = null,
  onDismissError,
  input,
  onInputChange,
  sending = null,
  onSend,
  onKey,
  keyPress = null,
  onBack,
  autoFocus = false,
  now,
  locale,
}: SessionViewProps) {
  const items = transcriptItems(records, sent);
  const recKeys = recordKeys(records);
  const tools = toolStates(records, gone ? "ended" : session.status);
  const readOnly = readOnlyReason(session);
  const notice = composerNotice(session);
  const canSend = !gone && !readOnly;
  const empty = !input.trim();

  // ---- what is new on this draw ----
  // A record that stands for a message sent from here takes the message's key, so it takes
  // the message's place on the screen rather than coming in again. It keeps that key after the
  // container drops the message.
  const echoOf = useRef(new Map<string, SentMessage>());
  const keyOf = (item: TranscriptItem): string =>
    item.kind === "sent" ? item.sent.id : ((item.sent ?? echoOf.current.get(recKeys[item.index]))?.id ?? recKeys[item.index]);
  const keys = items.map(keyOf);
  /** The keys drawn so far, the newest `SEEN_MAX` (`rememberKeys`). Null before the first draw. */
  const seen = useRef<Set<string> | null>(null);
  const drawnSnapshot = useRef(snapshot);
  const backfill = seen.current === null || drawnSnapshot.current !== snapshot;
  /** What this draw shows for the first time. A snapshot's are counted for the "N new" pill,
   *  but come in with no motion. */
  const added = new Set(seen.current ? keys.filter((k) => !seen.current!.has(k)) : []);
  const fresh = backfill ? new Set<string>() : added;

  const rootRef = useRef<HTMLDivElement>(null);
  const backRef = useRef<HTMLButtonElement>(null);
  const scrollRef = useRef<HTMLDivElement>(null);
  const listRef = useRef<HTMLDivElement>(null);
  const fieldRef = useRef<HTMLDivElement>(null);
  const areaRef = useRef<HTMLTextAreaElement>(null);
  const formRef = useRef<HTMLFormElement>(null);
  const sendIcon = useRef<SVGSVGElement>(null);
  const nodes = useRef(new Map<string, HTMLElement>());
  /** Where the last send's text was, for its message to fly from. */
  const launch = useRef<{ rect: DOMRect; at: number } | null>(null);
  const flights = useRef(new Set<() => void>());
  useEffect(() => {
    const all = flights.current;
    return () => all.forEach((stop) => stop());
  }, []);

  useEffect(() => {
    if (autoFocus) backRef.current?.focus({ preventScroll: true });
    // Once, when it opens
  }, []);
  /** The header's way to the message field has the focus, so it shows. */
  const [skipShown, setSkipShown] = useState(false);

  // Follow the end of the thread while it is read to the end. A reader who scrolled up stays
  // where they are, and a pill counts what came since.
  const follow = useRef(true);
  /** Where the thread last scrolled itself to: its own scroll event is not the reader's. */
  const ownScroll = useRef<number | null>(null);
  /** The pill's smooth scroll to the end is on its way: its scroll events are not the reader's
   *  either, so the thread follows what comes meanwhile. The reader's own wheel, touch, press
   *  or key takes the scroll back. */
  const seeking = useRef(false);
  const [unseen, setUnseen] = useState(0);
  useEffect(() => {
    follow.current = true;
    seeking.current = false;
    setUnseen(0);
  }, [session.id]);
  const pin = (box: HTMLElement, list: HTMLElement) => {
    const end = endOf(box, list);
    if (Math.abs(box.scrollTop - end) < 1) return 0;
    const was = box.scrollTop;
    // A jump to the end stops a smooth scroll to it
    seeking.current = false;
    box.scrollTop = end;
    ownScroll.current = box.scrollTop;
    return box.scrollTop - was;
  };

  // While the thread follows its end, it keeps to it when the thread or its box changes size
  // with no new item: a result opened, the field grown a line, an error over the composer. When
  // only the box changed, everything in it moved by as much, and glides there; an item that
  // grew (a result opened) is the operator's own doing, and the thread keeps up at once.
  useEffect(() => {
    const box = scrollRef.current;
    const list = listRef.current;
    if (!box || !list || typeof ResizeObserver === "undefined") return;
    const ro = new ResizeObserver((entries) => {
      if (!follow.current) return;
      const dy = pin(box, list);
      if (!dy || reducedMotion() || entries.some((e) => e.target === list)) return;
      glide(
        box,
        [...nodes.current.values()].map((node) => [node, dy] as const),
      );
    });
    ro.observe(box);
    ro.observe(list);
    return () => ro.disconnect();
  }, []);

  /** Where each item was, and the scroll, just before this draw changed the thread. */
  const before = useRef<{ tops: Map<string, number>; scroll: number } | null>(null);
  const readBefore = () => {
    const box = scrollRef.current;
    if (!box) return;
    const tops = new Map<string, number>();
    for (const [k, node] of nodes.current) tops.set(k, node.offsetTop);
    before.current = { tops, scroll: box.scrollTop };
  };
  const lastKey = keys[keys.length - 1] ?? "";
  const watch = `${snapshot}|${keys.length}|${keys[0] ?? ""}|${lastKey}`;

  useLayoutEffect(() => {
    const box = scrollRef.current;
    const list = listRef.current;
    const was = before.current;
    before.current = null;
    if (!box || !list) return;
    const still = reducedMotion();
    if (follow.current) pin(box, list);
    else {
      const records = items.filter((item, i) => item.kind === "rec" && added.has(keys[i])).length;
      if (records) setUnseen((n) => n + records);
    }
    // A snapshot's items are simply there
    if (backfill) return;
    // The newest message sent from here flies in from the field; the other new items come up
    // into place. The flight reads where the bubble lands before anything glides.
    const l = launch.current;
    let mine: TranscriptItem | undefined;
    if (l && performance.now() - l.at < LAUNCH_MS) for (const [i, item] of items.entries()) if (item.kind === "sent" && fresh.has(keys[i])) mine = item;
    const scroll = box.scrollTop;
    const h = box.clientHeight;
    const moves: [HTMLElement, number][] = [];
    /** How far the item above moved on the screen: a new item comes with what it follows. */
    let carry = 0;
    let entering = 0;
    items.forEach((item, i) => {
      const node = nodes.current.get(keys[i]);
      if (!node) return;
      const old = was?.tops.get(keys[i]);
      if (old === undefined) {
        if (!fresh.has(keys[i])) return;
        if (item === mine && rootRef.current && !still) {
          launch.current = null;
          const bubble = node.querySelector<HTMLElement>("[data-bubble]");
          const all = flights.current;
          const stop = bubble ? fly(rootRef.current, bubble, l!.rect, () => all.delete(stop!)) : null;
          if (stop) {
            all.add(stop);
            return;
          }
        }
        // Its rise first, so the glide adds to it
        riseIn(node, { delay: staggerDelay(entering++) });
        if (carry) moves.push([node, carry]);
        return;
      }
      // Each item from where it was on the screen to where it is now: one that did not move
      // (a sent message under the new record) stays still
      const dy = Math.max(-h, Math.min(h, old - was!.scroll - (node.offsetTop - scroll)));
      carry = Math.abs(dy) < 0.5 ? 0 : dy;
      if (carry) moves.push([node, carry]);
    });
    if (!still && was) glide(box, moves);
    // Runs when the thread gains, loses or replaces an item; `items` and `fresh` are this draw's
  }, [watch]);

  // Remember what this draw showed
  useLayoutEffect(() => {
    seen.current = rememberKeys(seen.current ?? new Set<string>(), keys);
    drawnSnapshot.current = snapshot;
    for (const item of items) if (item.kind === "rec" && item.sent) echoOf.current.set(recKeys[item.index], item.sent);
  });

  // A refused send shakes the composer, where its text is back
  const lastError = useRef(error);
  useEffect(() => {
    const was = lastError.current;
    lastError.current = error;
    if (!error || error === was || reducedMotion()) return;
    animate(
      formRef.current,
      [
        { transform: "none" },
        { transform: "translateX(-6px)" },
        { transform: "translateX(5px)" },
        { transform: "translateX(-4px)" },
        { transform: "translateX(3px)" },
        { transform: "translateX(-1px)" },
        { transform: "none" },
      ],
      { duration: 420, easing: EASE_OUT },
    );
  }, [error]);

  const toEnd = () => {
    const box = scrollRef.current;
    const list = listRef.current;
    if (!box || !list) return;
    follow.current = true;
    setUnseen(0);
    const end = endOf(box, list);
    seeking.current = end - box.scrollTop >= FOLLOW_PX;
    box.scrollTo({ top: end, behavior: reducedMotion() ? "auto" : "smooth" });
  };
  const stopSeeking = () => {
    seeking.current = false;
  };

  const submit = (priority: SendPriority) => {
    if (!canSend || empty || sending) return;
    follow.current = true;
    const field = fieldRef.current;
    launch.current = field ? { rect: field.getBoundingClientRect(), at: performance.now() } : null;
    if (priority === "next" && !reducedMotion())
      // The arrow goes out to the right and comes back in from the left
      animate(
        sendIcon.current,
        [
          { transform: "none", opacity: 1 },
          { transform: "translateX(14px)", opacity: 0, offset: 0.4 },
          { transform: "translateX(-12px)", opacity: 0, offset: 0.41 },
          { transform: "none", opacity: 1 },
        ],
        { duration: 520, easing: EASE_OUT },
      );
    onSend(priority);
    // The field has the focus for the next message: the button that sent this one has no text
    // to send now, and a disabled button drops the focus
    const area = areaRef.current;
    if (area && document.activeElement !== area) area.focus({ preventScroll: true });
  };

  // The second line of the strip: the call that waits on the operator, else the tool in flight
  const slot = session.pending
    ? {
        id: `asks:${session.pending.tool}:${session.pending.input ?? ""}`,
        text: `Asks: ${toolLine({ name: session.pending.tool, input: session.pending.input })}`,
        tone: NOTE_TEXT,
      }
    : session.tool
      ? { id: `tool:${session.tool.name}:${session.tool.input ?? ""}`, text: `⚙ ${toolLine(session.tool)}`, tone: TEXT_3 }
      : null;

  return (
    <div ref={rootRef} className="relative flex min-h-0 flex-1 flex-col">
      <div className={`flex h-9 shrink-0 items-center gap-1.5 border-b pr-1.5 ${LINE}`}>
        <button
          ref={backRef}
          type="button"
          onClick={onBack}
          aria-label="Back to the sessions"
          className={`flex h-9 w-9 shrink-0 items-center justify-center ${TEXT_2} ${PRESS}`}
        >
          <ChevronLeft aria-hidden className="size-5" />
        </button>
        <AgentLogo agent={session.agent} />
        <h3 className={`min-w-0 flex-1 truncate text-sm font-semibold ${TEXT}`} data-tip={session.cwd}>
          {sessionLabel(session)}
        </h3>
        <button
          type="button"
          onClick={() => onFullChange(!full)}
          aria-pressed={full}
          data-tip={full ? "Cut each record to its first 280 characters" : "Show each record in full, up to 4000 characters"}
          className={`rmng-sink flex h-7 shrink-0 items-center px-2 text-xs font-medium ${full ? `${R_PIECE} ${LIT}` : BUTTON}`}
        >
          Full
        </button>
        {canSend ? (
          // Past every tool and result line of the transcript, each a stop for the Tab key.
          // Hidden until it has the focus.
          <button
            type="button"
            onClick={() => areaRef.current?.focus()}
            onFocus={() => setSkipShown(true)}
            onBlur={() => setSkipShown(false)}
            className={skipShown ? `flex h-7 shrink-0 items-center whitespace-nowrap px-2 text-xs font-medium ${BUTTON}` : "sr-only"}
          >
            Go to the message field
          </button>
        ) : null}
      </div>

      <div className={`relative shrink-0 space-y-0.5 border-b px-3 py-1.5 ${LINE}`}>
        {/* Read out when the status changes (a new line), not when its time goes up */}
        <p
          aria-live="polite"
          aria-relevant="additions"
          className={`flex min-w-0 items-center gap-1.5 text-xs ${session.status === "waiting" && !gone ? NOTE_TEXT : TEXT_2}`}
        >
          <SessionDot session={session} />
          <span key={gone ? "ended" : session.status} className="rmng-fade-in min-w-0 truncate">
            {gone ? "ended" : statusLine(session, now)}
          </span>
        </p>
        {gone ? null : (
          <SwapText id={slot?.id ?? ""} className="h-4 font-mono text-[11px] leading-4">
            {slot ? (
              <span className={`block truncate ${slot.tone}`} data-tip={slot.text}>
                {slot.text}
              </span>
            ) : null}
          </SwapText>
        )}
        <StateLine status={gone ? "ended" : session.status} />
      </div>

      <div className="relative flex min-h-0 flex-1 flex-col">
        <div
          ref={scrollRef}
          data-transcript
          onScroll={(e) => {
            const box = e.currentTarget;
            const own = ownScroll.current;
            ownScroll.current = null;
            if (own !== null && Math.abs(box.scrollTop - own) < 1) return;
            const away = listRef.current ? endOf(box, listRef.current) - box.scrollTop : 0;
            if (seeking.current) {
              if (away >= FOLLOW_PX) return;
              seeking.current = false;
            }
            follow.current = away < FOLLOW_PX;
            if (follow.current && unseen) setUnseen(0);
          }}
          onScrollEnd={(e) => {
            // The smooth scroll stopped short of the end: the thread follows if it is near it
            if (!seeking.current) return;
            seeking.current = false;
            const box = e.currentTarget;
            follow.current = listRef.current ? endOf(box, listRef.current) - box.scrollTop < FOLLOW_PX : true;
          }}
          onWheel={stopSeeking}
          onTouchStart={stopSeeking}
          onPointerDown={stopSeeking}
          onKeyDown={stopSeeking}
          className="min-h-0 flex-1 overflow-y-auto overscroll-y-contain px-3 py-3"
        >
          {/* Positioned, so each item's `offsetTop` is its place in the thread */}
          <div ref={listRef} role="log" aria-label="Transcript" aria-live="polite" className="relative space-y-2">
            <BeforeChange watch={watch} onBefore={readBefore}>
              {/* An ended session loads nothing more: its stream is closed */}
              {loading && !gone && items.length === 0 ? (
                <p className={`rmng-fade-in text-sm ${TEXT_3}`}>Loading the transcript…</p>
              ) : items.length === 0 ? (
                <p className={`rmng-fade-in text-sm ${TEXT_3}`}>{gone ? "No transcript." : "Nothing in the transcript yet."}</p>
              ) : (
                items.map((item, i) => {
                  const key = keys[i];
                  const isNew = fresh.has(key);
                  return (
                    <div
                      key={key}
                      ref={(el) => {
                        if (el) nodes.current.set(key, el);
                        else nodes.current.delete(key);
                      }}
                    >
                      {item.kind === "rec"
                        ? recordElement({
                            rec: item.rec,
                            label: sidechainLabel(records, item.index),
                            agent: session.agent,
                            locale,
                            reveal: isNew && item.rec.k === "assistant",
                            tool: tools[item.index],
                            delivered: item.sent ?? echoOf.current.get(recKeys[item.index]),
                          })
                        : sentElement(item.sent)}
                    </div>
                  );
                })
              )}
            </BeforeChange>
          </div>
        </div>
        {/* What came while the thread was scrolled up; a press goes to the end */}
        <button
          type="button"
          onClick={toEnd}
          data-shown={unseen > 0}
          inert={unseen === 0}
          aria-label={`${unseen} new, go to the end`}
          className="rmng-pill glass glass-thick glass-control absolute inset-x-0 bottom-2 z-10 mx-auto flex h-7 w-fit items-center gap-1 rounded-full pl-2 pr-3 text-xs font-medium"
        >
          <ArrowDown aria-hidden className="size-3.5" />
          <span key={unseen} className="rmng-pop-in inline-block tabular-nums">
            {unseen}
          </span>
          new
        </button>
      </div>

      {error ? <ErrorLine message={error} onDismiss={onDismissError} /> : null}

      {gone ? (
        <p className={`rmng-fade-in shrink-0 border-t px-3 py-2 text-xs ${LINE} ${NOTE} ${TEXT_2}`}>This session ended.</p>
      ) : readOnly ? (
        <div className={`shrink-0 space-y-1.5 border-t px-3 py-2 ${LINE} ${NOTE}`}>
          <p className={`flex items-start gap-1.5 text-xs ${TEXT_2}`}>
            <Lock aria-hidden className="mt-px size-3.5 shrink-0" />
            <span>
              <span className="font-medium">Read only.</span> {readOnly}
            </span>
          </p>
          {session.keys ? (
            <KeyRow onKey={onKey} press={keyPress} busy={atWork(session.status)} attention={session.status === "waiting"} />
          ) : null}
        </div>
      ) : (
        <form
          ref={formRef}
          data-composer
          className={`flex shrink-0 flex-col gap-1.5 border-t p-1.5 ${LINE}`}
          onSubmit={(e) => {
            e.preventDefault();
            submit("next");
          }}
        >
          {notice ? <p className={`rmng-fade-in px-1 text-xs ${NOTE_TEXT}`}>{notice}</p> : null}
          {/* The field grows with its text up to eight lines, as the assistant's does: a
              hidden copy of the text in the same grid cell sizes the cell */}
          <div className="flex items-center gap-1.5">
            <div ref={fieldRef} className="grid min-w-0 flex-1">
              <div
                aria-hidden
                className="invisible max-h-[174px] overflow-hidden whitespace-pre-wrap break-words border px-2 py-1.5 text-sm leading-5 [grid-area:1/1]"
              >
                {input}{" "}
              </div>
              <textarea
                ref={areaRef}
                value={input}
                rows={1}
                aria-label="Message to the session"
                onChange={(e) => onInputChange(e.target.value)}
                onKeyDown={(e) => {
                  if (e.key === "Enter" && !e.shiftKey && !e.nativeEvent.isComposing) {
                    e.preventDefault();
                    submit("next");
                  }
                }}
                placeholder="Message this session…  (Enter to send)"
                className={`min-w-0 resize-none overflow-y-auto whitespace-pre-wrap break-words px-2 py-1.5 text-sm leading-5 [grid-area:1/1] placeholder:truncate placeholder:text-black/40 dark:placeholder:text-white/40 ${FIELD}`}
              />
            </div>
            <button
              type="submit"
              disabled={empty || sending !== null}
              aria-label="Send: the session reads it when its current step is done"
              data-tip="Send: the session reads it when its current step is done"
              // A mouse or a finger leaves the focus in the field (a phone's keyboard stays up)
              onMouseDown={(e) => e.preventDefault()}
              className={`rmng-sink rmng-sink-inset ${SQUARE} ${DONE_BUTTON}`}
            >
              <SendHorizontal ref={sendIcon} aria-hidden className="size-4" />
            </button>
          </div>
          <div className="flex flex-wrap items-center gap-1.5">
            <HoldButton
              label="Interrupt and send"
              hint="Hold to interrupt"
              disabled={empty || sending !== null}
              keepFocus
              onHold={() => submit("now")}
              className={`flex h-[34px] items-center gap-1.5 px-2.5 text-xs font-medium disabled:opacity-40 ${BUTTON}`}
            >
              <Zap aria-hidden className="size-3.5" />
              Interrupt and send
            </HoldButton>
            {session.keys ? (
              <div className="ml-auto">
                <KeyRow onKey={onKey} press={keyPress} busy={atWork(session.status)} attention={session.status === "waiting"} />
              </div>
            ) : null}
          </div>
        </form>
      )}
    </div>
  );
}
