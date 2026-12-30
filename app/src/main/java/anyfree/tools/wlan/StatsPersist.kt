package anyfree.tools.wlan

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 统计落盘节流，带尾随落盘。
 *
 * 原先两处统计都是「距上次落盘满 3 秒才写」：节流窗口内的最后一批
 * 只留在内存里，之后没有新事件就永远不落盘——注释说进程被杀最多丢
 * 最后几秒，实际是关掉优化过一夜再被系统清掉进程，那一批照样丢，
 * 一批还可能是几十条拦截/一大段流量。现节流时排一个尾随落盘，
 * 到点把最新状态写掉，丢失窗口真回到 3 秒以内。
 *
 * [persist] 的参数表示要不要同步落盘：即时写可能在 DNS 处理线程上，
 * 用 apply 不堵；尾随写在后台调度线程上，用 commit 写实。
 * 时钟回拨当到期处理，不拿负间隔把落盘拖没影。
 */
internal class ThrottledPersister(
    private val intervalMs: Long = 3_000,
    private val clock: () -> Long = System::currentTimeMillis,
    private val schedule: (delayMs: Long, task: () -> Unit) -> Unit =
        { delayMs, task ->
            scheduler.schedule(task, delayMs, TimeUnit.MILLISECONDS)
        },
    private val persist: (commit: Boolean) -> Unit
) {
    private var lastPersistMs = 0L
    private var dirty = false
    private var trailingScheduled = false

    /** 状态变了：到期（或 [force]，如跨天）立即写，没到期排尾随写。 */
    fun markDirty(force: Boolean = false) {
        val now = clock()
        val writeNow: Boolean
        synchronized(this) {
            dirty = true
            writeNow = force || now < lastPersistMs ||
                now - lastPersistMs >= intervalMs
            if (writeNow) {
                dirty = false
                lastPersistMs = now
            } else if (!trailingScheduled) {
                trailingScheduled = true
                val delayMs = (lastPersistMs + intervalMs - now)
                    .coerceAtLeast(1)
                schedule(delayMs) { flushTrailing() }
            }
        }
        // 落盘不持本锁：尾随写要回头拿统计对象的锁读最新状态，
        // 持锁写会和记录线程（持统计锁调 markDirty）互相等死
        if (writeNow) persist(false)
    }

    /** 尾随到点：期间没被即时写覆盖才真写，写最新状态。 */
    private fun flushTrailing() {
        val write: Boolean
        synchronized(this) {
            trailingScheduled = false
            write = dirty
            if (write) {
                dirty = false
                lastPersistMs = clock()
            }
        }
        if (write) persist(true)
    }

    companion object {
        private val scheduler =
            Executors.newSingleThreadScheduledExecutor { runnable ->
                Thread(runnable, "stats-persist").apply { isDaemon = true }
            }
    }
}
