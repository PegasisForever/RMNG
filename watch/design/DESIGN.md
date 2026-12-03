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
- `flow`: spring, damping 1, stiffness 300. One session opening out of the card the crown
  pulled in (element 13). It is critically damped, so the clip and the flying parts never
  overshoot.
- `breathe`: infinite, 2400 ms, ease in out sine. Ambient "alive" signals.
- `sweep`: infinite linear rotation, 1600 ms per turn. Busy indicators.
- Durations for tweens: 120 ms micro, 220 ms short, 360 ms medium, 560 ms long. Easing: emphasized
  decelerate in, emphasized accelerate out.
- Stagger: 28 ms per item, cap at 8 items.

Reduce motion: read `Settings.Global.ANIMATOR_DURATION_SCALE`. At 0 replace infinite animations
with static states and springs with 120 ms fades.

Ambient: every spec snaps, so a change that reaches the dimmed screen lands in one frame, and the
infinite animations take their reduced static states. See [Ambient](#ambient).

Performance: 60 fps on a Snapdragon W5 Gen 2. Read animated values in the draw phase
(`drawWithCache`, `graphicsLayer { }` lambdas), never in composition. Pause every infinite animation
when the screen is not resumed (`LifecycleResumeEffect`), when the item is off screen, and in
ambient.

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

   A deep link (tile, complication, watch face, the phone's "Open on watch") opens
   its clone the same way when the fleet already stands on screen. The clone grows out of its
   card with no tap, on the same 480 ms. When the link starts the app, or brings it back from a
   deeper screen, the cards are still rising. The clone then fades and settles in from 92%. A
   link that also opens the clone's one waiting session fades the clone in the same way, because
   Sessions enters over it in the same frame. A link the fleet cannot follow says so in the
   notice chip. The chip sits low over the rows, at 15% of the screen's height, or above Retry.
   "Waiting for the fleet" shows in `--surface` once a wait passes 360 ms. "No clone <id>" and
   "No fleet data yet" show for 4 s in `--wait-tx` on `--wait-deep`. The id shows only when it
   could be a clone's name: lowercase letters, digits and hyphens, at most 63. Any other id reads
   "No such clone", so a link from another app cannot put its own words in the chip. When
   nothing needs the operator, the fleet's own count says so, with no chip.
5. **Busy halo (session screen).** While a session is busy, a thin blue arc sweeps around the
   whole bezel (indeterminate, `sweep`, a gradient tail). Waiting: the halo turns amber and pulses
   (`breathe`), and the key row (1 2 3 Esc) rises from the bottom edge with `settle`. The question
   scrolls to the top of the screen under the status line, its first option below it. That
   happens when a waiting session opens, after the first jump to the end of the thread, and when
   a question arrives in an open session. Idle: the halo fades out over 560 ms. The halo is the
   session's state at a glance from across a desk.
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
   It never follows while the operator scrolls. It waits for 300 ms of quiet after the crown, its
   fling and any touch, and one spring carries it across a burst of records without stopping.
   While a question shows, new records and reading aloud leave the list where the question put it.
   Assistant text reveals with a fast typewriter (about 400 ms per block, whole words, skippable on
   tap). Tool calls are compact one line chips with a tool glyph. A tool still in flight has a small
   spinning arc. When its result arrives the arc morphs into a check (or a red cross for an error
   result). Subagent records are indented with a hairline and the agent label.
8. **Read aloud with highlight.** Auto read aloud (a setting) reads new assistant text with
   TextToSpeech and `UtteranceProgressListener.onRangeStart`: the word being spoken is
   highlighted in the message (karaoke style, color fill sweeping through the word). While it
   speaks, the Talk button on Speak's right shoulder shows the moving equalizer, and a tap on it
   stops the reading. Tap anywhere else stops it too. Talk (element 17) took the slot of the
   manual Read aloud button, and nothing is read aloud during a call.
9. **Usage gauges.** Each account is a ring gauge (7 day) with a thinner inner ring (Fable). The
   rings sweep from 0 to their value on open with a stagger. A small tick on the ring marks the even
   pace point (`pacePct` in `frontend/app/lib/accountUsage.ts`). Over 90 percent the ring is rose,
   over 70 amber, else blue. The selected account owns the bezel and the center. Every other
   account is a row under the center, by 7 day use, highest first: a `--surface-low` card with
   24 dp corners across the lens's width at the middle of the screen, as many as there are. A row
   holds a 28 dp gauge (the 7 day ring 4 dp wide over a `--surface` track, and the inner window's
   3 dp ring 1.5 dp inside it), the label in `t-title-s` `--on-surface`, the 7 day percentage in
   the level's text color, and the reset time in `t-label-s` `--on-surface-var`. On the 41 mm
   screen the percentage moves to the second line, before the reset time, which drops "resets".
   Rows enter with the text's stagger, capped at the fifth, and their gauges sweep in with it. A
   tap selects the row's account (a tick) and the list springs back to the top. The crown ticks
   as each row passes the middle.
10. **Screenshot.** A blurred low-resolution placeholder (the previous image, or a shimmer) sharpens
    into the new image (crossfade plus blur radius animating to 0). Crown zoom with a spring
    overscroll. Double tap toggles fit and 2x at the tap point. Open on phone and Refresh are a
    pair of 52 dp `--surface` icon buttons, 8 dp apart and 10 dp over the bottom edge, which
    clears the 41 mm bezel.
11. **Haptics choreography.** Click on press of a primary action, a confirm (a soft tick, then a
    full click 70 ms later) when a message or an action is delivered, a heavy click on error.
    While the app is open each fleet event has its own feel, built from composition primitives:
    - Needs you: two full clicks 100 ms apart, on the ring's ripple frame when the fleet is on
      screen.
    - A run starts: one low tick at 70%.
    - A run ends without asking: a quick rise at 50% that lands on a click at 80%.

    A vibrator without a primitive plays a plainer composition (a run start as a tick at 40%, a
    run end as three rising steps, tick 30%, tick 55%, click 90%, 50 ms apart), and one without
    those plays the predefined click, tick or double click. The choice is made once, from what
    the vibrator reports. One summary plays one haptic, the strongest, and within 800 ms of a
    play only a stronger one plays. A change the operator caused from the watch stays silent, as
    the send already confirmed it, and so does a run start while the screen is dimmed. The crown
    ticks once as each card of a list passes the middle of the screen (API 36 and later, the
    system's item tick). Transcripts, whose rows can be taller than the screen, keep the
    system's tick per distance, and so does every list on API 34 and 35. A turn into the end of
    a list bumps. The desk remote ticks as each clone comes up, with the same item tick, and
    bumps at its first and last clone. A crown turn that moves an open session to its neighbor clicks. On the
    screenshot the crown ticks at each half doubling of the zoom (1.4x, 2x, 2.8x, 4x, 5.7x) with
    the same item tick, and bumps once per turn into the fitted size or 6x. A double pinch
    clicks once, through the press of the button it presses, and the gesture library's own
    haptic stays silent. Haptics fire at the frame the visual event starts, not after it. The
    fleet haptics the ring does not play are the exception: they play as the stream delivers the
    event, a moment before the screen changes. A Talk call has its own set (element 17).
12. **Empty, loading and error states** are designed, not blank: loading uses Material 3 Expressive
    shape-morphing loading indicators, an unreachable server shows the ring in dim grey with one
    line saying which path was tried (phone relay or Wi-Fi) and a Retry `EdgeButton`.
13. **Session flow.** The crown carries an open session on to its neighbors in the sessions list.
    At the newest message, a stop and then a further turn pull up a compact card of the next
    session. It rises over Speak, and the transcript lifts away from that end. Past the title,
    the previous session's card drops in under the status line. The card's dot sits in a ring
    that fills with the pull (blue for busy, amber for waiting). A turn that runs into the end
    without the stop only shows the way, to a third of the ring.

    A fast spin therefore never leaves the session. A full ring clicks, and in that frame the
    session opens out of the card on `flow`, from the speed of the turn. The card's bounds grow
    to the round screen and its color gives way to black. Its agent mark and state fly into the
    status line and its title departs, as when a tap opens a sessions card. The session left
    sinks under it to 94% and moves on 24 dp the way the crown pushed it. It fades out before the
    growth covers it.

    One spin moves one session. Back closes into the card of the session shown, which the list
    centered behind it. Reduced motion: no lift, and the card only fades in while its ring still
    fills. The switch is a 120 ms crossfade.
14. **Double pinch (Wear OS 7).** The one-handed primary gesture does the one thing a screen
    leads with, so a reply needs no touch: raise, pinch, speak, pinch. One element takes it at
    a time, always one a tap also reaches (`core/Pinch.kt`):
    - Fleet: the card the count leads with. Session list: the first waiting card. A card low on
      the round screen (its middle outside 15% to 85% of the height) is brought to the middle
      by the first pinch.
    - Clone: Sessions, while a session waits.
    - Session: the newest message when scrolled up, then Speak. A waiting session's pinch starts
      Talk, which sends nothing: the call only talks until the operator confirms an action. The
      hint stands in for the wave on "Talk it through" when that chip is in view.
    - Talk: Confirm on a proposal card, except during its countdown. Without a card, the pinch
      stops Gemini while it talks and opens the mic. End never takes it. Confirm is the one
      pinch that answers a session, because the card shows its exact action first.
    - Voice orb: Send now once words show, Try again after a miss. The Interrupt orb and an orb
      over a waiting session take none.
    - Desk remote: the clone's card, which opens the clone.
    - A clone or session screen takes none while it opens or closes, whether it grows from a
      card or fades.

    Hints are the library's, at the system's pace. On a button or card, a pinching hand stands
    in for the label or icon, tinted with the content it replaces: `--on-mine` on Speak and
    Send now, `--wait-tx` on the Sessions icon, the title's color on a card. Speak's pill is
    under 48 dp, so its hand is the small one (28 dp). On a list, the floating hint shows: a
    `--mine` bubble with an `--on-mine` hand beside the scroll bar at 3 o'clock. The session
    and the fleet have no scroll bar (the halo and the ring own the edge), so theirs shows only
    while the hint plays. Reduced motion: the hint swaps in and out in one frame, and only the
    hand's drawing moves.

    In ambient nothing takes the pinch. The dimmed screen shows no hint, so the operator cannot
    see what a pinch would do. A pinch the system delivers as the wrist drops neither presses
    its element nor clicks. A hint that plays as the wrist drops stops in that frame, its
    element back at rest, and the hand's drawing leaves the dimmed screen. The pinch returns
    with the wake.

15. **Open on phone.** Where the watch is too small, Open on phone hands the clone to the web
    app on the phone: an icon button beside the screenshot's Refresh, and a `--surface` pill
    (phone glyph and `t-label-s` label) under a tool result longer than the 900 characters the
    watch shows. The glyph is an arrow going into a phone's open side, stroked 2 like the other
    line icons. A tap plays Material's Open on phone dialog in the operator's green: a
    `--mine-tx` glyph on a `--mine-deep` disc, ringed by a `--mine` progress arc on `--track`
    that fills over 4 s, then the disc turns `--mine-tx` and the glyph `--mine-deep`. "Check
    your phone" curves along the bottom. The phone taking the link plays the confirm haptic.
    A tap while the phone has not answered sends nothing more and shows that dialog again.
    When nothing opens, a confirmation dialog says why in balanced lines, the hint in
    `t-body-s` `--on-surface-var`, with the notice chip's colors on the icon's container:
    `--wait-deep` and `--wait-tx` for "No server URL", `--attn-deep` and `--attn-hi` for "Phone
    not connected" (Material's broken phone glyph) and "Not opened". A heavy click goes with
    it. Reduced motion drops the progress ring. In ambient the button hides with Refresh, the
    pill is an outline, and a dialog steps aside until the wake, when it shows for its full
    time again.

16. **Desk remote.** The crown as a remote for the desk, the clone the web app shows. The fleet's
    bezel ring holds one arc per clone in the fleet's order, and the shown clone's arc is lit,
    as the fleet lights the row in focus. In the middle stands the clone as a fleet card, in its
    row look: `--attn-deep` when it needs the operator, `--surface` when it works,
    `--surface-low` at rest. The card is 30 dp in from each side of the 228 dp screen, with
    26 dp corners, and holds the status dot and state in `t-label-m`, the title in `t-title-l`
    on up to three lines (two on the 41 mm screen, which drops the ticket), and the ticket in
    `t-label-s`. One step of the crown (36 dp of turn, a value to tune on the watch) brings the
    next clone with the item tick. The new card content rolls in from the way the crown turned
    and the old one rolls out the other way, both clipped to the card (`snappy`, the old one
    fading over `micro`, the new one over `short`). The card's fill crossfades over `short`.

    Under the card one line says where the desk is: "On desk" with the desktop glyph in
    `--mine-tx` when it shows this clone, "Showing on desk" in `--on-surface-var` while the
    switch runs, "Not shown: <reason>" in `--attn-hi` after a failure, else "Desk: <title>" or
    "Nothing on desk". A new line fades in once the old one has faded out. When the crown rests
    500 ms, the desk switches, one call at a time, and the line's "On desk" lands with the
    confirm haptic. A failure plays the heavy click. Reduced motion drops the roll: the card's
    content crossfades. In ambient the card is an outline, the ring a thin line, and the crown
    and the double pinch do nothing.

17. **Talk.** A voice call with Gemini about the open session (`ui/TalkScreen.kt`). Talk is
    the `--surface` side button right of Speak, with a voice wave of five bars stroked 2. A
    waiting session lowers that bar, so "Talk it through" follows its keys: a `--surface` pill
    with the wave and `t-label-m` text. Where both do not fit, as on the 41 mm screen, the pill
    drops the wave. A double pinch on a waiting session starts the call too.
    The call covers the session in black:

    - The session's state dot and title in `t-label-s` `--on-surface-var` at the status line's
      place.
    - The voice orb under it, 22 dp. It is `--mine` while the operator talks and follows the mic,
      and grey (`--on-surface` light, `--idle`, `--surface` rim) while Gemini talks and follows
      its voice. A 1.5 dp ring 7 dp outside it tells the link: a blue sweep while it connects,
      an amber sweep while it reconnects or the link is slow, a still `--idle` line when live.
    - Captions under the orb in `t-body-m`, centered: Gemini's words in `--on-surface`, the
      operator's in `--mine-tx`, the words being heard at the end at 75%. The newest stay at
      the bottom and older lines fade out at the top over 10 dp. The crown scrolls back.
    - End, a rose (`--attn`) ExtraSmall edge button.
    - A proposal rises from the bottom on `settle` as a `--surface-low` card with 28 dp top
      corners, over the captions and End. It holds the exact action in `t-title-s` (up to three
      lines), "Needs a tap" in `--wait-tx` above it for a destructive prompt, and two 48 dp
      round buttons 14 dp apart: Cancel (`--surface`, a cross) and Confirm (`--mine`, a check).
      During the countdown a 3 dp `--mine` ring on a `--track` circle fills around Confirm over
      2 s, linear, and Undo (text) replaces Cancel.
    - While Gemini talks, a tap anywhere stops it and opens the mic.
    - A call that does not start shows the grey orb with a thin `--attn` ring, the reason's
      title in `t-title-s` and its detail in `t-body-s` `--on-surface-var`, and "Try again"
      (`--mine`) or "Close" (`--surface`) as the edge button.

    In ambient the call goes on. The orb is an outline, the captions turn `--on-surface-var`,
    End hides, and the card is an outline with its text and no buttons: nothing runs with the
    screen dimmed, and the wake brings the buttons back.

    Haptics: the soft tick when the call connects, the tick again when the mic opens after
    Gemini spoke (so the operator knows when to talk without looking), the "needs you" double
    click when a card appears, the confirm haptic when an action is delivered, the heavy click
    when one is refused, fails or may not have gone out, and one low tick when the call ends.

### Ambient

The app is always on: with the wrist down the watch keeps the open screen up, dimmed, and wakes
it about once a minute. Every screen then takes its ambient form in place, in the language of
the watch face's ambient mode. In the screenshot tests each screen lights under the 15% of the
round screen that Google's always-on guide allows. A waiting session lights the most, 14.4% on
the 41 mm screen, as its question stands at the top.

- Fills become 1 dp outlines inside their old bounds, in the state's 500 token (`--attn`,
  `--mine`, `--wait`, `--work`, `--off`), or `--idle` for a neutral fill: cards, buttons,
  bubbles, option badges, number keys, the notice chip (a link's too), the "N new" pill and
  the Open on phone pill. The notice chip and the "N new" pill float over the rows, so their
  outline keeps a black inside, and the rows under them do not show through. Dark ink that
  stood on a bright fill (key 1's digit, the pill's label, the orb's Send now arrow) takes the
  outline's color. Text keeps its color.
- Rings thin to 1.5 dp lines with no track: the bezel ring, the usage gauges, and the busy and
  waiting halos, which also lose their glow and move 10 px in from the bezel. Status dots are
  1.5 dp rings, the loader and the voice orb outlines. The big numerals (the fleet count, the
  usage percentage) are 1.5 dp outlines, as the face draws its time.
- What sits at the bezel hides: Speak with Interrupt and Talk, Talk's End, Esc, Retry, Refresh with
  Open on phone, and the scroll indicators with the double pinch's scroll hint. The curved time
  keeps 10 px from the bezel. A screenshot fades out.
- Dialogs step aside: Open on phone's and Show on desk's confirm. Each comes back on wake.
  Nothing takes a double pinch, and no pinch hint plays.
- The crown moves nothing on the desk remote: its clone and the desk hold until the wake.
- Nothing moves. Every infinite animation stops in its reduced state, every spec snaps, and the
  screen's live data (summary, transcript, chat, sessions, usage, a link's notice) holds. It
  takes the newest values, the time and the ages on each ambient tick, in one frame. With
  burn-in protection on, each tick also moves the whole screen to the next of 9 positions up to
  3 px from center on each axis.
- Waking: the screen settles from 98% to full size while the fills fade back over the outlines,
  the rings thicken, the halos glow and the bottom controls rise back in (`medium`, emphasized
  decelerate). Reduced motion keeps the size and fades over 120 ms. The ring does not double
  click for an alert it shows on a tick or on waking: the app plays that buzz as the event
  arrives.

### Tile and complication

The tile mirrors the bezel ring: protolayout `Arc` with one `ArcLine` per state group (attention
rose, working blue, idle grey, offline purple), sweeping in with protolayout animated arc length
when the tile shows. The attention count is large in the center, with the counts line and one
attention clone title below it when the title fits above the edge button. The top line, where
Tile.dc.html has "RMNG", is the age of the data (`t-label-s`): a dynamic time expression that
counts up with no tile update, in `--on-surface-var`, and in `--wait-tx` once stale. The edge
button is Continue in `--mine` when a clone needs the operator, else Open in `--surface`.

Continue opens a small confirm screen instead of sending from the tile: the clone's title, the
reply as the operator's green bubble, and "Sending in 3" with the digit rolling down. An emerald
ring at the bezel runs down with the time, linear because it is a timer, with a `--mine-hi`
head, and a tick plays each second. Undo is the edge button. On delivery the ring closes round
the screen on `bouncy`, the check draws with the confirm haptic, and the screen closes. A failure
shakes the bubble with a heavy click. Retry finds the session again and runs the whole countdown
again, with Undo. Reduced motion steps the ring down once a second.

The complication is RANGED_VALUE (working over live clones) with the attention count as text,
SHORT_TEXT, WEIGHTED_ELEMENTS and LONG_TEXT.
WEIGHTED_ELEMENTS is the tile's ring for any face that draws it: one segment per state group in
the ring's order and colors (`--attn`, `--work`, `--idle`, `--off`), or one `--surface` segment
with no data or no clones. Its text is the count and its title "need", both within 7
characters. LONG_TEXT names the first attention clone under "2 need you".

### Watch face

The RMNG fleet face (`watch/watchface`, Watch Face Format 4) is the Main screen at rest, on a
450 px canvas. The face has no code, so the app's complication is its only data.

- Ring: the WEIGHTED_ELEMENTS ring at radius 205, 12 px segments with round caps over a 16 px
  `--track`, 6 degrees apart. It starts at 12 o'clock, so the gap there marks the start.
- Time: 120 px at weight 600 in the accent, centered at y 176, the date 26 px above it in the
  accent's second color.
- Count: 64 px bold under the time, `--attn-hi` over "need you" in `--attn-tx` while any clone
  needs the operator, else `--on-surface` over `--on-surface-var`, as the tile does.
- Complications: 72 px circles left and right of the count, `--surface-low` gauge tracks or a
  `--track` disc, and a 190 x 40 text slot at the bottom. Every slot stays inside the ring's tap
  band, which starts at radius 175, and no two slots overlap.
- Accent: Snow (`--on-surface`, `--on-surface-var`), Blue (`--work-hi`, `--work-tx`) and Emerald
  (`--mine-hi`, `--mine-tx`). The state colors stay fixed. Rose stays out of the accents, so rose
  always means a clone that needs the operator.
- Ambient: the ring as a 3 px line and the time as outlined digits (a 4 px outline over a black
  fill), moved 49 px down to the center. The rest fades out. About 6% of the face is lit.
- Motion: the format's ambient Variants animate both ways. Waking, the segments wind from -24
  degrees into place (decelerate, `0.05 0.7 0.1 1`) as they thicken, the time glides up and
  fills, and the date, count and slots fade in at offsets 0.2, 0.3, 0.35 and 0.4 of the
  transition. A Gyro shifts the time and date by up to 4 px against the fixed ring. The face
  runs no looping animation.
- Install entry (watch Settings, "Watch face"): one filled tonal button whose icon is the
  face's ring in miniature, the four state arcs at 2:4:2:1 from 12 o'clock. While a call runs
  the ring spins (`sweep`), thinner, with its arcs cut to dashes. When the call ends the ring
  winds forward to 12 o'clock and thickens (560 ms, emphasized decelerate), as the face does on
  wake, and the mark draws in its middle (path trim, `bouncy`): a `--mine-tx` check when the face
  is set, a `--wait-tx` exclamation mark on `--wait-deep` when the permission or a slot is
  missing, a `--attn-hi` cross on `--attn-deep` when a call failed. The ring dims to grey under
  the last two. The check plays the confirm haptic and the cross the heavy click, only after work
  the operator started. Each text line rolls to its new text: the old one rises and fades in the
  first 40% of 360 ms, the new one rises from 8 dp below, and the button's height springs
  (`settle`). Reduced motion keeps the ring still and turns the rest into 120 ms fades.

## Phone companion (Compose Material 3 Expressive on the phone)

A small app, still polished. One screen with a hero status card: a large animated ring
(the same bezel ring idea, as a circle) showing the fleet live, the connection state as a breathing
dot (green connected, amber reconnecting with a shape-morphing loading indicator, grey off), and
the watch connection as a watch glyph that lights when a node is connected. Under it: server URL
field with a Test button that morphs into a check or a cross, the stream toggle, and a live feed of
the last attention events that animate in. Dynamic color off: use the RMNG state colors on a dark
neutral surface. Notifications use MessagingStyle with the clone title as the conversation and an
agent avatar, so they look right on the watch. On the watch, Reply shows inline. Its first choice
is Show on desk, which sends no text, because a Pixel Watch double pinch sends the first Smart
Reply. Mark seen, which sends no text either, is second.
Open on watch, with a watch glyph, opens the clone in the watch app.

The home screen widget is the hero card on the home screen: the same ring on a `SurfaceLow` card
with the launcher's corner radius, at rest, as the ring draws with reduced motion. Glance has no
animation API, so the widget's motion is the launch: the card is the widget's background view
(`@android:id/background`), which lets Android 12 and later run the launcher's transition from
the widget into the app. The needs-you count sits inside
the ring, bold, in rose when it is above 0. The working, idle and offline counts and the time of
the summary sit beside the ring when the widget is wide and under it when it is tall. The text
inside the ring scales with the ring. The text outside follows the font scale and shrinks only
as far as it must to fit. With many clones the segments become dots, and a clone with no reading
a hollow amber dot.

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
