package anyfree.tools.wlan

internal data class SleepPolicy(val pauseCore: Boolean, val deferChecks: Boolean, val allowAutomatic: Boolean) {
    fun permitsWakeProbe(expected: PhysicalLink, current: PhysicalLink?, validated: Boolean): Boolean =
        allowAutomatic && validated && expected.permitsBackgroundCheck && expected.samePath(current) &&
            current?.permitsBackgroundCheck == true

    companion object {
        val UNKNOWN = SleepPolicy(false, false, false)

        fun from(idle: Boolean, interactive: Boolean, batteryExempt: Boolean, standby: StandbyPolicy?): SleepPolicy {
            val limited = idle && !batteryExempt
            val standbyRisk = !interactive && (standby == StandbyPolicy.LIMITED || standby == StandbyPolicy.ENABLED)
            return SleepPolicy(limited, limited || standbyRisk, autoRetestWindow(!idle, interactive, standby))
        }
    }
}

internal class SplitSleep {
    private var paused = false
    private var wakeAt: Long? = null
    private var observedOff = false
    private var blocksAtRest: Long? = null
    @Volatile var deferred = false
        private set
    @Volatile private var checkAfter = Long.MAX_VALUE

    fun sync(policy: SleepPolicy, now: Long, toggle: (Boolean) -> Unit) {
        if (paused != policy.pauseCore && runCatching { toggle(policy.pauseCore) }.isSuccess) {
            paused = policy.pauseCore
        }
        deferred = policy.deferChecks || paused
        checkAfter = if (deferred || wakePending(now)) now + 15_000L else Long.MAX_VALUE
    }

    fun needsSync(now: Long) = now >= checkAfter

    fun screenOff(blocks: Long?) {
        observedOff = true
        blocksAtRest = blocks
        checked()
    }

    fun screenOn(now: Long, wallSec: Long, asleep: Long, blocks: Long?, ageMs: Long): WakeReport? {
        if (asleep <= 0L) return null
        if (asleep >= LONG_SLEEP_MS && ageMs >= 30_000L) wakeAt = now
        if (!observedOff) return null
        observedOff = false
        return WakeReport.start(now, wallSec, asleep, blocksAtRest, blocks)
    }

    fun wakePending(now: Long) = wakeAt?.let { now - it in 0L..90_000L } == true

    fun checked() {
        wakeAt = null
        if (!deferred) checkAfter = Long.MAX_VALUE
    }
}

internal data class WakeReport(
    val awakeAt: Long,
    val afterSec: Long,
    val asleepMs: Long,
    val blocks: Long?,
    val verifiedMs: Long? = null,
    val downlinkMs: Long? = null
) {
    fun observing(now: Long) = now - awakeAt in 0L..90_000L

    fun verified(now: Long, sampleSec: Long): WakeReport =
        if (verifiedMs == null && sampleSec > afterSec && observing(now)) copy(verifiedMs = now - awakeAt) else this

    fun downlink(now: Long): WakeReport =
        if (downlinkMs == null && observing(now)) copy(downlinkMs = now - awakeAt) else this

    fun timing(delayMs: Long?) = when {
        delayMs == null -> "—"
        delayMs < 100L -> "< 0.1 秒"
        else -> "${delayMs / 1000}.${delayMs % 1000 / 100} 秒"
    }

    companion object {
        fun start(now: Long, wallSec: Long, asleep: Long, before: Long?, after: Long?): WakeReport? {
            if (asleep < LONG_SLEEP_MS) return null
            val blocks = if (before != null && before >= 0 && after != null && after >= before) after - before else null
            return WakeReport(now, wallSec, asleep, blocks)
        }
    }
}
