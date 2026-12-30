package anyfree.tools.wlan

import android.content.Context
import java.io.File
import java.net.InetAddress
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal enum class RootStage(val label: String) {
    IDLE("待授权"), OFF("已关闭"), PAUSED("广告拦截已关"), WORKING("正在应用"),
    ACTIVE("解析已验证"), DENIED("未取得 Root 授权"), CONFLICT("保留现有 Hosts"),
    UNSUPPORTED("挂载未完成"), UNVERIFIED("解析未验证"), REMOVE_FAILED("未确认已撤销"),
    UNREADABLE("无法核实系统 Hosts")
}

internal data class RootStatus(val stage: RootStage = RootStage.IDLE, val enabled: Boolean = false, val count: Int = 0)

internal object HostsMount {
    private const val TARGET = "/system/etc/hosts"
    private const val DIRECTORY = "/dev/anyfree_wlan_hosts"
    private const val SOURCE = "$DIRECTORY/hosts"
    private val header = """
        PATH=/system/bin:/system/xbin
        [ "$(id -u)" = 0 ] || exit 10
        [ -f $TARGET ] && [ ! -L $TARGET ] && [ ! -L $DIRECTORY ] || exit 11
        owned() {
            [ -f $SOURCE ] && [ ! -L $SOURCE ] &&
            [ "$(head -n 1 $TARGET)" = '${RootHosts.LIVE_MARKER}' ] &&
            stat -c '%d:%i' $SOURCE >/dev/null &&
            [ "$(stat -c '%d:%i' $SOURCE)" = "$(stat -c '%d:%i' $TARGET)" ]
        }
    """.trimIndent()

    fun digest(text: String): String = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
        .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

    fun applyScript(previous: String, desired: String, replacing: Boolean): String {
        val before = digest(previous)
        val after = digest(desired)
        val check = if (replacing) "owned || exit 11" else "! owned || exit 11"
        val detach = if (replacing) "umount $TARGET || exit 12" else ""
        return header + "\n" + """
            umask 077
            mkdir -p $DIRECTORY && chmod 700 $DIRECTORY || exit 12
            cd $DIRECTORY || exit 12
            rm -f incoming || exit 12
            trap 'rm -f incoming' EXIT
            cat > incoming || exit 12
            [ "$(sha256sum incoming | cut -d ' ' -f 1)" = '$after' ] || exit 12
            chmod 644 incoming && chcon u:object_r:system_file:s0 incoming || exit 12
            $check
            [ "$(sha256sum $TARGET | cut -d ' ' -f 1)" = '$before' ] || exit 11
            $detach
            mv -f incoming hosts || exit 12
            mount -o bind $SOURCE $TARGET || { rm -f hosts; exit 12; }
            owned && cmp -s $SOURCE $TARGET || { umount $TARGET; exit 12; }
            exit 0
        """.trimIndent()
    }

    fun removeScript(): String = header + "\n" + """
        [ -f $SOURCE ] || exit 0
        owned || exit 11
        umount $TARGET || exit 12
        rm -f $SOURCE
        exit 0
    """.trimIndent()

    fun run(context: Context, current: String, next: String?): Int {
        val script = if (next == null) removeScript() else
            applyScript(current, next, current.startsWith("${RootHosts.LIVE_MARKER}\n"))
        val input = File.createTempFile("hosts-", ".tmp", context.cacheDir)
        try {
            if (next != null) input.writeText(next)
            val process = ProcessBuilder("su", "--mount-master", "-c", script).redirectInput(input)
                .redirectOutput(File("/dev/null")).redirectErrorStream(true).start()
            return try {
                if (process.waitFor(25, TimeUnit.SECONDS)) process.exitValue() else -1
            } finally {
                if (process.isAlive) process.destroyForcibly()
            }
        } finally {
            input.delete()
        }
    }
}

internal object RootBlock {
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val resolver = NetTools.BoundedCall()
    private val lock = Mutex()
    private val current = MutableStateFlow(RootStatus())
    val status = current.asStateFlow()

    private fun prefs(context: Context) = context.getSharedPreferences("root_block", Context.MODE_PRIVATE)

    fun recheckAfterWake(context: Context) {
        val settings = prefs(context)
        if (settings.getBoolean("authorized", false) && settings.getBoolean("enabled", true) &&
            EnginePrefs.adBlockEnabled(context)) refresh(context.applicationContext)
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("enabled", enabled).apply()
        refresh(context, retry = true)
    }

    fun refresh(context: Context, offer: Boolean = false, retry: Boolean = false) = worker.launch {
        val app = context.applicationContext
        lock.withLock {
            val prefs = prefs(app)
            val enabled = prefs.getBoolean("enabled", true)
            val allowed = prefs.getBoolean("authorized", false)
            val requested = enabled && EnginePrefs.adBlockEnabled(app)
            val canAsk = retry || allowed || (offer && !prefs.getBoolean("asked", false))
            val before = RootHosts.readDevice()
            val live = before?.startsWith("${RootHosts.LIVE_MARKER}\n") == true
            val inactive = if (enabled) RootStage.PAUSED else RootStage.OFF
            if (!requested && !live && !prefs.getBoolean("mounted", false)) {
                current.value = RootStatus(inactive, enabled && allowed)
                return@withLock
            }
            if (!canAsk && requested && !live) {
                current.value = RootStatus(if (prefs.getBoolean("asked", false)) RootStage.DENIED else RootStage.IDLE)
                return@withLock
            }
            if (before == null) {
                current.value = RootStatus(RootStage.UNREADABLE, allowed && enabled)
                return@withLock
            }
            if (retry || !live) current.value = RootStatus(RootStage.WORKING, enabled)
            val next = if (requested) runCatching { RootHosts.load(app, live = true) }.getOrNull() else null
            if (requested && next == null) {
                current.value = RootStatus(RootStage.UNREADABLE, enabled && allowed)
                return@withLock
            }
            if (next != null && !live && next.inspect(before) != HostsState.STOCK) {
                current.value = RootStatus(RootStage.CONFLICT)
                return@withLock
            }
            if (before != next?.hosts) {
                if (!canAsk && prefs.getBoolean("asked", false)) {
                    current.value = RootStatus(if (requested) RootStage.DENIED else RootStage.REMOVE_FAILED, live)
                    return@withLock
                }
                current.value = RootStatus(RootStage.WORKING, enabled)
                prefs.edit().putBoolean("asked", true).commit()
                val result = runCatching { HostsMount.run(app, before, next?.hosts) }.getOrDefault(-1)
                val authorized = result == 0 || result == 11 || result == 12
                prefs.edit().putBoolean("authorized", authorized).apply {
                    if (result == 0) putBoolean("mounted", next != null)
                }.commit()
                if (result != 0) {
                    val stage = when {
                        next == null -> RootStage.REMOVE_FAILED
                        result == 11 -> RootStage.CONFLICT
                        result == 12 -> RootStage.UNSUPPORTED
                        else -> RootStage.DENIED
                    }
                    current.value = RootStatus(stage, live || enabled && authorized)
                    return@withLock
                }
            }
            val actual = RootHosts.readDevice()
            if (next == null) {
                val removed = actual != null && !actual.startsWith("${RootHosts.LIVE_MARKER}\n")
                current.value = RootStatus(if (removed) inactive else RootStage.REMOVE_FAILED, enabled || !removed)
            } else {
                val verified = actual == next.hosts && resolver.run(2000L) {
                    val addresses = InetAddress.getAllByName(RootHosts.PROBE)
                    addresses.isNotEmpty() && addresses.all { it.isAnyLocalAddress }
                } == true
                current.value = RootStatus(if (verified) RootStage.ACTIVE else RootStage.UNVERIFIED, true, next.size)
            }
        }
    }
}
