package anyfree.tools.wlan.ui

import androidx.compose.animation.core.spring
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalOverscrollConfiguration
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.collectLatest

internal fun unwindEdge(stretch: Float, delta: Float): Float = when {
    stretch > 0f && delta < 0f -> maxOf(-stretch, delta)
    stretch < 0f && delta > 0f -> minOf(-stretch, delta)
    else -> 0f
}

private val EdgeMotion = spring<Float>(0.82f, 510f, 0.4f)

private class ScrollEdge(private val axis: SpringAxis, private val limit: Float) : NestedScrollConnection {
    private var pulling = false

    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
        if (source != NestedScrollSource.UserInput) return Offset.Zero
        val used = unwindEdge(axis.value, available.y)
        if (used == 0f) return Offset.Zero
        axis.follow(axis.value + used)
        pulling = true
        return Offset(0f, used)
    }

    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
        if (source != NestedScrollSource.UserInput || available.y == 0f) return Offset.Zero
        axis.follow(axis.value + available.y)
        pulling = true
        return Offset(0f, available.y)
    }

    fun release(speed: Float = 0f) {
        if (!pulling) return
        pulling = false
        axis.settle(0f, speed.coerceIn(-limit * 36f, limit * 36f), EdgeMotion)
    }

    override suspend fun onPreFling(available: Velocity): Velocity {
        val stretched = pulling && axis.value != 0f
        release(if (stretched) available.y else 0f)
        return if (stretched) Velocity(0f, available.y) else Velocity.Zero
    }

    override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
        if (available.y == 0f || axis.value != 0f) return Velocity.Zero
        axis.settle(0f, available.y.coerceIn(-limit * 28f, limit * 28f), EdgeMotion)
        return Velocity(0f, available.y)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ElasticColumn(
    modifier: Modifier,
    padding: Modifier,
    arrangement: Arrangement.Vertical = Arrangement.Top,
    content: @Composable ColumnScope.() -> Unit
) {
    val state = rememberScrollState()
    val axis = rememberAxis(0f)
    val limit = with(LocalDensity.current) { 78.dp.toPx() }
    val edge = remember(axis, limit) { ScrollEdge(axis, limit) }
    val frames = LocalFrameDemand.current
    LaunchedEffect(state, edge, frames) {
        snapshotFlow { state.isScrollInProgress }.collectLatest { scrolling ->
            if (!scrolling) return@collectLatest
            frames?.acquire()
            try {
                awaitCancellation()
            } finally {
                edge.release()
                frames?.release()
            }
        }
    }
    val platformEffect = LocalOverscrollConfiguration.current
    CompositionLocalProvider(LocalOverscrollConfiguration provides null) {
        Column(modifier.clipToBounds().nestedScroll(edge).graphicsLayer {
            translationY = rubberBand(axis.value * 0.52f, minOf(limit, size.height * 0.18f))
        }.verticalScroll(state).then(padding), verticalArrangement = arrangement) {
            CompositionLocalProvider(LocalOverscrollConfiguration provides platformEffect) { content() }
        }
    }
}
