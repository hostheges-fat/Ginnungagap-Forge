package anyfree.tools.wlan.ui

import android.os.Build
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.activity.BackEventCompat
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs

internal val PageMotion = spring<Float>(0.84f, 510f, 0.0005f)
internal val DockMotion = spring<Float>(0.76f, 680f, 0.0005f)
internal val InkMotion = spring<Color>(1f, 720f)
internal val ValueMotion = spring<Float>(1f, 560f, 0.0005f)
internal val TouchMotion = spring<Float>(0.8f, 980f, 0.0005f)

internal fun contentMotion() = ContentTransform(fadeIn(ValueMotion), fadeOut(ValueMotion),
    sizeTransform = SizeTransform { _, _ -> spring(0.9f, 560f) })

internal fun rubberBand(distance: Float, limit: Float): Float =
    if (limit <= 0f) 0f else distance * limit / (limit + abs(distance))

internal fun phase(progress: Float, start: Float, end: Float = 1f): Float =
    ((progress - start) / (end - start)).coerceIn(0f, 1f)

internal fun View.tick() {
    if (isShown && hasWindowFocus()) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
}

internal class FrameDemand(private val change: (Boolean) -> Unit) {
    private var users = 0
    private var visible = true
    private var boosted = false

    fun acquire() {
        users++
        update()
    }

    fun release() {
        if (users > 0) users--
        update()
    }

    fun setVisible(started: Boolean) {
        visible = started
        update()
    }

    private fun update() {
        val needed = visible && users > 0
        if (boosted != needed) {
            boosted = needed
            change(needed)
        }
    }
}

internal val LocalFrameDemand = staticCompositionLocalOf<FrameDemand?> { null }

@Composable
internal fun rememberFrameDemand(view: View): FrameDemand? {
    if (Build.VERSION.SDK_INT < 35 || view.isInEditMode) return null
    val lifecycle = (LocalContext.current as? LifecycleOwner)?.lifecycle
    val demand = remember(view) {
        var original = 0f
        FrameDemand { boosted ->
            if (boosted) original = view.requestedFrameRate
            view.requestedFrameRate = if (boosted) View.REQUESTED_FRAME_RATE_CATEGORY_HIGH else original
        }
    }
    DisposableEffect(lifecycle, demand) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) demand.setVisible(false)
            if (event == Lifecycle.Event.ON_START) demand.setVisible(true)
        }
        demand.setVisible(lifecycle?.currentState?.isAtLeast(Lifecycle.State.STARTED) ?: true)
        lifecycle?.addObserver(observer)
        onDispose {
            lifecycle?.removeObserver(observer)
            demand.setVisible(false)
        }
    }
    return demand
}

internal class SpringAxis(initial: Float, private val scope: CoroutineScope, private val frames: FrameDemand?) {
    var value by mutableFloatStateOf(initial)
        private set
    var velocity = 0f
        private set
    private var job: Job? = null
    private var moving = false

    private fun start() {
        job?.cancel()
        job = null
        if (!moving) frames?.acquire()
        moving = true
    }

    fun follow(position: Float) {
        if (!scope.isActive) return stop()
        start()
        value = position
        velocity = 0f
    }

    fun settle(target: Float, speed: Float = velocity, spec: SpringSpec<Float> = PageMotion) {
        if (!scope.isActive || (value == target && speed == 0f)) return stop()
        start()
        velocity = speed
        job = scope.launch {
            animate(value, target, speed, spec) { position, currentSpeed ->
                value = position
                velocity = currentSpeed
            }
            value = target
            finish()
        }
    }

    private fun finish() {
        velocity = 0f
        if (moving) frames?.release()
        moving = false
    }

    fun stop() {
        job?.cancel()
        job = null
        finish()
    }
}

@Composable
internal fun rememberAxis(initial: Float): SpringAxis {
    val scope = rememberCoroutineScope()
    val frames = LocalFrameDemand.current
    val axis = remember(scope, frames) { SpringAxis(initial, scope, frames) }
    DisposableEffect(axis) { onDispose { axis.stop() } }
    return axis
}

internal fun Modifier.arrive(axis: SpringAxis?, start: Float, distance: Float): Modifier =
    if (axis == null) this else graphicsLayer {
        val amount = phase(axis.value, start)
        compositingStrategy = CompositingStrategy.ModulateAlpha
        alpha = amount
        translationY = (1f - amount) * distance.dp.toPx()
    }

@Composable
internal fun InteractiveBack(enabled: Boolean, drag: (Float, Boolean) -> Unit, end: (Boolean, Float) -> Unit) {
    val available by rememberUpdatedState(enabled)
    val finish by rememberUpdatedState(end)
    PredictiveBackHandler(enabled) { events ->
        val tracker = VelocityTracker()
        fun speed() = (tracker.calculateVelocity().x / 1000f).coerceIn(-5f, 5f)
        try {
            events.collect { event ->
                if (available) {
                    val progress = event.progress.coerceIn(0f, 1f)
                    tracker.addPosition(SystemClock.uptimeMillis(), Offset(progress * 1000f, 0f))
                    drag(progress, event.swipeEdge == BackEventCompat.EDGE_RIGHT)
                }
            }
            if (available) finish(true, speed())
        } catch (cancelled: CancellationException) {
            if (available) finish(false, speed())
            throw cancelled
        }
    }
}
