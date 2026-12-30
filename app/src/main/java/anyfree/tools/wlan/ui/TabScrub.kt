package anyfree.tools.wlan.ui

import kotlin.math.abs
import kotlin.math.roundToInt

internal class TabScrub(private val down: Float, position: Float, private val lastIndex: Int) {
    private val offset = (down - position).takeIf { abs(it) <= 0.5f } ?: 0f

    private fun rawPosition(pointer: Float): Float {
        val remaining = (1f - abs(pointer - down)).coerceAtLeast(0f)
        return pointer - offset * remaining
    }

    fun positionAt(pointer: Float) = rawPosition(pointer).coerceIn(0f, lastIndex.toFloat())

    fun stretchedPosition(pointer: Float): Float {
        val clamped = positionAt(pointer)
        return clamped + rubberBand(rawPosition(pointer) - clamped, 0.13f)
    }

    fun target(progress: Float, velocity: Float): Int =
        (progress + (velocity * 0.1f).coerceIn(-0.65f, 0.65f)).roundToInt().coerceIn(0, lastIndex)
}
