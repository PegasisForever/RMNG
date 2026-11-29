package dev.rmng.watch.phone.ui

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import dev.rmng.watch.phone.RingKind

/**
 * The RMNG palette: the tokens of the watch design (`watch/design/TOKENS.md`), under the same
 * names. Neutrals carry no hue. Each state has one fill at its Tailwind 500 step and lighter or
 * darker steps of the same hue for text (`Tx`) and containers (`Deep`). Tokens the phone does not
 * draw are left out.
 */
object RmngColors {
    // Neutrals

    /** The screen background. */
    val Bg = Color(0xFF000000)

    /** The fleet ring's empty track. */
    val Track = Color(0xFF1A1A1A)

    /** Cards and feed rows: neutral-800. */
    val SurfaceLow = Color(0xFF262626)

    /** Tonal buttons on a card, and what sits raised inside one. */
    val Surface = Color(0xFF303030)

    /** Primary text and icons. */
    val OnSurface = Color(0xFFF1F1F1)

    /** Secondary text. */
    val OnSurfaceVar = Color(0xFFC6C6C6)

    // State colors

    /** Working, blue-500: ring segments. */
    val Work = Color(0xFF3B82F6)

    /** Blue text, blue-300: "4 working". */
    val WorkTx = Color(0xFF93C5FD)

    /** blue-100: the light that travels along a working segment. */
    val WorkHi = Color(0xFFDBEAFE)

    /** Idle, neutral-500 (the web's dark-mode idle dot): ring segments, the "off" dot. */
    val Idle = Color(0xFF737373)

    /** Waiting or no reading, amber-500: the hollow segment, the reconnecting indicator. */
    val Wait = Color(0xFFF59E0B)

    /** Offline, purple-500: ring segments. */
    val Off = Color(0xFFA855F7)

    /** Purple text, purple-300: "1 offline". */
    val OffTx = Color(0xFFD8B4FE)

    /** Attention, rose-500: segments, the ripple, the avatar badge, the failed test. */
    val Attn = Color(0xFFF43F5E)

    /** rose-400: the big count, error text. */
    val AttnHi = Color(0xFFFB7185)

    /** rose-300: "need you", the time on a waiting feed row. */
    val AttnTx = Color(0xFFFDA4AF)

    /** rose-950: the feed row of a clone that wants the operator. */
    val AttnDeep = Color(0xFF4C0519)

    /** rose-100: the title on an [AttnDeep] row. */
    val OnAttnDeep = Color(0xFFFFE4E6)

    /** The operator's own green, emerald-500: the primary action, connected, the server reached. */
    val Mine = Color(0xFF10B981)

    /** emerald-950: text and marks on [Mine]. */
    val OnMine = Color(0xFF022C22)

    /** Green text, emerald-300: "Nearby", "Allowed". */
    val MineTx = Color(0xFF6EE7B7)

    /** emerald-900: the primary container. */
    val MineDeep = Color(0xFF064E3B)

    /** emerald-50: text on [MineDeep]. */
    val OnMineDeep = Color(0xFFECFDF5)

    /** `--claude`: the Claude agent mark. Not a state color. */
    val Claude = Color(0xFFD97757)

    // Phone only: TOKENS.md has no token for these.

    /** The Claude avatar's disc, a dark brown under [Claude]. */
    val ClaudeAvatar = Color(0xFF2A1A14)

    /** The Codex avatar's disc. */
    val CodexAvatar = Color(0xFF0D0D0D)

    /** The Cursor avatar's disc. */
    val CursorAvatar = Color(0xFF1C1C1F)

    /** neutral-700: every segment while the ring shows a cached fleet. */
    val Dim = Color(0xFF404040)

    /** The peak of a new feed row's glow: [AttnDeep] 30% of the way to [Attn], in Oklab. */
    val AttnGlow = lerp(AttnDeep, Attn, 0.3f)

    fun ring(kind: RingKind): Color = when (kind) {
        RingKind.ATTENTION -> Attn
        RingKind.WORKING -> Work
        RingKind.IDLE -> Idle
        RingKind.UNKNOWN -> Wait
        RingKind.OFFLINE -> Off
    }
}

/**
 * Black, neutral surfaces, and the state colors as the only saturated color. Dynamic color is
 * off. Cards are [RmngColors.SurfaceLow] and tonal buttons on them [RmngColors.Surface], as rows
 * and buttons are on the watch.
 */
private val Scheme: ColorScheme = darkColorScheme(
    primary = RmngColors.Mine,
    onPrimary = RmngColors.OnMine,
    primaryContainer = RmngColors.MineDeep,
    onPrimaryContainer = RmngColors.OnMineDeep,
    inversePrimary = RmngColors.MineDeep,
    secondary = RmngColors.OnSurfaceVar,
    onSecondary = RmngColors.SurfaceLow,
    secondaryContainer = RmngColors.Surface,
    onSecondaryContainer = RmngColors.OnSurface,
    tertiary = RmngColors.WorkTx,
    onTertiary = RmngColors.SurfaceLow,
    tertiaryContainer = RmngColors.Surface,
    onTertiaryContainer = RmngColors.WorkHi,
    error = RmngColors.AttnHi,
    onError = RmngColors.AttnDeep,
    errorContainer = RmngColors.AttnDeep,
    onErrorContainer = RmngColors.OnAttnDeep,
    background = RmngColors.Bg,
    onBackground = RmngColors.OnSurface,
    surface = RmngColors.Bg,
    onSurface = RmngColors.OnSurface,
    surfaceVariant = RmngColors.Surface,
    onSurfaceVariant = RmngColors.OnSurfaceVar,
    surfaceTint = RmngColors.Mine,
    inverseSurface = RmngColors.OnSurface,
    inverseOnSurface = RmngColors.SurfaceLow,
    // neutral-500: a field border at 3.19:1 on a card, over the 3:1 a control boundary needs.
    outline = RmngColors.Idle,
    outlineVariant = RmngColors.Dim,
    scrim = RmngColors.Bg,
    surfaceBright = RmngColors.Surface,
    surfaceDim = RmngColors.Bg,
    surfaceContainerLowest = RmngColors.Bg,
    surfaceContainerLow = RmngColors.Track,
    surfaceContainer = RmngColors.SurfaceLow,
    surfaceContainerHigh = RmngColors.Surface,
    surfaceContainerHighest = RmngColors.Surface,
)

private val Base = Typography()

private val Type = Base.copy(
    headlineSmall = Base.headlineSmall.copy(fontWeight = FontWeight.SemiBold),
    titleLarge = Base.titleLarge.copy(fontWeight = FontWeight.SemiBold),
    titleMedium = Base.titleMedium.copy(fontWeight = FontWeight.SemiBold),
    titleSmall = Base.titleSmall.copy(fontWeight = FontWeight.SemiBold, fontSize = 15.sp),
    labelLarge = Base.labelLarge.copy(fontWeight = FontWeight.SemiBold),
)

/** The phone app's theme: Material 3 Expressive (its expressive motion scheme), always dark. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun RmngTheme(reduceMotion: Boolean = rememberReduceMotion(), content: @Composable () -> Unit) {
    MaterialExpressiveTheme(colorScheme = Scheme, motionScheme = MotionScheme.expressive(), typography = Type) {
        CompositionLocalProvider(LocalReduceMotion provides reduceMotion, content = content)
    }
}
