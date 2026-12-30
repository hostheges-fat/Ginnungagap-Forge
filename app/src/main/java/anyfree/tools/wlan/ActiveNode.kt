package anyfree.tools.wlan

internal fun activePoolIndex(groupTag: String, selectedTag: String): Int? {
    if (groupTag != "vpn-auto") return null
    val match = Regex("""wg-(\d+)""").matchEntire(selectedTag.trim()) ?: return null
    return match.groupValues[1].toIntOrNull()
}

/** 状态行里的节点名：切到备胎就直说，不让用户以为还在主节点上。 */
internal fun poolDisplayName(poolNames: List<String>, activeIndex: Int?): String {
    val primary = poolNames.firstOrNull() ?: return ""
    if (poolNames.size == 1) return primary
    val active = activeIndex?.let { poolNames.getOrNull(it) }
    return when {
        active == null -> "$primary 等 ${poolNames.size} 个节点"
        activeIndex == 0 -> primary
        else -> "$active · 已自动切换"
    }
}
