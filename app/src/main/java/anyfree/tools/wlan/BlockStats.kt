package anyfree.tools.wlan

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Calendar
import java.util.TimeZone

/**
 * 拦截计数落盘：今日 + 累计，重启不清零。
 * 只记真拦下的条数（本地通道 DNS 拦截、HTTPS 过滤拦截、
 * 全开模式路由层 reject 的连接事件）；全开 DNS 层 reject
 * 不产生连接事件、数不到，不估算不编。
 * 不估算省了多少流量——拦一条广告省多少没法实测，编 MB 是假数字。
 */
data class BlockStatsState(
    val dayKey: String = "",
    val today: Long = 0,
    val total: Long = 0,
    val previous: Map<String, Long> = emptyMap()
)

private val blockDate = DateTimeFormatter.BASIC_ISO_DATE

internal fun blockDayKeys(today: String): List<String> {
    val end = LocalDate.parse(today, blockDate)
    return (6L downTo 0L).map { end.minusDays(it).format(blockDate) }
}

internal fun parseBlockArchive(entries: Set<String>): Map<String, Long> = entries.mapNotNull { entry ->
    val day = entry.substringBefore(':')
    val count = entry.substringAfter(':', "").toLongOrNull() ?: return@mapNotNull null
    if (count <= 0 || day.length != 8 || runCatching { LocalDate.parse(day, blockDate) }.isFailure) null
    else day to count
}.sortedByDescending { it.first }.take(6).toMap()

internal fun BlockStatsState.countOn(day: String): Long? = if (day == dayKey) today else previous[day]

internal fun BlockStatsState.rollover(day: String): BlockStatsState {
    if (day == dayKey) return this
    val known = if (today > 0L && dayKey.isNotEmpty()) previous + (dayKey to today) else previous
    val week = blockDayKeys(maxOf(day, known.keys.maxOrNull() ?: day))
    return copy(dayKey = day, today = known[day] ?: 0L,
        previous = known.filterKeys { it != day && it in week }.toSortedMap(reverseOrder()).entries.take(6).associate { it.toPair() })
}

/** 跨天后今日归零，累计保留。纯函数，方便单测。 */
fun blockStatsCurrent(state: BlockStatsState, todayKey: String): BlockStatsState =
    if (state.dayKey == todayKey) state
    else state.copy(dayKey = todayKey, today = state.previous[todayKey] ?: 0)

fun blockStatsRecorded(state: BlockStatsState, todayKey: String): BlockStatsState =
    blockStatsRecorded(state, todayKey, 1)

/** 一批拦截一次记（全开一次回调多条 reject）；count 不正原样返回。纯函数。 */
fun blockStatsRecorded(
    state: BlockStatsState,
    todayKey: String,
    count: Int
): BlockStatsState {
    if (count <= 0) return state
    val current = blockStatsCurrent(state, todayKey)
    return current.copy(
        today = current.today + count,
        total = current.total + count
    )
}

/** 界面一行话：没拦过就不占地方。 */
fun blockStatsLabel(state: BlockStatsState, todayKey: String): String {
    val current = blockStatsCurrent(state, todayKey)
    return when {
        current.today > 0 && current.total > current.today ->
            "今日拦截 ${current.today} 条 · 累计 ${current.total} 条"
        current.today > 0 -> "今日拦截 ${current.today} 条"
        current.total > 0 -> "累计拦截 ${current.total} 条"
        else -> ""
    }
}

/**
 * 日期键缓存：拦截/分流统计每条事件都问一次「今天是哪天」，
 * 界面每次重组也问，原先每次新建 SimpleDateFormat 现格式化，
 * 还在统计的锁里跑，24 个处理线程互相等。现把当天 [零点, 次日零点)
 * 缓存住，命中只比两个数；跨天、时钟回拨到缓存外、系统时区变了
 * （旅行换时区进程还活着）都重算。夏令时那天 23/25 小时由
 * Calendar 加一天算，不按 24 小时硬推。
 */
internal class DayKeyCache(
    private val zoneProvider: () -> TimeZone = { TimeZone.getDefault() }
) {
    private class Entry(
        val zoneId: String,
        val startMs: Long,
        val endMs: Long,
        val key: String
    )

    @Volatile
    private var cached: Entry? = null

    fun key(nowMs: Long): String {
        val zone = zoneProvider()
        cached?.let {
            if (it.zoneId == zone.id && nowMs >= it.startMs && nowMs < it.endMs) {
                return it.key
            }
        }
        synchronized(this) {
            cached?.let {
                if (it.zoneId == zone.id && nowMs >= it.startMs && nowMs < it.endMs) {
                    return it.key
                }
            }
            val cal = Calendar.getInstance(zone)
            cal.timeInMillis = nowMs
            val key = cal.get(Calendar.YEAR).toString().padStart(4, '0') +
                (cal.get(Calendar.MONTH) + 1).toString().padStart(2, '0') +
                cal.get(Calendar.DAY_OF_MONTH).toString().padStart(2, '0')
            cal.set(Calendar.HOUR_OF_DAY, 0)
            cal.set(Calendar.MINUTE, 0)
            cal.set(Calendar.SECOND, 0)
            cal.set(Calendar.MILLISECOND, 0)
            val startMs = cal.timeInMillis
            cal.add(Calendar.DAY_OF_MONTH, 1)
            val endMs = cal.timeInMillis
            // 零点被夏令时跳过的时区算出的区间可能不含 nowMs，
            // 那就不缓存，下次重算，绝不拿错区间冒充一整天
            if (nowMs >= startMs && nowMs < endMs) {
                cached = Entry(zone.id, startMs, endMs, key)
            }
            return key
        }
    }
}

object BlockStats {
    private val _state = MutableStateFlow(BlockStatsState())
    val state: StateFlow<BlockStatsState> = _state.asStateFlow()

    @Volatile
    private var loaded = false

    internal val loadedTotal: Long? get() = if (loaded) _state.value.total else null

    @Volatile
    private var appContext: Context? = null

    private val persister = ThrottledPersister { commit ->
        val context = appContext ?: return@ThrottledPersister
        synchronized(this) {
            val state = _state.value
            val editor = prefs(context).edit()
                .putString("blocked_day", state.dayKey)
                .putLong("blocked_today", state.today)
                .putLong("blocked_total", state.total)
                .putStringSet("blocked_week", state.previous.mapTo(mutableSetOf()) { "${it.key}:${it.value}" })
            if (commit) editor.commit() else editor.apply()
        }
    }

    private val dayKeys = DayKeyCache()

    fun todayKey(nowMs: Long = System.currentTimeMillis()): String =
        dayKeys.key(nowMs)

    fun label(): String = blockStatsLabel(_state.value, todayKey())

    @Synchronized
    fun ensureLoaded(context: Context) {
        appContext = context.applicationContext
        if (loaded) return
        val prefs = prefs(context)
        _state.value = BlockStatsState(
            dayKey = prefs.getString("blocked_day", "").orEmpty().takeIf {
                it.length == 8 && runCatching { LocalDate.parse(it, blockDate) }.isSuccess
            }.orEmpty(),
            today = prefs.getLong("blocked_today", 0),
            total = prefs.getLong("blocked_total", 0),
            previous = parseBlockArchive(prefs.getStringSet("blocked_week", null).orEmpty())
        )
        loaded = true
    }

    @Synchronized
    fun record(context: Context) = recordCount(context, 1)

    /** 一批拦截一次记，整批只发一次状态流、只判一次落盘节流。 */
    @Synchronized
    fun recordCount(context: Context, count: Int) {
        if (count <= 0) return
        ensureLoaded(context)
        val before = _state.value
        val day = todayKey()
        val after = blockStatsRecorded(before.rollover(day), day, count)
        _state.value = after
        // 拦截可能一秒几十条，落盘节流到 3 秒一次；跨天立即写。
        // 节流内的最后一批有尾随落盘兜底（见 ThrottledPersister），
        // 进程被杀最多丢最后几秒的计数，不值得为它每条写盘。
        persister.markDirty(force = after.dayKey != before.dayKey)
    }

    private fun prefs(context: Context) =
        context.applicationContext
            .getSharedPreferences("anyfree", Context.MODE_PRIVATE)
}
