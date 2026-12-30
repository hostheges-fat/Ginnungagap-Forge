package anyfree.tools.wlan

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class SplitRequest(val generation: Long, val config: VpnConfig)

internal data class NodeChange(val fileName: String, val rejected: Boolean = false) {
    fun notice(selected: String?): String? = when {
        fileName != selected -> null
        rejected -> "未能切换，仍用原线路"
        else -> "正在切换线路"
    }
}

internal enum class AfterRemoval { NONE, RELOAD, REPLACE, DIRECT }

internal data class FilterRoute(val enabled: Boolean? = null, val updating: Boolean = false, val limited: Boolean = false) {
    fun mismatch(preference: Boolean) = enabled != null && (enabled != preference || preference && limited)

    fun notice(preference: Boolean): String? = when {
        !mismatch(preference) -> null
        updating -> "正在应用设置"
        preference && enabled == true && limited -> "仅基础规则生效"
        else -> "设置未生效"
    }
}

internal class SplitRequests {
    private val gate = GenerationGate()
    private var request: SplitRequest? = null
    private var live: VpnConfig? = null
    private var owner: Long? = null
    private var applying: Long? = null
    private var queued: VpnConfig? = null
    private val route = MutableStateFlow(FilterRoute())
    val filter = route.asStateFlow()
    private val change = MutableStateFlow<NodeChange?>(null)
    val nodeChange = change.asStateFlow()

    fun current() = gate.current()
    fun isCurrent(gen: Long) = gate.isCurrent(gen)
    fun isStopKilled(gen: Long) = gate.isStopKilled(gen)

    @Synchronized fun running() = live
    @Synchronized fun target() = queued ?: request?.config ?: live
    @Synchronized fun canFallBack(gen: Long) = isCurrent(gen) && applying == null &&
        queued == null && request == null && live == null

    @Synchronized
    fun afterRemoval(removed: String, inPool: Boolean, sameSelection: Boolean, replacement: VpnConfig?): AfterRemoval {
        val target = target() ?: return AfterRemoval.NONE
        return when {
            target.fileName != removed -> if (inPool || request != null || queued != null) AfterRemoval.RELOAD else AfterRemoval.NONE
            !sameSelection -> AfterRemoval.NONE
            replacement != null -> AfterRemoval.REPLACE
            else -> AfterRemoval.DIRECT
        }
    }

    private fun updateChange(next: VpnConfig?) {
        change.value = next?.takeUnless { it.fileName == live?.fileName }?.let { NodeChange(it.fileName) }
    }

    @Synchronized
    fun begin(config: VpnConfig? = null, expected: Long? = null): SplitRequest? {
        if (expected != null && !isCurrent(expected)) return null
        val next = config ?: target() ?: return null
        updateChange(next)
        if (applying != null) {
            queued = next
            return null
        }
        route.value = route.value.copy(updating = true)
        return SplitRequest(gate.next(), next).also { request = it }
    }

    @Synchronized
    fun bind(gen: Long): Boolean {
        if (request?.generation != gen || owner == gen) return false
        owner = gen
        return true
    }

    @Synchronized
    fun applying(gen: Long): Boolean {
        if (owner != gen || request?.generation != gen || applying != null) return false
        applying = gen
        return true
    }

    @Synchronized
    fun accept(gen: Long, ads: Boolean, limited: Boolean = false): Boolean {
        if (applying != gen || request?.generation != gen) return false
        live = request?.config
        request = null
        updateChange(queued)
        route.value = FilterRoute(ads, queued != null, limited && ads)
        return true
    }

    @Synchronized
    fun reject(gen: Long): Boolean {
        if (request?.generation != gen || live == null || applying != null) return false
        request = null
        change.value = change.value?.copy(rejected = true)
        route.value = route.value.copy(updating = false)
        return true
    }

    @Synchronized
    fun fail(gen: Long): Boolean {
        if (!isCurrent(gen)) return false
        request = null
        live = null
        owner = null
        updateChange(queued)
        route.value = FilterRoute()
        return true
    }

    @Synchronized
    fun finish(gen: Long): SplitRequest? {
        if (applying != gen) return null
        applying = null
        val next = queued ?: return null
        queued = null
        return begin(next, gen)
    }

    @Synchronized
    fun invalidate(ownerToken: Long? = null): Long? {
        if (ownerToken != null && ownerToken != owner) return null
        val stopped = gate.invalidate()
        owner = null
        request = null
        live = null
        queued = null
        applying = null
        change.value = null
        route.value = FilterRoute()
        return stopped
    }

    @Synchronized
    fun idleOwner(token: Long): Long? = current().takeIf { owner == token && live != null && request == null && applying == null }
}
