package anyfree.tools.wlan

import android.content.Context
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.Inflater

/**
 * 全开规则集（geoip-cn / geosite-cn / geosite-category-ads-all）无感更新。
 *
 * 以前规则集随 APK 冻结在 assets 里，不重装就永远过期：新广告域名
 * 漏拦、新内地域名被挤进 VPN。现在每周在后台查一次（本 app 流量
 * 不进自己的 TUN，直连下载），三件套全部下完并校验通过才整体换，
 * 任一失败保留旧的，绝不让规则集问题拖垮全开启动。换完若全开
 * 正在跑就重载一次生效；界面不加任何字。
 *
 * 下载源：jsDelivr 的 fastly 节点优先（内地可达性好），
 * raw.githubusercontent.com 兜底。文件无签名，靠 HTTPS + 格式校验
 * （SRS 魔数、版本只认当前内核能读的 1、大小上下限）防坏文件；
 * 上游若升格式版本，这里会拒绝更新、继续用内置版，不会把
 * 内核读不了的文件喂进去。
 */
object RuleSetUpdate {

    /** 规则集文件名与上游仓库路径（SagerNet 官方 rule-set 分支）。 */
    internal val files: List<Pair<String, String>> = listOf(
        "geoip-cn.srs" to "sing-geoip/rule-set/geoip-cn.srs",
        "geosite-cn.srs" to "sing-geosite/rule-set/geosite-cn.srs",
        "geosite-category-ads-all.srs" to
            "sing-geosite/rule-set/geosite-category-ads-all.srs"
    )

    private const val SUCCESS_INTERVAL_MS = 7L * 24 * 3600 * 1000
    private const val RETRY_INTERVAL_MS = 24L * 3600 * 1000
    private const val MIN_BYTES = 1024
    private const val MAX_BYTES = 8 * 1024 * 1024
    private const val MAX_INFLATED_BYTES = 32 * 1024 * 1024

    // 三件套加起来才一百多 KB，两个源轮着试也给足 90 秒；
    // 没有总时限时，对端滴水式慢发能让单次读超时永远不触发，
    // 更新线程和 running 标记被永久占住，之后再也不查新版。
    private const val DOWNLOAD_BUDGET_MS = 90_000L

    private val running = AtomicBoolean(false)

    /** 一个文件的两个下载地址：jsDelivr fastly 优先，GitHub raw 兜底。 */
    internal fun urlsFor(repoPath: String): List<String> {
        // repoPath 形如 sing-geosite/rule-set/geosite-cn.srs，
        // jsDelivr 形态是 gh/SagerNet/<repo>@<branch>/<file>
        val parts = repoPath.split('/')
        val jsdelivr = "https://fastly.jsdelivr.net/gh/SagerNet/" +
            "${parts[0]}@${parts[1]}/${parts.drop(2).joinToString("/")}"
        return listOf(jsdelivr, "https://raw.githubusercontent.com/SagerNet/$repoPath")
    }

    /**
     * 到没到检查时间：成功过等 7 天，失败过等 1 天再试，
     * 没查过立刻查。时钟被拨乱（记录在未来）超过一天当没查过，
     * 免得一次改时间把更新锁死很久。
     */
    internal fun updateDue(lastSuccessMs: Long, lastAttemptMs: Long, nowMs: Long): Boolean {
        if (lastSuccessMs > nowMs + RETRY_INTERVAL_MS) return true
        if (lastAttemptMs > nowMs + RETRY_INTERVAL_MS) return true
        if (nowMs - lastSuccessMs < SUCCESS_INTERVAL_MS) return false
        return nowMs - lastAttemptMs >= RETRY_INTERVAL_MS
    }

    /**
     * 下载内容能不能用：SRS 魔数 + 格式版本 1（当前 libbox 能读的，
     * 内置三件套都是 1）+ 大小在合理范围。错误页 HTML、截断文件、
     * 未来格式版本一律拒绝。
     */
    internal fun isValidRuleSet(bytes: ByteArray): Boolean {
        if (bytes.size !in MIN_BYTES..MAX_BYTES || bytes[0] != 'S'.code.toByte() ||
            bytes[1] != 'R'.code.toByte() || bytes[2] != 'S'.code.toByte() || bytes[3] != 1.toByte()
        ) return false
        val inflater = Inflater()
        return try {
            inflater.setInput(bytes, 4, bytes.size - 4)
            val buffer = ByteArray(8192)
            var total = 0
            while (!inflater.finished()) {
                val count = inflater.inflate(buffer)
                if (count == 0 && !inflater.finished()) return false
                total += count
                if (total > MAX_INFLATED_BYTES) return false
            }
            total > 0 && inflater.remaining == 0
        } catch (_: java.util.zip.DataFormatException) {
            false
        } finally {
            inflater.end()
        }
    }

    internal fun extractionStamp(source: String, output: File): String =
        "$source:${output.length()}:${output.lastModified()}"

    internal fun validExtractedFile(file: File, big: Boolean): Boolean = runCatching {
        val head = ByteArray(4)
        if (file.inputStream().use { it.read(head) } != head.size) return false
        if (big) isValidBigAdBlock(file.length(), head)
        else file.length() in MIN_BYTES.toLong()..MAX_BYTES.toLong() && validHeader(head)
    }.getOrDefault(false)

    internal fun extractNeeded(
        stampNow: String?,
        stamp: String,
        outLength: Long
    ): Boolean = outLength <= 0 || stampNow != stamp

    /**
     * 66 万表规则集（adblock.srs）能不能喂给内核：SRS 魔数 +
     * 格式版本 1 + 大小在全表量级。截断/错误页/未来格式一律
     * 拒绝，全开退回 geosite+cn 拦截，不硬挂。
     */
    internal fun isValidBigAdBlock(length: Long, head: ByteArray): Boolean =
        length in 1_000_000L..MAX_BYTES.toLong() && validHeader(head)

    private fun validHeader(head: ByteArray): Boolean = head.size >= 4 &&
            head[0] == 'S'.code.toByte() &&
            head[1] == 'R'.code.toByte() &&
            head[2] == 'S'.code.toByte() &&
            head[3] == 1.toByte()

    internal fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    /** 已下载更新存放目录；extractRuleSets 优先从这里取。 */
    internal fun updatedDir(context: Context): File =
        File(context.filesDir, "sing-box/rulesets-updated")

    internal fun apkUpdatedAt(context: Context): Long = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
    }.getOrDefault(0L)

    internal fun currentDownload(name: String, modifiedAt: Long, installedAt: Long, now: Long): Boolean =
        installedAt > 0 && modifiedAt in installedAt..now && files.any { it.first == name }

    internal fun updatedFile(context: Context, name: String, installedAt: Long = apkUpdatedAt(context)): File? {
        val file = File(updatedDir(context), name)
        if (!file.isFile || file.length() !in MIN_BYTES.toLong()..MAX_BYTES.toLong()) {
            return null
        }
        if (!currentDownload(name, file.lastModified(), installedAt, System.currentTimeMillis())) return null
        return file.takeIf { runCatching { isValidRuleSet(it.readBytes()) }.getOrDefault(false) }
    }

    /**
     * 该查就后台查一次，不阻塞调用方。触发点：打开 app、全开启动
     * （含开机恢复/磁贴）。查到新版且全开在跑就重载生效。
     */
    fun maybeUpdate(context: Context) {
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences("anyfree", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (!updateDue(
                prefs.getLong("ruleset_last_success", 0L),
                prefs.getLong("ruleset_last_attempt", 0L),
                now
            )
        ) return
        if (!running.compareAndSet(false, true)) return
        Thread({
            var changed: Boolean? = null
            try {
                prefs.edit().putLong("ruleset_last_attempt", now).apply()
                changed = downloadAndSwap(appContext)
                if (changed != null) {
                    prefs.edit()
                        .putLong("ruleset_last_success", System.currentTimeMillis())
                        .apply()
                }
            } catch (_: Exception) {
                // 更新失败静默保留旧规则集，明天再试，不打扰用户
            } finally {
                running.set(false)
            }
            if (changed == true) SingBoxEngine.reloadIfRunning(appContext)
        }, "ruleset-update").apply { isDaemon = true }.start()
    }

    /**
     * 三件套全下完校验过才整体换。返回 true=换了新版，
     * false=已是最新，null=没下成（保留旧的）。
     */
    private fun downloadAndSwap(context: Context): Boolean? {
        // 三件套两个源共用一个截止时刻，慢源耗光预算就整轮放弃、
        // 明天再试，不一个文件拖几分钟把更新线程长期占着
        val deadlineNanos =
            System.nanoTime() + DOWNLOAD_BUDGET_MS * 1_000_000L
        val downloaded = mutableMapOf<String, ByteArray>()
        for ((name, repoPath) in files) {
            val bytes = downloadValid(urlsFor(repoPath), deadlineNanos)
                ?: return null
            downloaded[name] = bytes
        }
        // 与当前生效版逐个比哈希，全同就不动文件、不重载
        val anyChanged = downloaded.any { (name, bytes) ->
            sha256(bytes) != sha256(currentBytes(context, name))
        }
        if (!anyChanged) return false
        val dir = updatedDir(context).apply { mkdirs() }
        for ((name, bytes) in downloaded) {
            // 原子写：写失败清临时文件并报没换成，不留 .tmp 残留；
            // 已换好的前几件是校验过的新版，混搭也各自可用，
            // 下周更新会再整体对齐
            if (!writeBytesAtomically(File(dir, name), bytes)) return null
        }
        return true
    }

    /**
     * 逐源试到下到能用的为止。原先只在下载返回 null（连不上/
     * 超时）时才轮到兜底源，首源返回坏内容（200 错误页、截断、
     * 内核读不了的新格式）整轮直接放弃——兜底源明明是好的也
     * 轮不到，之后每天重试还是同一个坏内容，更新永远成不了。
     */
    internal fun downloadValid(
        urls: List<String>,
        deadlineNanos: Long,
        fetch: (String, Long) -> ByteArray? = { url, deadline ->
            download(url, deadline)
        }
    ): ByteArray? = urls.firstNotNullOfOrNull { url ->
        fetch(url, deadlineNanos)?.takeIf { isValidRuleSet(it) }
    }

    /** 当前生效内容：已下载更新优先，否则内置 assets。 */
    private fun currentBytes(context: Context, name: String): ByteArray {
        updatedFile(context, name)?.let { return it.readBytes() }
        return context.assets.open("rulesets/$name").use { it.readBytes() }
    }

    /** 单步超时不超过总预算剩余：预算快耗光时不许再等满一轮。 */
    internal fun stepTimeoutMs(
        deadlineNanos: Long,
        nowNanos: Long,
        capMs: Int
    ): Int {
        val remainingMs = (deadlineNanos - nowNanos) / 1_000_000L
        return remainingMs.coerceIn(0L, capMs.toLong()).toInt()
    }

    /**
     * 下一个文件：超上限立刻放弃（防异常大文件吃内存/流量），
     * 连接/读响应/读正文全算进同一个截止时刻，滴水慢发也拖不久。
     * 正文靠 readBytesCapped 查截止时刻，但响应头阶段只有单次
     * 读超时：对端每隔几秒滴一字节头，读超时永不触发、截止
     * 时刻没人查，更新线程和 running 标记被永久占住，之后
     * 再也不查新版。与自检/测速同口径挂断连看门狗，到整轮
     * 截止时刻断连接把堵在读头上的线程顶出来。
     */
    internal fun download(url: String, deadlineNanos: Long): ByteArray? {
        val budgetMs = stepTimeoutMs(
            deadlineNanos, System.nanoTime(), DOWNLOAD_BUDGET_MS.toInt()
        )
        if (budgetMs <= 0) return null
        var conn: HttpURLConnection? = null
        val cancelWatchdog = SpeedTest.startStopWatchdog(
            { true }, budgetMs.toLong()
        ) { conn?.disconnect() }
        try {
            return runCatching {
                val connectMs =
                    stepTimeoutMs(deadlineNanos, System.nanoTime(), 8000)
                if (connectMs <= 0) return null
                val c = URL(url).openConnection() as HttpURLConnection
                conn = c
                c.connectTimeout = connectMs
                c.readTimeout =
                    stepTimeoutMs(deadlineNanos, System.nanoTime(), 15000)
                        .coerceAtLeast(1)
                c.setRequestProperty("User-Agent", "AnyFREE-WLAN")
                if (c.responseCode != HttpURLConnection.HTTP_OK) return null
                // 声明长度已超上限就不读正文，省流量也省时间；
                // 没声明（chunked/透明 gzip）靠封顶读兜底
                val declared = c.contentLengthLong
                if (declared > MAX_BYTES) return null
                c.readTimeout =
                    stepTimeoutMs(deadlineNanos, System.nanoTime(), 15000)
                        .coerceAtLeast(1)
                val bytes = c.inputStream.use { input ->
                    readBytesCapped(input, MAX_BYTES, deadlineNanos)
                } ?: return null
                // 声明了长度就对账：中途断流时读到的半截文件魔数
                // 和大小都可能过校验，喂进内核才发现读不了，全开
                // 启动跟着挂。对不上按没下成，轮到兜底源。
                if (declared > 0 && bytes.size.toLong() != declared) {
                    return null
                }
                bytes
            }.getOrNull()
        } finally {
            cancelWatchdog()
            conn?.disconnect()
        }
    }
}
