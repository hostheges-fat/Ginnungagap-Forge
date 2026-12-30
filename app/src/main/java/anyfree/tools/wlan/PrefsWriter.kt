package anyfree.tools.wlan

import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * 界面开关的同步落盘挪出主线程：原先点开关/选节点/勾直连应用
 * 都在主线程 commit()，整份偏好文件写盘+fsync，开关动画陪着卡。
 * 现在内存缓存先同步更新（进程内读到的永远是新值，引擎立刻生效），
 * commit 排到单线程后台串行写，顺序不乱；同一键连点只写最后一次，
 * 队列长度被键数封顶，不会连点攒一串 fsync。
 * 代价如实：排队那几毫秒里进程被杀，最后一次切换可能没落盘——
 * 开关类丢了只是回到上次状态；开机恢复记录（last_engine）不走
 * 这里，仍同步 commit，丢了会改变重启后行为。
 */
internal class CoalescingSerialQueue(private val executor: Executor) {
    private val lock = Any()
    private val pending = LinkedHashMap<String, () -> Unit>()
    private var running = false

    fun enqueue(key: String, task: () -> Unit) {
        synchronized(lock) {
            // 同键覆盖：位置保留首次排队处，值换最新，连点只落最后一次
            pending[key] = task
            if (running) return
            running = true
        }
        executor.execute { drain() }
    }

    private fun drain() {
        while (true) {
            val task = synchronized(lock) {
                val first = pending.entries.firstOrNull()
                if (first == null) {
                    running = false
                    return
                }
                pending.remove(first.key)
                first.value
            }
            // 一次写盘失败不能堵死后面所有开关的落盘
            runCatching { task() }
        }
    }
}

/** 全 app 共用一条偏好落盘队列：不同键的写入也串行，不互相踩文件。 */
internal object PrefsWriter {
    private val queue = CoalescingSerialQueue(
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "anyfree-prefs").apply { isDaemon = true }
        }
    )

    fun enqueue(key: String, commit: () -> Unit) = queue.enqueue(key, commit)
}

/**
 * 单个偏好值的内存缓存：首次读才碰盘，setter 同步更新缓存、
 * 落盘走 [PrefsWriter]。读方（包括组合里每帧读的已选节点）
 * 只读 volatile，不再每次进 SharedPreferences 的同步锁。
 */
internal class CachedPref<T> {
    @Volatile private var loaded = false
    @Volatile private var value: T? = null

    fun get(load: () -> T): T {
        if (loaded) {
            @Suppress("UNCHECKED_CAST")
            return value as T
        }
        return synchronized(this) {
            if (loaded) {
                @Suppress("UNCHECKED_CAST")
                value as T
            } else {
                load().also {
                    value = it
                    loaded = true
                }
            }
        }
    }

    fun set(newValue: T) {
        synchronized(this) {
            value = newValue
            loaded = true
        }
    }
}
