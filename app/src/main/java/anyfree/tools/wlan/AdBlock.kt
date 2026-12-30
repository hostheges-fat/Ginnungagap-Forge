package anyfree.tools.wlan

import android.content.Context
import anyfree.tools.core.DomainIndex
import anyfree.tools.core.FilterEngine
import anyfree.tools.core.normalizeHostName
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * 广告拦截规则：assets/adblock-domains-*.txt + adblock-allow.txt + cn-platform-rules.txt
 * 合并来源（均为 GPL-3.0，2026-12-27）：
 * HaGeZi Multi PRO++、HaGeZi TIF Medium、OISD Big、AdGuard DNS filter（含其例外白名单）。
 * cn-platform-rules 是内地平台一一核对的补充（淘宝/拼多多/酷安/易校园/地图等）：
 * 其中整域规则进 DNS 拦截层，证书固定的 App 也生效；带路径的只进 HTTPS 过滤。
 * 冲突时更具体的赢：@@amap.com 放行地图，但 optimus-ads.amap.com 仍拦；
 * images.pinduoduo.com 在 66 万表里被误杀，靠 cn 例外放行商品图。
 * 全开模式用同一张表编译的 rulesets/adblock.srs（sing-box 二进制规则集，
 * scripts/build-adblock-ruleset.py 生成，挖洞名单 adblock-allow-singbox.txt
 * 与它一起生成）：改域名表或例外后必须重跑脚本，两个产物一起换。
 *
 * 加载失败不许静默：原先任一 asset 读不到就当空表、还永久缓存，
 * 直连/HTTPS 拦截悄悄失效，界面照样报「运行中」；例外表读不到更糟，
 * 拦截照拦但支付/图源例外没了，直接误杀。现在统一快照加载并记健康状态：
 * 例外不完整或大表为空时内置拦截停用（用户自己定的规则照常），
 * 大表缺一片时用剩下的继续拦；没加载全的每分钟后台重试一次，
 * 连接页广告拦截状态位如实报「规则没加载/规则不完整」。
 */
enum class AdBlockHealth { LOADING, OK, PARTIAL, FAILED }

data class AdBlockSources(
    val bigShardsOk: Int,
    val bigCount: Int,
    val allowOk: Boolean,
    val cnOk: Boolean,
    val cnBlockCount: Int,
    val extraOk: Boolean = true
)

/** 健康判定纯逻辑：例外（allow+cn 例外）不全或大表为空=不能拦；缺片=能拦但不全。 */
fun assessAdBlock(s: AdBlockSources): AdBlockHealth = when {
    !s.allowOk || !s.cnOk || s.bigCount == 0 -> AdBlockHealth.FAILED
    s.bigShardsOk < 4 || s.cnBlockCount == 0 || !s.extraOk -> AdBlockHealth.PARTIAL
    else -> AdBlockHealth.OK
}

fun adBlockBuiltinUsable(health: AdBlockHealth): Boolean =
    health == AdBlockHealth.OK || health == AdBlockHealth.PARTIAL

/** 没加载全才重试，间隔内不反复读 13MB；时钟回拨也重试，不锁死。 */
fun adBlockRetryDue(health: AdBlockHealth, lastAttemptMs: Long, nowMs: Long): Boolean =
    (health == AdBlockHealth.FAILED || health == AdBlockHealth.PARTIAL) &&
        (nowMs < lastAttemptMs || nowMs - lastAttemptMs >= 60_000L)

/** 界面状态词：正常不占地方，坏了才说。 */
fun adBlockStatusLabel(health: AdBlockHealth): String? = when (health) {
    AdBlockHealth.FAILED -> "规则没加载"
    AdBlockHealth.PARTIAL -> "规则不完整"
    else -> null
}

/**
 * 广告拦截二级页状态。ruleCount 为 -1 表示大表还没加载：
 * 全开走 sing-box 规则集、直连没开时，这张 13MB 表根本用不上，
 * 不能为了显示一个数字就把它读进内存常驻，更不能因此把
 * 「运行中/未开启」写成「加载中」。只有直连正在开启、
 * 表马上要真用时才报加载中。纯函数。
 */
fun adBlockDetailStatus(
    adBlock: Boolean,
    sbRunning: Boolean,
    health: AdBlockHealth,
    ruleCount: Int,
    blockLabel: String,
    engineRunning: Boolean,
    engineStarting: Boolean
): String = when {
    !adBlock -> "已关闭"
    // 全开走 sing-box 规则集，不拿直连表的状态吓人；
    // 直连/HTTPS 靠这张表，坏了必须说出来，不能报运行中
    !sbRunning && adBlockStatusLabel(health) != null ->
        adBlockStatusLabel(health)!!
    blockLabel.isNotEmpty() -> blockLabel
    engineRunning || sbRunning -> "运行中"
    ruleCount < 0 && engineStarting -> "加载中"
    else -> "未开启"
}

/**
 * 首次加载预热门：没加载过且没人在预热才许起线程，加载完/失败都
 * 放行下一次（失败下次开启再试，不把一次失败烘死）。纯逻辑可单测。
 */
internal class PrewarmGate {
    private val inFlight = AtomicBoolean(false)

    fun tryBegin(loaded: Boolean): Boolean =
        !loaded && inFlight.compareAndSet(false, true)

    fun finish() {
        inFlight.set(false)
    }
}

object AdBlock {
    private class Snapshot(
        val big: DomainIndex,
        val cn: DomainIndex,
        val exact: Set<String>,
        val allowed: DomainIndex,
        val count: Int,
        val health: AdBlockHealth,
        val attemptedAtMs: Long
    )

    @Volatile private var snapshot: Snapshot? = null
    private val reloading = AtomicBoolean(false)
    private val prewarmGate = PrewarmGate()
    private val _health = MutableStateFlow(AdBlockHealth.LOADING)
    val health: StateFlow<AdBlockHealth> = _health

    /** 读一个 asset 的非注释行；读不到返回 null，与「读到了但为空」分开。 */
    private fun loadAsset(context: Context, name: String): List<String>? =
        runCatching {
            context.assets.open(name).bufferedReader().useLines { lines ->
                lines.map { it.trim().lowercase() }
                    .filter { it.isNotEmpty() && !it.startsWith("#") }
                    .toList()
            }
        }.getOrNull()

    /**
     * 66 万表逐行流式读：文件本身已排序，DomainIndex.fromLines 直接打包成
     * 字节块，不生成 66 万个 String 也不重排，加载快、常驻内存小。
     * 哪一片打不开/读一半坏了就跳过那一片并记数，不拖垮整表。
     */
    private fun loadBig(context: Context): Pair<DomainIndex, Int> {
        var shardsOk = 0
        val lines = sequence {
            for (i in 0..3) {
                val reader = runCatching {
                    context.assets.open("adblock-domains-0$i.txt").bufferedReader()
                }.getOrNull() ?: continue
                var complete = true
                try {
                    while (true) {
                        val line = try {
                            reader.readLine()
                        } catch (e: Exception) {
                            complete = false
                            null
                        } ?: break
                        val s = line.trim()
                        if (s.isNotEmpty() && !s.startsWith("#")) yield(s)
                    }
                } finally {
                    runCatching { reader.close() }
                }
                if (complete) shardsOk++
            }
        }
        return DomainIndex.fromLines(lines) to shardsOk
    }

    private fun load(context: Context): Snapshot {
        val (big, shardsOk) = loadBig(context)
        val allowList = loadAsset(context, "adblock-allow.txt")
        val extra = loadAsset(context, "adblock-extra.txt").orEmpty()
        val media = loadAsset(context, "ad-media.txt").orEmpty()
        val exact = (extra + media).toSet()
        // cn 只读一次：整域拦截和例外同源，不能一边读到一边没读到
        val cnRules = runCatching {
            context.assets.open("cn-platform-rules.txt").bufferedReader().readLines()
                .mapNotNull { FilterEngine.parse(it) }
                .filter { it.pathPrefix == null }
        }.getOrNull()
        val cnBlock = cnRules?.filter { !it.exception }?.map { it.host } ?: emptyList()
        val cnAllow = cnRules?.filter { it.exception }?.map { it.host } ?: emptyList()
        val health = assessAdBlock(
            AdBlockSources(
                bigShardsOk = shardsOk,
                bigCount = big.size,
                allowOk = !allowList.isNullOrEmpty(),
                // cn 例外一条都没有说明文件坏了/截断了，例外不完整
                cnOk = cnRules != null && cnAllow.isNotEmpty(),
                cnBlockCount = cnBlock.size,
                extraOk = extra.isNotEmpty() && media.isNotEmpty()
            )
        )
        // 条数如实：cn 里已在大表中的不重复计数
        val count = big.size + (cnBlock + exact).distinct().count { !big.containsExact(it) }
        return Snapshot(
            big = big,
            cn = DomainIndex(cnBlock),
            exact = exact,
            allowed = DomainIndex((allowList ?: emptyList()) + cnAllow),
            count = count,
            health = health,
            attemptedAtMs = System.currentTimeMillis()
        )
    }

    /**
     * 拿快照：第一次同步加载（调用方本就在 IO/处理线程）；之后没加载全的
     * 到点后台重试，当前查询先用旧快照，不堵 DNS 处理线程等读表。
     */
    private fun snapshot(context: Context): Snapshot {
        snapshot?.let { current ->
            if (adBlockRetryDue(current.health, current.attemptedAtMs, System.currentTimeMillis()) &&
                reloading.compareAndSet(false, true)
            ) {
                val app = context.applicationContext
                Thread({
                    try {
                        synchronized(this) { reloadLocked(app) }
                    } finally {
                        reloading.set(false)
                    }
                }, "adblock-reload").apply { isDaemon = true }.start()
            }
            return current
        }
        return synchronized(this) {
            snapshot ?: load(context.applicationContext).also {
                snapshot = it
                _health.value = it.health
            }
        }
    }

    /** 已持锁时重试：别人刚重试完就别再读一遍；结果更差就留旧的。 */
    private fun reloadLocked(context: Context) {
        val current = snapshot
        if (current != null &&
            !adBlockRetryDue(current.health, current.attemptedAtMs, System.currentTimeMillis())
        ) return
        val fresh = load(context)
        // ordinal 越小越健康（OK<PARTIAL<FAILED，LOADING 不进快照）
        snapshot = if (current == null || fresh.health.ordinal <= current.health.ordinal) {
            fresh
        } else {
            Snapshot(
                current.big, current.cn, current.exact, current.allowed, current.count,
                current.health, fresh.attemptedAtMs
            )
        }
        _health.value = snapshot!!.health
    }

    fun ruleCount(context: Context): Int = snapshot(context).count

    /**
     * 通道开启时后台预热大表：原先只有 MITM 代理预热，直连通道
     * 首启第一批 DNS 查询全堵在同步加载 13MB/66 万条上，24 个
     * 处理线程排在同一把锁后，冷启动解析先卡一截。开启动作一
     * 发出就后台加载，与建 TUN、系统切 DNS 并行；已加载/正在
     * 预热直接返回，不重复起线程。加载失败不抛，健康状态照常
     * 由 snapshot 记，查询路径该怎么报还怎么报。
     */
    fun prewarmAsync(context: Context) {
        if (!prewarmGate.tryBegin(snapshot != null)) return
        val app = context.applicationContext
        Thread({
            try {
                runCatching { snapshot(app) }
            } finally {
                prewarmGate.finish()
            }
        }, "adblock-prewarm").apply { isDaemon = true }.start()
    }

    /** 已加载才给条数，没加载返回 null，绝不为显示数字触发加载。 */
    fun loadedRuleCount(): Int? = snapshot?.count

    /**
     * 用户自己定的规则优先于内置表，也不受拦截总开关管（点了拦截就是要拦）。
     * 内置表：更具体的命中赢；同等具体时放行赢（支付/图源优先）。
     * 内置表没加载全（例外不全）时不拦，宁可漏广告不误杀支付/图源。
     */
    fun isBlocked(context: Context, host: String, builtinEnabled: Boolean = true): Boolean {
        val h = normalizeHostName(host)
        if (h.isEmpty()) return false
        when (UserRules.decision(context, h)) {
            UserRuleAction.BLOCK -> return true
            UserRuleAction.ALLOW -> return false
            null -> Unit
        }
        if (!builtinEnabled) return false
        val s = snapshot(context)
        if (!adBlockBuiltinUsable(s.health)) return false
        if (h in s.exact && s.allowed.longestMatch(h) == 0) return true
        val blockLen = maxOf(s.big.longestMatch(h), s.cn.longestMatch(h))
        if (blockLen == 0) return false
        return blockLen > s.allowed.longestMatch(h)
    }

    /**
     * 查询名被明确放行（用户点了放行，或内置例外整条命中如商品图源）：
     * 这时它的 CNAME 指向哪都按放行走，不然放行点了也白点。
     * 父域名例外（@@amap.com 一类）不算明确放行它下面的每个子域，
     * 子域 CNAME 到广告域照样要拦。内置表没加载全时只认用户放行。
     */
    fun isExplicitlyAllowed(context: Context, host: String, builtinEnabled: Boolean = true): Boolean {
        val h = normalizeHostName(host)
        if (h.isEmpty()) return false
        if (UserRules.decision(context, h) == UserRuleAction.ALLOW) return true
        if (!builtinEnabled) return false
        val s = snapshot(context)
        return adBlockBuiltinUsable(s.health) && s.allowed.containsExact(h)
    }

    /**
     * 改道 cloaking：应答链（CNAME/SVCB）上第一个被拦的名字，没有返回 null。
     * 查询名本身已在调用方查过，这里跳过它；链上中间跳和最终目标
     * 只要命中拦截表（或用户自己定的拦截），整条查询按拦截处理。
     */
    fun cloakedTarget(
        context: Context,
        queryHost: String,
        chain: List<String>,
        builtinEnabled: Boolean = true
    ): String? {
        // 绝大多数应答链上只有查询名自己（普通 A/AAAA 记录）：
        // 没有别的名字可查就直接放行，不白查一遍用户规则和
        // 例外表，更不为它触发大表加载。每条应答都走这里。
        if (!hasCloakCandidate(queryHost, chain)) return null
        return cloakTarget(
            queryHost, chain,
            queryAllowed = isExplicitlyAllowed(context, queryHost, builtinEnabled)
        ) { isBlocked(context, it, builtinEnabled) }
    }
}

/** 链上有没有查询名之外的名字可查。纯函数。 */
fun hasCloakCandidate(queryHost: String, chain: List<String>): Boolean {
    val q = normalizeHostName(queryHost)
    return chain.any { name ->
        val n = normalizeHostName(name)
        n.isNotEmpty() && n != q
    }
}

/** cloaking 判定纯逻辑，方便单测：放行的查询名不查链，其余逐个查。 */
fun cloakTarget(
    queryHost: String,
    chain: List<String>,
    queryAllowed: Boolean,
    isBlocked: (String) -> Boolean
): String? {
    if (queryAllowed) return null
    val q = normalizeHostName(queryHost)
    for (name in chain) {
        val n = normalizeHostName(name)
        if (n.isNotEmpty() && n != q && isBlocked(n)) return n
    }
    return null
}
