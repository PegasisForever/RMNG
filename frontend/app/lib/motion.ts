// The motion tokens of the Sessions pane and the assistant's switch, and the small helpers
// that run them. The tokens are the ones the watch uses (DESIGN.md, "Motion tokens"), so one
// state change moves the same way on every surface.
//
// Everything animates `transform` and `opacity` only, on the compositor. The CSS half (the
// keyframes, the sweep, the springs as CSS `linear()` curves) is in `../motion.css`.
//
// Reduced motion: `reducedMotion()` is read when an animation is about to start, so a change
// of the OS setting takes effect at once. Under it, nothing moves across the screen: the
// helpers below skip movement, and the CSS keeps short fades only.

/** Ease out with a long tail: a piece slowing into its place (Material's emphasized
 *  decelerate). */
export const EASE_EMPHASIZED = "cubic-bezier(0.05, 0.7, 0.1, 1)";
/** A plain strong ease out: a control's light, a row's glide. */
export const EASE_OUT = "cubic-bezier(0.2, 0, 0, 1)";
/** Ease in: a piece on its way out. */
export const EASE_IN = "cubic-bezier(0.3, 0, 0.8, 0.15)";

/** Tween durations, ms. */
export const DURATION = { micro: 120, short: 220, medium: 360, long: 560 } as const;
/** The delay between two items of a list coming in, and the most items that wait for it. */
export const STAGGER_MS = 28;
export const STAGGER_CAP = 8;

/** The delay of the `i`th item of a staggered entry. */
export function staggerDelay(i: number): number {
  return Math.min(i, STAGGER_CAP) * STAGGER_MS;
}

/** The OS asks for reduced motion. False where there is no `matchMedia` (a test page). */
export function reducedMotion(): boolean {
  return (
    typeof window !== "undefined" &&
    typeof window.matchMedia === "function" &&
    window.matchMedia("(prefers-reduced-motion: reduce)").matches
  );
}

/** A damped spring, as Compose names it: the damping ratio (1 is critical, under 1 overshoots)
 *  and the stiffness, for a unit mass. */
export interface SpringSpec {
  damping: number;
  stiffness: number;
}

export const SPRINGS = {
  /** Presses, toggles, chips. */
  snappy: { damping: 0.8, stiffness: 800 },
  /** Layout changes, list reorders, a piece settling in its place. */
  settle: { damping: 0.85, stiffness: 380 },
  /** Confirmations only: a check, a count that changed. */
  bouncy: { damping: 0.55, stiffness: 500 },
} satisfies Record<string, SpringSpec>;

/** Where the spring is at `t` seconds, going from 0 to 1 from rest. */
export function springAt({ damping: z, stiffness }: SpringSpec, t: number): number {
  const w0 = Math.sqrt(stiffness);
  if (z < 1) {
    const wd = w0 * Math.sqrt(1 - z * z);
    return 1 - Math.exp(-z * w0 * t) * (Math.cos(wd * t) + ((z * w0) / wd) * Math.sin(wd * t));
  }
  // Critically damped (an overdamped spec is drawn as critical: close enough for a UI)
  return 1 - Math.exp(-w0 * t) * (1 + w0 * t);
}

/** How long the spring takes to come within 0.1 % of its end and stay there, ms. */
export function springDuration(spec: SpringSpec): number {
  const w0 = Math.sqrt(spec.stiffness);
  const z = Math.min(spec.damping, 0.999);
  // The envelope of the oscillation bounds the distance to the end
  const t = Math.log(1000 / Math.sqrt(1 - z * z)) / (z * w0);
  return Math.round(t * 1000);
}

/** The spring as a CSS `linear()` easing over its own duration: one point per frame at 60 fps,
 *  at most 48. */
export function springLinear(spec: SpringSpec): { easing: string; duration: number } {
  const duration = springDuration(spec);
  const n = Math.max(12, Math.min(48, Math.round(duration / (1000 / 60))));
  const points: string[] = [];
  for (let i = 0; i <= n; i++) {
    const v = i === n ? 1 : springAt(spec, ((i / n) * duration) / 1000);
    points.push(String(Math.round(v * 10_000) / 10_000));
  }
  return { easing: `linear(${points.join(", ")})`, duration };
}

/** A cubic-bezier stand-in for a browser with no `linear()`: an overshoot for a bouncy spring,
 *  a strong ease out for the others. */
function springFallback(spec: SpringSpec): string {
  return spec.damping < 0.7 ? "cubic-bezier(0.34, 1.56, 0.64, 1)" : EASE_OUT;
}

let linearOk: boolean | null = null;
function supportsLinear(): boolean {
  if (linearOk === null) {
    linearOk = typeof CSS !== "undefined" && typeof CSS.supports === "function" && CSS.supports("animation-timing-function", "linear(0, 1)");
  }
  return linearOk;
}

/** The timing of a spring for the Web Animations API: its `linear()` curve where the browser
 *  has one, else a cubic-bezier over the same duration. */
export function spring(spec: SpringSpec): { easing: string; duration: number } {
  const curve = springLinear(spec);
  return supportsLinear() ? curve : { easing: springFallback(spec), duration: curve.duration };
}

/** `el.animate(...)` where the page has the Web Animations API, else nothing (a test page). */
export function animate(
  el: Element | null | undefined,
  keyframes: Keyframe[],
  options: KeyframeAnimationOptions,
): Animation | null {
  if (!el || typeof (el as HTMLElement).animate !== "function") return null;
  try {
    return el.animate(keyframes, options);
  } catch {
    return null;
  }
}

/** A text cut into words for a word-by-word reveal: the words and the runs of white space
 *  between them in order (white space is kept as it is, for `pre-wrap`), up to `max` words,
 *  and the rest of the text in one piece. */
export function revealTokens(text: string, max = 60): { tokens: string[]; words: number; rest: string } {
  const parts = text.split(/(\s+)/);
  const tokens: string[] = [];
  let words = 0;
  let i = 0;
  for (; i < parts.length && words < max; i++) {
    if (parts[i] === "") continue;
    tokens.push(parts[i]);
    if (!/^\s+$/.test(parts[i])) words++;
  }
  return { tokens, words, rest: parts.slice(i).join("") };
}

/** How long a word reveal takes in all: the last word starts by then. */
export const REVEAL_MS = 300;

/** What a fade of `el` sets the opacity of: `el` itself, unless glass is in it. An element
 *  under full opacity is a backdrop root (`~/desk/GLASS.md`, Rules for the code): the glass in it
 *  would blur nothing for the whole fade, look clear, and turn frosted at its end. So then the
 *  glass and the pieces beside it fade, each on its own. `onScreen`: only those in the window
 *  (a pane with a long thread in it); the rest are out of sight and need no fade. */
export function fadeTargets(el: Element, onScreen = false): Element[] {
  if (!el.querySelector(".glass")) return [el];
  const out: Element[] = [];
  const h = typeof window === "undefined" ? Infinity : window.innerHeight;
  const walk = (node: Element) => {
    for (const c of node.children) {
      if (onScreen) {
        const r = c.getBoundingClientRect();
        if (r.bottom < 0 || r.top > h) continue;
      }
      if (c.classList.contains("glass") || !c.querySelector(".glass")) out.push(c);
      else walk(c);
    }
  };
  walk(el);
  return out;
}

/** The opacity `el` has now: what a fade in goes up to (a dim piece stays dim, a hidden one
 *  hidden). */
function opacityOf(el: Element): number {
  const o = parseFloat(getComputedStyle(el).opacity);
  return Number.isFinite(o) ? o : 1;
}

/** `el` fades in while it comes from the transform `from` to its place, with one timing, its
 *  glass frosted all the way (`fadeTargets`). Each piece fades up to the opacity it has. Answers
 *  the move, or the fade of `el` itself when it has no glass. */
export function fadeAndMove(
  el: Element | null | undefined,
  from: string,
  timing: KeyframeAnimationOptions,
  onScreen = false,
): Animation | null {
  if (!el || typeof (el as HTMLElement).animate !== "function") return null;
  const targets = fadeTargets(el, onScreen);
  if (targets.length === 1 && targets[0] === el) {
    const to = opacityOf(el);
    return animate(el, [{ opacity: 0, transform: from }, { opacity: to, transform: "none" }], timing);
  }
  for (const t of targets) {
    const to = opacityOf(t);
    if (to > 0) animate(t, [{ opacity: 0 }, { opacity: to }], timing);
  }
  return animate(el, [{ transform: from }, { transform: "none" }], timing);
}

/** A piece that just arrived comes up into its place and in: `distance` px (8), in `duration`
 *  ms (180), after `delay`, with a plain ease out (the emphasized curve would cover three
 *  quarters of it in the first frames, and it would pop). Under reduced motion it only fades
 *  in. */
export function riseIn(
  el: Element | null | undefined,
  { delay = 0, distance = 8, duration = 180 }: { delay?: number; distance?: number; duration?: number } = {},
): Animation | null {
  const still = reducedMotion();
  return fadeAndMove(el, still ? "none" : `translateY(${distance}px)`, {
    duration: still ? DURATION.micro : duration,
    delay,
    easing: EASE_OUT,
    fill: "backwards",
  });
}

/** Puts every endless animation in `el` (and in what it holds, `subtree`) on the page's clock:
 *  each loop is where it would be had it started when the page loaded. Two loops of one kind
 *  are then in step, and a loop whose element React moved (which restarts its CSS animation)
 *  carries on from where it was instead of from its start. A paused loop is left alone: a
 *  start time would set it running. */
export function syncLoops(el: Element | null | undefined, subtree = true): void {
  if (!el || typeof el.getAnimations !== "function") return;
  for (const a of el.getAnimations({ subtree })) {
    if (a.playState !== "running" || a.effect?.getTiming().iterations !== Infinity) continue;
    try {
      a.startTime = 0;
    } catch {
      // An animation with no timeline
    }
  }
}
