package com.hoeteam.opendroidchat

import com.hoeteam.opendroidchat.data.StreamRefreshMode
import com.hoeteam.opendroidchat.performance.ChatPerformanceDiagnostics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class ChatPerformanceDiagnosticsTest {
    @Test
    fun aggregatesOnlyMetricsAndIgnoresFramesOutsideGeneration() {
        ChatPerformanceDiagnostics.recordFrame(90_000_000L, true)
        ChatPerformanceDiagnostics.beginGeneration(StreamRefreshMode.THIRTY_HZ)

        ChatPerformanceDiagnostics.recordFrame(16_000_000L, false)
        ChatPerformanceDiagnostics.recordFrame(41_000_000L, true)
        ChatPerformanceDiagnostics.recordUiPublication(10)
        ChatPerformanceDiagnostics.recordUiPublication(0)

        ChatPerformanceDiagnostics.finishGeneration()
        ChatPerformanceDiagnostics.recordFrame(100_000_000L, true)

        val report = ChatPerformanceDiagnostics.latestSnapshot.value
        assertNotNull(report)
        report!!
        assertEquals(StreamRefreshMode.THIRTY_HZ, report.refreshMode)
        assertEquals(10L, report.characterCount)
        assertEquals(2L, report.uiPublicationCount)
        assertEquals(2L, report.totalFrames)
        assertEquals(1L, report.jankFrames)
        assertEquals(41_000_000L, report.maxFrameDurationNanos)
    }
}
