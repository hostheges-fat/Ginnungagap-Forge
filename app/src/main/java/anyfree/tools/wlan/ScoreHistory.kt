package anyfree.tools.wlan

import android.content.Context

/** 24 小时评分曲线的数据：真实采样，10 分钟最多记一个点，不补假点。 */
object ScoreHistory {
    private const val KEY = "score_history"
    private const val WINDOW_MS = 24 * 60 * 60 * 1000L
    private const val MIN_GAP_MS = 10 * 60 * 1000L

    data class Point(val timeMs: Long, val score: Int)

    fun record(context: Context, score: Int, nowMs: Long = System.currentTimeMillis()) {
        val points = load(context, nowMs).toMutableList()
        val last = points.lastOrNull()
        if (last != null && nowMs - last.timeMs < MIN_GAP_MS && last.score == score) return
        if (last != null && nowMs - last.timeMs < MIN_GAP_MS) {
            // 间隔内只更新最后一个点，曲线不抖
            points[points.lastIndex] = Point(last.timeMs, score.coerceIn(0, 100))
        } else {
            points += Point(nowMs, score.coerceIn(0, 100))
        }
        prefs(context).edit().putString(KEY, encode(points, nowMs)).apply()
    }

    fun load(context: Context, nowMs: Long = System.currentTimeMillis()): List<Point> =
        decode(prefs(context).getString(KEY, "").orEmpty(), nowMs)

    private fun prefs(context: Context) =
        context.getSharedPreferences("anyfree", Context.MODE_PRIVATE)

    internal fun encode(points: List<Point>, nowMs: Long): String =
        points.filter { nowMs - it.timeMs in 0..WINDOW_MS }
            .joinToString(",") { "${it.timeMs}:${it.score}" }

    internal fun decode(text: String, nowMs: Long): List<Point> =
        text.split(',').mapNotNull { item ->
            val parts = item.split(':')
            if (parts.size != 2) return@mapNotNull null
            val time = parts[0].toLongOrNull() ?: return@mapNotNull null
            val score = parts[1].toIntOrNull() ?: return@mapNotNull null
            if (nowMs - time !in 0..WINDOW_MS) null
            else Point(time, score.coerceIn(0, 100))
        }.sortedBy { it.timeMs }
}
