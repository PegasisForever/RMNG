package dev.rmng.watch.wear.ui

import android.graphics.BitmapFactory
import android.os.Build
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.text.style.TextOverflow
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.CompactButton
import androidx.wear.compose.material3.IconButtonDefaults
import dev.rmng.watch.wear.ui.motion.collectAsHeldState
import dev.rmng.watch.wear.io.Haptic
import dev.rmng.watch.wear.ui.motion.LocalHaptics
import dev.rmng.watch.wear.ui.motion.LocalMotion
import dev.rmng.watch.wear.ui.motion.Motion
import dev.rmng.watch.wear.ui.motion.MorphingLoader
import dev.rmng.watch.wear.ui.motion.PressHaptic
import dev.rmng.watch.wear.ui.motion.KeepTicking
import dev.rmng.watch.wear.ui.motion.LocalAmbient
import dev.rmng.watch.wear.ui.motion.ambientFill
import dev.rmng.watch.wear.ui.motion.border
import dev.rmng.watch.wear.ui.motion.colors
import dev.rmng.watch.wear.ui.motion.hiddenInAmbient
import dev.rmng.watch.wear.ui.motion.currentLiveClock
import dev.rmng.watch.wear.ui.theme.RmngColors
import dev.rmng.watch.wear.ui.theme.RmngType
import kotlinx.coroutines.delay
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.wear.compose.material3.FilledTonalIconButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import dev.rmng.watch.shared.ReplyTooLargeException
import dev.rmng.watch.shared.RmngHttpException
import dev.rmng.watch.wear.AppGraph
import dev.rmng.watch.wear.core.Detent
import dev.rmng.watch.wear.core.ZoomDetents
import dev.rmng.watch.wear.core.ZoomPan
import dev.rmng.watch.wear.graph
import dev.rmng.watch.wear.net.LinkStatus
import dev.rmng.watch.wear.net.reason
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class ShotUi(val image: ImageBitmap? = null, val loading: Boolean = false, val error: String? = null)

class ScreenshotViewModel(private val graph: AppGraph, private val id: String) : ViewModel() {
    private val _ui = MutableStateFlow(ShotUi())
    val ui: StateFlow<ShotUi> = _ui

    /**
     * Fetches a JPEG that fits [w] x [h]. Over the phone relay a reply must stay under 90 KB, so a
     * reply the relay left out for size, or a 502 from the relay, retries once at two thirds of the size.
     */
    fun load(w: Int, h: Int) {
        if (_ui.value.loading) return
        _ui.update { it.copy(loading = true, error = null) }
        viewModelScope.launch {
            try {
                val bytes = try {
                    graph.api.screenshot(id, w, h)
                } catch (e: RmngHttpException) {
                    if (e.status != 502 || w < 200) throw e
                    graph.api.screenshot(id, w * 2 / 3, h * 2 / 3)
                } catch (e: ReplyTooLargeException) {
                    if (w < 200) throw e
                    graph.api.screenshot(id, w * 2 / 3, h * 2 / 3)
                }
                val bitmap = withContext(Dispatchers.Default) { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }
                    ?: throw IOException("The server sent no image")
                _ui.value = ShotUi(bitmap.asImageBitmap())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _ui.update { it.copy(loading = false, error = e.reason()) }
            }
        }
    }
}

/** A clone's screen: crown zooms, drag pans, pinch zooms, double tap toggles 2x, the button refreshes. */
@Composable
fun ScreenshotScreen(id: String) {
    val graph = LocalContext.current.graph
    val vm = viewModel(key = "shot:$id") { ScreenshotViewModel(graph, id) }
    val ui by vm.ui.collectAsHeldState()
    val screen = LocalWindowInfo.current.containerSize
    val status by graph.connection.status.collectAsHeldState()
    // Direct Wi-Fi has room for a sharper image to zoom into. The relay keeps it at screen size.
    val factor = if (status is LinkStatus.Direct) 2 else 1
    val reqW = screen.width.coerceAtLeast(192) * factor
    val reqH = screen.height.coerceAtLeast(192) * factor
    LaunchedEffect(vm) { if (ui.image == null) vm.load(reqW, reqH) }
    val handoff = rememberPhoneHandoff()
    ScreenshotView(id, ui, onRefresh = { vm.load(reqW, reqH) }, onOpenOnPhone = { handoff.open(id) })
    HandoffDialogs(handoff)
}

/**
 * The screenshot viewer. A new image sharpens in over the old one (crossfade while the blur
 * radius runs to 0). The first load shows a shimmer. Zoom follows the crown on a spring and
 * stretches a little past its limits before it springs back. The crown ticks at each zoom step
 * and bumps once at a limit ([ZoomDetents]). With [onOpenOnPhone], Open on phone sits left of
 * Refresh, the pair raised to clear the 41 mm bezel. Pure: tests drive it.
 *
 * In ambient the image fades out, as a lit picture would break the always-on limits, and comes
 * back as the screen wakes.
 */
@Composable
fun ScreenshotView(id: String, ui: ShotUi, onRefresh: () -> Unit, onOpenOnPhone: (() -> Unit)? = null) {
    val motion = LocalMotion.current
    val ambient = LocalAmbient.current
    val haptics = LocalHaptics.current
    val playDetent = rememberDetentPlayer()
    val scope = rememberCoroutineScope()
    var view by remember { mutableStateOf(IntSize.Zero) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }

    // The image on screen and the one it replaces, for the blur-up crossfade.
    var shown by remember { mutableStateOf(ui.image) }
    var previous by remember { mutableStateOf<ImageBitmap?>(null) }
    val arrival = remember { Animatable(1f) }
    LaunchedEffect(ui.image) {
        val next = ui.image ?: return@LaunchedEffect
        if (next === shown && arrival.value >= 1f) return@LaunchedEffect
        previous = shown
        shown = next
        arrival.snapTo(0f)
        arrival.animateTo(1f, motion.timed(Motion.LONG_MS, easing = Motion.EmphasizedDecelerate))
        previous = null
    }

    // Until the crossfade effect runs, draw the new image directly.
    val image = shown ?: ui.image
    val box = ZoomPan.Box(
        imageWidth = image?.width?.toFloat() ?: 1f,
        imageHeight = image?.height?.toFloat() ?: 1f,
        viewWidth = view.width.toFloat(),
        viewHeight = view.height.toFloat(),
    )
    // The resting zoom, and the drawn one that chases it on a spring.
    var zp by remember { mutableStateOf(ZoomPan()) }
    var crownScale by remember { mutableFloatStateOf(1f) }
    val scale = remember { Animatable(1f) }
    val offX = remember { Animatable(0f) }
    val offY = remember { Animatable(0f) }
    fun settleTo(target: ZoomPan, spring: Boolean = true) {
        zp = target
        crownScale = target.scale
        scope.launch {
            val spec = if (spring) motion.snappy<Float>() else motion.timed(0)
            launch { scale.animateTo(target.scale, spec) }
            launch { offX.animateTo(target.offsetX, spec) }
            offY.animateTo(target.offsetY, spec)
        }
    }
    var crownIdle by remember { mutableIntStateOf(0) }
    val detents = remember { ZoomDetents(GESTURE_GAP_MS) }
    LaunchedEffect(crownIdle) {
        if (crownIdle == 0) return@LaunchedEffect
        delay(CROWN_SETTLE_MS)
        // The crown stopped: spring back inside the limits.
        if (crownScale !in ZoomPan.MIN_SCALE..ZoomPan.MAX_SCALE) settleTo(zp.zoomBy(1f, box))
    }

    ScreenScaffold(timeText = {}) { _ ->
        Box(
            Modifier
                .fillMaxSize()
                .background(RmngColors.Bg)
                .onSizeChanged { view = it }
                .onRotaryScrollEvent {
                    val from = zp.scale
                    val raw = crownScale * ZoomPan.crownFactor(it.verticalScrollPixels)
                    crownScale = raw.coerceIn(ZoomPan.MIN_SCALE * 0.7f, ZoomPan.MAX_SCALE * 1.3f)
                    zp = zp.zoomBy(raw / zp.scale, box)
                    detents.onCrown(from, zp.scale, raw, it.uptimeMillis)?.let { d -> playDetent(d, it.inputDeviceId) }
                    val drawn = ZoomPan.stretched(crownScale)
                    scope.launch { scale.animateTo(drawn, motion.snappy()) }
                    scope.launch { offX.animateTo(zp.offsetX, motion.snappy()) }
                    scope.launch { offY.animateTo(zp.offsetY, motion.snappy()) }
                    crownIdle++
                    true
                }
                .focusRequester(focus)
                .focusable()
                .transformable(
                    rememberTransformableState { _, zoom, pan, _ ->
                        zp = zp.zoomBy(zoom, box).panBy(pan.x, pan.y, box)
                        crownScale = zp.scale
                        scope.launch {
                            scale.snapTo(zp.scale)
                            offX.snapTo(zp.offsetX)
                            offY.snapTo(zp.offsetY)
                        }
                    },
                    // A one finger drag pans only a zoomed image. At the fitted size it is left to
                    // the swipe that goes back, which below API 36 sees only drags no child took.
                    canPan = { zp.scale > ZoomPan.MIN_SCALE },
                )
                .pointerInput(box) {
                    detectTapGestures(onDoubleTap = { at ->
                        haptics.play(Haptic.TICK)
                        settleTo(zp.toggledAt(at.x - view.width / 2f, at.y - view.height / 2f, box))
                    })
                },
            contentAlignment = Alignment.Center,
        ) {
            val zoomLayer = Modifier.fillMaxSize().graphicsLayer {
                scaleX = scale.value
                scaleY = scale.value
                translationX = offX.value
                translationY = offY.value
                alpha = 1f - ambient.dim
            }
            if (image == null) {
                if (ui.error == null) Shimmer(Modifier.fillMaxWidth().aspectRatio(16f / 10f).padding(horizontal = 6.dp))
            } else {
                val old = previous
                if (old != null) {
                    Image(
                        bitmap = old,
                        contentDescription = null,
                        contentScale = ContentScale.Fit,
                        modifier = zoomLayer.graphicsLayer {
                            val a = arrival.value
                            alpha = 1f - a
                            val r = BLUR_PX * (0.4f + 0.6f * a)
                            renderEffect = BlurEffect(r, r, TileMode.Decal)
                        },
                    )
                }
                Image(
                    bitmap = image,
                    contentDescription = "Screen of $id",
                    contentScale = ContentScale.Fit,
                    modifier = zoomLayer.graphicsLayer {
                        val a = arrival.value
                        alpha = a.coerceIn(0f, 1f)
                        val r = BLUR_PX * (1f - a)
                        renderEffect = if (r > 0.5f) BlurEffect(r, r, TileMode.Decal) else null
                    },
                )
                // Refreshing: the current image goes soft and dim under the loader.
                val dim by animateFloatAsState(if (ui.loading) 1f else 0f, motion.timed(Motion.MEDIUM_MS), label = "refresh dim")
                Box(Modifier.fillMaxSize().graphicsLayer { alpha = dim * 0.45f }.background(RmngColors.Bg))
            }
            if (ui.loading) MorphingLoader(size = 40.dp, contained = image != null)
            if (image == null && !ui.loading) {
                ShotError(ui.error ?: "No image", onRefresh)
            }
            if (image != null && ui.error != null) {
                Text(
                    ui.error,
                    style = RmngType.LabelS,
                    color = RmngColors.AttnTx,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 26.dp, start = 30.dp, end = 30.dp)
                        .ambientFill(RmngColors.AttnDeep, RoundedCornerShape(12.dp))
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                )
            }
            if (image != null || ui.loading) {
                if (onOpenOnPhone == null) {
                    RefreshButton(ui.loading, onRefresh, Modifier.align(Alignment.BottomCenter).padding(bottom = 6.dp))
                } else {
                    Row(Modifier.align(Alignment.BottomCenter).padding(bottom = PAIR_BOTTOM), horizontalArrangement = Arrangement.spacedBy(PAIR_GAP)) {
                        OpenOnPhoneButton(onOpenOnPhone)
                        RefreshButton(ui.loading, onRefresh, Modifier)
                    }
                }
            }
        }
    }
}

/** The first load: a dark frame with a light band sweeping across, the shape of a screen. */
@Composable
private fun Shimmer(modifier: Modifier) {
    val clock = currentLiveClock()
    val ambient = LocalAmbient.current
    KeepTicking(clock)
    Box(
        modifier
            .clip(RoundedCornerShape(10.dp))
            .drawBehind {
                // In ambient the frame goes: only the loader's outline stays.
                drawRect(RmngColors.SurfaceLow, alpha = 1f - ambient.dim)
                if (!clock.animating) return@drawBehind
                val p = clock.loop(SHIMMER_MS)
                val band = size.width * 0.5f
                val x = -band + (size.width + 2 * band) * p
                drawRect(
                    Brush.linearGradient(
                        0f to RmngColors.Surface.copy(alpha = 0f),
                        0.5f to RmngColors.Surface.copy(alpha = 0.7f),
                        1f to RmngColors.Surface.copy(alpha = 0f),
                        start = Offset(x - band, 0f),
                        end = Offset(x + band, size.height * 0.4f),
                    ),
                )
            },
    )
}

@Composable
private fun ShotError(message: String, onRetry: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(horizontal = 26.dp)) {
        Icon(Icons.Image, contentDescription = null, tint = RmngColors.OnSurfaceVar, modifier = Modifier.size(28.dp))
        Spacer(Modifier.height(6.dp))
        Text("No screenshot", style = RmngType.TitleM, color = RmngColors.OnSurface)
        Text(message, style = RmngType.LabelS, color = RmngColors.OnSurfaceVar, textAlign = TextAlign.Center, maxLines = 3, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(8.dp))
        val press = remember { MutableInteractionSource() }
        PressHaptic(press, Haptic.CLICK)
        val ambient = LocalAmbient.current
        CompactButton(
            onClick = onRetry,
            interactionSource = press,
            icon = { ButtonIcon(Icons.Refresh, null) },
            label = { Text("Retry") },
            colors = ambient.colors(ButtonDefaults.filledTonalButtonColors(containerColor = RmngColors.Surface)),
            border = ambient.border(RmngColors.Surface),
        )
    }
}

/** Refresh, its arrow spinning while a new image loads. */
@Composable
private fun RefreshButton(loading: Boolean, onClick: () -> Unit, modifier: Modifier) {
    val clock = currentLiveClock()
    KeepTicking(clock, loading)
    val press = remember { MutableInteractionSource() }
    PressHaptic(press, Haptic.CLICK)
    FilledTonalIconButton(
        onClick = onClick,
        enabled = !loading,
        interactionSource = press,
        modifier = modifier.hiddenInAmbient(LocalAmbient.current),
        colors = IconButtonDefaults.filledTonalIconButtonColors(containerColor = RmngColors.Surface.copy(alpha = 0.92f), contentColor = RmngColors.OnSurface),
    ) {
        Icon(
            Icons.Refresh,
            contentDescription = "Refresh",
            modifier = Modifier.size(24.dp).graphicsLayer { if (loading) rotationZ = clock.loop(Motion.SWEEP_MS / 2) * 360f },
        )
    }
}

/** Open on phone and Refresh: 8 dp apart, 10 dp over the bottom, so both clear the 41 mm bezel by 3 dp. */
private val PAIR_GAP = 8.dp
private val PAIR_BOTTOM = 10.dp

/**
 * Plays a crown detent with the Haptics setting on: the system's crown item and limit haptics
 * from API 36, as card lists play them, and a tick for a step before. The screenshot's zoom and
 * the desk remote use it.
 */
@Composable
internal fun rememberDetentPlayer(): (Detent, Int) -> Unit {
    val on by rememberUpdatedState(LocalCrownTicks.current)
    val feedback by rememberUpdatedState(LocalCrownFeedback.current)
    val haptics by rememberUpdatedState(LocalHaptics.current)
    return remember {
        { detent, deviceId ->
            when {
                !on -> Unit
                Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA -> if (detent == Detent.Step) haptics.play(Haptic.TICK)
                detent is Detent.Limit -> feedback.limit(deviceId, detent.atStart)
                else -> feedback.item(deviceId)
            }
        }
    }
}

private const val BLUR_PX = 36f
private const val SHIMMER_MS = 1400
private const val CROWN_SETTLE_MS = 160L
