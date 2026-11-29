// The moving parts of the Sessions pane and the assistant's switch. Each one is presentational:
// it draws from its props and moves when they change, with no data of its own. The tokens are in
// `~/lib/motion.ts`, the keyframes in `~/motion.css`.
//
// - `FlipList`: rows glide to their new places when the order changes (FLIP).
// - `PaneStack`: two panes in one place, one shown; a change slides one out and the other in.
// - `Slide`: a pane that slides in from a side when it mounts.
// - `WordReveal`: a new message's words come in one after another, once.
// - `SweepLine`: the 1 px busy line with a light that travels along it.
// - `ToolGlyph`: a tool call's spinner, which turns into a check or a cross when its result comes.
// - `HoldButton`: a button that acts after a 600 ms press, with a ring that fills around it.
// - `CountBadge`: a small count that pops in.
// - `SwapText`: one line in a slot of its own size; a new text crossfades in over the old one.
import {
  Component,
  createRef,
  type KeyboardEvent as ReactKeyboardEvent,
  type PointerEvent as ReactPointerEvent,
  type ReactNode,
  useEffect,
  useLayoutEffect,
  useRef,
  useState,
} from "react";

import {
  animate,
  DURATION,
  EASE_IN,
  EASE_OUT,
  fadeAndMove,
  REVEAL_MS,
  reducedMotion,
  revealTokens,
  riseIn,
  spring,
  SPRINGS,
  staggerDelay,
  syncLoops,
} from "~/lib/motion";
import type { ToolState } from "~/lib/sessions";

// ---- FlipList ----

interface FlipListProps {
  /** The rows' ids, in order. Each row is an element with `data-flip` set to its id. */
  ids: readonly string[];
  /** The rows come in one after another when the list first draws. */
  appear?: boolean;
  className?: string;
  "aria-label"?: string;
  children: ReactNode;
}

const sameIds = (a: readonly string[], b: readonly string[]) => a.length === b.length && a.every((id, i) => id === b[i]);

/** A list whose rows glide to their new places: when the order changes, and when a row above
 *  them grows or shrinks (a card that gains its tool line). Each row's place is read just
 *  before React changes the list and just after, and the row is drawn back at its old place
 *  and let go (FLIP, 220 ms, ease out). The places are the layout's, with no transform in
 *  them, and each glide adds to the ones still running, so a glide that starts mid-glide goes
 *  on from where the row is. In a reorder, a row that rises is lifted over the others it
 *  passes: a solid fill, a shadow, a little larger on the way. A new row comes up into its
 *  place.
 *
 *  A class component for `getSnapshotBeforeUpdate`, the one hook that runs before React
 *  changes the DOM. */
export class FlipList extends Component<FlipListProps> {
  private list = createRef<HTMLUListElement>();

  private rows(): HTMLElement[] {
    const el = this.list.current;
    return el ? ([...el.children] as HTMLElement[]).filter((c) => c.dataset.flip) : [];
  }

  componentDidMount() {
    if (!this.props.appear || reducedMotion()) return;
    this.rows().forEach((row, i) => riseIn(row, { delay: staggerDelay(i), duration: DURATION.short }));
  }

  getSnapshotBeforeUpdate(): Map<string, number> | null {
    if (reducedMotion()) return null;
    const tops = new Map<string, number>();
    for (const row of this.rows()) tops.set(row.dataset.flip!, row.offsetTop);
    return tops;
  }

  componentDidUpdate(prev: FlipListProps, _state: unknown, before: Map<string, number> | null) {
    const rows = this.rows();
    const reordered = !sameIds(prev.ids, this.props.ids);
    // A row React moved has its endless animations started again (the sweep, a waiting dot's
    // breath): each goes back to where the page's clock has it
    if (reordered) for (const row of rows) syncLoops(row);
    if (!before) return;
    // Reads, then writes: one layout for the whole list
    const tops = rows.map((row) => row.offsetTop);
    let entering = 0;
    rows.forEach((row, i) => {
      const was = before.get(row.dataset.flip!);
      if (was === undefined) {
        riseIn(row, { delay: staggerDelay(entering++), duration: DURATION.short });
        return;
      }
      const dy = was - tops[i];
      if (Math.abs(dy) < 0.5) return;
      // A row that rises in a reorder is lifted over the ones it passes (`[data-lifted]` in
      // `~/motion.css`); one that only follows a card above it as it changes size just glides
      const lift = reordered && dy > 0;
      if (lift) row.dataset.lifted = "";
      const a = animate(
        row,
        lift
          ? [
              { transform: `translateY(${dy}px)` },
              { transform: `translateY(${dy * 0.35}px) scale(1.015)`, offset: 0.55 },
              { transform: "none" },
            ]
          : [{ transform: `translateY(${dy}px)` }, { transform: "none" }],
        { id: "flip", duration: lift ? DURATION.short + 60 : DURATION.short, easing: EASE_OUT, composite: "add" },
      );
      if (!lift) return;
      const done = () => {
        delete row.dataset.lifted;
      };
      if (a) {
        a.onfinish = done;
        a.oncancel = done;
      } else done();
    });
  }

  render() {
    // Positioned, so each row's `offsetTop` is its place in the list
    return (
      <ul ref={this.list} aria-label={this.props["aria-label"]} className={`relative ${this.props.className ?? ""}`}>
        {this.props.children}
      </ul>
    );
  }
}

// ---- PaneStack ----

/** Two (or more) panes in one place, one shown. The others stay mounted, laid out but not
 *  drawn, and take no focus or press (`inert`), so a half-typed message in one is still there
 *  after a switch and a pane can tell it is on the screen. The panes are in a row, left to
 *  right, as the switch's pieces are: a change pushes the old pane out to its side and brings
 *  the new one in from the other, side by side, with the spring the switch's lit piece moves
 *  with (`settle`). Under reduced motion the old one fades out, then the new one in. */
export function PaneStack({ active, panes }: { active: string; panes: { id: string; node: ReactNode }[] }) {
  const refs = useRef(new Map<string, HTMLDivElement>());
  const prev = useRef(active);
  const leavingAnim = useRef<Animation | null>(null);
  const [leaving, setLeaving] = useState<string | null>(null);

  useLayoutEffect(() => {
    const from = prev.current;
    prev.current = active;
    if (from === active) return;
    leavingAnim.current?.cancel();
    leavingAnim.current = null;
    const ids = panes.map((p) => p.id);
    const dir = ids.indexOf(active) > ids.indexOf(from) ? 1 : -1;
    const still = reducedMotion();
    const s = spring(SPRINGS.settle);
    const enter = animate(
      refs.current.get(active),
      still
        ? [{ opacity: 0 }, { opacity: 1 }]
        : [{ transform: `translateX(${dir * 100}%)` }, { transform: "none" }],
      still ? { duration: DURATION.micro, delay: DURATION.micro, easing: EASE_OUT, fill: "backwards" } : s,
    );
    const out = animate(
      refs.current.get(from),
      still
        ? [{ opacity: 1 }, { opacity: 0 }]
        : [{ transform: "none" }, { transform: `translateX(${-dir * 100}%)` }],
      still ? { duration: DURATION.micro, easing: EASE_IN, fill: "forwards" } : { ...s, fill: "forwards" },
    );
    if (!enter || !out) return;
    leavingAnim.current = out;
    setLeaving(from);
    out.onfinish = () => setLeaving((l) => (l === from ? null : l));
    // `panes` is read for their order only, which does not change
  }, [active]);

  // The pane that went out is hidden now: its held end state can go
  useLayoutEffect(() => {
    if (leaving === null && leavingAnim.current) {
      leavingAnim.current.cancel();
      leavingAnim.current = null;
    }
  }, [leaving]);

  return (
    <div className="grid min-h-0 flex-1 grid-cols-[minmax(0,1fr)] grid-rows-[minmax(0,1fr)] overflow-hidden">
      {panes.map((p) => {
        const on = p.id === active;
        const drawn = on || p.id === leaving;
        return (
          <div
            key={p.id}
            ref={(el) => {
              if (el) refs.current.set(p.id, el);
              else refs.current.delete(p.id);
            }}
            inert={!on}
            data-pane={p.id}
            className={`flex min-h-0 min-w-0 flex-col [grid-area:1/1] ${drawn ? "" : "invisible rmng-paused"} ${on ? "" : "pointer-events-none"}`}
          >
            {p.node}
          </div>
        );
      })}
    </div>
  );
}

// ---- Slide ----

/** A pane that slides in from a side when it mounts, 20 px with a fade (300 ms, ease out), as a
 *  piece that comes in does (`~/desk/GLASS.md`). The glass in it stays frosted on the way
 *  (`fadeAndMove`). `appear` false: it is simply there. */
export function Slide({
  from,
  appear = true,
  className = "flex min-h-0 flex-1 flex-col",
  children,
}: {
  from: "left" | "right";
  appear?: boolean;
  className?: string;
  children: ReactNode;
}) {
  const ref = useRef<HTMLDivElement>(null);
  useLayoutEffect(() => {
    if (!appear) return;
    const still = reducedMotion();
    fadeAndMove(
      ref.current,
      still ? "none" : `translateX(${from === "right" ? 20 : -20}px)`,
      { duration: still ? DURATION.micro : 300, easing: EASE_OUT, fill: "backwards" },
      true,
    );
    // Once, on mount
  }, []);
  return (
    <div ref={ref} className={className}>
      {children}
    </div>
  );
}

// ---- WordReveal ----

/** A message's text. `animate`: its words come in one after another, all of them started
 *  within 300 ms, the first time it draws; a text that draws with no reveal is plain text.
 *  Only the first 60 words go one by one; the rest comes in as one piece at the end. A text
 *  that was revealed keeps its pieces once they are in, with no animation on them: the same
 *  nodes, so a live region (the transcript's log) does not read the text out a second time. */
export function WordReveal({ text, animate: on }: { text: string; animate: boolean }) {
  const [revealed] = useState(on);
  const [revealing, setRevealing] = useState(on);
  useEffect(() => {
    if (!revealing) return;
    const t = window.setTimeout(() => setRevealing(false), REVEAL_MS + 200);
    return () => window.clearTimeout(t);
  }, [revealing]);
  if (!revealed) return <>{text}</>;
  const { tokens, words, rest } = revealTokens(text);
  const step = REVEAL_MS / Math.max(1, words);
  const word = revealing ? "rmng-word" : undefined;
  let w = 0;
  return (
    <>
      {tokens.map((t, i) =>
        /^\s+$/.test(t) ? (
          t
        ) : (
          <span key={i} className={word} style={revealing ? { animationDelay: `${Math.round(w++ * step)}ms` } : undefined}>
            {t}
          </span>
        ),
      )}
      {rest ? (
        <span className={word} style={revealing ? { animationDelay: `${REVEAL_MS}ms` } : undefined}>
          {rest}
        </span>
      ) : null}
    </>
  );
}

// ---- SweepLine ----

/** The busy line: 1 px, a faint track and a light that travels along it, 1600 ms a pass.
 *  `tone` waiting: amber, and it breathes instead. Place it with `className` (absolute). */
export function SweepLine({ tone = "busy", className = "" }: { tone?: "busy" | "waiting"; className?: string }) {
  const ref = useRef<HTMLSpanElement>(null);
  // On the page's clock (`syncLoops`): every line's light is at the same place, and a line
  // that comes back mid-pass does not start over
  useLayoutEffect(() => syncLoops(ref.current), [tone]);
  if (tone === "waiting")
    return <span ref={ref} aria-hidden className={`pointer-events-none h-px rmng-breathe bg-amber-500/80 ${className}`} />;
  return (
    <span ref={ref} aria-hidden className={`pointer-events-none h-px overflow-hidden bg-blue-500/15 ${className}`}>
      <span className="rmng-sweep block h-full" />
    </span>
  );
}

// ---- ToolGlyph ----

const GLYPH_TIP: Record<ToolState, string> = {
  running: "Running",
  asks: "Waiting for your answer",
  done: "Done",
  failed: "Failed",
  stopped: "No result",
};

/** A tool call's state, 12 px. In flight: an arc that turns. Waiting on the operator: an amber
 *  ring that breathes. Done: a green check; failed: a red cross. When the result comes while
 *  the glyph is on the screen, the arc shrinks away and the check draws itself and pops. */
export function ToolGlyph({ state, className = "" }: { state: ToolState; className?: string }) {
  // What it was when it first drew: a call already done when the transcript opened just shows it
  const [first] = useState(state);
  const inFlight = state === "running" || state === "asks";
  const morph = !inFlight && (first === "running" || first === "asks");
  // Calls in flight together turn together (`syncLoops`)
  const ref = useRef<SVGSVGElement>(null);
  useLayoutEffect(() => syncLoops(ref.current), [state]);
  return (
    <svg
      ref={ref}
      viewBox="0 0 16 16"
      aria-label={GLYPH_TIP[state]}
      data-tip={GLYPH_TIP[state]}
      data-tool-state={state}
      className={`size-3 shrink-0 overflow-visible ${className}`}
      fill="none"
      strokeLinecap="round"
      strokeLinejoin="round"
    >
      {state === "running" || morph ? (
        <g className={morph ? "rmng-glyph-out" : ""}>
          <circle cx="8" cy="8" r="6" strokeWidth="2" className="stroke-blue-500/20" />
          <circle
            cx="8"
            cy="8"
            r="6"
            strokeWidth="2"
            pathLength={100}
            strokeDasharray="28 100"
            className="rmng-spin stroke-blue-500"
          />
        </g>
      ) : null}
      {state === "asks" ? <circle cx="8" cy="8" r="5.5" strokeWidth="2" className="rmng-breathe stroke-amber-500" /> : null}
      {state === "stopped" ? <circle cx="8" cy="8" r="4.5" strokeWidth="1.5" className="stroke-black/30 dark:stroke-white/30" /> : null}
      {state === "done" ? (
        <path
          d="M3.5 8.5 6.5 11.5 12.5 4.5"
          strokeWidth="2"
          pathLength={1}
          className={`stroke-emerald-600 dark:stroke-emerald-400 ${morph ? "rmng-draw rmng-pop" : ""}`}
        />
      ) : null}
      {state === "failed" ? (
        <path
          d="M4.5 4.5l7 7M11.5 4.5l-7 7"
          strokeWidth="2"
          pathLength={1}
          className={`stroke-rose-600 dark:stroke-rose-400 ${morph ? "rmng-draw rmng-pop" : ""}`}
        />
      ) : null}
    </svg>
  );
}

// ---- HoldButton ----

/** How long a press must last. */
export const HOLD_MS = 600;

/** A button that acts only after a press of 600 ms (a mouse, a finger, or Space or Enter held):
 *  for an action that must never happen by accident. A ring fills around it as it is held, and
 *  goes back if it is let go early, with the hint over it. Under reduced motion the ring
 *  does not travel: it is drawn whole and grows from faint to full. */
export function HoldButton({
  onHold,
  disabled = false,
  hint,
  className = "",
  label,
  keepFocus = false,
  children,
}: {
  onHold: () => void;
  disabled?: boolean;
  /** What a short press says ("Hold to interrupt"). */
  hint: string;
  className?: string;
  /** Its name for a screen reader and the tooltip. */
  label: string;
  /** A mouse or a finger leaves the focus where it is (in the composer's field, so a phone's
   *  keyboard stays up). The keyboard still reaches it with Tab. */
  keepFocus?: boolean;
  children: ReactNode;
}) {
  const button = useRef<HTMLButtonElement>(null);
  const ring = useRef<SVGRectElement>(null);
  const [size, setSize] = useState<{ w: number; h: number } | null>(null);
  const [hintAt, setHintAt] = useState(0);
  const hold = useRef<{ anim: Animation | null; timer: number } | null>(null);
  const onHoldRef = useRef(onHold);
  onHoldRef.current = onHold;

  // The ring's size is the button's, measured
  useLayoutEffect(() => {
    const el = button.current;
    if (!el) return;
    const read = () => setSize((s) => (s && s.w === el.offsetWidth && s.h === el.offsetHeight ? s : { w: el.offsetWidth, h: el.offsetHeight }));
    read();
    if (typeof ResizeObserver === "undefined") return;
    const ro = new ResizeObserver(read);
    ro.observe(el);
    return () => ro.disconnect();
  }, []);

  const fire = () => {
    const h = hold.current;
    if (!h) return;
    hold.current = null;
    window.clearTimeout(h.timer);
    h.anim?.cancel();
    onHoldRef.current();
    try {
      navigator.vibrate?.(12);
    } catch {
      // No vibration here
    }
    if (!reducedMotion()) {
      animate(
        ring.current,
        [
          { strokeDashoffset: 0, opacity: 1, transform: "scale(1)" },
          { strokeDashoffset: 0, opacity: 0, transform: "scale(1.08)" },
        ],
        {
          duration: 320,
          easing: EASE_OUT,
        },
      );
      const s = spring(SPRINGS.bouncy);
      animate(button.current, [{ transform: "scale(0.94)" }, { transform: "none" }], s);
    }
  };

  const start = () => {
    if (disabled || hold.current) return;
    const still = reducedMotion();
    const anim = animate(
      ring.current,
      still
        ? [
            { strokeDashoffset: 0, opacity: 0.15 },
            { strokeDashoffset: 0, opacity: 1 },
          ]
        : [
            { strokeDashoffset: 100, opacity: 1 },
            { strokeDashoffset: 0, opacity: 1 },
          ],
      { duration: HOLD_MS, easing: "linear", fill: "forwards" },
    );
    hold.current = { anim, timer: window.setTimeout(fire, HOLD_MS) };
  };

  const stop = () => {
    const h = hold.current;
    if (!h) return;
    hold.current = null;
    window.clearTimeout(h.timer);
    // Let go too soon: say how it works
    setHintAt(Date.now());
    // The ring goes back from where it got to
    const a = h.anim;
    if (!a) return;
    const done = Math.min(1, Number(a.currentTime ?? 0) / HOLD_MS);
    a.cancel();
    if (reducedMotion()) return;
    animate(ring.current, [{ strokeDashoffset: 100 * (1 - done), opacity: 1 }, { strokeDashoffset: 100, opacity: 1 }], {
      duration: Math.max(80, 180 * done),
      easing: EASE_OUT,
    });
  };

  useEffect(() => () => window.clearTimeout(hold.current?.timer), []);
  useEffect(() => {
    // `stop` reads refs only
    if (disabled) stop();
  }, [disabled]);

  const keyDown = (e: ReactKeyboardEvent) => {
    if ((e.key === " " || e.key === "Enter") && !e.repeat) {
      e.preventDefault();
      start();
    }
  };
  const keyUp = (e: ReactKeyboardEvent) => {
    if (e.key === " " || e.key === "Enter") stop();
  };
  const down = (e: ReactPointerEvent<HTMLButtonElement>) => {
    if (e.button !== 0) return;
    try {
      e.currentTarget.setPointerCapture(e.pointerId);
    } catch {
      // A pointer the page did not see go down
    }
    start();
  };

  // The ring sits 3 px outside the button, so its corners are the button's 10 px plus 3
  const pad = 3;
  return (
    <span className="relative inline-flex shrink-0">
      <button
        ref={button}
        type="button"
        disabled={disabled}
        aria-label={`${label} (press and hold)`}
        data-tip={`${label}: press and hold`}
        onPointerDown={down}
        onMouseDown={keepFocus ? (e) => e.preventDefault() : undefined}
        onPointerUp={stop}
        onPointerCancel={stop}
        onLostPointerCapture={stop}
        onKeyDown={keyDown}
        onKeyUp={keyUp}
        onBlur={stop}
        onClick={(e) => e.preventDefault()}
        onContextMenu={(e) => e.preventDefault()}
        className={`touch-none select-none [-webkit-touch-callout:none] ${className}`}
      >
        {children}
      </button>
      {size ? (
        <svg
          aria-hidden
          className="pointer-events-none absolute overflow-visible text-neutral-900 dark:text-white"
          style={{ left: -pad, top: -pad, width: size.w + 2 * pad, height: size.h + 2 * pad }}
        >
          <rect
            ref={ring}
            x={1}
            y={1}
            width={size.w + 2 * pad - 2}
            height={size.h + 2 * pad - 2}
            rx={10 + pad - 1}
            fill="none"
            stroke="currentColor"
            strokeWidth={2}
            pathLength={100}
            strokeDasharray="100 100"
            strokeDashoffset={100}
            strokeLinecap="round"
            style={{ transformBox: "fill-box", transformOrigin: "center" }}
          />
        </svg>
      ) : null}
      {hintAt ? (
        <span
          key={hintAt}
          role="status"
          onAnimationEnd={() => setHintAt(0)}
          className="rmng-hint glass glass-thick pointer-events-none absolute bottom-full left-0 z-10 mb-2 whitespace-nowrap rounded-md px-2 py-1 text-xs"
        >
          {hint}
        </span>
      ) : null}
    </span>
  );
}

// ---- CountBadge ----

/** A small count, a drop of red glass as the tabs' counts are (`~/desk/GLASS.md`, Color): it
 *  pops in when it comes, and again when the number changes. Nothing at 0. */
export function CountBadge({ n, label }: { n: number; label: string }) {
  if (n <= 0) return null;
  return (
    <span
      key={n}
      aria-label={label}
      data-tip={label}
      className="rmng-pop-in inline-flex h-4 min-w-4 items-center justify-center rounded-full bg-rose-500 px-1 text-[10px] font-semibold leading-none text-white shadow-[inset_0_1px_0_rgb(255_255_255/0.4),0_1px_2px_rgb(0_0_0/0.45)]"
    >
      {n}
    </span>
  );
}

// ---- SwapText ----

/** One line of text in a slot that keeps its size. When `id` changes, the old text goes up and
 *  out where it is while the new one comes up and in over it; a text that changes under the
 *  same id (a running time) changes in place. `id` "": the slot is empty (the old text still
 *  goes out). Under reduced motion both only fade. */
export function SwapText({ id, children, className = "" }: { id: string; children?: ReactNode; className?: string }) {
  const last = useRef<{ id: string; node: ReactNode }>({ id, node: children });
  const [out, setOut] = useState<{ key: string; node: ReactNode } | null>(null);
  /** The id that came in moving: none on the first draw. */
  const [entered, setEntered] = useState<string | null>(null);
  const seq = useRef(0);
  useLayoutEffect(() => {
    const was = last.current;
    last.current = { id, node: children };
    if (was.id === id) return;
    setEntered(id);
    if (was.id) setOut({ key: `${was.id}#${++seq.current}`, node: was.node });
  });
  // The old text goes when its animation ends, or after a moment if none ran (a paused pane)
  useEffect(() => {
    if (!out) return;
    const t = window.setTimeout(() => setOut((o) => (o === out ? null : o)), 600);
    return () => window.clearTimeout(t);
  }, [out]);
  return (
    <span className={`grid min-w-0 grid-cols-[minmax(0,1fr)] overflow-hidden ${className}`}>
      {out ? (
        <span key={out.key} aria-hidden onAnimationEnd={() => setOut(null)} className="rmng-swap-out truncate [grid-area:1/1]">
          {out.node}
        </span>
      ) : null}
      {id ? (
        <span key={id} className={`truncate [grid-area:1/1] ${entered === id ? "rmng-swap-in" : ""}`}>
          {children}
        </span>
      ) : null}
    </span>
  );
}

// ---- DrawnCheck ----

/** A check that draws itself and pops when it mounts: a confirmation (a message the session
 *  now has). */
export function DrawnCheck({ className = "size-3" }: { className?: string }) {
  return (
    <svg viewBox="0 0 16 16" aria-hidden className={`shrink-0 overflow-visible ${className}`} fill="none" strokeLinecap="round" strokeLinejoin="round">
      <path d="M3.5 8.5 6.5 11.5 12.5 4.5" strokeWidth="2" pathLength={1} className="rmng-draw rmng-pop stroke-current" />
    </svg>
  );
}
