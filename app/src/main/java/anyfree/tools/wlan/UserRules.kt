package anyfree.tools.wlan

import android.content.Context
import anyfree.tools.core.normalizeHostName
import java.io.File

enum class UserRuleAction { ALLOW, BLOCK }

data class UserRule(val host: String, val action: UserRuleAction)

/**
 * 用户自己定的放行/拦截，优先级高于内置规则：误杀了点放行，漏网了点拦截。
 * 存私有目录 user-rules.txt，一行一条：+域名 放行，-域名 拦截。
 * 规则对该域名及其子域名生效；冲突时更具体的赢（放行父域、拦截子域可以并存）。
 * 只认域名不认 IP：IP 连接没有域名可匹配，硬拦会误伤同 IP 的其它站。
 */
fun normalizeUserHost(raw: String): String? {
    // 手填时常整条网址粘进来：剥掉协议/账号/端口/路径和 *. 前缀，只留域名
    var s = raw.trim().lowercase()
    if ("://" in s) s = s.substringAfter("://")
    s = s.substringBefore('/').substringBefore('?').substringBefore('#')
    if ('@' in s) s = s.substringAfterLast('@')
    s = s.substringBefore(':').removePrefix("*.")
    // 中文域名转 punycode，和 DNS 里问到的样子对齐
    val host = runCatching { java.net.IDN.toASCII(s) }.getOrNull()
        ?.trimEnd('.') ?: return null
    if (host.length !in 4..253 || !host.contains('.')) return null
    val labels = host.split('.')
    if (labels.any { it.isEmpty() || it.length > 63 || it.startsWith('-') || it.endsWith('-') }) {
        return null
    }
    if (labels.any { label -> label.any { !it.isLetterOrDigit() && it != '-' } }) return null
    // 纯数字 TLD 是 IP 或坏域名，不收
    if (labels.last().all { it.isDigit() }) return null
    return host
}

/**
 * 规则索引：判定在 DNS 热路径上每条查询都走，原先逐条扫全部规则，
 * 备份恢复进上万条后每条查询都跟着慢。改按域名建表、判定从完整
 * 域名逐级往父域查，第一个命中的就是最具体的，语义与逐条扫一致
 * （同域名重复时先定的算数，与 parseUserRules 的去重口径相同）。
 */
internal class UserRuleIndex(rules: List<UserRule>) {
    private val byHost = HashMap<String, UserRule>(rules.size * 2 + 1).apply {
        for (rule in rules) putIfAbsent(rule.host, rule)
    }

    fun decision(host: String): UserRuleAction? = match(host)?.action

    fun match(host: String): UserRule? {
        // 没定过规则是常态：每条查询都来问一遍，空表直接退，
        // 不规范化、不逐级截后缀白忙
        if (byHost.isEmpty()) return null
        var h = normalizeHostName(host)
        while (h.isNotEmpty()) {
            byHost[h]?.let { return it }
            val dot = h.indexOf('.')
            if (dot < 0) return null
            h = h.substring(dot + 1)
        }
        return null
    }
}

fun userRuleDecision(rules: List<UserRule>, host: String): UserRuleAction? =
    UserRuleIndex(rules).decision(host)

/**
 * 批量合并（备份恢复）：incoming 按域名覆盖 existing，同批重复
 * 后定的算数（与逐条 set 的结果一致）。纯函数，写盘在调用方一次完成。
 */
internal fun mergeUserRules(
    existing: List<UserRule>,
    incoming: List<UserRule>
): List<UserRule> {
    if (incoming.isEmpty()) return existing
    val byHost = LinkedHashMap<String, UserRuleAction>()
    for (rule in existing) byHost.putIfAbsent(rule.host, rule.action)
    for (rule in incoming) byHost[rule.host] = rule.action
    return byHost.map { (host, action) -> UserRule(host, action) }
}

fun parseUserRules(text: String): List<UserRule> =
    text.lineSequence().mapNotNull { line ->
        val s = line.trim()
        if (s.length < 2) return@mapNotNull null
        val action = when (s[0]) {
            '+' -> UserRuleAction.ALLOW
            '-' -> UserRuleAction.BLOCK
            else -> return@mapNotNull null
        }
        normalizeUserHost(s.substring(1))?.let { UserRule(it, action) }
    }.distinctBy { it.host }.toList()

/** 连接页「我的规则」一行摘要，没定的不占地方。 */
fun userRulesSummary(rules: List<UserRule>): String {
    val allow = rules.count { it.action == UserRuleAction.ALLOW }
    val block = rules.size - allow
    return listOfNotNull(
        if (allow > 0) "放行 $allow" else null,
        if (block > 0) "拦截 $block" else null
    ).joinToString(" · ").ifEmpty { "无" }
}

fun serializeUserRules(rules: List<UserRule>): String =
    rules.sortedBy { it.host }.joinToString("\n") {
        (if (it.action == UserRuleAction.ALLOW) "+" else "-") + it.host
    }

object UserRules {
    private const val FILE = "user-rules.txt"

    // 列表与索引同生共死，一起换，避免判定读到新列表配旧索引
    private class Snapshot(val rules: List<UserRule>) {
        val index = UserRuleIndex(rules)
    }

    @Volatile private var cache: Snapshot? = null
    private val prewarmGate = PrewarmGate()

    private fun snapshot(context: Context): Snapshot = cache ?: synchronized(this) {
        cache ?: Snapshot(
            runCatching {
                parseUserRules(File(context.filesDir, FILE).readText())
            }.getOrDefault(emptyList())
        ).also { cache = it }
    }

    fun all(context: Context): List<UserRule> = snapshot(context).rules

    internal fun cachedMatch(host: String): UserRule? = cache?.index?.match(host)

    /**
     * 通道开启时后台预热：我的规则判定排在每条 DNS 查询最前面，
     * 备份恢复进上万条后首次读盘解析全压在第一批查询上（还持锁，
     * 其余查询一起等）。用户规则不受拦截总开关管，关着内置拦截
     * 也要预热。已加载/正在预热直接返回。
     */
    fun prewarmAsync(context: Context) {
        if (!prewarmGate.tryBegin(cache != null)) return
        val app = context.applicationContext
        Thread({
            try {
                runCatching { snapshot(app) }
            } finally {
                prewarmGate.finish()
            }
        }, "user-rules-prewarm").apply { isDaemon = true }.start()
    }

    fun decision(context: Context, host: String): UserRuleAction? =
        snapshot(context).index.decision(host)

    fun allowDomains(context: Context): List<String> =
        all(context).filter { it.action == UserRuleAction.ALLOW }.map { it.host }

    fun blockDomains(context: Context): List<String> =
        all(context).filter { it.action == UserRuleAction.BLOCK }.map { it.host }

    /** action 为 null 表示删掉这条。返回 false 表示域名不合规或写盘失败。 */
    fun set(context: Context, rawHost: String, action: UserRuleAction?): Boolean {
        val host = normalizeUserHost(rawHost) ?: return false
        synchronized(this) {
            val next = all(context).filter { it.host != host } +
                listOfNotNull(action?.let { UserRule(host, it) })
            // 原子写：失败不留 .tmp 残留、不毁旧规则，缓存也不更新
            val ok = writeTextAtomically(
                File(context.filesDir, FILE), serializeUserRules(next)
            )
            if (ok) {
                cache = Snapshot(next)
                RootBlock.refresh(context.applicationContext)
            }
            return ok
        }
    }

    /**
     * 批量合并（备份恢复）：整批只写一次盘。原先逐条 set，每条都把
     * 整个规则文件重写一遍，恢复上万条就是上万次写盘、越写越大。
     * 返回实际生效的条数（同域名重复只算一条），写盘失败返回 0、
     * 旧规则原样保留。
     */
    fun mergeAll(context: Context, incoming: List<UserRule>): Int {
        val valid = incoming.mapNotNull { rule ->
            normalizeUserHost(rule.host)?.let { UserRule(it, rule.action) }
        }
        if (valid.isEmpty()) return 0
        synchronized(this) {
            val next = mergeUserRules(all(context), valid)
            val ok = writeTextAtomically(
                File(context.filesDir, FILE), serializeUserRules(next)
            )
            if (!ok) return 0
            cache = Snapshot(next)
            RootBlock.refresh(context.applicationContext)
            return valid.distinctBy { it.host }.size
        }
    }
}
