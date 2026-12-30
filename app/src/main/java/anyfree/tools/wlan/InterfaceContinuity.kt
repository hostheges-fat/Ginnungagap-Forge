package anyfree.tools.wlan

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

internal data class SocketRoute(
    val ipv4: Set<Inet4Address> = emptySet(),
    val ipv6Prefixes: Set<Long> = emptySet(),
    val gateways4: Set<InetAddress> = emptySet(),
    val gateways6: Set<InetAddress> = emptySet()
) {
    fun replaces(previous: SocketRoute): Boolean = ipv4.replaces(previous.ipv4) ||
        ipv6Prefixes.replaces(previous.ipv6Prefixes) || gateways4.replaces(previous.gateways4) ||
        gateways6.replaces(previous.gateways6)

    fun continuousWith(previous: SocketRoute) = SocketRoute(
        ipv4.continuousWith(previous.ipv4), ipv6Prefixes.continuousWith(previous.ipv6Prefixes),
        gateways4.continuousWith(previous.gateways4), gateways6.continuousWith(previous.gateways6)
    )

    private fun <T> Set<T>.continuousWith(old: Set<T>): Set<T> = when {
        isEmpty() -> old
        old.isEmpty() || this == old -> this
        else -> intersect(old)
    }

    private fun <T> Set<T>.replaces(old: Set<T>) = isNotEmpty() && old.isNotEmpty() && none { it in old }

    companion object {
        fun from(addresses: List<InetAddress>, gateways: List<InetAddress>): SocketRoute {
            val local = addresses.filterNot {
                it.isLoopbackAddress || it.isAnyLocalAddress || it.isLinkLocalAddress || it.isMulticastAddress
            }
            val routers = gateways.filterNot { it.isAnyLocalAddress }
            return SocketRoute(
                local.filterIsInstance<Inet4Address>().toSet(),
                local.filterIsInstance<Inet6Address>().mapTo(mutableSetOf()) {
                    java.nio.ByteBuffer.wrap(it.address).long
                },
                routers.filterIsInstance<Inet4Address>().toSet(),
                routers.filterIsInstance<Inet6Address>().toSet()
            )
        }
    }
}

internal data class InterfaceUpdate(val link: PhysicalLink, val report: Boolean, val reset: Boolean)

internal class InterfaceContinuity {
    private var last: PhysicalLink? = null
    private var route = SocketRoute()
    private var revision = 0L
    private var pendingReset = false

    fun update(current: PhysicalLink, observed: SocketRoute): InterfaceUpdate {
        val previous = last
        val sameInterface = previous != null && current.index == previous.index && current.name == previous.name
        val reused = sameInterface && current.index >= 0 && current.name.isNotEmpty()
        val replaced = !sameInterface || current.handle != previous?.handle || observed.replaces(route)
        if (replaced || current.canCheckExit != previous?.canCheckExit) revision++
        route = if (replaced) observed else observed.continuousWith(route)
        pendingReset = reused && (pendingReset || replaced)
        val reset = pendingReset && current.canCheckExit
        if (reset) pendingReset = false
        val link = current.copy(revision = revision)
        last = link
        val report = reset || !sameInterface || previous?.handle != link.handle || previous.metered != link.metered
        return InterfaceUpdate(link, report, reset)
    }
}

internal class InterfaceLookupRetry(
    private val post: (Runnable, Long) -> Boolean,
    private val remove: (Runnable) -> Unit
) {
    constructor(handler: android.os.Handler) : this(handler::postDelayed, handler::removeCallbacks)

    private val delays = longArrayOf(150L, 450L, 1_200L)
    private var handle = 0L
    private var attempts = 0
    private var ticket: Runnable? = null

    @Synchronized
    fun waiting(link: PhysicalLink, recheck: () -> Unit): Boolean {
        if (link.handle != handle) cancel()
        if (link.handle == 0L || !link.permitsExit || link.canCheckExit) {
            cancel()
            return false
        }
        if (ticket != null) return true
        val delay = delays.getOrNull(attempts) ?: return false
        handle = link.handle
        attempts++
        val task = object : Runnable {
            override fun run() {
                synchronized(this@InterfaceLookupRetry) {
                    if (ticket !== this) return
                    ticket = null
                }
                recheck()
            }
        }
        ticket = task
        if (post(task, delay)) return true
        ticket = null
        return false
    }

    @Synchronized
    fun cancel() {
        ticket?.let(remove)
        ticket = null
        handle = 0L
        attempts = 0
    }
}
