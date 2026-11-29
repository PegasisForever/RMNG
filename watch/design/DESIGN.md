# RMNG watch, phone and web sessions: visual and motion design

The operator asked for UX that is "impressive af" with the best motion design we can do. This is
the bar. Every screen must feel alive, physical and fast, and it must still read in under a second
on a 1.3 inch round screen. Motion carries meaning: it shows what changed, where a thing came from,
and what the system is doing. Motion that carries nothing is cut.

## Shared identity (all three surfaces)

State colors are the web app's (`frontend/app/components/CloneStatus.tsx`). Keep them exact so the
operator's eye learns one code:

| State | Color (Tailwind name, hex) | Meaning |
|---|---|---|
| working / busy | blue-500 `#3B82F6` | an agent is producing |
| idle / not working | neutral-400 `#A3A3A3` | waiting for nothing, finished |
| waiting (session) | amber-500 `#F59E0B` | a dialog or prompt needs the operator |
| no reading | amber-500 hollow ring | unknown |
| offline | purple-500 `#A855F7` | stopped |
| attention (unread) | rose-500 `#F43F5E` | stopped working, not yet seen |
| operator's own message | green glass, the web app's send green | what the operator said |

Agent marks: Claude uses `frontend/app/assets/claude.svg`, Codex uses `chatgpt.svg`, Cursor a
simple cursor glyph. Convert the SVGs to Android vector drawables.

## Watch (Wear OS 7, Compose Material 3 Expressive)

Wear Compose Material 3 is Material 3 Expressive: use its `MotionScheme` (expressive springs),
shape-morphing buttons, `EdgeButton`, `TransformingLazyColumn` with `rememberTransformationSpec()`
and `SurfaceTransformation` so cards morph and shrink at the curved screen edges, `ScreenScaffold`
with the scroll indicator, `TimeText`. Pure black background (OLED, battery). Content is dark
surfaces with the state colors as the only saturated color.

### Motion tokens

Define them once in a `Motion.kt` and use nothing else:

- `snappy`: spring, damping 0.8, stiffness 800. Presses, toggles, chips.
- `settle`: spring, damping 0.85, stiffness 380. Layout changes, list reorders, sheet reveals.
- `bouncy`: spring, damping 0.55, stiffness 500. Confirmations only (sent, delivered).
- `breathe`: infinite, 2400 ms, ease in out sine. Ambient "alive" signals.
- `sweep`: infinite linear rotation, 1600 ms per turn. Busy indicators.
- Durations for tweens: 120 ms micro, 220 ms short, 360 ms medium, 560 ms long. Easing: emphasized
  decelerate in, emphasized accelerate out.
- Stagger: 28 ms per item, cap at 8 items.

Reduce motion: read `Settings.Global.ANIMATOR_DURATION_SCALE`. At 0 replace infinite animations
with static states and springs with 120 ms fades.

Performance: 60 fps on a Snapdragon W5 Gen 2. Read animated values in the draw phase
(`drawWithCache`, `graphicsLayer { }` lambdas), never in composition. Pause every infinite animation
when the screen is not resumed (`LifecycleResumeEffect`) or when the item is off screen.

### Signature elements

1. **The bezel ring (fleet).** The round screen's edge is the fleet. A ring 6 dp inside the bezel
   holds one arc segment per live clone (2 degree gaps), colored by state. Working segments carry
   a soft light that travels along them (a short gradient comet, `sweep`). Attention segments
   breathe in rose. When a clone changes state its segment crossfades color and springs its width
   (`settle`). When a new attention event arrives: the segment flashes, one ripple ring travels
   inward from the bezel toward the center, and the watch double clicks (haptic synced to the
   ripple start). Rotating the crown on the fleet screen moves a highlight along the ring that
   tracks the focused list row, so ring and list are one object.
2. **The center count.** The fleet screen's header is a big number: clones that need you. It rolls
   to its new value (vertical slot animation per digit, `snappy`). Under it, "3 working · 5 idle"
   in small text, each count also rolling.
3. **Rows.** Cards enter with a stagger (translate 24 dp up, fade, `settle`). The status dot of a
   working clone has a thin rotating arc around it (`sweep`). An attention dot breathes. A row that
   changes state does a quick color wipe from the dot across its card (220 ms) and then reorders
   with `animateItem()` (`settle`).
4. **Container transform.** Opening a clone or a session expands from the tapped card: the card's
   bounds grow to the full screen, its title and status dot travel to their new place
   (`SharedTransitionLayout` if it works with `SwipeDismissableNavHost`, otherwise an equivalent
   custom expand from the card bounds). Swipe to dismiss stays the system gesture and the content
   scales down as it is dragged.
5. **Busy halo (session screen).** While a session is busy, a thin blue arc sweeps around the
   whole bezel (indeterminate, `sweep`, a gradient tail). Waiting: the halo turns amber and pulses
   (`breathe`), and the key row (1 2 3 Esc) rises from the bottom edge with `settle`. Idle: the
   halo fades out over 560 ms. The halo is the session's state at a glance from across a desk.
6. **Voice orb.** Speak is the `EdgeButton` at the bottom, one tap away on every session and
   clone screen. Tapping it morphs the button (shape morph from pill to circle, `settle`) into a
   full-screen listening orb: a soft blob that scales and wobbles with the voice level
   (`SpeechRecognizer.onRmsChanged`, smoothed), with the partial transcript appearing word by word
   under it (each word fades and rises 4 dp). Use an in-app `SpeechRecognizer` for this. If no
   recognition service is available fall back to `RecognizerIntent` (system UI, no orb). Release or
   end of speech: the orb collapses into a green glass bubble that flies into the transcript where
   the message will land. On send success the bubble shows a drawn check (path trim, `bouncy`) and a
   tiny label "typed into tmux" or "via Claude socket". On failure it shakes (3 cycles, 6 dp) with a
   heavy click haptic and offers Retry.
7. **Live transcript.** New records slide up from the bottom (`settle`) and the list follows the
   bottom unless the operator scrolled up (then a small "N new" pill appears and pulses once).
   Assistant text reveals with a fast typewriter (about 400 ms per block, whole words, skippable on
   tap). Tool calls are compact one line chips with a tool glyph. A tool still in flight has a small
   spinning arc. When its result arrives the arc morphs into a check (or a red cross for an error
   result). Subagent records are indented with a hairline and the agent label.
8. **Read aloud with highlight.** TextToSpeech with `UtteranceProgressListener.onRangeStart`: the
   word being spoken is highlighted in the message (karaoke style, color fill sweeping through the
   word). A small equalizer glyph in the corner animates while speaking. Tap anywhere to stop.
9. **Usage gauges.** Each account is a ring gauge (7 day) with a thinner inner ring (Fable). The
   rings sweep from 0 to their value on open with a stagger. A small tick on the ring marks the even
   pace point (`pacePct` in `frontend/app/lib/accountUsage.ts`). Over 90 percent the ring is rose,
   over 70 amber, else blue.
10. **Screenshot.** A blurred low-resolution placeholder (the previous image, or a shimmer) sharpens
    into the new image (crossfade plus blur radius animating to 0). Crown zoom with a spring
    overscroll. Double tap toggles fit and 2x at the tap point.
11. **Haptics choreography.** Click on press of a primary action, tick on each crown detent in
    lists (system), double click on attention arrival, a confirm pattern on delivered, a heavy click
    on error. Haptics fire at the frame the visual event starts, not after it.
12. **Empty, loading and error states** are designed, not blank: loading uses Material 3 Expressive
    shape-morphing loading indicators, an unreachable server shows the ring in dim grey with one
    line saying which path was tried (phone relay or Wi-Fi) and a Retry `EdgeButton`.

### Tile and complication

The tile mirrors the bezel ring: protolayout `Arc` with one `ArcLine` per state group (attention
rose, working blue, idle grey), the attention count large in the center, up to two attention clone
titles below it. Use protolayout animated arc length (`AnimatedFloat` / dynamic data) where the
library supports it so the ring sweeps on update. The complication is RANGED_VALUE (working over
live clones) with the attention count as text, and SHORT_TEXT.

## Phone companion (Compose Material 3 Expressive on the phone)

A small app, still polished. One screen with a hero status card: a large animated ring
(the same bezel ring idea, as a circle) showing the fleet live, the connection state as a breathing
dot (green connected, amber reconnecting with a shape-morphing loading indicator, grey off), and
the watch connection as a watch glyph that lights when a node is connected. Under it: server URL
field with a Test button that morphs into a check or a cross, the stream toggle, and a live feed of
the last attention events that animate in. Dynamic color off: use the RMNG state colors on a dark
neutral surface. Notifications use MessagingStyle with the clone title as the conversation and an
agent avatar, so they look right on the watch.

## Web app sessions view (frontend)

The web app has a strict design language: read `frontend/app/desk/GLASS.md` and follow it. Glass
is for surfaces, content is flat, dots are flat with no glow. Motion here is restrained and
precise rather than flashy:

- Session rows reorder with a FLIP animation (220 ms, ease out) when their status changes.
- A busy session's dot has no glow, but its row carries a 1 px blue progress line under the title
  that sweeps (indeterminate, 1600 ms) while busy.
- New transcript records slide in 8 px and fade (180 ms). The list sticks to the bottom unless
  scrolled up, then a "N new" pill appears.
- Assistant text in a new record reveals quickly (word stagger, 300 ms total) the first time it
  is shown, never on re-render or backfill.
- Tool calls are flat one line rows. In flight shows a small spinner, done shows a check.
- The composer's send button gives a press sink (the glass-control pressed look) and the sent
  message lands as a green glass bubble. "Interrupt and send" is press-and-hold for 600 ms with a
  ring that fills around the button, so it is never hit by accident.
- Everything respects `prefers-reduced-motion`.
- Use CSS transitions and the Web Animations API, unless the frontend already depends on a motion
  library, in which case use that one.

## Reference mockups

For color, type and layout, `TOKENS.md` and the six device-scale artboards in `mockups/*.dc.html`
override this file: Main (fleet bezel ring), Session (busy halo and live transcript), Voice
(listening orb), Waiting (amber state with the key row), Usage (ring gauges) and Tile. This file
still governs motion and behavior. The artboards are HTML and CSS: read their markup and
`@keyframes` for exact sizes, colors, easing curves and timings.
