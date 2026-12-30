package anyfree.tools.wlan

import android.content.Context
import java.io.File
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal enum class HostsState(val label: String) {
    STOCK("未安装"), CURRENT("文件一致"), OLD("规则有变"), LIVE("由 Root 拦截管理"), OTHER("已有自定义 Hosts"), UNKNOWN("无法核实")
}

internal class RootHosts private constructor(val size: Int, val hosts: String) {
    fun inspect(current: String?): HostsState {
        if (current.isNullOrBlank()) return HostsState.UNKNOWN
        if (current == hosts) return HostsState.CURRENT
        if (current.startsWith("$LIVE_MARKER\n")) return HostsState.LIVE
        if (current.startsWith("$MARKER\n")) return HostsState.OLD
        val entries = current.lineSequence().map { it.substringBefore('#').trim() }.filter { it.isNotEmpty() }
        return if (entries.all { stockEntry.matches(it) }) HostsState.STOCK else HostsState.OTHER
    }

    fun deviceState(): HostsState = inspect(readDevice())

    fun writeTo(output: OutputStream) {
        ZipOutputStream(output.buffered()).use { zip ->
            fun entry(path: String, text: String) {
                zip.putNextEntry(ZipEntry(path).apply { time = 0L })
                zip.write(text.toByteArray())
                zip.closeEntry()
            }
            entry("module.prop", """
                id=anyfree_wlan_hosts
                name=AnyFREE WLAN Hosts
                version=1.0
                versionCode=1
                author=AnyFREE
                description=本地广告拦截 · $size 个精确域名。停用或卸载后重启可恢复。
            """.trimIndent() + "\n")
            entry("system/etc/hosts", hosts)
        }
    }

    companion object {
        private const val MARKER = "# AnyFREE WLAN Hosts v1"
        const val LIVE_MARKER = "# AnyFREE WLAN runtime hosts v2"
        const val PROBE = "check.anyfree-wlan.invalid"
        private val stockEntry = Regex("127\\.0\\.0\\.1\\s+localhost|::1(?:\\s+(?:localhost|ip6-localhost|ip6-loopback))+")
        private val hostname = Regex("(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z][a-z0-9-]{1,62}")

        fun readDevice(): String? = runCatching {
            val file = File("/system/etc/hosts")
            if (file.length() !in 1..4_194_304L) return null
            file.readText()
        }.getOrNull()

        fun exactLiveBlock(current: String?, host: String): Boolean? {
            if (current == null || !current.startsWith("$LIVE_MARKER\n") || !hostname.matches(host)) return null
            return "\n0.0.0.0 $host\n:: $host\n" in current
        }

        fun load(context: Context, live: Boolean = false): RootHosts = context.assets.open("mobile-hosts.txt").bufferedReader().useLines {
            val media = context.assets.open("ad-media.txt").bufferedReader().use { reader -> reader.readLines() }
            build(it + media.asSequence(), UserRules.all(context), live).also { module ->
                require(module.size <= 50_000 && module.hosts.length <= 4_194_304)
            }
        }

        fun build(lines: Sequence<String>, rules: List<UserRule>, live: Boolean = false): RootHosts {
            val index = UserRuleIndex(rules)
            val blocked = sortedSetOf<String>()
            val credits = mutableListOf<String>()
            for (line in lines) {
                if (line.startsWith('#')) {
                    require('\r' !in line && '\n' !in line)
                    credits += line
                    continue
                }
                if (line.isBlank()) continue
                require(line.length <= 253 && hostname.matches(line))
                if (index.decision(line) != UserRuleAction.ALLOW) blocked.add(line)
            }
            if (live) for (rule in rules) {
                if (rule.action == UserRuleAction.BLOCK && rule.host.length <= 253 && hostname.matches(rule.host) &&
                    index.decision(rule.host) == UserRuleAction.BLOCK) blocked.add(rule.host)
            }
            require(blocked.isNotEmpty())
            val text = buildString {
                appendLine(if (live) LIVE_MARKER else MARKER)
                credits.forEach { appendLine(it) }
                appendLine("127.0.0.1 localhost")
                appendLine("::1 localhost")
                appendLine("::1 ip6-localhost ip6-loopback")
                if (live) {
                    appendLine("0.0.0.0 $PROBE")
                    appendLine(":: $PROBE")
                }
                for (host in blocked) {
                    appendLine("0.0.0.0 $host")
                    appendLine(":: $host")
                }
            }
            return RootHosts(blocked.size, text)
        }
    }
}
