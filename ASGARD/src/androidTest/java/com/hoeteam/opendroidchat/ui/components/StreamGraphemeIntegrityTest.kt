package com.hoeteam.opendroidchat.ui.components

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.hoeteam.opendroidchat.network.StreamChunk
import com.hoeteam.opendroidchat.network.collectWithReveal
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StreamGraphemeIntegrityTest {

    @Test
    fun keepsIndicConjunctTogetherWhenUtf8DeltaBoundarySplitsIt() = runBlocking {
        val publications = mutableListOf<String>()

        flow {
            emit(StreamChunk(content = "क्"))
            delay(40)
            emit(StreamChunk(content = "षि!"))
        }.collectWithReveal(intervalMillis = 10L, targetDrainMillis = 20L) { chunk ->
            if (chunk.content.isNotEmpty()) publications += chunk.content
        }

        assertEquals("क्षि!", publications.joinToString(""))
        assertTrue("The conjunct must not be published as a partial grapheme", publications.first() == "क्षि")
    }

    @Test
    fun doesNotPublishDanglingEmojiJoinerOrPartialFlagPair() = runBlocking {
        val publications = mutableListOf<String>()

        flow {
            emit(StreamChunk(content = "👩‍"))
            delay(40)
            emit(StreamChunk(content = "💻🇨"))
            delay(40)
            emit(StreamChunk(content = "🇳x"))
        }.collectWithReveal(intervalMillis = 10L, targetDrainMillis = 20L) { chunk ->
            if (chunk.content.isNotEmpty()) publications += chunk.content
        }

        assertEquals("👩‍💻🇨🇳x", publications.joinToString(""))
        assertTrue(publications.none { it.endsWith("\u200D") || it.endsWith("🇨") })
    }
}
