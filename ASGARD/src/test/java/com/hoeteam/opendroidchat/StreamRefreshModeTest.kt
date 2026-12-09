package com.hoeteam.opendroidchat

import com.hoeteam.opendroidchat.data.StreamRefreshMode
import org.junit.Assert.assertEquals
import org.junit.Test

class StreamRefreshModeTest {
    @Test
    fun modesUseExpectedPublicationIntervals() {
        assertEquals(16L, StreamRefreshMode.EVERY_FRAME.throttleMillis)
        assertEquals(33L, StreamRefreshMode.THIRTY_HZ.throttleMillis)
        assertEquals(67L, StreamRefreshMode.FIFTEEN_HZ.throttleMillis)
    }

    @Test
    fun unknownOrMissingPreferenceFallsBackToFastestMode() {
        assertEquals(StreamRefreshMode.EVERY_FRAME, StreamRefreshMode.fromStorageKey(null))
        assertEquals(StreamRefreshMode.EVERY_FRAME, StreamRefreshMode.fromStorageKey("unknown"))
    }

    @Test
    fun storedModeRoundTrips() {
        StreamRefreshMode.values().forEach { mode ->
            assertEquals(mode, StreamRefreshMode.fromStorageKey(mode.storageKey))
        }
    }
}
