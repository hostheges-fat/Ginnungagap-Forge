package anyfree.tools.wlan

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 线程数和排队数都有上限的任务池：submit 返回 false 表示池满，
 * 调用方必须当场给个答复（比如回 SERVFAIL），不能把任务悄悄丢掉
 * 让对方挂到超时。空闲线程超时回收，通道挂 24 小时不常驻占内存。
 *
 * 直连 TCP DNS 用它：会话上限 64、每会话待答上限 32，一查询
 * 一线程时理论能冲出 2048 条线程；池满回 SERVFAIL，解析器会
 * 自己重试，比线程爆掉整个进程强。
 */
class BoundedTaskPool(
    maxThreads: Int,
    queueCapacity: Int,
    threadName: String
) {
    private val executor = ThreadPoolExecutor(
        maxThreads, maxThreads, 60, TimeUnit.SECONDS,
        ArrayBlockingQueue(queueCapacity),
        object : ThreadFactory {
            private val counter = AtomicInteger()
            override fun newThread(runnable: Runnable): Thread =
                Thread(runnable, "$threadName-${counter.incrementAndGet()}").apply {
                    isDaemon = true
                }
        },
        ThreadPoolExecutor.AbortPolicy()
    ).apply {
        allowCoreThreadTimeOut(true)
    }

    /** 收下返回 true；池满（线程全忙且队列满）或已关停返回 false。 */
    fun submit(task: () -> Unit): Boolean = try {
        executor.execute(task)
        true
    } catch (_: RejectedExecutionException) {
        false
    }

    /** 清掉还没开始跑的排队任务（通道停了，旧查询不用再处理）。 */
    fun clearQueued() {
        executor.queue.clear()
    }

    fun shutdownNow() {
        executor.shutdownNow()
    }
}
