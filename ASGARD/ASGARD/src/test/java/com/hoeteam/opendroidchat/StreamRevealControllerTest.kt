package com.hoeteam.opendroidchat

import com.hoeteam.opendroidchat.data.StreamRefreshMode
import com.hoeteam.opendroidchat.network.StreamChunk
import com.hoeteam.opendroidchat.network.collectWithReveal
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

class StreamRevealControllerTest {

    @Test
    fun combinesSplitCombiningMarksAndEmojiJoinerSequences() = runBlocking {
        val received = StringBuilder()
        flow {
            emit(StreamChunk(content = "Cafe"))
            delay(4)
            emit(StreamChunk(content = "\u0301 👩"))
            delay(4)
            emit(StreamChunk(content = "\u200D💻"))
        }.collectWithReveal(intervalMillis = 24L, targetDrainMillis = 96L) {
            received.append(it.content)
        }

        assertEquals("Cafe\u0301 👩‍💻", received.toString())
    }

    @Test
    fun preservesCjkLatinFlagsAndSkinToneEmojiInOriginalOrder() = runBlocking {
        val expected = "你好 Asitdo 🇨🇳👍🏽"
        val received = StringBuilder()
        flow {
            emit(StreamChunk(content = "你"))
            emit(StreamChunk(content = "好 A"))
            emit(StreamChunk(content = "sitdo 🇨"))
            emit(StreamChunk(content = "🇳👍"))
            emit(StreamChunk(content = "🏽"))
        }.collectWithReveal(intervalMillis = 12L, targetDrainMillis = 48L) {
            received.append(it.content)
        }

        assertEquals(expected, received.toString())
    }

    @Test
    fun spreadsLargeBurstAcrossSeveralRevealsWithoutLoss() = runBlocking {
        val expected = "长文本".repeat(240)
        val received = StringBuilder()
        var publications = 0

        flow { emit(StreamChunk(content = expected)) }
            .collectWithReveal(intervalMillis = 10L, targetDrainMillis = 80L) {
                received.append(it.content)
                publications++
            }

        assertEquals(expected, received.toString())
        assertTrue("Expected multiple reveal batches, got $publications", publications >= 4)
    }

    @Test
    fun zeroIntervalStillProtectsSplitGraphemeBoundaries() = runBlocking {
        val publications = mutableListOf<String>()
        flow {
            emit(StreamChunk(content = "👩"))
            emit(StreamChunk(content = "\u200D💻🇨"))
            emit(StreamChunk(content = "🇳!"))
        }.collectWithReveal(intervalMillis = 0L) { chunk ->
            if (chunk.content.isNotEmpty()) publications += chunk.content
        }

        assertEquals("👩‍💻🇨🇳!", publications.joinToString(""))
        assertTrue(publications.none { it.endsWith("\u200D") || it.endsWith("🇨") })
    }

    @Test
    fun flushesReceivedDeltasWhenCollectionIsCancelled() = runBlocking {
        val received = StringBuilder()
        val job = this@runBlocking.launch {
            flow {
                emit(StreamChunk(content = "已经到达"))
                kotlinx.coroutines.awaitCancellation()
            }.collectWithReveal(intervalMillis = 500L, targetDrainMillis = 100L) {
                received.append(it.content)
            }
        }
        delay(20)
        job.cancel()
        job.join()

        assertEquals("已经到达", received.toString())
    }

    @Test
    fun cancellationFlushesDeltasAlreadyQueuedBehindTheRevealClock() = runBlocking {
        val received = StringBuilder()
        val job = this@runBlocking.launch {
            flow {
                repeat(30) { emit(StreamChunk(content = "x")) }
                kotlinx.coroutines.awaitCancellation()
            }.collectWithReveal(intervalMillis = 500L, targetDrainMillis = 100L) {
                received.append(it.content)
            }
        }

        delay(30)
        job.cancel()
        job.join()

        assertEquals("x".repeat(30), received.toString())
    }

    @Test
    fun publishesReasoningAndBodyWithoutCrossingTheirChannels() = runBlocking {
        val body = StringBuilder()
        val reasoning = StringBuilder()
        flow {
            emit(StreamChunk(reasoningText = "先思考"))
            emit(StreamChunk(content = "正文", reasoningText = "，再思考"))
        }.collectWithReveal(intervalMillis = 12L, targetDrainMillis = 48L) {
            body.append(it.content)
            reasoning.append(it.reasoningText.orEmpty())
        }

        assertEquals("正文", body.toString())
        assertEquals("先思考，再思考", reasoning.toString())
    }

    @Test
    fun defaultRefreshModeTargetsAboutSixtyUpdatesPerSecond() {
        assertEquals(16L, StreamRefreshMode.EVERY_FRAME.throttleMillis)
    }

    @Test
    fun continuousIncomingChunksAreNeverDroppedAtRevealTimeoutBoundaries() = runBlocking {
        repeat(12) { iteration ->
            val expected = (0 until 24).joinToString("") { ('A'.code + it).toChar().toString() }
            val received = StringBuilder()
            val sourceFinished = AtomicBoolean(false)
            var publishedBeforeSourceCompleted = 0

            flow {
                repeat(24) { index ->
                    emit(StreamChunk(content = ('A'.code + index).toChar().toString()))
                    delay(5)
                }
                sourceFinished.set(true)
            }.collectWithReveal(intervalMillis = 20L, targetDrainMillis = 80L) { chunk ->
                received.append(chunk.content)
                if (!sourceFinished.get()) publishedBeforeSourceCompleted += chunk.content.length
            }

            assertEquals("Stream order/content mismatch in run $iteration", expected, received.toString())
            assertTrue(
                "The reveal clock should publish while SSE input is still arriving (run $iteration)",
                publishedBeforeSourceCompleted > 0
            )
        }
    }

    @Test
    fun finalBurstDrainsWithinOneConfiguredRevealWindow() = runBlocking {
        val expected = "长文本".repeat(120)
        val received = StringBuilder()
        var publications = 0

        flow { emit(StreamChunk(content = expected)) }
            .collectWithReveal(intervalMillis = 10L, targetDrainMillis = 80L) { chunk ->
                received.append(chunk.content)
                if (chunk.content.isNotEmpty()) publications++
            }

        assertEquals(expected, received.toString())
        assertTrue("A burst should be split across frames", publications > 1)
        assertTrue(
            "The final burst should drain within its eight-tick target window; got $publications releases",
            publications <= 8
        )
    }
}
