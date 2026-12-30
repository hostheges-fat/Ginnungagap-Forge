package anyfree.tools.wlan.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import kotlin.math.abs
import kotlin.math.roundToInt

private val tabs = listOf("首页" to NetworkSymbol.Home, "连接" to NetworkSymbol.Link,
    "记录" to NetworkSymbol.Pulse, "工具" to NetworkSymbol.Tools)

internal val LocalDockInset = compositionLocalOf { 0.dp }
internal val LocalArrival = compositionLocalOf<SpringAxis?> { null }
private val LocalTabs = compositionLocalOf<List<TabLayer>?> { null }
private val LocalIndicator = compositionLocalOf<SpringAxis?> { null }

private class TabLayer(val amount: SpringAxis) {
    var direction = 1f
    var start = 0f

    fun prepare(index: Int, from: Int, to: Int) {
        if (amount.value <= 0.001f || amount.value >= 0.999f) {
            direction = if (index < (if (index == to) from else to)) -1f else 1f
        }
        start = amount.value
    }
}

@Composable
internal fun RetainedPage(index: Int, visible: Boolean, content: @Composable () -> Unit) {
    val layer = LocalTabs.current?.get(index)
    val moving by remember(layer) { derivedStateOf { (layer?.amount?.value ?: 0f) > 0.001f } }
    val modifier = if (visible) Modifier.zIndex(1f) else Modifier.inert()
    Layout(modifier = modifier, content = {
        val transform = if (layer == null) Modifier else Modifier.graphicsLayer {
            val progress = layer.amount.value
            alpha = progress.coerceIn(0f, 1f)
            translationX = (1f - progress) * layer.direction * size.width * 0.14f
            scaleX = 0.968f + 0.032f * progress
            scaleY = scaleX
        }
        CompositionLocalProvider(LocalArrival provides layer?.amount) {
            Box(Modifier.fillMaxSize().then(transform)) { content() }
        }
    }) { children, constraints ->
        val page = if (visible || moving) children.single().measure(constraints) else null
        layout(constraints.maxWidth, constraints.maxHeight) { page?.place(0, 0) }
    }
}

@Composable
internal fun WlanShell(home: @Composable (Boolean, (String) -> Unit) -> Unit = { active, open ->
    HomeScreen(active, open = open)
}) {
    var selected by rememberSaveable { mutableIntStateOf(0) }
    var visited by rememberSaveable { mutableIntStateOf(1) }
    val shortcut = rememberSaveable { mutableStateOf<String?>(null) }
    val focus = LocalFocusManager.current
    val view = LocalView.current
    val layers = tabs.indices.map { index ->
        val amount = rememberAxis(if (index == selected) 1f else 0f)
        remember(amount) { TabLayer(amount) }
    }
    val indicator = rememberAxis(selected.toFloat())
    var returning by remember { mutableStateOf(false) }
    var indicatorStart by remember { mutableStateOf(0f) }
    fun switchTo(index: Int, speed: Float? = null) {
        if (index == selected && !returning) return
        focus.clearFocus(force = true)
        layers.forEachIndexed { slot, layer ->
            if (!returning) layer.prepare(slot, selected, index)
            val target = if (slot == index) 1f else 0f
            val velocity = speed?.let { ((if (slot == 0) 1f else 0f) - layer.start) * it }
            layer.amount.settle(target, velocity ?: layer.amount.velocity, if (slot == index) PageMotion else ValueMotion)
        }
        if (returning) indicator.settle(index.toFloat(), -indicatorStart * (speed ?: 0f), DockMotion)
        returning = false
        visited = visited or (1 shl index)
        selected = index
    }
    InteractiveBack(selected != 0, drag = { progress, _ ->
        if (!returning) {
            returning = true
            indicatorStart = indicator.value
            layers.forEachIndexed { index, layer -> layer.prepare(index, selected, 0) }
        }
        layers.forEachIndexed { index, layer ->
            val target = if (index == 0) 1f else 0f
            layer.amount.follow(layer.start + (target - layer.start) * progress)
        }
        indicator.follow(indicatorStart * (1f - progress))
    }) { commit, speed ->
        if (commit) view.tick()
        switchTo(if (commit) 0 else selected, if (returning) speed else null)
    }
    CompositionLocalProvider(LocalTabs provides layers, LocalIndicator provides indicator) {
        DockFrame(selected, { switchTo(it) }) {
            val homeVisible = selected == 0
            val covered = homeVisible && shortcut.value != null
            RetainedPage(0, homeVisible) {
                Box(if (covered) Modifier.inert() else Modifier) {
                    home(homeVisible && !covered) { destination ->
                        focus.clearFocus(force = true)
                        visited = visited or 2
                        shortcut.value = destination
                    }
                }
            }
            if (visited and 2 != 0) {
                ConnectScreen(active = selected == 1 || covered, homeSheet = shortcut, showHome = homeVisible)
            }
            if (visited and 4 != 0) RetainedPage(2, selected == 2) { CaptureScreen(selected == 2) }
            if (visited and 8 != 0) RetainedPage(3, selected == 3) { RouterScreen(selected == 3) }
        }
    }
}

@Composable
internal fun DockFrame(selected: Int, onSelect: (Int) -> Unit, content: @Composable () -> Unit) {
    val slotHeight = with(LocalDensity.current) { maxOf(56.dp, 38.dp + 17.sp.toDp()) }
    val inset = slotHeight + 32.dp
    Box(Modifier.fillMaxSize().background(Background).windowInsetsPadding(WindowInsets.safeDrawing),
        contentAlignment = Alignment.BottomCenter) {
        CompositionLocalProvider(LocalDockInset provides inset, LocalLaunchSite provides remember { LaunchSite() }) {
            Box(Modifier.widthIn(max = 660.dp).fillMaxSize()) { content() }
        }
        Box(Modifier.fillMaxWidth().height(inset + 10.dp).background(Brush.verticalGradient(
            listOf(Background.copy(alpha = 0f), Background.copy(alpha = 0.92f), Background))))
        TideDock(selected, onSelect, slotHeight)
    }
}

@Composable
private fun TideDock(selected: Int, onSelect: (Int) -> Unit, slotHeight: Dp) {
    val view = LocalView.current
    val position = LocalIndicator.current ?: rememberAxis(selected.toFloat())
    val lift = rememberAxis(0f)
    val select by rememberUpdatedState(onSelect)
    val fill = Primary
    LaunchedEffect(selected) {
        position.settle(selected.toFloat(), spec = DockMotion)
        lift.settle(0f, spec = TouchMotion)
    }
    val rim = Brush.verticalGradient(listOf(Ink.copy(alpha = 0.07f), Line, Ink.copy(alpha = 0.15f)))
    Box(Modifier.padding(horizontal = 18.dp).padding(bottom = 12.dp).widthIn(max = 388.dp).fillMaxWidth()
        .graphicsLayer {
            translationY = -lift.value * 3.dp.toPx()
            scaleX = 1f + 0.012f * lift.value
            scaleY = 1f + 0.04f * lift.value
        }
        .shadow(14.dp, CircleShape, ambientColor = Color.Black.copy(alpha = 0.25f),
            spotColor = Color.Black.copy(alpha = 0.34f))
        .background(Card, CircleShape).border(1.dp, rim, CircleShape).padding(5.dp)) {
        val gesture = Modifier.selectableGroup().pointerInput(selected, position) {
            var scrub: TabScrub? = null
            val tracker = VelocityTracker()
            var last = selected
            fun slot(pixel: Float) = pixel * tabs.size / size.width - 0.5f
            detectHorizontalDragGestures(
                onDragStart = { start ->
                    scrub = TabScrub(slot(start.x), position.value, tabs.lastIndex)
                    tracker.resetTracking()
                    lift.settle(1f, spec = TouchMotion)
                },
                onDragCancel = {
                    position.settle(selected.toFloat(), 0f, DockMotion)
                    lift.settle(0f, spec = TouchMotion)
                },
                onDragEnd = {
                    val speed = (tracker.calculateVelocity().x * tabs.size / size.width).coerceIn(-9f, 9f)
                    val target = scrub?.target(position.value, speed) ?: selected
                    if (target != last) view.tick()
                    position.settle(target.toFloat(), speed, DockMotion)
                    lift.settle(0f, spec = TouchMotion)
                    select(target)
                }
            ) { change, _ ->
                val drag = scrub ?: return@detectHorizontalDragGestures
                tracker.addPosition(change.uptimeMillis, change.position)
                position.follow(drag.stretchedPosition(slot(change.position.x)))
                if (abs(position.value - last) > 0.55f) {
                    last = position.value.roundToInt().coerceIn(tabs.indices)
                    view.tick()
                }
            }
        }
        repeat(2) { pass ->
            val current = pass == 1
            val tint = if (current) OnPrimary else Muted
            val paint = if (!current) gesture else Modifier.clearAndSetSemantics {}.drawWithCache {
                val path = Path()
                val width = size.width / tabs.size
                val radius = CornerRadius(size.height / 2f)
                onDrawWithContent {
                    val stretch = width * (0.036f * lift.value + 0.012f * abs(position.velocity).coerceAtMost(8f))
                    val left = position.value * width
                    path.reset()
                    path.addRoundRect(RoundRect(left - stretch, 0f, left + width + stretch, size.height, radius))
                    clipPath(path) {
                        drawRect(fill)
                        this@onDrawWithContent.drawContent()
                    }
                }
            }
            Row(Modifier.fillMaxWidth().then(paint)) {
                tabs.forEachIndexed { index, (title, symbol) ->
                    val tap = if (current) Modifier else Modifier.clip(CircleShape)
                        .selectable(index == selected, role = Role.Tab) {
                            if (selected != index) view.tick()
                            select(index)
                        }
                    Column(Modifier.weight(1f).height(slotHeight).then(tap),
                        verticalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterVertically),
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        val icon = Modifier.size(23.dp).graphicsLayer {
                            val near = (1f - abs(position.value - index)).coerceIn(0f, 1f)
                            val raised = near * (lift.value + abs(position.velocity).coerceAtMost(8f) * 0.08f)
                            scaleX = 1f + 0.09f * raised
                            scaleY = scaleX
                            translationY = -1.5.dp.toPx() * raised
                        }
                        NetworkIcon(symbol, tint, tint, icon)
                        Text(title, fontSize = 12.sp, lineHeight = 17.sp, color = tint, maxLines = 1,
                            fontWeight = if (current) FontWeight.Bold else FontWeight.Medium)
                    }
                }
            }
        }
    }
}
