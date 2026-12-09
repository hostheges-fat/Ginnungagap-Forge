package com.hoeteam.opendroidchat.performance

import com.hoeteam.opendroidchat.data.StreamRefreshMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class GenerationDiagnostics(
    val startedAtMillis: Long,
    val endedAtMillis: Long,
    val refreshMode: StreamRefreshMode,
    /** UTF-16 code units appended to visible assistant body and reasoning fields. */
    val characterCount: Long,
    val uiPublicationCount: Long,
    val totalFrames: Long,
    /** JankStats heuristic classifications, not a platform ground-truth dropped-frame count. */
    val jankFrames: Long,
    /** Maximum UI frame duration reported by JankStats, in nanoseconds. */
    val maxFrameDurationNanos: Long
) {
    val durationMillis: Long
        get() = (endedAtMillis - startedAtMillis).coerceAtLeast(0L)
}

/** Process-local, content-free diagnostics. The frame callback performs atomic counters only. */
object ChatPerformanceDiagnostics {
    private val recording = AtomicBoolean(false)
    private val characterCount = AtomicLong(0L)
    private val uiPublicationCount = AtomicLong(0L)
    private val totalFrames = AtomicLong(0L)
    private val jankFrames = AtomicLong(0L)
    private val maxFrameDurationNanos = AtomicLong(0L)

    @Volatile private var startedAtMillis: Long = 0L
    @Volatile private var activeRefreshMode: StreamRefreshMode = StreamRefreshMode.EVERY_FRAME

    private val _latestSnapshot = MutableStateFlow<GenerationDiagnostics?>(null)
    val latestSnapshot: StateFlow<GenerationDiagnostics?> = _latestSnapshot.asStateFlow()

    fun beginGeneration(refreshMode: StreamRefreshMode) {
        recording.set(false)
        characterCount.set(0L)
        uiPublicationCount.set(0L)
        totalFrames.set(0L)
        jankFrames.set(0L)
        maxFrameDurationNanos.set(0L)
        activeRefreshMode = refreshMode
        startedAtMillis = System.currentTimeMillis()
        recording.set(true)
    }

    /** Called on JankStats' frame-delivery thread. Do not allocate, log, or touch disk here. */
    fun recordFrame(frameDurationUiNanos: Long, isJank: Boolean) {
        if (!recording.get()) return
        totalFrames.incrementAndGet()
        if (isJank) jankFrames.incrementAndGet()
        var previous = maxFrameDurationNanos.get()
        while (frameDurationUiNanos > previous &&
            !maxFrameDurationNanos.compareAndSet(previous, frameDurationUiNanos)
        ) {
            previous = maxFrameDurationNanos.get()
        }
    }

    /** Count one active-message state publication without retaining the actual text. */
    fun recordUiPublication(characterDelta: Int) {
        if (!recording.get()) return
        if (characterDelta > 0) characterCount.addAndGet(characterDelta.toLong())
        uiPublicationCount.incrementAndGet()
    }

    fun finishGeneration() {
        if (!recording.compareAndSet(true, false)) return
        _latestSnapshot.value = GenerationDiagnostics(
            startedAtMillis = startedAtMillis,
            endedAtMillis = System.currentTimeMillis(),
            refreshMode = activeRefreshMode,
            characterCount = characterCount.get(),
            uiPublicationCount = uiPublicationCount.get(),
            totalFrames = totalFrames.get(),
            jankFrames = jankFrames.get(),
            maxFrameDurationNanos = maxFrameDurationNanos.get()
        )
    }
}
