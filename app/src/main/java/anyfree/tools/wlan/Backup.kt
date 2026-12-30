package anyfree.tools.wlan

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * 备份：换手机/重装不用重新下几十个节点配置、重定规则。
 * 一个 zip：全部 VPN 配置原文 + 我的规则 + 直连应用 + 开关 + 已选节点。
 * 配置原文含私钥，备份文件就是钥匙串：只在用户点了确认后写到
 * 用户自己选的位置，不进日志、不进界面展示。
 * 恢复是合并不是清空：同名同内容跳过、同名不同内容改名存，
 * 规则按域名覆盖、直连应用取并集，现有东西不被备份冲掉。
 */
data class BackupData(
    /** 文件名 -> 配置原文。原文含私钥，只在内存里过手。 */
    val configs: List<Pair<String, String>>,
    val userRules: List<UserRule>,
    val directPackages: Set<String>,
    val selectedFileName: String?,
    val adBlock: Boolean,
    val vpnDisabled: Boolean,
    val preferDirectSites: Boolean = false
)

data class BackupRestoreResult(
    val configsAdded: Int,
    val configsSkipped: Int,
    val rulesApplied: Int,
    val directApps: Int
)

private const val BACKUP_VERSION = "1"

// 恢复上限必须装得下自己导出的备份：规则可上万条（256KB 只够
// 一万多条，导出成功恢复却报「不是备份文件」是最坑的假成功），
// 配置 26 个内置加手导入也可能过 200。放宽后仍有总封顶防
// zip 炸弹把解压内容全堆进内存；导出前再用同一套上限验一遍
// （backupWithinLimits），真装不下当场报备份失败，不产出
// 恢复不了的文件。
private const val MAX_ENTRIES = 1000
private const val MAX_TOTAL_BYTES = 16 * 1024 * 1024
private const val MAX_RULES_BYTES = 4 * 1024 * 1024
private const val MAX_OTHER_BYTES = 256 * 1024

private val PACKAGE_NAME_REGEX =
    Regex("[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+")

/** 备份里只认这几种条目，别的（路径穿越、临时凭据文件）一律不收。 */
internal fun backupEntryKind(name: String): String? = when {
    name == "manifest.txt" -> "manifest"
    name == "user-rules.txt" -> "rules"
    name == "direct-apps.txt" -> "direct"
    name.startsWith("configs/") -> {
        val base = name.removePrefix("configs/")
        val ok = base.isNotEmpty() && '/' !in base && '\\' !in base &&
            !base.startsWith(".") &&
            (base.endsWith(".conf", true) || base.endsWith(".ovpn", true))
        if (ok) "config" else null
    }
    else -> null
}

private fun manifestText(data: BackupData): String = listOf(
    "version=$BACKUP_VERSION",
    "selected=${data.selectedFileName.orEmpty()}",
    "adblock=${data.adBlock}",
    "vpn_disabled=${data.vpnDisabled}",
    "prefer_direct_sites=${data.preferDirectSites}"
).joinToString("\n")

private fun directAppsText(data: BackupData): String =
    data.directPackages.sorted().joinToString("\n")

private fun configBase(fileName: String): String =
    fileName.substringAfterLast('/').substringAfterLast('\\')

/**
 * 这份数据导出的备份恢复时装不装得下（与 readBackup 同一套上限）。
 * 有配置名字不合规/重名也算装不下：原先 writeBackup 静默跳过、
 * 导出却按全部配置报成功，恢复时才发现少了节点。
 */
internal fun backupWithinLimits(data: BackupData): Boolean {
    if (data.configs.size + 3 > MAX_ENTRIES) return false
    val bases = data.configs.map { configBase(it.first) }
    if (bases.toSet().size != bases.size) return false
    if (bases.any { backupEntryKind("configs/$it") != "config" }) return false
    val rulesBytes = serializeUserRules(data.userRules)
        .toByteArray(Charsets.UTF_8).size
    if (rulesBytes > MAX_RULES_BYTES) return false
    val manifestBytes = manifestText(data).toByteArray(Charsets.UTF_8).size
    val directBytes = directAppsText(data).toByteArray(Charsets.UTF_8).size
    if (manifestBytes > MAX_OTHER_BYTES || directBytes > MAX_OTHER_BYTES) {
        return false
    }
    var total = manifestBytes + rulesBytes + directBytes
    for ((_, text) in data.configs) {
        val bytes = text.toByteArray(Charsets.UTF_8).size
        if (bytes > MAX_CONFIG_BYTES) return false
        total += bytes
        if (total > MAX_TOTAL_BYTES) return false
    }
    return true
}

fun writeBackup(out: OutputStream, data: BackupData) {
    ZipOutputStream(out).use { zip ->
        fun entry(name: String, text: String) {
            zip.putNextEntry(ZipEntry(name))
            zip.write(text.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        entry("manifest.txt", manifestText(data))
        data.configs.forEach { (fileName, text) ->
            // 只写文件名部分，防坏名字把条目写到 configs/ 外面；
            // 不合规的名字导出前已被 backupWithinLimits 拦下
            val base = configBase(fileName)
            if (backupEntryKind("configs/$base") == "config") {
                entry("configs/$base", text)
            }
        }
        entry("user-rules.txt", serializeUserRules(data.userRules))
        entry("direct-apps.txt", directAppsText(data))
    }
}

/**
 * 读备份。不是备份/版本不对/太大返回 null；单个配置解析不过
 * 只跳过那一个，不拖垮整包。条目数和总大小封顶防 zip 炸弹。
 */
fun readBackup(input: InputStream): BackupData? {
    var manifest: Map<String, String>? = null
    val configs = mutableListOf<Pair<String, String>>()
    var rules: List<UserRule> = emptyList()
    var direct: Set<String> = emptySet()
    var entries = 0
    var total = 0L
    val seen = mutableSetOf<String>()
    runCatching {
        ZipInputStream(input).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (++entries > MAX_ENTRIES) return null
                val kind = backupEntryKind(entry.name)
                if (kind == null || !seen.add(entry.name)) {
                    // 未知/重复条目也不能整段跳过：closeEntry 会把
                    // 解压后的全部内容读完，zip 炸弹塞一个几 GB 的
                    // 未知条目就能把恢复线程拖死。封顶排空，超了
                    // 整包不收（我们的备份不会有这种条目）。
                    val drained = drainBytesCapped(zip, MAX_OTHER_BYTES)
                        ?: return null
                    total += drained
                    if (total > MAX_TOTAL_BYTES) return null
                    zip.closeEntry()
                    continue
                }
                val cap = when (kind) {
                    "config" -> MAX_CONFIG_BYTES
                    "rules" -> MAX_RULES_BYTES
                    else -> MAX_OTHER_BYTES
                }
                val bytes = readBytesCapped(zip, cap) ?: return null
                total += bytes.size
                if (total > MAX_TOTAL_BYTES) return null
                val text = bytes.toString(Charsets.UTF_8)
                when (kind) {
                    "manifest" -> manifest = text.lineSequence()
                        .mapNotNull { line ->
                            val i = line.indexOf('=')
                            if (i <= 0) null
                            else line.substring(0, i).trim() to
                                line.substring(i + 1).trim()
                        }.toMap()
                    "rules" -> rules = parseUserRules(text)
                    "direct" -> direct = text.lineSequence()
                        .map { it.trim() }
                        .filter { it.matches(PACKAGE_NAME_REGEX) }
                        .toSet()
                    "config" -> {
                        val base = entry.name.removePrefix("configs/")
                        val parsed = parseVpnConfig(
                            base.substringBeforeLast('.'), base, text
                        )
                        if (parsed is ParseResult.Ok) configs += base to text
                    }
                }
                zip.closeEntry()
            }
        }
    }.onFailure { return null }
    val m = manifest ?: return null
    if (m["version"] != BACKUP_VERSION) return null
    return BackupData(
        configs = configs,
        userRules = rules,
        directPackages = direct,
        selectedFileName = m["selected"]?.takeIf { it.isNotEmpty() },
        adBlock = m["adblock"]?.toBooleanStrictOrNull() ?: true,
        vpnDisabled = m["vpn_disabled"]?.toBooleanStrictOrNull() ?: false,
        preferDirectSites = m["prefer_direct_sites"]?.toBooleanStrictOrNull() ?: false
    )
}

/**
 * 封顶读流：超过 cap 立刻放弃返回 null，不把异常大内容读进内存。
 * 给了 deadlineNanos 还管总时长：对端每隔一会儿滴一小口时，
 * 单次读超时永远不触发、却能把调用线程拖到天荒地老，
 * 过了截止时刻读到的也整份放弃，调用方按失败处理。
 */
internal fun readBytesCapped(
    input: InputStream,
    cap: Int,
    deadlineNanos: Long = Long.MAX_VALUE,
    nanoTime: () -> Long = System::nanoTime
): ByteArray? {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        if (nanoTime() >= deadlineNanos) return null
        val n = input.read(buffer)
        if (nanoTime() >= deadlineNanos) return null
        if (n < 0) break
        if (out.size() + n > cap) return null
        out.write(buffer, 0, n)
    }
    return out.toByteArray()
}

/**
 * 封顶排空一条不需要的 zip 条目：返回排掉的字节数，
 * 超过 cap 返回 null 让调用方整包放弃，不把内容读进内存。
 */
internal fun drainBytesCapped(input: InputStream, cap: Int): Long? {
    val buffer = ByteArray(8192)
    var total = 0L
    while (true) {
        val n = input.read(buffer)
        if (n < 0) break
        total += n
        if (total > cap) return null
    }
    return total
}

object AppBackup {

    /** 写到用户选的位置。返回备份了几个配置，失败返回 -1。 */
    fun export(context: Context, out: OutputStream): Int {
        val configs = VpnConfigStore.list(context).mapNotNull { config ->
            val text = VpnConfigStore.openStream(context, config.fileName)
                ?.use { readConfigTextCapped(it) }
                ?: return@mapNotNull null
            config.fileName to text
        }
        val data = BackupData(
            configs = configs,
            userRules = UserRules.all(context),
            directPackages = DirectApps.packages(context),
            selectedFileName = VpnConfigStore.selected(context),
            adBlock = EnginePrefs.adBlockEnabled(context),
            vpnDisabled = EnginePrefs.vpnDisabled(context),
            preferDirectSites = EnginePrefs.preferDirectSites(context)
        )
        // 装不下恢复上限就当场失败，不写一份恢复不了的假备份
        if (!backupWithinLimits(data)) return -1
        return runCatching {
            writeBackup(out, data)
            configs.size
        }.getOrDefault(-1)
    }

    /**
     * 合并恢复。不是备份返回 null。
     * 已选节点：备份里选的那个恢复后还在（或改名存了）就选它。
     */
    fun restore(context: Context, input: InputStream): BackupRestoreResult? {
        val data = readBackup(input) ?: return null
        // 恢复前的设置先记下：恢复后运行中引擎只跟这次真正改了的走
        val vpnDisabledBefore = EnginePrefs.vpnDisabled(context)
        val selectedBefore = VpnConfigStore.selected(context)
        // 先播种内置再算避让，恢复不覆盖内置节点；
        // taken 含目录里全部实际文件（解析不过的残留也算），
        // 每写一份就登记，后面的同批配置不许盖掉先写的。
        // 原先只看恢复前已解析列表：同名改出的 a2 会被备份里
        // 后面的 a2 原样覆盖，扩展名与内容不一致时落盘名变了
        // 也照样盖掉已有文件；改名还逐份整表重读解析，越恢复越慢
        VpnConfigStore.list(context)
        val initialExisting = VpnConfigStore.existingFileNames(context)
        val taken = initialExisting.toMutableSet()
        // 同批待写的落盘名先占住：改名不许抢后面配置的名字
        val reserved = data.configs
            .map { configFileNameForImport(it.first, it.second) }
            .toSet()
        var added = 0
        var skipped = 0
        var restoredSelected: String? = null
        data.configs.forEach { (fileName, text) ->
            val sameContent = fileName in initialExisting &&
                VpnConfigStore.openStream(context, fileName)
                    ?.use { readConfigTextCapped(it) } == text
            if (sameContent) {
                skipped++
                if (fileName == data.selectedFileName) {
                    restoredSelected = fileName
                }
            } else {
                val desired = configFileNameForImport(fileName, text)
                val base = if (desired !in taken) {
                    sanitizeConfigBaseName(fileName)
                } else {
                    // 落盘名已被占（已有/同批先写）：改名存，
                    // 且不抢同批后面配置预定的名字
                    chooseUniqueConfigBaseName(
                        fileName, text, taken + reserved
                    )
                }
                val result = VpnConfigStore.import(context, base, text)
                if (result is ParseResult.Ok) {
                    added++
                    taken += result.config.fileName
                    if (fileName == data.selectedFileName) {
                        restoredSelected = result.config.fileName
                    }
                } else skipped++
            }
        }
        // 规则和直连应用整批一次写盘，不逐条重写文件/commit
        val rulesApplied = UserRules.mergeAll(context, data.userRules)
        DirectApps.addAll(context, data.directPackages)
        EnginePrefs.setAdBlockEnabled(context, data.adBlock)
        EnginePrefs.setVpnDisabled(context, data.vpnDisabled)
        EnginePrefs.setPreferDirectSites(context, data.preferDirectSites)
        restoredSelected?.let { VpnConfigStore.select(context, it) }
        AutoOptimize.reconcileAfterRestore(
            context,
            vpnDisabledBefore = vpnDisabledBefore,
            selectedChanged = restoredSelected != null &&
                restoredSelected != selectedBefore
        )
        return BackupRestoreResult(
            configsAdded = added,
            configsSkipped = skipped,
            rulesApplied = rulesApplied,
            directApps = data.directPackages.size
        )
    }
}
