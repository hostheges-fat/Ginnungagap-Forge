package anyfree.tools.wlan.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer

enum class NetworkSymbol { Home, Link, Shield, Pulse, Tools, Signal, Rate, Channel, Back, Next, External }

private val homeOutline = Path().apply {
    moveTo(2.7f, 11.2f)
    quadraticTo(2.7f, 9.6f, 4f, 8.6f)
    lineTo(10f, 3.7f)
    quadraticTo(12f, 2f, 14f, 3.7f)
    lineTo(20f, 8.6f)
    quadraticTo(21.3f, 9.6f, 21.3f, 11.2f)
    lineTo(20.5f, 18.2f)
    quadraticTo(20.2f, 21f, 17.3f, 21f)
    lineTo(6.7f, 21f)
    quadraticTo(3.8f, 21f, 3.5f, 18.2f)
    close()
}

private val linkOutline = Path().apply {
    moveTo(9.5f, 8.5f)
    lineTo(14f, 4f)
    cubicTo(18.2f, -0.2f, 24.2f, 5.8f, 20f, 10f)
    lineTo(15.5f, 14.5f)
    moveTo(14.5f, 15.5f)
    lineTo(10f, 20f)
    cubicTo(5.8f, 24.2f, -0.2f, 18.2f, 4f, 14f)
    lineTo(8.5f, 9.5f)
}

private val pulseOutline = Path().apply {
    moveTo(2f, 13f)
    lineTo(6f, 13f)
    lineTo(9f, 4f)
    lineTo(14f, 20f)
    lineTo(17.5f, 10.5f)
    lineTo(19f, 13f)
    lineTo(22f, 13f)
}

private val shieldOutline = Path().apply {
    moveTo(12f, 2f)
    lineTo(21f, 5.5f)
    cubicTo(21f, 14f, 19f, 18.5f, 12f, 22f)
    cubicTo(5f, 18.5f, 3f, 14f, 3f, 5.5f)
    close()
}

private val outline = Stroke(width = 1.85f, cap = StrokeCap.Round, join = StrokeJoin.Round)

@Composable
internal fun DisclosureArrow(expanded: Boolean, modifier: Modifier) {
    val rotation = animateFloatAsState(if (expanded) -90f else 90f, PageMotion, label = "disclosure")
    NetworkIcon(NetworkSymbol.Next, Muted, Muted, modifier.graphicsLayer { rotationZ = rotation.value })
}

@Composable
fun NetworkIcon(symbol: NetworkSymbol, color: Color, accent: Color, modifier: Modifier) {
    Canvas(modifier) {
        scale(size.minDimension / 24f, pivot = Offset.Zero) {
            fun line(startX: Float, startY: Float, endX: Float, endY: Float, tint: Color = color) {
                drawLine(tint, Offset(startX, startY), Offset(endX, endY), outline.width, StrokeCap.Round)
            }
            when (symbol) {
                NetworkSymbol.Back -> {
                    line(4f, 12f, 20f, 12f)
                    line(4f, 12f, 10.5f, 5.5f)
                    line(4f, 12f, 10.5f, 18.5f)
                }
                NetworkSymbol.Next -> {
                    line(9f, 5.5f, 15.5f, 12f)
                    line(9f, 18.5f, 15.5f, 12f)
                }
                NetworkSymbol.External -> {
                    line(5f, 19f, 18.5f, 5.5f)
                    line(6.5f, 5.5f, 18.5f, 5.5f)
                    line(18.5f, 5.5f, 18.5f, 17.5f)
                }
                NetworkSymbol.Home -> {
                    drawPath(homeOutline, color, style = outline)
                    line(9f, 16f, 15f, 16f, accent)
                }
                NetworkSymbol.Link -> {
                    drawPath(linkOutline, color, style = outline)
                    line(8.5f, 15.5f, 15.5f, 8.5f, accent)
                }
                NetworkSymbol.Shield -> {
                    drawPath(shieldOutline, color, style = outline)
                    line(8.5f, 11.5f, 11f, 14f, accent)
                    line(11f, 14f, 15.8f, 9f, accent)
                }
                NetworkSymbol.Pulse -> drawPath(pulseOutline, color, style = outline)
                NetworkSymbol.Tools -> {
                    val tile = Size(7.2f, 7.2f)
                    val radius = CornerRadius(2.3f)
                    drawRoundRect(color, Offset(2.7f, 2.7f), tile, radius, style = outline)
                    drawRoundRect(color, Offset(2.7f, 14.1f), tile, radius, style = outline)
                    drawRoundRect(color, Offset(14.1f, 14.1f), tile, radius, style = outline)
                    drawCircle(accent, 4f, Offset(17.7f, 6.3f))
                }
                NetworkSymbol.Signal -> {
                    drawArc(color, 227f, 86f, false, Offset(-3f, 4f), Size(30f, 30f), style = outline)
                    drawArc(color, 227f, 86f, false, Offset(2f, 9f), Size(20f, 20f), style = outline)
                    drawArc(color, 227f, 86f, false, Offset(7f, 14f), Size(10f, 10f), style = outline)
                    drawCircle(accent, 1.5f, Offset(12f, 19f))
                }
                NetworkSymbol.Rate -> {
                    drawArc(color, 150f, 240f, false, Offset(2f, 4f), Size(20f, 20f), style = outline)
                    line(12f, 14f, 16f, 10f, accent)
                    drawCircle(accent, 1.8f, Offset(12f, 14f))
                }
                NetworkSymbol.Channel -> {
                    line(4f, 18f, 4f, 14f)
                    line(9f, 18f, 9f, 11f)
                    line(14f, 18f, 14f, 8f)
                    line(19f, 18f, 19f, 5f, accent)
                }
            }
        }
    }
}
