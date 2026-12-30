package anyfree.tools.wlan.ui

import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalView
import kotlinx.coroutines.flow.filterIsInstance

@Composable
internal fun Modifier.bouncy(source: InteractionSource, down: Float = 0.97f): Modifier {
    val scale = rememberAxis(1f)
    val view = LocalView.current
    LaunchedEffect(source, view, down) {
        source.interactions.filterIsInstance<PressInteraction>().collect { event ->
            when (event) {
                is PressInteraction.Press -> scale.settle(down, spec = TouchMotion)
                is PressInteraction.Release -> {
                    view.tick()
                    val impulse = if (scale.value > 0.998f) (down - 1f) * 52f else scale.velocity
                    scale.settle(1f, impulse, TouchMotion)
                }
                is PressInteraction.Cancel -> scale.settle(1f, spec = ValueMotion)
            }
        }
    }
    return graphicsLayer { scaleX = scale.value; scaleY = scale.value }
}
