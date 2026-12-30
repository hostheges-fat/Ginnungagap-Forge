package anyfree.tools.wlan.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs

internal fun Modifier.inert(): Modifier = clearAndSetSemantics { }.pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
    }
}

internal fun dismissSheet(depth: Float, velocity: Float, width: Float): Boolean =
    width > 0f && velocity > -width * 0.75f && (depth < 0.67f || velocity > width * 1.2f)

internal fun sheetTravel(fraction: Float): Float = when {
    fraction < 0f -> rubberBand(fraction, 0.055f)
    fraction > 0.55f -> 0.55f + rubberBand(fraction - 0.55f, 0.21f)
    else -> fraction
}

private class SheetOutline(private val height: Float, private val radius: Float) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline =
        Outline.Rounded(RoundRect(0f, 0f, size.width, height, CornerRadius(radius)))
}

internal class SheetMotion(val reveal: SpringAxis, val pull: SpringAxis) {
    var tracking = false
    var crossed = false
    var edge = 1f

    fun drag(offset: Float) {
        if (!tracking) {
            reveal.follow(reveal.value)
            tracking = true
            crossed = false
        }
        pull.follow(offset)
    }

    fun release(commit: Boolean, speed: Float) {
        tracking = false
        pull.settle(0f, speed.coerceIn(-4f, 4f), PageMotion)
        val kick = if (commit) -abs(speed).coerceAtMost(4f) else 0f
        reveal.settle(if (commit) 0f else 1f, kick)
    }
}

@Composable
fun PageWithSub(
    active: Boolean,
    subTitle: String?,
    onBack: () -> Unit,
    parentTitle: String? = null,
    animateFirst: Boolean = false,
    main: @Composable () -> Unit,
    sub: @Composable (String) -> Unit
) {
    val holder = rememberSaveableStateHolder()
    val focus = LocalFocusManager.current
    val close = { focus.clearFocus(force = true); onBack() }
    LaunchedEffect(subTitle, active) {
        if (active && subTitle != null) focus.clearFocus(force = true)
    }
    Box(Modifier.fillMaxSize()) {
        Box(if (subTitle != null) Modifier.inert() else Modifier) { main() }
        SheetLayer(parentTitle ?: subTitle, active, covered = parentTitle != null,
            animateFirst = animateFirst, onBack = close) { title, reveal, source ->
            holder.SaveableStateProvider(title) { SheetContent(title, reveal, source, close, sub) }
        }
        SheetLayer(if (parentTitle != null) subTitle else null, active, nested = true, onBack = close) { title, reveal, source ->
            holder.SaveableStateProvider(title) { SheetContent(title, reveal, source, close, sub) }
        }
    }
}

@Composable
private fun SheetLayer(
    title: String?, active: Boolean, covered: Boolean = false, nested: Boolean = false,
    animateFirst: Boolean = false, onBack: () -> Unit, content: @Composable (String, SpringAxis, LaunchBounds?) -> Unit
) {
    val reveal = rememberAxis(if (title != null && !animateFirst) 1f else 0f)
    val pull = rememberAxis(0f)
    val motion = remember(reveal, pull) { SheetMotion(reveal, pull) }
    val site = LocalLaunchSite.current
    val view = LocalView.current
    val close by rememberUpdatedState(onBack)
    var source by remember { mutableStateOf<LaunchBounds?>(null) }
    var panelWidth by remember { mutableIntStateOf(0) }
    var origin by remember { mutableStateOf(Offset.Zero) }
    var previous by remember { mutableStateOf(title) }
    val visible by remember(reveal) { derivedStateOf { reveal.value > 0.001f } }
    val enabled = active && title != null && !covered
    SideEffect { if (title != null) previous = title }
    LaunchedEffect(title) {
        if (title != null) source = site?.take(title)
        reveal.settle(if (title == null) 0f else 1f)
    }
    LaunchedEffect(enabled) {
        if (!enabled && motion.tracking) motion.release(title == null, 0f)
    }
    InteractiveBack(enabled, drag = { fraction, right ->
        motion.edge = if (right) -1f else 1f
        motion.drag(fraction * motion.edge * 0.46f)
    }) { commit, speed ->
        if (motion.tracking) motion.release(commit, speed * motion.edge * 0.46f)
        if (commit) {
            view.tick()
            close()
        }
    }
    val shown = title ?: previous?.takeIf { visible } ?: return
    val dim = if (Background.luminance() > 0.5f) 0.25f else 0.54f
    Box(Modifier.fillMaxSize().then(if (title == null || covered) Modifier.inert() else Modifier)) {
        Box(Modifier.fillMaxSize().drawBehind {
            val shade = reveal.value.coerceIn(0f, 1f) * (1f - abs(pull.value)).coerceIn(0f, 1f)
            drawRect(Color.Black.copy(alpha = dim * shade))
        }
            .clickable(remember { MutableInteractionSource() }, indication = null, enabled = enabled,
                onClickLabel = "返回") { view.tick(); close() }.clearAndSetSemantics {})
        Box(Modifier.fillMaxSize()
            .padding(start = if (nested) 36.dp else 22.dp, end = 8.dp, top = if (nested) 22.dp else 8.dp,
                bottom = LocalDockInset.current + 2.dp)
            .onGloballyPositioned {
                if (panelWidth > 0 && panelWidth != it.size.width) source = null
                panelWidth = it.size.width
                origin = it.positionInRoot()
            }) {
            Box(Modifier.fillMaxSize().graphicsLayer {
                val progress = reveal.value.coerceIn(0f, 1f)
                val remaining = 1f - progress
                val entry = source?.container
                val width = size.width.coerceAtLeast(1f)
                val fromWidth = entry?.width ?: width * 0.93f
                val fromHeight = entry?.height ?: size.height * 0.8f
                val travel = pull.value
                val shrink = 1f - abs(travel).coerceAtMost(1f) * 0.12f
                val zoom = (1f + (fromWidth / width - 1f) * remaining).coerceAtLeast(0.01f)
                transformOrigin = TransformOrigin(0f, 0f)
                scaleX = zoom * shrink
                scaleY = scaleX
                translationX = ((entry?.left?.minus(origin.x) ?: (width * 0.09f)) * remaining) + width * travel
                translationY = ((entry?.top?.minus(origin.y) ?: (size.height * 0.08f)) * remaining) +
                    size.height * (1f - shrink) * 0.5f
                val height = (fromHeight * remaining + size.height * progress) / zoom
                shape = SheetOutline(height, (20f + 10f * progress).dp.toPx() / zoom)
                clip = true
                shadowElevation = 12.dp.toPx() * progress
                alpha = phase(progress, 0f, 0.22f)
            }.background(Background).semantics { paneTitle = shown }
                .pointerInput(enabled, motion) {
                    if (!enabled) return@pointerInput
                    val tracker = VelocityTracker()
                    var distance = 0f
                    var initial = 0f
                    detectHorizontalDragGestures(
                        onDragStart = {
                            tracker.resetTracking()
                            distance = 0f
                            initial = pull.value
                            motion.drag(initial)
                        },
                        onDragCancel = { if (motion.tracking) motion.release(false, 0f) },
                        onDragEnd = {
                            val width = size.width.toFloat().coerceAtLeast(1f)
                            val speed = tracker.calculateVelocity().x
                            val commit = dismissSheet(1f - pull.value, speed, width)
                            motion.release(commit, speed / width)
                            if (commit) {
                                if (!motion.crossed) view.tick()
                                close()
                            }
                        }
                    ) { change, delta ->
                        distance += delta
                        tracker.addPosition(change.uptimeMillis, Offset(distance, 0f))
                        motion.drag(sheetTravel(initial + distance / size.width.coerceAtLeast(1)))
                        if (pull.value > 0.33f && !motion.crossed) {
                            motion.crossed = true
                            view.tick()
                        } else if (pull.value < 0.28f) motion.crossed = false
                    }
                }) { content(shown, reveal, source) }
        }
    }
}

@Composable
private fun SheetContent(title: String, reveal: SpringAxis, source: LaunchBounds?, onBack: () -> Unit, sub: @Composable (String) -> Unit) {
    var width by remember { mutableIntStateOf(0) }
    Column(Modifier.fillMaxSize().onSizeChanged { width = it.width }) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            val presses = remember { MutableInteractionSource() }
            IconButton(onClick = onBack, interactionSource = presses,
                colors = IconButtonDefaults.iconButtonColors(containerColor = Card),
                modifier = Modifier.size(48.dp).arrive(reveal, 0.25f, 9f).bouncy(presses, 0.92f).semantics { contentDescription = "返回" }) {
                NetworkIcon(NetworkSymbol.Back, Ink, Ink, Modifier.size(22.dp))
            }
            Text(title, Modifier.padding(horizontal = 12.dp).graphicsLayer {
                val label = source?.label
                val progress = phase(reveal.value, 0f, 0.92f)
                if (label != null && width > 0) {
                    val ratio = (source.container.width / width).coerceAtLeast(0.01f)
                    val remaining = 1f - progress
                    val initialLeft = (label.left - source.container.left) / ratio
                    val initialCenter = (label.center.y - source.container.top) / ratio
                    transformOrigin = TransformOrigin(0f, 0.5f)
                    translationX = (initialLeft - 72.dp.toPx()) * remaining
                    translationY = (initialCenter - 12.dp.toPx() - maxOf(24.dp.toPx(), size.height / 2f)) * remaining
                    scaleX = 1f + (16f / 22f / ratio - 1f) * remaining
                    scaleY = scaleX
                } else {
                    alpha = progress
                    translationY = (1f - progress) * 9.dp.toPx()
                }
            }, fontSize = 22.sp, lineHeight = 30.sp,
                fontWeight = FontWeight.Bold, color = Ink)
        }
        ElasticColumn(Modifier.weight(1f).fillMaxWidth().arrive(reveal, 0.36f, 26f),
            Modifier.padding(horizontal = 14.dp).padding(bottom = 28.dp)) { sub(title) }
    }
}
