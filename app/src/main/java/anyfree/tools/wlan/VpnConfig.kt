package anyfree.tools.wlan

import android.content.Context
import java.io.File
import java.io.InputStream
import java.util.concurrent.atomic.AtomicLong

/**
 * 单份配置大小上限。WireGuard 配置几百字节，OpenVPN 带内联证书
 * 也就几 KB；512KB 已极宽裕。导入/粘贴/备份共用同一上限，
 * 免得能导入的配置备份恢复时被拒。超限一律不解析不落盘：
 * 误选大文件/剪贴板塞了整篇东西时不把原文读进内存反复解析，
 * 也不在私有目录留一份每次列配置都要重读的大文件。
 */
internal const val MAX_CONFIG_BYTES = 512 * 1024

/** 封顶读配置原文：超限返回 null，调用方按读不了处理。 */
fun readConfigTextCapped(input: InputStream): String? =
    readBytesCapped(input, MAX_CONFIG_BYTES)?.toString(Charsets.UTF_8)

enum class VpnProtocol(val label: String) { WIREGUARD("WireGuard"), OPENVPN("OpenVPN") }

/**
 * 解析结果只带展示需要的信息。
 * 私钥只记"有没有"，绝不进 UI、不进日志、不进代码。
 */
data class VpnConfig(
    val name: String,
    val protocol: VpnProtocol,
    val endpoint: String,
    val dns: String,
    val address: String,
    val hasPrivateKey: Boolean,
    val fileName: String,
    // OpenVPN 账号密码只记状态，值不进 UI/日志
    val needsCredentials: Boolean = false,
    val hasCredentials: Boolean = false
)

sealed interface ParseResult {
    data class Ok(val config: VpnConfig) : ParseResult
    data class Err(val reason: String) : ParseResult
}

/**
 * 默认配置：WireGuard 是正妻，OpenVPN 只是备胎。
 * 已选的是 WireGuard 就用它（节点选择保留）；已选 OpenVPN 但有
 * WireGuard 时默认仍走 WireGuard；一个 WireGuard 都没有才用 OpenVPN。
 */
fun defaultVpnConfig(configs: List<VpnConfig>, selectedFileName: String?): VpnConfig? {
    val selected = configs.firstOrNull { it.fileName == selectedFileName }
    if (selected?.protocol == VpnProtocol.WIREGUARD) return selected
    return configs.firstOrNull { it.protocol == VpnProtocol.WIREGUARD }
        ?: selected
        ?: configs.firstOrNull()
}

/**
 * 全开的节点池：主节点（用户选的那个）在前，其余 WireGuard 配置作备胎，
 * 主节点挂了内核自动切备胎，用户不用发现、不用动手。
 * 同一台服务器重复导入只留一份；最多 8 个，探活和耗电都有上限。
 * OpenVPN 是备胎协议，不进 WireGuard 节点池。
 */
fun wireGuardPool(
    configs: List<VpnConfig>,
    primary: VpnConfig,
    cap: Int = 8,
    latencies: Map<String, Int?> = emptyMap()
): List<VpnConfig> {
    if (primary.protocol != VpnProtocol.WIREGUARD) return listOf(primary)
    val seenEndpoints = mutableSetOf(primary.endpoint.lowercase())
    val backups = configs.filter { config ->
        config.protocol == VpnProtocol.WIREGUARD &&
            config.fileName != primary.fileName &&
            seenEndpoints.add(config.endpoint.lowercase())
    }
    val regions = mutableMapOf<String, Int>()
    fun rank(config: VpnConfig): Int {
        val region = config.name.substringBefore("-FREE-", "")
        if (region.length != 2) return 0
        val count = regions.getOrDefault(region, 0)
        regions[region] = count + 1
        return count
    }
    rank(primary)
    val ranked = backups.map { it to rank(it) }.sortedWith(
        compareBy<Pair<VpnConfig, Int>> { (config, _) ->
            when {
                latencies[config.fileName] != null -> 0
                config.fileName in latencies -> 2
                else -> 1
            }
        }.thenBy { (config, order) -> latencies[config.fileName] ?: order }
    )
    return (listOf(primary) + ranked.map { it.first }).take(cap.coerceAtLeast(1))
}

fun parseVpnConfig(name: String, fileName: String, text: String): ParseResult {
    if (text.length > MAX_CONFIG_BYTES) return ParseResult.Err("配置文件太大")
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return ParseResult.Err("文件为空")
    return when {
        trimmed.contains("[Interface]", ignoreCase = true) ->
            parseWireGuard(name, fileName, trimmed)
        trimmed.lineSequence().any {
            val t = it.trim().lowercase()
            t.startsWith("remote ") || t == "client" || t.startsWith("dev tun")
        } -> parseOpenVpn(name, fileName, trimmed)
        else -> ParseResult.Err("格式不对，需 .conf 或 .ovpn")
    }
}

private fun parseWireGuard(name: String, fileName: String, text: String): ParseResult {
    var section = ""
    var address = ""
    var dns = ""
    var hasPrivateKey = false
    var endpoint = ""
    var hasPublicKey = false
    for (raw in text.lineSequence()) {
        val line = raw.substringBefore('#').trim()
        if (line.isEmpty()) continue
        if (line.startsWith("[") && line.endsWith("]")) {
            section = line.trim('[', ']').lowercase()
            continue
        }
        val key = line.substringBefore('=').trim().lowercase()
        val value = line.substringAfter('=', "").trim()
        when (section) {
            "interface" -> when (key) {
                "address" -> address = value
                "dns" -> dns = value
                "privatekey" -> hasPrivateKey = value.isNotEmpty()
            }
            "peer" -> when (key) {
                "endpoint" -> endpoint = value
                "publickey" -> hasPublicKey = value.isNotEmpty()
            }
        }
    }
    if (!hasPrivateKey) return ParseResult.Err("缺私钥")
    if (!hasPublicKey || endpoint.isEmpty()) return ParseResult.Err("缺服务器")
    return ParseResult.Ok(
        VpnConfig(name, VpnProtocol.WIREGUARD, endpoint, dns, address, true, fileName)
    )
}

private fun parseOpenVpn(name: String, fileName: String, text: String): ParseResult {
    var endpoint = ""
    var hasCa = false
    var hasKey = false
    var dns = ""
    var needsCredentials = false
    var credentialLines = 0
    var inBlock = ""
    for (raw in text.lineSequence()) {
        val line = raw.trim()
        val lower = line.lowercase()
        if (inBlock.isNotEmpty()) {
            if (lower == "</$inBlock>") inBlock = ""
            else if (inBlock == "auth-user-pass" && line.isNotEmpty()) credentialLines++
            continue
        }
        val blockOpen = Regex("^<([a-z0-9-]+)>$").matchEntire(lower)
            ?.groupValues?.get(1)
        if (blockOpen != null) {
            inBlock = blockOpen
            if (blockOpen == "ca") hasCa = true
            if (blockOpen == "key") hasKey = true
            continue
        }
        when {
            lower.startsWith("remote ") -> {
                val parts = line.split(Regex("\\s+"))
                if (parts.size >= 2) {
                    endpoint = if (parts.size >= 3) "${parts[1]}:${parts[2]}" else parts[1]
                }
            }
            lower.startsWith("ca ") -> hasCa = true
            lower.startsWith("key ") -> hasKey = true
            lower == "auth-user-pass" || lower.startsWith("auth-user-pass ") ->
                needsCredentials = true
            lower.startsWith("dhcp-option dns") ->
                dns = line.split(Regex("\\s+")).getOrNull(2).orEmpty()
        }
    }
    if (endpoint.isEmpty()) return ParseResult.Err("缺服务器")
    if (!hasCa) return ParseResult.Err("缺证书")
    return ParseResult.Ok(
        VpnConfig(
            name, VpnProtocol.OPENVPN, endpoint, dns, "", hasKey, fileName,
            needsCredentials = needsCredentials,
            hasCredentials = credentialLines >= 2
        )
    )
}

/**
 * 把 OpenVPN 账号密码写进配置原文的 <auth-user-pass> 内联块。
 * Proton 的 .ovpn 只有 auth-user-pass 指令、没有账号，填一次就不用再管。
 * 已有内联块先整段去掉再写新的；账号密码带换行/控制字符直接拒绝，
 * 防把额外指令注入配置。返回值含密码，只许落私有目录，不进 UI/日志。
 */
fun embedOpenVpnCredentials(text: String, username: String, password: String): String? {
    val user = username.trim()
    val pass = password.trim()
    if (user.isEmpty() || pass.isEmpty()) return null
    if (user.any { it.isISOControl() } || pass.any { it.isISOControl() }) return null
    val kept = mutableListOf<String>()
    var inCredentialBlock = false
    var hasDirective = false
    for (raw in text.lineSequence()) {
        val lower = raw.trim().lowercase()
        when {
            lower == "<auth-user-pass>" -> inCredentialBlock = true
            lower == "</auth-user-pass>" -> inCredentialBlock = false
            inCredentialBlock -> Unit
            else -> {
                if (lower == "auth-user-pass" || lower.startsWith("auth-user-pass ")) {
                    hasDirective = true
                }
                kept += raw
            }
        }
    }
    if (inCredentialBlock) return null
    val body = kept.joinToString("\n").trimEnd()
    return buildString {
        append(body).append('\n')
        if (!hasDirective) append("auth-user-pass\n")
        append("<auth-user-pass>\n")
        append(user).append('\n')
        append(pass).append('\n')
        append("</auth-user-pass>\n")
    }
}

/** saveCredentials 的临时文件：含账号密码，崩溃残留不能当正式配置。 */
internal fun isTmpConfigFile(name: String): Boolean = name.startsWith(".tmp-")

/**
 * 内置配置的 asset 文件名是否可用：只认干净的 .conf 名，
 * 带路径/怪字符的一律不当内置配置，防 asset 清单被塞穿越路径。
 * 返回节点名（去扩展名），不可用返回 null。
 */
internal fun builtinConfigName(assetFileName: String): String? {
    if (!assetFileName.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]*\\.conf"))) {
        return null
    }
    return assetFileName.removeSuffix(".conf").takeIf { it.isNotBlank() }
}

/**
 * 配置列表缓存。直连通道每条非直连 DNS 查询都要借默认配置的 DNS，
 * 原来每次都把全部配置原文（含私钥）重读重解析一遍，几十个节点时
 * 24 小时保活纯属白耗电。配置只经 VpnConfigStore 增删改（备份恢复
 * 也走导入），变更时失效即可，不必盯文件时间。
 * 加载全程持锁：24 个 DNS 线程同时首查也只解析一遍。
 */
internal class ConfigListCache {
    @Volatile private var entry: Pair<String, List<VpnConfig>>? = null

    fun get(key: String, load: () -> List<VpnConfig>): List<VpnConfig> {
        entry?.takeIf { it.first == key }?.let { return it.second }
        return synchronized(this) {
            entry?.takeIf { it.first == key }?.second
                ?: java.util.Collections.unmodifiableList(load())
                    .also { entry = key to it }
        }
    }

    fun invalidate() {
        synchronized(this) { entry = null }
    }

    /** 只看已缓存的，不触发加载：调用方在主线程时靠它决定要不要异步。 */
    fun peek(key: String): List<VpnConfig>? =
        entry?.takeIf { it.first == key }?.second
}

/**
 * 导入落盘用的安全基名：只剥 .conf/.ovpn 扩展名（可重复剥，
 * 保证结果再喂回 import 不变样），名字里的其它点保留。
 * 原先无条件剥最后一个点：备份恢复先剥一层、import 再剥一层，
 * 「a.b.conf」恢复后变成 a.conf，和已有的 a.conf 撞名覆盖；
 * 改名加序号的「a.b2」同样会被剥回 a，避让等于白避。
 * 开头点也去掉：隐藏文件备份导出不认，一份就拖垮整包导出。
 */
internal fun sanitizeConfigBaseName(displayName: String): String {
    var name = displayName
    while (true) {
        name = when {
            name.endsWith(".conf", ignoreCase = true) -> name.dropLast(5)
            name.endsWith(".ovpn", ignoreCase = true) -> name.dropLast(5)
            else -> break
        }
    }
    return name.replace(Regex("[^\\p{L}\\p{N}._-]"), "_")
        .trimStart('.')
        .ifBlank { "配置" }
}

/** 落盘扩展名只认内容：WireGuard 是 .conf，其余按 OpenVPN .ovpn。 */
internal fun configExtensionForText(text: String): String =
    if (text.contains("[Interface]", ignoreCase = true)) "conf" else "ovpn"

/** 这份配置导入后真正落盘的文件名，避让判定必须按它算。 */
internal fun configFileNameForImport(displayName: String, text: String): String =
    "${sanitizeConfigBaseName(displayName)}.${configExtensionForText(text)}"

/**
 * 给导入挑一个不撞名的基名：按落盘文件名避让 [takenFileNames]
 * （已有文件+同批已写+同批待写都算），撞了加序号。
 * 只看已解析配置名不够：解析不过/超限的残留文件不在列表里，
 * 照样会被同名导入覆盖；扩展名与内容不一致时落盘名也和
 * 原文件名不同，按原名避让同样漏。
 */
internal fun chooseUniqueConfigBaseName(
    displayName: String,
    text: String,
    takenFileNames: Set<String>
): String {
    val base = sanitizeConfigBaseName(displayName)
    val ext = configExtensionForText(text)
    var candidate = base
    var suffix = 2
    while ("$candidate.$ext" in takenFileNames) {
        candidate = "$base${suffix++}"
    }
    return candidate
}

/**
 * 配置存应用私有目录，不进仓库、不进备份明文展示。
 * 导入的原文只落盘，界面只显示解析摘要。
 */
object VpnConfigStore {
    private val cache = ConfigListCache()

    // 配置代次：导入/删除/存账号/换已选都递增。直连通道借默认
    // 配置 DNS 的结果按代次缓存（见 UpstreamChoiceCache），
    // 代次没变就不必每条查询重扫配置列表挑节点。
    private val generationCounter = AtomicLong(0)

    internal fun generation(): Long = generationCounter.get()

    private fun invalidateCache() {
        cache.invalidate()
        generationCounter.incrementAndGet()
    }

    private fun dir(context: Context): File =
        File(context.filesDir, "vpn-configs").apply { mkdirs() }

    fun list(context: Context): List<VpnConfig> {
        ensureBuiltinSeeded(context)
        return cache.get(dir(context).absolutePath) { loadList(context) }
    }

    /**
     * 已缓存的配置列表，没加载过返回 null，绝不触发播种/读盘解析。
     * 一键优化在主线程点下时靠它分流：缓存里有就同步决定，
     * 没有就把首次播种（26 份原子写带 fsync）+解析搬后台，
     * 不冻住点击。缓存只经 list 填充，播种必已尝试过。
     */
    fun cachedList(context: Context): List<VpnConfig>? =
        cache.peek(dir(context).absolutePath)

    private val seedLock = Any()
    @Volatile private var seedAttempted = false

    /**
     * 内置节点（Proton 免费配置，构建时进 assets）首次播种进私有目录，
     * 之后和手导入的配置完全一样：能选、能测速选最快、能删。
     * 只播一次并记戳：用户删掉的内置节点不复活；同名已有配置不覆盖。
     * 包里没带内置配置（构建环境无 private-vpn/）时不记戳，
     * 以后装上带内置的包还能播。原文只经 import 落盘，不进 UI/日志。
     */
    private fun ensureBuiltinSeeded(context: Context) {
        if (seedAttempted) return
        synchronized(seedLock) {
            if (seedAttempted) return
            seedAttempted = true
            val prefs = context.getSharedPreferences(
                "anyfree", Context.MODE_PRIVATE
            )
            if (prefs.getBoolean("builtin_configs_seeded_v1", false)) return
            val assetNames = runCatching {
                context.assets.list("vpn-configs")?.toList().orEmpty()
            }.getOrDefault(emptyList())
                .filter { builtinConfigName(it) != null }
            if (assetNames.isEmpty()) return
            var allOk = true
            for (assetName in assetNames) {
                if (File(dir(context), assetName).isFile) continue
                val text = runCatching {
                    context.assets.open("vpn-configs/$assetName")
                        .use { readConfigTextCapped(it) }
                }.getOrNull()
                if (text == null ||
                    import(context, assetName, text) !is ParseResult.Ok
                ) {
                    allOk = false
                }
            }
            // 全播成才记戳；有失败下个进程再试，已播的靠同名跳过不重复
            if (allOk) {
                prefs.edit()
                    .putBoolean("builtin_configs_seeded_v1", true)
                    .commit()
            }
        }
    }

    private fun loadList(context: Context): List<VpnConfig> =
        dir(context).listFiles()
            ?.filter { it.isFile }
            // 崩溃残留的 .tmp-* 含账号密码：不当配置进节点池，顺手删掉
            ?.filter { file ->
                if (isTmpConfigFile(file.name)) {
                    runCatching { file.delete() }
                    false
                } else {
                    true
                }
            }
            ?.sortedBy { it.name.lowercase() }
            // 超上限的残留文件不读进内存（旧版误导入的大文件），
            // 也不当配置；删配置入口仍可按文件名清掉它
            ?.filter { it.length() <= MAX_CONFIG_BYTES }
            ?.mapNotNull { file ->
                val result = parseVpnConfig(
                    name = file.nameWithoutExtension,
                    fileName = file.name,
                    text = runCatching { file.readText() }.getOrDefault("")
                )
                (result as? ParseResult.Ok)?.config
            }
            .orEmpty()

    fun import(context: Context, displayName: String, text: String): ParseResult {
        val safeName = sanitizeConfigBaseName(displayName)
        val fileName = "$safeName.${configExtensionForText(text)}"
        val result = parseVpnConfig(safeName, fileName, text)
        if (result !is ParseResult.Ok) return result
        // 先写临时文件再换名：同名覆盖导入时写一半断电/被杀，
        // 旧配置还完整可用，不留半份配置把节点弄丢
        val target = File(dir(context), fileName)
        if (!writeTextAtomically(target, text, ".tmp-$fileName")) {
            return ParseResult.Err("保存失败")
        }
        invalidateCache()
        return result
    }

    /**
     * 配置目录里实际存在的文件名（含解析不过/超限的残留）。
     * 避让按它算：只看已解析列表，残留文件会被同名导入覆盖。
     * 只列目录不读内容，不触发整表解析。
     */
    fun existingFileNames(context: Context): Set<String> =
        dir(context).listFiles()
            ?.filter { it.isFile }
            ?.map { it.name }
            ?.toSet()
            .orEmpty()

    /** 粘贴/二维码导入没有文件名：用给定名字，重名自动加序号，不覆盖已有文件。 */
    fun importUnique(context: Context, baseName: String, text: String): ParseResult {
        // 内置节点先播种再避让，免得和还没落盘的内置同名；
        // 原先靠 list() 顺带播种并整表解析，这里只列目录
        ensureBuiltinSeeded(context)
        val name = chooseUniqueConfigBaseName(
            baseName, text, existingFileNames(context)
        )
        return import(context, name, text)
    }

    /**
     * 打开配置原文给内核解析。只取文件名部分，防路径穿越。
     * 调用方读完即关，原文不许进 UI 和日志。
     */
    fun openStream(context: Context, fileName: String): java.io.InputStream? {
        if (isTmpConfigFile(File(fileName).name)) return null
        val file = File(dir(context), File(fileName).name)
        // 超上限的残留不当配置读：列配置早已过滤，这里堵住
        // 绕过列表直读原文的调用方（内核解析/备份），防大文件进内存
        if (!file.isFile || file.length() > MAX_CONFIG_BYTES) return null
        return runCatching { file.inputStream() }.getOrNull()
    }

    /**
     * 给 OpenVPN 配置保存账号密码：写回私有目录里的配置原文，
     * 删配置即删账号，allowBackup 关着不进备份。成功返回 true。
     */
    fun saveCredentials(
        context: Context, fileName: String, username: String, password: String
    ): Boolean {
        val file = File(dir(context), File(fileName).name)
        if (!file.isFile || file.length() > MAX_CONFIG_BYTES) return false
        val updated = embedOpenVpnCredentials(
            runCatching { file.readText() }.getOrNull() ?: return false,
            username, password
        ) ?: return false
        val parsed = parseVpnConfig(file.nameWithoutExtension, file.name, updated)
        if ((parsed as? ParseResult.Ok)?.config?.hasCredentials != true) return false
        // 先写临时文件再换名，写一半断电不毁原配置；换名失败
        // 也不回退截断原文件硬写，宁可报保存失败保住旧配置
        if (!writeTextAtomically(file, updated, ".tmp-${file.name}")) return false
        invalidateCache()
        return true
    }

    fun delete(context: Context, fileName: String): Boolean {
        val name = File(fileName).name
        val target = File(dir(context), name)
        if (!target.delete() && target.exists()) return false
        // 对应临时凭据残留一起删，含账号密码不能留
        File(dir(context), ".tmp-$name").delete()
        // sing-box 配置含主+备胎私钥，删任一配置都粗暴删掉，
        // 引擎下次开启/重载会重新生成
        SingBoxEngine.deleteConfigFile(context)
        invalidateCache()
        synchronized(this) {
            if (selected(context) == fileName) select(context, null)
        }
        return true
    }

    // 已选节点内存缓存：组合里每帧读「已选」只读 volatile，
    // 不再每次进 SharedPreferences 同步锁；点选先更新缓存、
    // commit 排后台（见 PrefsWriter），界面和引擎立刻认新节点
    private val selectedCache = CachedPref<String?>()

    @Synchronized
    fun select(context: Context, fileName: String?) {
        selectedCache.set(fileName)
        val app = context.applicationContext
        PrefsWriter.enqueue("selected_vpn") {
            app.getSharedPreferences("anyfree", Context.MODE_PRIVATE)
                .edit()
                .apply {
                    if (fileName == null) remove("selected_vpn")
                    else putString("selected_vpn", fileName)
                }
                .commit()
        }
        // 默认节点可能跟着变，借 DNS 的缓存按代次失效
        generationCounter.incrementAndGet()
    }

    fun selected(context: Context): String? = selectedCache.get {
        context.getSharedPreferences("anyfree", Context.MODE_PRIVATE)
            .getString("selected_vpn", null)
    }

    /** 当前默认配置（WireGuard 优先，OpenVPN 备胎）。 */
    fun defaultConfig(context: Context): VpnConfig? =
        defaultVpnConfig(list(context), selected(context))

    /**
     * 导入后要不要设为已选：导入 WireGuard 就选它；
     * 导入 OpenVPN 且已有 WireGuard 时不抢默认，只当备胎存着。
     */
    fun selectOnImport(context: Context, config: VpnConfig) {
        if (config.protocol == VpnProtocol.WIREGUARD ||
            list(context).none { it.protocol == VpnProtocol.WIREGUARD }
        ) {
            select(context, config.fileName)
        }
    }
}
