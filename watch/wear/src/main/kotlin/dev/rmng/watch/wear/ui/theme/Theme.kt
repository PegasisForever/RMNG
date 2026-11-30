package dev.rmng.watch.wear.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.DeviceFontFamilyName
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextMotion
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.CurvedTextStyle
import androidx.wear.compose.foundation.LocalAmbientModeManager
import androidx.wear.compose.foundation.LocalReduceMotion
import androidx.wear.compose.material3.ColorScheme
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Typography
import dev.rmng.watch.wear.R
import dev.rmng.watch.wear.ui.CrownFeedback
import dev.rmng.watch.wear.ui.LocalCrownFeedback
import dev.rmng.watch.wear.ui.LocalCrownTicks
import dev.rmng.watch.wear.ui.motion.HapticChoreographer
import dev.rmng.watch.wear.ui.motion.LocalAmbient
import dev.rmng.watch.wear.ui.motion.LocalHaptics
import dev.rmng.watch.wear.ui.motion.LocalMotion
import dev.rmng.watch.wear.ui.motion.MotionSpec
import dev.rmng.watch.wear.ui.motion.rememberAmbient
import dev.rmng.watch.wear.ui.motion.rememberReduceMotion

/**
 * The RMNG watch palette: the tokens of `watch/design/TOKENS.md`, one Kotlin name per token
 * (`--work-tx` is [WorkTx]). Every color the app draws is one of these, sometimes at an alpha.
 * Neutrals carry no hue. Each state has a fill at Tailwind 500 and lighter or darker steps of
 * the same hue for text and containers.
 */
object RmngColors {
    // Neutrals.
    /** `--bg`: the face, OLED off. */
    val Bg = Color(0xFF000000)

    /** `--track`: the fleet ring's track. */
    val Track = Color(0xFF1A1A1A)

    /** `--surface-low`: the idle row, gauge tracks. */
    val SurfaceLow = Color(0xFF262626)

    /** `--surface`: the working row, tonal buttons (Read aloud, Cancel, Esc, Open). */
    val Surface = Color(0xFF303030)

    /** `--on-surface`: primary text and icons, the pace tick. */
    val OnSurface = Color(0xFFF1F1F1)

    /** `--on-surface-var`: secondary text, the curved time, the idle row title, a finished tool line. */
    val OnSurfaceVar = Color(0xFFC6C6C6)

    // Working: blue.
    /** `--work`, blue-500: ring segments, the busy halo, spinners, gauges under 70%. */
    val Work = Color(0xFF3B82F6)

    /** `--work-tx`, blue-300: blue text, command lines. */
    val WorkTx = Color(0xFF93C5FD)

    /** `--work-hi`, blue-100: the comet, the halo's head. */
    val WorkHi = Color(0xFFDBEAFE)

    // Idle.
    /** `--idle`, neutral-500: idle ring segments and dots, the tile's idle arc. */
    val Idle = Color(0xFF737373)

    // Waiting: amber.
    /** `--wait`, amber-500: waiting or unknown, the halo, gauges 70% to 89%. */
    val Wait = Color(0xFFF59E0B)

    /** `--wait-tx`, amber-300: the waiting caption, digits on dark keys and badges. */
    val WaitTx = Color(0xFFFCD34D)

    /** `--wait-fill`, amber-400: the default key. */
    val WaitFill = Color(0xFFFBBF24)

    /** `--wait-deep`: the other keys, option badges, the digit on the default key. */
    val WaitDeep = Color(0xFF3B2805)

    // Offline: purple.
    /** `--off`, purple-500: the offline ring segment, the tile's offline arc. */
    val Off = Color(0xFFA855F7)

    /** `--off-tx`, purple-300: "1 offline". */
    val OffTx = Color(0xFFD8B4FE)

    // Attention: rose.
    /** `--attn`, rose-500: attention dots, segments, the ripple, gauges 90% and over. */
    val Attn = Color(0xFFF43F5E)

    /** `--attn-hi`, rose-400: the big counts, the Interrupt glyph. */
    val AttnHi = Color(0xFFFB7185)

    /** `--attn-tx`, rose-300: "need you", the attention row's second line. */
    val AttnTx = Color(0xFFFDA4AF)

    /** `--attn-deep`, rose-950: the attention row, the Interrupt button. */
    val AttnDeep = Color(0xFF4C0519)

    /** `--on-attn-deep`, rose-100: text on [AttnDeep]. */
    val OnAttnDeep = Color(0xFFFFE4E6)

    // The operator's own: emerald.
    /** `--mine`, emerald-500: the Speak and Send now fills, the orb's body. */
    val Mine = Color(0xFF10B981)

    /** `--on-mine`, emerald-950: the Speak label and mic, the Send now arrow. */
    val OnMine = Color(0xFF022C22)

    /** `--mine-tx`, emerald-300: the live word, the orb's level rings. */
    val MineTx = Color(0xFF6EE7B7)

    /** `--mine-soft`, emerald-200: the orb's highlight. */
    val MineSoft = Color(0xFFA7F3D0)

    /** `--mine-hi`, emerald-100: the orb's sheen. */
    val MineHi = Color(0xFFD1FAE5)

    /** `--mine-deep`, emerald-900: the operator's bubble, the orb's rim. */
    val MineDeep = Color(0xFF064E3B)

    /** `--on-mine-deep`, emerald-50: text in the operator's bubble. */
    val OnMineDeep = Color(0xFFECFDF5)

    /** `--claude`: the Claude agent mark. Not a state color. */
    val Claude = Color(0xFFD97757)
}

/**
 * The ambient palette (DESIGN.md, "Ambient"): a filled container becomes a thin outline in its
 * state's 500 token, and a neutral one an outline in `--idle`.
 */
object AmbientInk {
    /** The outline that stands in for a container of [fill]. */
    fun line(fill: Color): Color = when (fill) {
        RmngColors.AttnDeep, RmngColors.Attn, RmngColors.AttnHi -> RmngColors.Attn
        RmngColors.MineDeep, RmngColors.Mine -> RmngColors.Mine
        RmngColors.WaitDeep, RmngColors.WaitFill, RmngColors.Wait -> RmngColors.Wait
        RmngColors.Work, RmngColors.WorkTx -> RmngColors.Work
        RmngColors.Off -> RmngColors.Off
        else -> RmngColors.Idle
    }

    /**
     * The content color that stood on [fill]: [ink] when it reads on black, or the outline's
     * color when it was dark ink on a bright fill (Speak's label, key 1's digit).
     */
    fun on(fill: Color, ink: Color): Color = if (ink.luminance() >= DARK_INK) ink else line(fill)

    /** Ink under this relative luminance is dark ink: it disappears on black. */
    private const val DARK_INK = 0.1f
}

/**
 * The fonts. Roboto Flex is the system face, named as Wear Material 3 1.7.2 names it
 * (`TypefaceTokens.Brand`: `DeviceFontFamilyName("roboto-flex")`), with its weight and width
 * set as variation settings the way `TypographyVariableFontsTokens` sets them. The app ships no
 * Roboto Flex: only debug builds carry a fallback copy for the screenshot tests
 * ([FlexFallback]). Google Sans Code is bundled, for tool and command lines only.
 */
private object RmngFonts {
    private val Flex = DeviceFontFamilyName("roboto-flex")

    /** Every weight a style or a span asks for: the Wear tokens' and the mockups'. */
    private val Weights = intArrayOf(450, 500, 520, 550, 560, 580, 599, 600, 650, 700, 750, 760)

    private val cache = HashMap<Pair<Float, Float>, FontFamily>()

    /**
     * Roboto Flex at [width] (the `wdth` axis), drawn at the optical size [opsz]. The mockups
     * are drawn at device scale with the browser's automatic optical size, which sets `opsz` to
     * the size in px: 2 px per sp on the watch.
     */
    fun flex(width: Float, opsz: Float): FontFamily = cache.getOrPut(width to opsz) {
        FontFamily(
            Weights.flatMap { w ->
                val weight = FontWeight(w)
                val settings = FontVariation.Settings(
                    FontVariation.Setting("wght", w.toFloat()),
                    FontVariation.Setting("wdth", width),
                    FontVariation.Setting("opsz", opsz),
                )
                listOfNotNull(Font(Flex, weight, variationSettings = settings), FlexFallback.font(weight, settings))
            },
        )
    }

    /** Google Sans Code (OFL 1.1, `assets/licenses`) at weight 450. */
    val Code: FontFamily = FontFamily(
        Font(R.font.google_sans_code, FontWeight(450), variationSettings = FontVariation.Settings(FontVariation.Setting("wght", 450f))),
        Font(R.font.google_sans_code, FontWeight(650), variationSettings = FontVariation.Settings(FontVariation.Setting("wght", 650f))),
    )
}

/** Wear Material 3's text defaults (`Typography.kt`, `DefaultTextStyle`), which every style starts from. */
private val Base = TextStyle(
    platformStyle = PlatformTextStyle(includeFontPadding = false),
    lineHeightStyle = LineHeightStyle(alignment = LineHeightStyle.Alignment.Center, trim = LineHeightStyle.Trim.None),
    textMotion = TextMotion.Animated,
    fontFeatureSettings = "pnum",
)

/** A Roboto Flex style: [size] and [line] in sp, [tracking] in sp, at [width]. */
private fun flex(size: Float, line: Float, weight: Int, tracking: Float, width: Float = 110f, tabular: Boolean = false): TextStyle =
    Base.copy(
        fontFamily = RmngFonts.flex(width, (size * 2f).coerceIn(8f, 144f)),
        fontWeight = FontWeight(weight),
        fontSize = size.sp,
        lineHeight = line.sp,
        letterSpacing = tracking.sp,
        fontFeatureSettings = if (tabular) "tnum" else "pnum",
    )

/**
 * The type scale of `TOKENS.md`, named after the mockup classes (`t-title-m` is [TitleM]). Each
 * notes the Wear Material 3 role whose size it shares. Numerals are tabular, text is
 * proportional. Text is sentence case everywhere.
 */
object RmngType {
    /** `t-num-display`, 84 sp: the tile's count. */
    val NumDisplay = flex(84f, 84f, 760, 0f, tabular = true)

    /** `t-num-xl`, `numeralExtraLarge` at its prominent weight: the fleet count, the usage percentage. */
    val NumXl = flex(60f, 60f, 760, 0f, tabular = true)

    /** `t-num-xs`, `numeralExtraSmall` at its prominent weight: the number keys, the % sign. */
    val NumXs = flex(24f, 24f, 750, 0f, width = 100f, tabular = true)

    /** `t-voice`, `labelLarge` size and weight: what the voice orb hears. */
    val Voice = flex(20f, 26f, 500, 0.2f)

    /** `t-title-l`, `titleLarge` size at 600: session and screen titles. */
    val TitleL = flex(18f, 22f, 600, 0.2f)

    /** `t-read`, `titleLarge` size at body weight, 1.33 line height: assistant text, the question. */
    val Read = flex(18f, 24f, 450, 0.2f)

    /** `t-title-m`, `titleMedium`: row titles, "need you". */
    val TitleM = flex(16f, 18f, 550, 0.4f)

    /** `t-body-l`, `bodyLarge`: options of a question. */
    val BodyL = flex(16f, 18f, 450, 0.4f)

    /** `t-label-m`, `labelMedium`: Speak, Esc, Open, button labels. */
    val LabelM = flex(15f, 18f, 500, 0.4f)

    /** `t-bubble`, `labelMedium` size at body weight: the operator's bubble. */
    val Bubble = flex(15f, 20f, 450, 0.4f)

    /** `t-arc`, `arcMedium`: the curved time. */
    val Arc = flex(15f, 18f, 599, 0.6f, width = 100f)

    /** `t-title-s`, `titleSmall`: small titles, the voice target, badges. */
    val TitleS = flex(14f, 16f, 550, 0.4f)

    /** `t-body-m`, `bodyMedium`: summary lines. Counts in it take [COUNT_WEIGHT]. */
    val BodyM = flex(14f, 16f, 450, 0.4f)

    /** `t-label-s`, `labelSmall`: status lines, row second lines, small labels. */
    val LabelS = flex(13f, 16f, 500, 0.4f)

    /** `t-code`: tool and command lines, in Google Sans Code. */
    val Code = Base.copy(fontFamily = RmngFonts.Code, fontWeight = FontWeight(450), fontSize = 13.sp, lineHeight = 16.sp, letterSpacing = 0.sp)

    /** `t-body-s`, `bodySmall`: the smallest text. */
    val BodyS = flex(12f, 14f, 500, 0.4f)

    /** The prominent weight of a count inside a summary line ("4 working"). */
    val COUNT_WEIGHT = FontWeight(650)

    /** A count inside a line of [style]: tabular, at [COUNT_WEIGHT]. */
    fun count(style: TextStyle): TextStyle = style.copy(fontWeight = COUNT_WEIGHT, fontFeatureSettings = "tnum")

    /** The same style with tabular digits. */
    fun tabular(style: TextStyle): TextStyle = style.copy(fontFeatureSettings = "tnum")
}

/**
 * Sets a one-line text's box to its [style]'s line height, the glyphs centered in it, as a CSS
 * line box does. Compose never makes a line shorter than the font's own height, 1.17 em for
 * Roboto Flex, so a numeral set 60 on 60 would stand 70 sp tall and push what follows down.
 */
fun Modifier.lineBox(style: TextStyle): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity))
    val h = if (style.lineHeight.isSp) style.lineHeight.roundToPx() else placeable.height
    layout(placeable.width, h) { placeable.place(0, (h - placeable.height) / 2) }
}

/** Wear Material 3's roles at their `TypeScaleTokens` values, in the app's Roboto Flex. */
private val AppTypography = Typography(
    arcLarge = CurvedTextStyle(flex(18f, 22f, 599, 0.4f, width = 100f)).copy(letterSpacingCounterClockwise = 1.6.sp),
    arcMedium = CurvedTextStyle(RmngType.Arc).copy(letterSpacingCounterClockwise = 1.4.sp),
    arcSmall = CurvedTextStyle(flex(14f, 16f, 560, 0.6f, width = 100f)).copy(letterSpacingCounterClockwise = 1.4.sp),
    displayLarge = flex(40f, 44f, 500, 0.2f),
    displayMedium = flex(30f, 34f, 520, 0.2f),
    displaySmall = flex(24f, 26f, 550, 0.2f),
    titleLarge = flex(18f, 20f, 500, 0.2f),
    titleMedium = flex(16f, 18f, 550, 0.4f),
    titleSmall = RmngType.TitleS,
    labelLarge = flex(20f, 22f, 500, 0.4f),
    labelMedium = RmngType.LabelM,
    labelSmall = RmngType.LabelS,
    bodyLarge = RmngType.BodyL,
    bodyMedium = RmngType.BodyM,
    bodySmall = RmngType.BodyS,
    bodyExtraSmall = flex(10f, 12f, 500, 0.2f, width = 104f),
    numeralExtraLarge = flex(60f, 60f, 560, 0f, tabular = true),
    numeralLarge = flex(50f, 50f, 580, 0f, tabular = true),
    numeralMedium = flex(40f, 40f, 580, 0f, width = 100f, tabular = true),
    numeralSmall = flex(30f, 30f, 550, 0f, width = 100f, tabular = true),
    numeralExtraSmall = flex(24f, 24f, 550, 0f, width = 100f, tabular = true),
)

/** Material's roles in the palette, so stock components (dialogs, list headers) match the app. */
private val Scheme = ColorScheme(
    primary = RmngColors.Work,
    primaryDim = RmngColors.Work,
    primaryContainer = RmngColors.Surface,
    onPrimary = RmngColors.Bg,
    onPrimaryContainer = RmngColors.OnSurface,
    secondary = RmngColors.WorkTx,
    secondaryDim = RmngColors.WorkTx,
    secondaryContainer = RmngColors.Surface,
    onSecondary = RmngColors.Bg,
    onSecondaryContainer = RmngColors.OnSurface,
    tertiary = RmngColors.Mine,
    tertiaryDim = RmngColors.Mine,
    tertiaryContainer = RmngColors.MineDeep,
    onTertiary = RmngColors.OnMine,
    onTertiaryContainer = RmngColors.OnMineDeep,
    surfaceContainerLow = RmngColors.SurfaceLow,
    surfaceContainer = RmngColors.Surface,
    surfaceContainerHigh = RmngColors.Surface,
    onSurface = RmngColors.OnSurface,
    onSurfaceVariant = RmngColors.OnSurfaceVar,
    outline = RmngColors.Idle,
    outlineVariant = RmngColors.Surface,
    background = RmngColors.Bg,
    onBackground = RmngColors.OnSurface,
    error = RmngColors.Attn,
    errorDim = RmngColors.Attn,
    errorContainer = RmngColors.AttnDeep,
    onError = RmngColors.Bg,
    onErrorContainer = RmngColors.OnAttnDeep,
)

/** [Scheme] in ambient: the stock components keep their text and icons and lose their containers. */
private val AmbientScheme = Scheme.copy(
    primaryContainer = Color.Transparent,
    secondaryContainer = Color.Transparent,
    tertiaryContainer = Color.Transparent,
    surfaceContainerLow = Color.Transparent,
    surfaceContainer = Color.Transparent,
    surfaceContainerHigh = Color.Transparent,
    errorContainer = Color.Transparent,
)

/**
 * The app theme: pure black, the RMNG palette, Roboto Flex, the motion tokens (reduced when
 * the system removes animations), the haptic choreographer and the crown's own haptics in lists
 * ([crownFeedback]). [crownTicks] is the Haptics setting: off, the crown plays no haptics in
 * lists either.
 *
 * It follows the [LocalAmbientModeManager] given to it ([LocalAmbient]): in ambient, motion is
 * [MotionSpec.Ambient] and the stock components lose their containers.
 */
@Composable
fun RmngTheme(
    haptics: HapticChoreographer = HapticChoreographer.Silent,
    crownTicks: Boolean = true,
    crownFeedback: CrownFeedback = CrownFeedback.Silent,
    content: @Composable () -> Unit,
) {
    // The system "Remove animations" scale, or Wear's own reduce motion setting.
    val reduced = rememberReduceMotion() || LocalReduceMotion.current
    val ambient = rememberAmbient(LocalAmbientModeManager.current, wake = if (reduced) MotionSpec.Reduced else MotionSpec.Full)
    val dimmed = ambient.active
    val motion = remember(reduced, dimmed) {
        when {
            dimmed -> MotionSpec.Ambient
            reduced -> MotionSpec.Reduced
            else -> MotionSpec.Full
        }
    }
    CompositionLocalProvider(
        LocalMotion provides motion,
        LocalAmbient provides ambient,
        LocalHaptics provides haptics,
        LocalCrownTicks provides crownTicks,
        LocalCrownFeedback provides crownFeedback,
    ) {
        MaterialTheme(colorScheme = if (dimmed) AmbientScheme else Scheme, typography = AppTypography, motionScheme = motion.materialScheme(), content = content)
    }
}
