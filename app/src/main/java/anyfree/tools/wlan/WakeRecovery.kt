package anyfree.tools.wlan

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.ContextCompat

internal class ElapsedTask(
    private val now: () -> Long,
    private val post: (Runnable, Long) -> Boolean,
    private val remove: (Runnable) -> Unit
) {
    constructor(handler: Handler) : this(SystemClock::elapsedRealtime, handler::postDelayed, handler::removeCallbacks)

    private var ticket: Runnable? = null
    private var deadline = 0L
    val pending get() = ticket != null
    var checking = false
        private set

    fun schedule(delayMs: Long, recheck: ((() -> Unit) -> Unit)? = null, action: () -> Unit): Long? {
        cancel()
        val task = object : Runnable {
            override fun run() {
                if (ticket !== this || checking) return
                checking = true
                if (recheck == null) finish() else recheck(::finish)
            }

            private fun finish() {
                if (ticket !== this) return
                checking = false
                ticket = null
                action()
            }
        }
        deadline = now() + delayMs
        ticket = task
        if (post(task, delayMs)) return deadline
        ticket = null
        return null
    }

    fun resume() {
        val task = ticket ?: return
        if (checking) return
        remove(task)
        val remaining = deadline - now()
        if (remaining <= 0L || !post(task, remaining)) task.run()
    }

    fun cancel() {
        ticket?.let(remove)
        ticket = null
        checking = false
    }
}

internal const val LONG_SLEEP_MS = 15 * 60_000L

internal fun idleWindowOpen(deepIdle: Boolean?, lightIdle: Boolean?) = deepIdle == false && lightIdle == false

internal class SleepWindow {
    private var offSince: Long? = null

    fun screenOff(now: Long): Boolean {
        if (offSince != null) return false
        offSince = now
        return true
    }

    fun screenOn(now: Long): Long {
        val start = offSince ?: return 0L
        offSince = null
        return (now - start).coerceAtLeast(0L)
    }
}

internal class WakeRecovery(
    private val context: Context,
    private val resting: (screenOff: Boolean) -> Unit = {},
    private val resume: (Long) -> Unit
) : BroadcastReceiver() {
    private val window = SleepWindow()
    private var listening = false

    fun start() {
        if (listening) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
            if (Build.VERSION.SDK_INT >= 33) addAction(PowerManager.ACTION_DEVICE_LIGHT_IDLE_MODE_CHANGED)
        }
        listening = runCatching {
            ContextCompat.registerReceiver(context, this, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        }.isSuccess
        if (power()?.isInteractive == false) window.screenOff(SystemClock.elapsedRealtime())
    }

    fun stop() {
        if (!listening) return
        listening = false
        runCatching { context.unregisterReceiver(this) }
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (!listening) return
        val now = SystemClock.elapsedRealtime()
        when (intent.action) {
            Intent.ACTION_SCREEN_OFF -> if (window.screenOff(now)) resting(true)
            Intent.ACTION_SCREEN_ON -> {
                val asleep = window.screenOn(now)
                resume(asleep)
                if (asleep >= LONG_SLEEP_MS) RootBlock.recheckAfterWake(context)
            }
            PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED, PowerManager.ACTION_DEVICE_LIGHT_IDLE_MODE_CHANGED -> {
                val available = runCatching {
                    val power = power() ?: return
                    idleWindowOpen(power.isDeviceIdleMode, Build.VERSION.SDK_INT >= 33 && power.isDeviceLightIdleMode)
                }.getOrDefault(false)
                if (available) resume(0L) else resting(false)
            }
        }
    }

    private fun power() = context.getSystemService(PowerManager::class.java)
}
