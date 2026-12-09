package com.hoeteam.opendroidchat.network

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ChannelResult
import android.os.Build
import android.icu.text.BreakIterator
import androidx.annotation.RequiresApi
import java.util.Locale
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlin.math.ceil

/**
 * A bounded-lifetime buffer for the not-yet-revealed suffix of one text channel.
 *
 * The complete transcript remains owned by the message/ViewModel. This buffer only
 * holds the pending suffix, so an SSE event never requires copying the whole answer.
 */
internal class StreamTextBuffer {
    private val pending = StringBuilder()

    fun append(value: String) {
        if (value.isNotEmpty()) pending.append(value)
    }

    fun hasPending(): Boolean = pending.isNotEmpty()

    fun pendingClusterCount(): Int = GraphemeBoundary.count(pending)

    fun take(maxClusters: Int, allowTrailingCluster: Boolean): String {
        if (pending.isEmpty() || maxClusters <= 0) return ""
        val totalClusters = GraphemeBoundary.count(pending)
        val available = if (allowTrailingCluster) totalClusters else (totalClusters - 1).coerceAtLeast(0)
        val count = maxClusters.coerceAtMost(available)
        if (count <= 0) return ""

        val end = GraphemeBoundary.prefixEnd(pending, count)
        if (end <= 0) return ""
        val result = pending.substring(0, end)
        pending.delete(0, end)
        return result
    }

    fun drain(): String {
        if (pending.isEmpty()) return ""
        return pending.toString().also { pending.setLength(0) }
    }
}

/**
 * Coordinates the body and reasoning queues. A normal reveal drains a burst over
 * targetDrainMillis; finalization and cancellation can drain the remaining suffix.
 */
internal class StreamRevealController(
    private val intervalMillis: Long,
    private val targetDrainMillis: Long = 240L
) {
    private val body = StreamTextBuffer()
    private val reasoning = StreamTextBuffer()

    fun append(chunk: StreamChunk) {
        body.append(chunk.content)
        reasoning.append(chunk.reasoningText.orEmpty())
    }

    fun hasPending(): Boolean = body.hasPending() || reasoning.hasPending()

    /** Keep one trailing grapheme as look-ahead until a following delta confirms its boundary. */
    fun hasReleasable(): Boolean =
        body.pendingClusterCount() > 1 || reasoning.pendingClusterCount() > 1

    fun release(allowTrailingCluster: Boolean, ticksRemaining: Int? = null): StreamChunk? {
        if (!hasPending()) return null
        val ticks = ticksRemaining?.coerceAtLeast(1) ?: if (intervalMillis <= 0L) 1 else {
            ceil(targetDrainMillis.toDouble() / intervalMillis.toDouble()).toInt().coerceAtLeast(1)
        }
        val bodyCount = body.pendingClusterCount()
        val reasoningCount = reasoning.pendingClusterCount()
        val bodyLimit = if (bodyCount == 0) 0 else ceil(bodyCount.toDouble() / ticks).toInt().coerceAtLeast(1)
        val reasoningLimit = if (reasoningCount == 0) 0 else ceil(reasoningCount.toDouble() / ticks).toInt().coerceAtLeast(1)
        val visibleBody = body.take(bodyLimit, allowTrailingCluster)
        val visibleReasoning = reasoning.take(reasoningLimit, allowTrailingCluster)
        if (visibleBody.isEmpty() && visibleReasoning.isEmpty()) return null
        return StreamChunk(content = visibleBody, reasoningText = visibleReasoning.ifEmpty { null })
    }

    fun drainAll(): StreamChunk? {
        if (!hasPending()) return null
        val visibleBody = body.drain()
        val visibleReasoning = reasoning.drain()
        return StreamChunk(content = visibleBody, reasoningText = visibleReasoning.ifEmpty { null })
    }
}

/**
 * Applies a separate reveal clock to raw network deltas.
 *
 * Complete grapheme clusters are released on the selected cadence; the newest
 * cluster is held as look-ahead until the next delta makes its boundary unambiguous.
 * A fast burst is spread over a short target window. All remaining text is flushed
 * when the source completes, fails, or is cancelled.
 */
@OptIn(ExperimentalCoroutinesApi::class)
suspend fun Flow<StreamChunk>.collectWithReveal(
    intervalMillis: Long,
    targetDrainMillis: Long = 240L,
    collector: suspend (StreamChunk) -> Unit
) {
    if (intervalMillis <= 0L) {
        val controller = StreamRevealController(intervalMillis = 0L, targetDrainMillis = targetDrainMillis)
        try {
            collect { chunk ->
                if (chunk.toolCalls != null) {
                    controller.append(chunk)
                    controller.drainAll()?.let { collector(it) }
                    collector(StreamChunk(toolCalls = chunk.toolCalls))
                } else {
                    controller.append(chunk)
                    controller.release(allowTrailingCluster = false)?.let { collector(it) }
                }
            }
            controller.drainAll()?.let { collector(it) }
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                controller.drainAll()?.let { collector(it) }
            }
            throw cancelled
        } catch (failure: Throwable) {
            controller.drainAll()?.let { collector(it) }
            throw failure
        }
        return
    }

    coroutineScope {
        val incoming = Channel<StreamChunk>(Channel.BUFFERED)
        val producer = launch {
            try {
                this@collectWithReveal.collect { incoming.send(it) }
                incoming.close()
            } catch (cancelled: CancellationException) {
                // close() preserves already buffered deltas so the consumer's
                // NonCancellable cleanup can append and flush them without loss.
                incoming.close(cancelled)
                throw cancelled
            } catch (failure: Throwable) {
                incoming.close(failure)
            }
        }
        val controller = StreamRevealController(intervalMillis, targetDrainMillis)
        val intervalNanos = intervalMillis * 1_000_000L
        var nextFlushNanos = 0L
        var sourceFinished = false
        var sourceFailure: Throwable? = null

        fun appendEvent(chunk: StreamChunk) {
            val alreadyReleasable = controller.hasReleasable()
            controller.append(chunk)
            // Start the clock when text first becomes releasable. Never restart it
            // for each SSE packet: continuous input must not starve UI publications.
            if (!alreadyReleasable && controller.hasReleasable()) {
                nextFlushNanos = System.nanoTime() + intervalNanos
            }
        }

        fun scheduleNextReveal() {
            nextFlushNanos = if (controller.hasReleasable()) {
                System.nanoTime() + intervalNanos
            } else {
                0L
            }
        }

        try {
            while (!sourceFinished) {
                if (!controller.hasReleasable()) {
                    val result = incoming.receiveCatching()
                    if (result.isClosed) {
                        sourceFinished = true
                        sourceFailure = result.exceptionOrNull()
                    } else {
                        val event = result.getOrThrow()
                        if (event.toolCalls != null) {
                            appendEvent(event)
                            controller.drainAll()?.let { collector(it) }
                            scheduleNextReveal()
                            collector(StreamChunk(toolCalls = event.toolCalls))
                        } else {
                            appendEvent(event)
                        }
                    }
                    continue
                }

                val remainingNanos = nextFlushNanos - System.nanoTime()
                if (remainingNanos <= 0L) {
                    controller.release(allowTrailingCluster = false)?.let { collector(it) }
                    scheduleNextReveal()
                    continue
                }

                val waitMillis = ceil(remainingNanos.toDouble() / 1_000_000.0)
                    .toLong()
                    .coerceAtLeast(1L)
                val result = select<ChannelResult<StreamChunk>?> {
                    incoming.onReceiveCatching { it }
                    onTimeout(waitMillis) { null }
                }
                if (result == null) {
                    controller.release(allowTrailingCluster = false)?.let { collector(it) }
                    scheduleNextReveal()
                } else if (result.isClosed) {
                    sourceFinished = true
                    sourceFailure = result.exceptionOrNull()
                } else {
                    val event = result.getOrThrow()
                    if (event.toolCalls != null) {
                        appendEvent(event)
                        controller.drainAll()?.let { collector(it) }
                        scheduleNextReveal()
                            collector(StreamChunk(toolCalls = event.toolCalls))
                    } else {
                        appendEvent(event)
                    }

                    // Merge everything already queued into the pending suffix. The timer,
                    // not the number of SSE packets, remains the UI publication clock.
                    while (true) {
                        val queued = incoming.tryReceive().getOrNull() ?: break
                        if (queued.toolCalls != null) {
                            appendEvent(queued)
                            controller.drainAll()?.let { collector(it) }
                            scheduleNextReveal()
                            collector(StreamChunk(toolCalls = queued.toolCalls))
                        } else {
                            appendEvent(queued)
                        }
                    }
                }
            }

            // Drain the final burst over one fixed target window. Recomputing a
            // full target window after every release creates an exponential tail.
            val tailDeadlineNanos = System.nanoTime() + targetDrainMillis.coerceAtLeast(0L) * 1_000_000L
            while (controller.hasPending()) {
                val remainingNanos = tailDeadlineNanos - System.nanoTime()
                val ticksRemaining = if (remainingNanos <= 0L) 1 else {
                    ceil(remainingNanos.toDouble() / intervalNanos.toDouble()).toInt().coerceAtLeast(1)
                }
                controller.release(
                    allowTrailingCluster = true,
                    ticksRemaining = ticksRemaining
                )?.let { collector(it) }

                if (controller.hasPending()) {
                    val timeLeftNanos = tailDeadlineNanos - System.nanoTime()
                    if (timeLeftNanos <= 0L) {
                        controller.drainAll()?.let { collector(it) }
                    } else {
                        val waitMillis = ceil(timeLeftNanos.toDouble() / 1_000_000.0)
                            .toLong()
                            .coerceAtMost(intervalMillis)
                            .coerceAtLeast(1L)
                        delay(waitMillis)
                    }
                }
            }
            sourceFailure?.let { throw it }
        } catch (cancelled: CancellationException) {
            // Stop/cancel is a user-visible terminal event: retain every delta already received.
            withContext(NonCancellable) {
                while (true) {
                    val queued = incoming.tryReceive().getOrNull() ?: break
                    if (queued.toolCalls == null) controller.append(queued)
                }
                controller.drainAll()?.let { collector(it) }
            }
            throw cancelled
        } finally {
            producer.cancel()
            incoming.cancel()
        }
    }
}

/**
 * Minimal extended-grapheme boundary scanner for streamed text.
 *
 * Android ICU provides Unicode extended-grapheme segmentation on API 24+.
 * A conservative fallback covers combining marks, variation selectors, emoji
 * modifiers, tag characters, ZWJ sequences, CRLF, Hangul and regional-indicator flags.
 * Segmentation is character-based, never whitespace-based, so CJK text stays intact.
 */
private object GraphemeBoundary {
    /**
     * Android ICU implements Unicode extended grapheme clusters, including newer
     * Indic conjunct and emoji rules. API 23 falls back to the local conservative
     * scanner so the app keeps its minSdk without adding a large ICU dependency.
     */
    @RequiresApi(Build.VERSION_CODES.N)
    private fun icuBoundaries(text: CharSequence): IntArray? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || text.isEmpty()) return null
        return runCatching {
            val iterator = BreakIterator.getCharacterInstance(Locale.ROOT)
            iterator.setText(text.toString())
            val result = ArrayList<Int>(text.length + 1)
            var boundary = iterator.first()
            while (boundary != BreakIterator.DONE) {
                result += boundary
                boundary = iterator.next()
            }
            result.toIntArray()
        }.getOrNull()
    }

    fun count(text: CharSequence): Int {
        icuBoundaries(text)?.let { return (it.size - 1).coerceAtLeast(0) }
        var count = 0
        var index = 0
        while (index < text.length) {
            index = clusterEnd(text, index)
            count++
        }
        return count
    }

    fun prefixEnd(text: CharSequence, clusterCount: Int): Int {
        if (clusterCount <= 0) return 0
        icuBoundaries(text)?.let { boundaries ->
            return boundaries.getOrNull(clusterCount)?.coerceAtMost(text.length) ?: text.length
        }
        var index = 0
        var count = 0
        while (index < text.length && count < clusterCount) {
            index = clusterEnd(text, index)
            count++
        }
        return index
    }

    private fun clusterEnd(text: CharSequence, start: Int): Int {
        var index = start
        var previous = codePointAt(text, index)
        index += Character.charCount(previous)
        var regionalIndicators = if (isRegionalIndicator(previous)) 1 else 0
        var joinNext = false

        while (index < text.length) {
            val next = codePointAt(text, index)
            val joins = when {
                previous == 0x000D && next == 0x000A -> true
                isExtend(next) || next == 0x200D -> true
                joinNext -> true
                isRegionalIndicator(previous) && isRegionalIndicator(next) &&
                    regionalIndicators % 2 == 1 -> true
                joinsHangul(previous, next) -> true
                isPrepend(previous) -> true
                else -> false
            }
            if (!joins) break

            if (next == 0x200D) {
                joinNext = true
            } else if (joinNext) {
                joinNext = false
            }
            if (isRegionalIndicator(next)) regionalIndicators++ else if (!isExtend(next)) regionalIndicators = 0
            previous = next
            index += Character.charCount(next)
        }
        return index
    }

    private fun codePointAt(text: CharSequence, index: Int): Int {
        val first = text[index]
        return if (Character.isHighSurrogate(first) && index + 1 < text.length &&
            Character.isLowSurrogate(text[index + 1])
        ) Character.toCodePoint(first, text[index + 1]) else first.code
    }

    private fun isExtend(codePoint: Int): Boolean {
        val type = Character.getType(codePoint)
        return type == Character.NON_SPACING_MARK.toInt() ||
            type == Character.COMBINING_SPACING_MARK.toInt() ||
            type == Character.ENCLOSING_MARK.toInt() ||
            codePoint == 0x200C ||
            codePoint in 0xFE00..0xFE0F ||
            codePoint in 0xE0100..0xE01EF ||
            codePoint in 0x1F3FB..0x1F3FF ||
            codePoint in 0xE0020..0xE007F
    }

    private fun isRegionalIndicator(codePoint: Int): Boolean =
        codePoint in 0x1F1E6..0x1F1FF

    private fun isPrepend(codePoint: Int): Boolean =
        codePoint in 0x0600..0x0605 ||
            codePoint == 0x06DD ||
            codePoint == 0x070F ||
            codePoint == 0x08E2 ||
            codePoint == 0x110BD ||
            codePoint == 0x110CD

    private fun joinsHangul(previous: Int, next: Int): Boolean {
        val previousType = hangulType(previous)
        val nextType = hangulType(next)
        return when (previousType) {
            HangulType.L -> nextType == HangulType.L || nextType == HangulType.V ||
                nextType == HangulType.LV || nextType == HangulType.LVT
            HangulType.LV, HangulType.V -> nextType == HangulType.V || nextType == HangulType.T
            HangulType.LVT, HangulType.T -> nextType == HangulType.T
            HangulType.NONE -> false
        }
    }

    private enum class HangulType { L, V, T, LV, LVT, NONE }

    private fun hangulType(cp: Int): HangulType = when {
        cp in 0x1100..0x115F || cp in 0xA960..0xA97C -> HangulType.L
        cp in 0x1160..0x11A7 || cp in 0xD7B0..0xD7C6 -> HangulType.V
        cp in 0x11A8..0x11FF || cp in 0xD7CB..0xD7FB -> HangulType.T
        cp in 0xAC00..0xD7A3 -> if ((cp - 0xAC00) % 28 == 0) HangulType.LV else HangulType.LVT
        else -> HangulType.NONE
    }
}
