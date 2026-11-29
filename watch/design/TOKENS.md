# RMNG watch design tokens

This file is for the engineers who apply the polished watch mockups to the Compose watch app, the phone app and the web Sessions view. The mockups are the six artboards in `mockups/*.dc.html` next to this file. They are Claude Design artboards: they render on the RMNG Watch design canvas (https://claude.ai/artifact/1AdYAdP7Jgci1nXFbzw8eP), which loads their runtime. Opened as plain files, they do not render. They build on direction A (Native Pixel) with grafts from directions B and C. Every number here was read from the Wear Compose Material 3 1.7.2 sources, the RMNG web code, or measured in Chrome on the final artboards.

Units: px means Cascading Style Sheets (CSS) pixels in the mockup. dp means density-independent pixels and sp means scale-independent pixels, the Android units.

## Scale: read this first

The artboards draw the watch at device scale: 2 px per dp and 2 px per sp. The 456 px face is a 228 dp round screen. A 15 sp label is set at 30 px, and a 48 dp touch target is 96 px. Halve any px figure in this file to get dp.

The Compose screenshot tests render on these Robolectric qualifiers, read from `Screens` in `watch/wear/src/test/kotlin/dev/rmng/watch/wear/shots/ShotHarness.kt`:

| Screen | Qualifier | Density | Pixels |
|---|---|---|---|
| Large (45 mm) | `w227dp-h227dp-small-notlong-round-watch-xhdpi-keyshidden-nonav` | xhdpi, 2 px per dp | 454 x 454 |
| Small (41 mm) | `w192dp-h192dp-small-notlong-round-watch-340dpi-keyshidden-nonav` | 340 dpi, 2.125 px per dp | 408 x 408 |

The Android software development kit (SDK) has a "Wear OS Large Round" profile of 454 x 454 px at xhdpi (`sdklib-32.5.3.jar`, `com/android/sdklib/devices/wear.xml`). The mockup face is 1 dp wider than the large qualifier. A large Compose screenshot and an artboard therefore compare at the same size.

What this means for Compose:

1. Read sizes straight off the artboards and halve them for dp and sp.
2. Main, Session and Waiting scroll. Each artboard shows its list at rest. "Per artboard" lists what sits below the fold.
3. List items at the screen edge use `rememberTransformationSpec()` with `SurfaceTransformation`. The artboards compute the same scale and alpha (see "List transformation").
4. Text that does not fit wraps or scrolls. It never shrinks below its token.

## Fonts

| Family | Used for | Weights and axes | Watch (Wear OS) | Phone | Web |
|---|---|---|---|---|---|
| Roboto Flex | All text and numerals | wght 450 to 760, wdth 100 and 110, opsz automatic | System font. Wear Material 3 `TypefaceTokens.Brand` and `Plain` are `DeviceFontFamilyName("roboto-flex")`. Ship nothing. | Bundle it to match the watch, or keep the platform default sans-serif. I did not verify the phone's default face. | Keep the web's own stack (`frontend/app/app.css`: `ui-sans-serif, system-ui, -apple-system, "Segoe UI", Roboto, sans-serif`). |
| Google Sans Code | Tool and command lines only | wght 450 | Bundle `GoogleSansCode[wght].ttf` as `res/font/google_sans_code.ttf` and set the weight axis to 450. | Same file as the watch. | Keep Tailwind `font-mono`, which `SessionView.tsx` already uses. |

Mockup stylesheet link, one per artboard:

```
https://fonts.googleapis.com/css2?family=Google+Sans+Code:wght@300..800&family=Roboto+Flex:opsz,wdth,wght@8..144,100..125,300..800&display=swap
```

CSS stacks in the mockups:

- `--font: 'Roboto Flex', Roboto, 'Segoe UI', system-ui, Arial, sans-serif`
- `--font-code: 'Google Sans Code', 'Roboto Mono', ui-monospace, SFMono-Regular, Menlo, Consolas, monospace`

Font files to fetch, from the `google/fonts` repository on GitHub:

| File | Size | License |
|---|---|---|
| `ofl/googlesanscode/GoogleSansCode[wght].ttf` | 126,224 bytes | SIL Open Font License (the font's name table points to openfontlicense.org) |
| `ofl/robotoflex/RobotoFlex[GRAD,XOPQ,XTRA,YOPQ,YTAS,YTDE,YTFI,YTLC,YTUC,opsz,slnt,wdth,wght].ttf` | 1,787,292 bytes | Only needed if the phone bundles Roboto Flex |

The Google Sans Code latin subset that the browser loads is 34,948 bytes as woff2. Google Sans Code has no gear glyph (U+2699). The "⚙" in Main's working row falls back to another font in the browser. In the apps, draw it as an icon.

## Type scale

Size and line height are sp in Compose and px at 2 px per dp in the mockup. Tracking is letter spacing in sp, so 0.4 sp is 0.8 px. "Wear token" names the Wear Material 3 `Typography` role whose size matches. Its sp values match `tokens/TypeScaleTokens.kt` in Wear Compose Material 3 1.7.2. A changed weight, line height or tracking is listed in the token column.

| Mockup class | Size sp | Size px | Weight | Line height sp | Line height px | Axes and features | Wear token | Used for |
|---|---|---|---|---|---|---|---|---|
| `t-num-display` | 84 | 168 | 760 | 84 | 168 | wdth 110, tabular | None. The largest Wear numeral token is 60. | Tile count |
| `t-num-xl` | 60 | 120 | 760 | 60 | 120 | wdth 110, tabular | `numeralExtraLarge`, prominent weight | Main count, Usage 74 |
| `t-num-xs` | 24 | 48 | 750 | 24 | 48 | wdth 100, tabular | `numeralExtraSmall`, prominent weight | Keys 1 2 3, the % on Usage |
| `t-voice` | 20 | 40 | 500 | 26 | 52 | wdth 110, tracking 0.2, balanced wrap | `labelLarge` size and weight, line height 26 instead of 22, tracking 0.2 instead of 0.4 | Voice transcript |
| `t-title-l` | 18 | 36 | 600 | 22 | 44 | wdth 110, tracking 0.2 | `titleLarge` size, weight 600 instead of 500, line height 22 instead of 20 | Session and Waiting titles |
| `t-read` | 18 | 36 | 450, question 500 | 24 | 48 | wdth 110, tracking 0.2 | `titleLarge` size at body weight, line height 24 | Assistant text, the Waiting question |
| `t-title-m` | 16 | 32 | 550, idle row 500 | 18 | 36 | wdth 110, tracking 0.4 | `titleMedium` | Row titles, "need you" |
| `t-body-l` | 16 | 32 | 450 | 18 | 36 | wdth 110, tracking 0.4 | `bodyLarge` | Waiting options |
| `t-label-m` | 15 | 30 | 500, Speak 650 | 18 | 36 | wdth 110, tracking 0.4 | `labelMedium` | Speak, Esc, Open, Tile titles |
| `t-bubble` | 15 | 30 | 450 | 20 | 40 | wdth 110, tracking 0.4 | `labelMedium` size at body weight, line height 20 | Operator message bubble |
| `t-arc` | 15 | 30 | 599 | 18 | 36 | wdth 100, tracking 0.6 | `arcMedium` | Curved time on Main |
| `t-title-s` | 14 | 28 | 550 | 16 | 32 | wdth 110, tracking 0.4 | `titleSmall` | Usage title, Voice target, RMNG, option badges |
| `t-body-m` | 14 | 28 | 450, counts 650 | 16 | 32 | wdth 110, tracking 0.4 | `bodyMedium`, counts at its prominent weight | Summary lines, "Fable 31%", "To" |
| `t-label-s` | 13 | 26 | 500 | 16 | 32 | wdth 110, tracking 0.4 | `labelSmall` | Status lines, row second lines, mini gauge labels |
| `t-code` | 13 | 26 | 450 | 16 | 32 | Google Sans Code | None | Tool and command lines |
| `t-body-s` | 12 | 24 | 500 | 14 | 28 | wdth 110, tracking 0.4 | `bodySmall` | "work · resets Fri" |

Rules:

- Text is sentence case everywhere. Nothing uses an uppercase transform.
- Counts in a summary line ("4 working · 2 idle · 1 offline") set the number at 650 inside the phrase's color.
- Wear numeral roles are tabular by default and text roles are proportional (`Typography.kt`). Keep that split.
- Multi-line reading text uses a line height of 1.33 (18 on 24). The Wear token line heights of 1.1 to 1.2 are for single lines.
- At these sizes long lines wrap. A Main row has 228 px for text: "Ledger tail for" (211 px) fits on a line and "Fix login redirect" (252 px) wraps. The summary line "4 working · 2 idle · 1 offline" is 353 px wide.

## Palette

All values are tokens in one `:root` block, identical in the six artboards. No color literal appears outside it. Contrast is the Web Content Accessibility Guidelines (WCAG) contrast ratio, computed from the hex values.

### Neutrals

| Token | Hex | oklch | Use | On black | Source |
|---|---|---|---|---|---|
| `--bg` | `#000000` | 0% 0 | Face background, organic LED (OLED) off | 1.00 | Wear `Background` (Neutral0) |
| `--track` | `#1A1A1A` | 21.8% 0 | Fleet ring track on Main | 1.21 | No Tailwind step |
| `--surface-low` | `#262626` | 26.9% 0 | Idle row, gauge tracks | 1.39 | Wear `SurfaceContainerLow` (`#272430`) at the same oklch lightness with the chroma removed. Equals `neutral-800`. |
| `--surface` | `#303030` | 30.9% 0 | Working row, tonal buttons (Read aloud, Cancel, Esc, Open) | 1.59 | Wear `SurfaceContainer` (`#332E3C`) without chroma |
| `--on-surface` | `#F1F1F1` | 95.8% 0 | Primary text and icons, pace tick | 18.59 | Wear `OnSurface` (`#F6EDFF`) without chroma |
| `--on-surface-var` | `#C6C6C6` | 82.7% 0 | Secondary text, curved time, idle row title, finished tool line | 12.29 | Wear `OnSurfaceVariant` (`#CAC4D0`) without chroma |

The greys carry no hue, as `frontend/app/desk/GLASS.md` asks ("Neutral grey only: no blue in the greys").

### State colors

Each state has one fill at the web's Tailwind 500 and lighter or darker steps of the same hue for text and containers.

| Token | Hex | oklch | Use | On black | Tailwind (v3 hex, as in DESIGN.md) |
|---|---|---|---|---|---|
| `--work` | `#3B82F6` | 62.3% 0.188 259.8 | Working: ring segments, busy halo, spinners, gauges under 70% | 5.71 | `blue-500` |
| `--work-tx` | `#93C5FD` | 80.9% 0.096 251.8 | Blue text: "4 working", "busy 4 min", command lines, "Fable 31%" | 11.65 | `blue-300` |
| `--work-hi` | `#DBEAFE` | 93.2% 0.032 255.6 | Comet on working segments, halo head, link hover | 17.21 | `blue-100` |
| `--idle` | `#737373` | 55.6% 0 | Idle ring segments, idle dot, tile idle arc | 4.43 | `neutral-500`, the web's dark-mode idle dot |
| `--wait` | `#F59E0B` | 76.9% 0.165 70.1 | Waiting or unknown: halo, gauges 70% to 89% | 9.78 | `amber-500` |
| `--wait-tx` | `#FCD34D` | 87.9% 0.153 91.6 | Waiting caption, digits on dark keys and badges | 14.56 | `amber-300` |
| `--wait-fill` | `#FBBF24` | 83.7% 0.164 84.4 | Default key 1 | 12.58 | `amber-400` |
| `--wait-deep` | `#3B2805` | 29.3% 0.056 78.3 | Keys 2 and 3, option badges, digit on key 1 | 1.49 | None. Tailwind's `amber-900` and `amber-950` turn toward red-brown (hue 46). |
| `--off` | `#A855F7` | 62.7% 0.233 303.9 | Offline ring segment, tile offline arc | 5.31 | `purple-500` |
| `--off-tx` | `#D8B4FE` | 82.7% 0.108 306.4 | "1 offline" | 11.88 | `purple-300` |
| `--attn` | `#F43F5E` | 64.5% 0.215 16.4 | Attention: dots, segments, ripple, tile arc, gauges 90% and over | 5.72 | `rose-500` |
| `--attn-hi` | `#FB7185` | 71.9% 0.169 13.4 | Big counts on Main and Tile, Interrupt glyph | 7.80 | `rose-400` |
| `--attn-tx` | `#FDA4AF` | 81.0% 0.106 11.6 | "need you", attention row second line | 11.11 | `rose-300` |
| `--attn-deep` | `#4C0519` | 27.1% 0.101 12.1 | Attention row, Interrupt button | 1.34 | `rose-950` |
| `--on-attn-deep` | `#FFE4E6` | 94.1% 0.030 12.6 | Title on the attention row | 17.49 | `rose-100` |
| `--mine` | `#10B981` | 69.6% 0.149 162.5 | The operator's own: Speak and Send now fills, orb body | 8.28 | `emerald-500` |
| `--on-mine` | `#022C22` | 26.2% 0.049 172.6 | Speak label and mic, Send now arrow | 1.39 | `emerald-950` |
| `--mine-tx` | `#6EE7B7` | 84.5% 0.130 165.0 | Live partial word, orb level rings | 13.78 | `emerald-300` |
| `--mine-soft` | `#A7F3D0` | 90.5% 0.089 164.2 | Orb highlight | 16.37 | `emerald-200` |
| `--mine-hi` | `#D1FAE5` | 95.0% 0.051 163.1 | Orb sheen | 18.52 | `emerald-100` |
| `--mine-deep` | `#064E3B` | 37.8% 0.073 168.9 | Operator bubble, orb rim | 2.16 | `emerald-900` |
| `--on-mine-deep` | `#ECFDF5` | 97.9% 0.021 166.1 | Text in the operator bubble | 19.94 | `emerald-50` |
| `--claude` | `#D97757` | 67.2% 0.131 38.8 | Claude agent mark | 6.73 | Not a state color. Same as the fill in `frontend/app/assets/claude.svg`. |

Mockup only, not for the apps: `--board` `#111111` (artboard around the watch), `--bezel` `#242424`, `--bezel-rim` `#3A3A3A`.

### Measured pairs

| Foreground on background | Ratio | Kind |
|---|---|---|
| `--on-mine` on `--mine` (Speak, 15 sp at 650, 30 px) | 5.97 | Text. The lowest text pair in the set. |
| `--wait-deep` on `--wait-fill` (key 1 digit) | 8.43 | Text, 24 sp |
| `--wait-tx` on `--wait-deep` (keys 2 and 3, badges) | 9.76 | Text |
| `--attn-tx` on `--attn-deep` | 8.27 | Text |
| `--on-attn-deep` on `--attn-deep` | 13.02 | Text |
| `--work-tx` on `--surface` (command line in the working row) | 7.32 | Text |
| `--on-surface-var` on `--surface-low` (idle row title) | 8.86 | Text |
| `--on-mine-deep` on `--mine-deep` (bubble) | 9.23 | Text |
| `--attn-hi` on `--attn-deep` (stop glyph) | 5.81 | Icon |
| `--attn` on `--attn-deep` (attention dot) | 4.26 | Icon |
| `--work` on `--surface` (working dot) | 3.59 | Icon |
| `--idle` on `--surface-low` (idle dot) | 3.19 | Icon |

The audit (`tools/design-shoot/shoot.mjs --audit`) runs on the six artboards at 2600 ms. Judged by real size, it finds no text under 4.5:1 below 18 sp (36 px) and none under 3:1 at 18 sp or more. The lowest is Speak at 5.97:1. Every text element loads its font.

The audit reads each element's own color. A list item at the bottom edge is also faded by its list transformation (see "List transformation"). Computed from the hex values and those alphas, at rest:

| Faded item | Ratio |
|---|---|
| Main attention row title, `--on-attn-deep` | 7.29 |
| Main attention row second line, `--attn-tx` | 4.90 |
| Main attention dot (icon), under 3:1 only while faded | 2.82 |
| Waiting option 2 text, `--on-surface` on black | 7.76 |
| Waiting option 2 badge digit, `--wait-tx` on `--wait-deep` | 5.06 |

### Where the watch differs from the web

- The web build uses Tailwind 4.1, which defines colors in oklch. The watch uses the Tailwind 3 hexes that DESIGN.md lists. Converted to sRGB, the standard web color space, Tailwind 4 gives `blue-500` `#2B7FFF`, `amber-500` `#FE9A00`, `purple-500` `#AD46FF`, `rose-500` `#FF2056` and `emerald-500` `#00BC7D`. For these five, lightness and hue match and the Tailwind 4 values have more chroma. The two neutrals the watch uses, `neutral-500` and `neutral-800`, match exactly.
- Idle is `neutral-500` `#737373`, the web's dark-mode idle dot (`CloneStatus.tsx`: `bg-neutral-400 dark:bg-neutral-500`). DESIGN.md lists `neutral-400` `#A3A3A3`, the light-mode value.
- The operator's green: the web send button and bubble tint are `emerald-600` `#059669` (`glass.css` `.glass-green`, `rgb(5 150 105)`). The watch fills Speak and Send now with `emerald-500`, one step lighter, because `emerald-950` on `emerald-600` is 4.02:1 and white on it is 3.77:1, both under 4.5:1 for the 15 sp (30 px) Speak label.
- Usage gauges under 70% are blue on the watch (DESIGN.md) and `emerald-500` on the web (`frontend/app/lib/accountUsage.ts`, `barColor`). This is still open.
- `--wait-deep` `#3B2805` has no Tailwind step.

## Spacing and round-screen rules

Measured on the final artboards at 2600 ms. Reach is the farthest point of an element from the face center, rounded corners included. The face radius is 228.

- Text boxes, measured per line, stay 8 px or more inside the edge. The farthest are Session "dedupes" at 215.9, the Session status line at 213.0, the Voice transcript at 203.2, Tile "RMNG" at 193.7 and the Main summary line at 183.6. The summary line's ink reaches 179.7, inside the Main lens's opaque radius of 180. Two kinds of text cross the line on purpose: the list item cut by the scroll at the bottom edge (Main, Waiting), and the rolling count digit, which its 1 em window clips.
- Curved text is measured per glyph cell, because an axis-aligned box overstates a curve. The Voice target reaches 214.4 and the Main time 182.3.
- Controls stay 16 px or more inside the edge. Session Interrupt and Read aloud reach 211.9, Voice Cancel 209.6 and Send now 194.1. EdgeButtons hug the bottom curve 6 px (3 dp) off the edge by design.
- Lists scroll inside a lens: a radial mask, opaque to a radius and clear 8 to 10 px further out. Main fades from 180 to 188, inside the fleet ring's inner edge at 192. Usage fades from 160 to 168, inside the Fable ring's inner edge at 176. Waiting fades from 200 to 210, inside the halo at 218. Content passes into black, never over a ring.
- Main rows are 352 px wide. A 180 px row with 52 px corners, centered on the screen, reaches 181.7, so it clears the fleet ring by 10 px.
- A bottom-anchored transcript ends 16 px above the controls. On Session the last line ends at y 244 and the side buttons start at 260.
- Rings: the fleet ring has radius 200, a 16 px track and 12 px segments that breathe to 16, with its outer edge 20 px inside the face. The Session and Waiting halos are 10 px at the edge. The Usage ring has radius 212 and a 24 px stroke, 4 px from the edge. Tile arcs have radius 212 and a 20 px stroke, 6 px from the edge.

Wear Material 3 1.7.2 values used (source files under `androidx/wear/compose/material3/` unless noted):

| Value | Source |
|---|---|
| Content padding 5.2% of width horizontally and 10% of height vertically | `Padding.kt` |
| Edge padding 2 dp, used by TimeText and full-screen progress rings | `Padding.kt` (`edgePadding`) |
| List item spacing 4 dp by default | `TransformingLazyColumn.kt` (compose-foundation) |
| Minimum touch target 48 dp | `InteractiveComponentSize.kt` |
| Icon buttons 48, 52 (default) and 60 (large) dp | `tokens/IconButtonTokens.kt` |
| EdgeButton heights 46, 56, 70 and 96 dp, 3 dp from the bottom | `EdgeButton.kt` |
| EdgeButton shape: top corner radius is the height minus half the ellipse height. The ellipse height is 58 dp plus 1.42 times (height minus 46 dp). Its half width is the square root of half the ellipse height times (button width / 2 minus 3 dp). | `EdgeButton.kt` (`ShapeHelper`, `EdgeButtonShape`) |
| With an EdgeButton, ScreenScaffold sizes it to the space under the last list item. It is 0 tall while the last item is below the fold. | `ScreenScaffold.kt`, `lastItemOffset` in `ScrollInfoProvider.kt` (compose-foundation) |
| AlertDialog confirm 63 x 54 dp, `CircleShape`, turned -45 degrees. Dismiss 60 dp, `shapes.medium` (18 dp corners). Gap 3% of screen width (`ConfirmDismissBetweenButtonsPaddingFraction`) | `AlertDialog.kt`, `tokens/ShapeTokens.kt` |
| Progress ring stroke 12 dp (large) and 8 dp (small) on large screens, start angle 270 | `CircularProgressIndicator.kt` |
| Tile EdgeButton 46 dp tall, 17 dp top corners, 26% side margin on large screens, 3 dp bottom margin, 12 dp text top padding. On a renderer with asymmetric corners, its bottom corners are half the button width across by 29 dp (the height minus the top corner). | protolayout-material3 1.4.2 `EdgeButton.kt` |

On the 228 dp face, EdgeButton ExtraSmall (46 dp) is 113.5 dp wide with 17 dp top corners and a bottom half ellipse of 56.7 by 29 dp: 227 x 92 px, corners 34 px, ellipse 113.5 by 58 px.

### List transformation

`rememberTransformationSpec()` reads `screenHeightDp` and interpolates between a 192 dp spec and a 240 dp spec (`lazy/ResponsiveTransformationSpec.kt`). At 228 dp the fraction is 0.75:

| Value | 192 dp | 240 dp | 228 dp |
|---|---|---|---|
| Min element height, share of the viewport | 0.2 | 0.15 | 0.1625 |
| Max element height | 0.6 | 0.45 | 0.4875 |
| Min transition area | 0.35 | 0.4 | 0.3875 |
| Max transition area | 0.55 | 0.6 | 0.5875 |
| Scale at the edge | 0.7 | 0.6 | 0.625 |
| Container alpha at the edge | 0.5 | 0.5 | 0.5 |
| Content alpha at the edge | 0.5 | 0.5 | 0.5 |
| Easing | `cubic-bezier(0.3, 0, 0.7, 1)` | same | same |

An item in the bottom transition area transforms like this (`TransitionAreaProgress.kt`, `ResponsiveTransformationSpecImpl`):

1. Take its measured height over the viewport height (456 px) as h.
2. Find where h falls between 0.1625 and 0.4875, clamped to 0 to 1.
3. Interpolate the transition area from 0.3875 to 0.5875 by that amount, capped at (1 + h) / 2.
4. Divide (1 minus its top over 456) by the transition area, clamped to 0 to 1. This is the progress.
5. Ease the progress, then interpolate scale from 0.625 and both alphas from 0.5 up to 1.

The container scales about its top center: `translationY` cancels the center pivot's shift. Its alpha fades the whole item, and the content alpha applies again inside it (`Surface.kt`). The next item starts after the scaled height (`transformedHeight`) plus the list spacing. Each artboard's script runs this formula.

## Per artboard

Positions are px from the face's top left corner (0 to 456), at 2 px per dp.

### Main (fleet)

- Fleet ring: 9 segments with 2.5 degree gaps on radius 200. Segments are 12 px over a 16 px `--track`.
- Time: "10:09" in `t-arc`, `--on-surface-var`, on a curve of baseline radius 154, 50 degrees each side of 12 o'clock.
- The list scrolls in the lens of radius 188 (opaque to 180).
- Header item from y 80: the count in `t-num-xl` `--attn-hi` (y 80 to 200), "need you" 4 px below (204 to 240), the summary line 6 px below (246 to 278). The header has 16 px of bottom padding.
- Rows: list items 8 px apart, 352 px wide (x 52 to 404), corner radius 52. Padding is 20 px top and bottom, 36 px left and 40 px right. The 24 px dot sits on the first line (6 px down), 24 px from the text. Lines are 4 px apart. Titles and second lines wrap.
- Row heights: 180 for the attention and working rows and 116 for the idle row. The idle row's one line is centered, 40 px from the top and bottom. At scale 0.84 the idle row is 97 px tall, over the 48 dp (96 px) touch target.
- Only the attention row is tinted (`--attn-deep`). The working row is `--surface` with a blue spinner dot and a `--work-tx` command line.
- The idle row recedes by size and tone, not opacity. It sits in a wrapper at scale 0.84 from the top center, on `--surface-low`, with its title at weight 500 in `--on-surface-var`. Its dot stays at full strength (3.19:1 on the row).

Visible at rest: the time, the count, "need you", the summary line, and the top of the attention row. That row starts at y 302 at scale 0.884 and alpha 0.846, with a layout height of 160. Its title ("Fix login" / "redirect") and the first line of its second line ("WE-142 · stopped") show as it fades into the lens.

Below the fold: the rest of the attention row ("2 min ago"), the working row from y 470 ("Ledger tail for workflows", "⚙ cargo test -p ledger") and the idle row from y 591 ("Pixel Watch client").

### Session (busy halo)

- Halo: a 10 px ring at the edge.
- Status line, fixed: the 28 px Claude mark and "Claude · busy 4 min" in `t-label-s` `--work-tx`, 12 px apart, centered, y 68 to 100.
- Transcript: a list that follows its newest record, x 52 to 404, records 20 px apart. Its last line ends at y 244. Records that scroll up fade out over 8 px, from y 108 to 100, just under the status line. The first line drawn at rest has its ink from y 109, so it shows at full strength.
- The bubble is right-aligned, at most 84% wide, corners 40 40 8 40, `--mine-deep`. Tool lines use `t-code` with 28 px glyphs, 16 px from the text. The finished check is grey, so green means only the operator's own message. Assistant text uses `t-read`.
- Interrupt (`--attn-deep`, 40 px `--attn-hi` stop glyph) and Read aloud (`--surface`, 44 px glyph): 104 px circles (52 dp) centered at (92, 312) and (364, 312). Each is 12 px clear of Speak's top corner.
- Speak: EdgeButton ExtraSmall, 227 x 92 at (114.5, 358). `--mine` fill, `--on-mine` label at 650 with a 48 px mic, 16 px apart, 20 px from the top. With Medium (140 px tall, 286 px wide, 48 px top corners), the side buttons would have to start at y 202 or higher to stay 12 px clear of it.

Visible at rest: the status line, the last three lines of the reply ("dedupes by value." / "Running the server" / "tests now."), Interrupt, Read aloud and Speak.

Above the fold, scrolled up: the title "Watch summary route" at the head of the transcript, the operator bubble ("add the slim watch summary route"), "Edit web.rs", "cargo test -p control-server" and the reply's first line ("The route is in and"). The title is 372 px wide and fits on one line only from y 110 down, so it scrolls with the transcript.

### Voice (listening orb)

- Target: "To" in `t-body-m` and the target in `t-title-s`, 10 px apart, curved along the top on a baseline radius of 188, 55 degrees each side of 12 o'clock. As a straight line (339 px) it would fit only from y 88 down.
- Orb: 100 px, centered at y 106. Radial gradient `--mine-soft` to `--mine` to `--mine-deep`, a 40 px glow of `--mine` at 50%. Two level rings, 122 px including their 4 px border, `--mine-tx` at 50%. The orb takes the space left between the target and the transcript.
- The orb is green because Speak is green and the orb lands as the green bubble. The approved baseline orb was blue.
- Transcript: `t-voice`, x 28 to 428, from y 170, balanced over two lines ("looks good, run clippy" / "and then commit"). The live last word is `--mine-tx`.
- Buttons: the Wear AlertDialog pair, 14 px apart, its row 46 px from the bottom (centers at y 350). Cancel is the dismiss button, a 120 px `--surface` square with 36 px corners. Send now is the confirm button, a 126 x 108 oval turned -45 degrees, `--mine` with a 52 px `--on-mine` arrow.

Visible at rest: everything. Voice does not scroll.

### Waiting (question)

- Amber halo: a 10 px ring at the edge with an 80 px inner glow of `--wait` at 35%, pulsing.
- Status line, fixed: "Waiting · question" in `t-label-s` `--wait-tx`, centered, y 68 to 100.
- The artboard shows the list scrolled to the top of the question card. The list scrolls in the lens of radius 210 (opaque to 200).
- Question: `t-read` at 500, centered, balanced, x 58 to 398, y 116 to 260, three lines.
- Options: list items 16 px apart, the first 36 px below the question. Each has a 52 px `--wait-deep` badge with a `--wait-tx` digit, 24 px from its text in `t-body-l` (8 px top margin). Rows run x 70 to 386, with 240 px for text. A two-line option is 80 px tall.

Visible at rest: the status line, the question, option 1 (top 296, scale 0.985, alpha 0.980) and the top of option 2 fading at the bottom edge (top 391, scale 0.739, alpha 0.652).

Below the fold: the rest of option 2, option 3 and the keys. Keys 1, 2 and 3 are 120 px circles (60 dp), 8 px apart, after the options. Key 1 is `--wait-fill` with a `--wait-deep` digit. Keys 2 and 3 are `--wait-deep` with `--wait-tx` digits, so key 1 is the only bright key. Esc is the screen's EdgeButton (ExtraSmall, `--surface`), which ScreenScaffold grows from the bottom edge as the list reaches its end.

Above the fold: the title "Fix login redirect", at the head of the session's transcript.

### Usage (gauges)

- Main ring: the full-screen progress ring, radius 212, 24 px stroke (12 dp), 4 px (2 dp) from the edge, starting at 12 o'clock, over a `--surface-low` track. The pace tick is a 6 px line from radius 194 to 226.
- Fable ring: radius 184, 16 px stroke (8 dp), 8 px inside the main ring. Same color rule as every gauge: 90% and over `--attn`, 70% and over `--wait`, otherwise `--work`.
- The list scrolls in the lens of radius 168 (opaque to 160).
- "Usage · 7 days" in `t-title-s` at y 96.
- Center group from y 144: "74" in `t-num-xl` with "%" in `t-num-xs` 4 px after it, then "Fable 31%" 20 px below in `--work-tx`, then "work · resets Fri" 8 px below. It ends at y 352 and has 32 px of bottom padding.

Visible at rest: both rings, the pace tick, the title and the center group.

Below the fold: the other accounts, a list item from y 400, under the lens's lower edge at 396. Mini gauges are 88 px rings (radius 38, 12 px stroke), 32 px apart, with labels 12 px below in `t-label-s`. At 108 px (54 dp) with 56 px gaps the row would be 436 px wide, wider than the 336 px lens.

### Tile

- Arcs: one per state group, in Main's order: attention 2, working 4, idle 2, offline 1. Radius 212, 20 px stroke, 6 px from the edge. They form a 280 degree horseshoe with 4 degree gaps that stops clear of the Open button. It starts between 7 and 8 o'clock and runs clockwise. Offline has its own `--off` arc, so the arcs match the counts line.
- "RMNG" in `t-title-s` at y 40.
- The count in `t-num-display` `--attn-hi`: line box y 65 to 233, ink 84 to 206. "need you" starts 8 px under the ink (a -19 px top margin), y 214 to 250.
- The counts line 8 px below: "4 working · 2 idle · 1 offline", y 258 to 290.
- One attention title 16 px below in `t-label-m`, with a 16 px `--attn` dot 20 px from the text, y 306 to 342. It is a plain row, not a chip, so it does not look like a button.
- Open: tile EdgeButton, 219 x 92 at (118.5, 358), 34 px top corners and elliptical bottom corners 109.5 px across by 58 px tall, `--surface` with an `--on-surface` label 24 px from its top. Its bottom reaches 222, 6 px inside the face.

Visible at rest: everything above, the first attention title included.

Not drawn: the second attention title, "Usage reset banner". It does not fit above Open, and a tile does not scroll. Open launches the app (`MainActivity`, `FleetTileService.kt`), which starts on the fleet screen that lists it.

## Motion

All `@keyframes` durations, easings, delays and staggers match the approved baseline. Distances that stand for dp are doubled. Compared with the 1 px per dp set, only these distances change:

- Main: the row rise is 48 px, the attention dot pulse spreads 10 px, attention segments breathe from 12 to 16 px, and the comet is 36 px long. The ripple runs from the ring at radius 200 inward to radius 120, its stroke from 6 to 2 px.
- Session: words rise 8 px, records slide up 36 px.
- Voice: words rise 8 px out of a 6 px blur.
- Waiting: the key row rises 120 px. The pop delays (120, 148, 176 and 204 ms) are unchanged. At rest the key row is below the fold, so the artboard does not show its rise.
- Usage: the group fades up 12 px.
- The count roll moves 1 em, so it scales with the type.

Layout that changes what a motion covers:

- Usage: the rings sit at radius 212 and 184, so the 1.1 s fill sweeps those arcs.
- Tile: four arcs share the 280 degree horseshoe on radius 212. The 140 ms stagger starts them at 0, 140, 280 and 420 ms. The 1 s duration and easing are unchanged.
- Main: the idle row's scale sits on a wrapper, so the rise animation does not override it.
- Voice: the level rings use border-box sizing (122 px including the border), so they center on the orb.

With reduced motion every animation is off and each element shows its static style. Four elements set a static style for this case, and the running animation overrides it:

- Usage: each gauge rests at its value (`stroke-dashoffset` at the fill's end value), not as a full ring.
- Voice: the orb rests as a circle (`border-radius: 50%`).
- Main: the attention ripple is hidden (`opacity: 0`).
- Main: the count shows its current value, 2 (`transform: translateY(-1em)` on the rolling column).
