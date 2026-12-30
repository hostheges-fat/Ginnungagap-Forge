package anyfree.tools.wlan

/**
 * 首页刷新节奏：WiFi 本地状态便宜，5 秒一读，信号/速率不做标本；
 * 延迟探针一轮 8 次 TCP 建连，贵，30 秒一轮（原 5 秒一轮约 96 次/分钟，
 * 后台还不停，白耗电也白打公共 DNS）。
 * 切网、回前台发现数据过期、手动回滚时立即重测，不拿旧网的数字冒充新网。
 */
object HomeProbeSchedule {
    const val WIFI_POLL_MS = 5_000L
    const val PROBE_INTERVAL_MS = 30_000L

    /** 同一张网的指纹：换 AP、换频段、换 IP 都算切网，旧探针结果作废。 */
    fun networkKey(wifi: WifiState): String =
        if (!wifi.connected) "off"
        else "${wifi.networkHandle}|${wifi.bssid}|${wifi.ssid}|${wifi.ip}|${wifi.frequencyMhz}|${wifi.access}"

    internal fun probeMatches(wifi: WifiState, handle: Long?): Boolean =
        wifi.connected && handle != null && handle == wifi.networkHandle

    /**
     * @param nowMs 单调时钟（elapsedRealtime），别用墙钟，改系统时间不该乱节奏
     * @param lastProbeFinishedAtMs 上一轮探针跑完的时刻；从跑完起算间隔，
     *        网络全黑时一轮要耗满 8 次超时，不能刚跑完又立刻再打一轮
     */
    fun shouldProbe(
        nowMs: Long,
        lastProbeFinishedAtMs: Long?,
        networkChanged: Boolean,
        forced: Boolean = false
    ): Boolean {
        if (forced || networkChanged || lastProbeFinishedAtMs == null) return true
        return nowMs - lastProbeFinishedAtMs >= PROBE_INTERVAL_MS
    }
}
