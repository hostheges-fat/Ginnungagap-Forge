package anyfree.tools.wlan

import android.content.Context
import anyfree.tools.core.FilterEngine
import anyfree.tools.core.SingBoxConfig
import anyfree.tools.core.SingBoxOptions
import anyfree.tools.core.OpenVpnParse
import anyfree.tools.core.parseOpenVpnParams
import anyfree.tools.core.parseWgParams
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * 启停代次：start 领新代次，stop 递增作废。启动流程每步耗时后
 * 校验代次，变了就放弃——重载中点停止，流程不能自己把通道重开。
 * isStopKilled 区分「被 stop 杀的」和「被更新的 start 取代的」：
 * 前者要清理收尾，后者什么都不碰，新启动自己管。
 */
internal class GenerationGate {
    private val value = AtomicLong(0)

    @Volatile
    private var stoppedAt = 0L

    fun next(): Long = value.incrementAndGet()

    fun nextIfCurrent(expected: Long): Long? =
        if (value.compareAndSet(expected, expected + 1)) expected + 1 else null

    fun invalidate(): Long {
        val current = value.incrementAndGet()
        stoppedAt = current
        return current
    }

    fun invalidateIfCurrent(expected: Long): Long? {
        val current = nextIfCurrent(expected) ?: return null
        stoppedAt = current
        return current
    }

    fun current(): Long = value.get()

    fun isCurrent(gen: Long): Boolean = value.get() == gen

    /** gen 是被 stop 作废且之后没人重新启动：清理归这次收尾。 */
    fun isStopKilled(gen: Long): Boolean =
        gen < stoppedAt && value.get() == stoppedAt
}

/** 生成的 sing-box 配置大小上限：域名名单+节点池都在内，4MB 已极宽裕。 */
internal const val MAX_SINGBOX_CONFIG_BYTES = 4 * 1024 * 1024

/**
 * 原子写文本：先写同目录临时文件再换名。原 writeText 先截断旧文件
 * 再写，写一半被杀/断电只剩半份；重载时服务层并发读还会读到撕裂
 * 内容误判校验失败。换名后读者要么看到完整旧版、要么完整新版。
 * 失败删临时文件（可能含私钥）并返回 false，旧文件原样保留。
 * 同一目标的并发写由调用方串行（configFileLock）。
 */
internal fun writeTextAtomically(
    target: File, text: String, tmpName: String = ".${target.name}.tmp"
): Boolean = writeBytesAtomically(target, text.toByteArray(Charsets.UTF_8), tmpName)

/**
 * 同上，字节版。tmpName 给有既有临时文件识别约定的目录用
 * （vpn-configs 的 .tmp-* 残留清理/备份排除都认这个前缀）。
 * 换名失败绝不回退成直接截断旧文件写：那正是要防的撕裂写，
 * 宁可这次保存失败、旧文件原样，也不能写一半被杀把旧的也毁了。
 *
 * 只换名不落盘防不了断电：数据还在页缓存、换名先落盘时，
 * 重启后新文件可能是空的或半份，旧版也已被顶掉。所以换名前
 * 先把临时文件 fsync 到盘，换名后再 fsync 父目录把换名本身
 * 落盘。这些写都是低频的（配置/规则/证书/规则集），多等一次
 * 落盘换断电不丢。目录 fsync 失败只算尽力：文件已换上，
 * 报失败会让调用方以为没存上、缓存与磁盘不一致。
 */
internal fun writeBytesAtomically(
    target: File, bytes: ByteArray, tmpName: String = ".${target.name}.tmp"
): Boolean {
    val tmp = File(target.parentFile, tmpName)
    return try {
        FileOutputStream(tmp).use { out ->
            out.write(bytes)
            out.flush()
            out.fd.sync()
        }
        Files.move(
            tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING
        )
        target.parentFile?.let { syncDirBestEffort(it) }
        true
    } catch (_: Exception) {
        runCatching { tmp.delete() }
        false
    }
}

/** 把目录项（换名结果）落盘；失败不算数，文件本身已经换上。 */
internal fun syncDirBestEffort(dir: File) {
    runCatching {
        FileChannel.open(dir.toPath(), StandardOpenOption.READ)
            .use { it.force(true) }
    }
}

/**
 * sing-box 全开引擎：内地直连 + 国际 VPN（WireGuard/OpenVPN）+ 全地域拦截，一个开关。
 *
 * 内核是 libbox.aar（singbox-android/libbox 1.14.10，sing-box GPL-3.0-or-later，
 * 个人自用；公开分发 APK 要按 GPL 给对应源码）。AAR 不进仓库，
 * scripts/fetch-libbox.sh 按固定版本+校验和下载。
 *
 * 配置含私钥，只写私有目录 files/sing-box/config.json，不进日志/UI/仓库。
 * 安卓只能开一个 VPN：开全开先关本地通道和 WireGuard 单独引擎。
 */
object SingBoxEngine {

    /** 启停代次：stop 递增，启动/重载流程每步校验，关了不自己重开。 */
    private val generation = SplitRequests()
    internal val filter = generation.filter
    internal val nodeChange = generation.nodeChange

    internal fun canFallBack(gen: Long) = generation.canFallBack(gen)

    internal fun currentGeneration(): Long = generation.current()

    internal fun isCurrentGeneration(gen: Long): Boolean =
        generation.isCurrent(gen)

    internal fun isStopKilledGeneration(gen: Long): Boolean =
        generation.isStopKilled(gen)

    /** 服务层收到停止类事件（通知关闭/被顶掉/内核要求停）时作废在途启动。 */
    internal fun invalidateGeneration(): Long = synchronized(generation) {
        staged = null
        requireNotNull(generation.invalidate())
    }

    internal fun invalidateOwnedGeneration(owner: Long): Long? = synchronized(generation) {
        generation.invalidate(owner)?.also { staged = null }
    }

    internal fun bindService(gen: Long) = generation.bind(gen)

    internal fun beginApply(gen: Long) = generation.applying(gen)

    internal fun finishApply(context: Context, gen: Long) {
        generation.finish(gen)?.let { enqueue(context.applicationContext, it) }
    }

    internal fun reloadFromService(context: Context, owner: Long) {
        val gen = generation.idleOwner(owner) ?: return
        reloadIfRunning(context, gen)
    }

    /** config.json 写入与删除互斥，防 stop 删完启动流程又把私钥写回来。 */
    private val configFileLock = Any()

    /**
     * 启动/重载的准备工作（读池子配置、提规则集、生成配置、原子写盘
     * 带 fsync）全在这条线程上串行做。原先在调用方线程同步做：
     * 一键优化/拦截开关/定规则这些界面入口点下去，主线程先冻住
     * 做完准备才有反馈，首次开启还要提 5.4MB 规则集。WireGuard
     * 引擎早就是异步+立即报开启中，全开与它同口径。
     */
    private val startExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "anyfree-singbox-start").apply { isDaemon = true }
    }

    private fun configFile(context: Context): File =
        File(context.filesDir, "sing-box/config.json")

    /** 原子写的临时文件同样含私钥，删除时一并清。 */
    private fun deleteConfigFiles(context: Context) {
        runCatching { configFile(context).delete() }
        runCatching { File(context.filesDir, "sing-box/.config.json.tmp").delete() }
    }

    /** 含主+备胎私钥的配置：停引擎/失败就删，不留残留。 */
    internal fun deleteConfigFile(context: Context) {
        synchronized(configFileLock) { deleteConfigFiles(context) }
    }

    /**
     * 代次仍是 gen 才删：关闭收尾时若已有新启动写了新配置，
     * 不能把新配置删掉。
     */
    internal fun deleteConfigFileIfGeneration(context: Context, gen: Long) {
        synchronized(configFileLock) {
            if (generation.isCurrent(gen)) deleteConfigFiles(context)
        }
    }

    /** gen 被 stop 作废且没人重新启动时删残留配置；有新启动则不碰它的。 */
    internal fun deleteConfigFileIfStopKilled(context: Context, gen: Long) {
        synchronized(configFileLock) {
            if (generation.isStopKilled(gen)) deleteConfigFiles(context)
        }
    }

    private var staged: Prepared? = null

    private val _status = MutableStateFlow(EngineStatus.STOPPED)
    val status: StateFlow<EngineStatus> = _status.asStateFlow()

    private val _runningName = MutableStateFlow("")
    val runningName: StateFlow<String> = _runningName.asStateFlow()

    /** 本次全开的累计流量，状态订阅没回来之前是 null，界面不显示。 */
    private val _traffic = MutableStateFlow<EngineTraffic?>(null)
    val traffic: StateFlow<EngineTraffic?> = _traffic.asStateFlow()

    internal fun setTraffic(traffic: EngineTraffic?) {
        _traffic.value = traffic
    }

    @Volatile
    var lastError: String = ""
        private set

    /** 正在跑的节点池（主节点+备胎）文件名；删配置时靠它判断要不要重载。 */
    @Volatile
    var poolFileNames: Set<String> = emptySet()
        private set

    /** 池子顺序（0=主节点）：内核报 wg-N 时靠它换回配置名。 */
    @Volatile
    private var poolOrdered: List<VpnConfig> = emptyList()

    internal val exitGroup: String get() = poolOrdered.let { pool ->
        when {
            pool.size > 1 -> "vpn-auto"
            pool.singleOrNull()?.protocol == VpnProtocol.WIREGUARD -> "wg-out"
            pool.singleOrNull()?.protocol == VpnProtocol.OPENVPN -> "ovpn-out"
            else -> ""
        }
    }

    private val _exit = MutableStateFlow(SplitExit())
    internal val exit = _exit.asStateFlow()
    private val _wakeReport = MutableStateFlow<WakeReport?>(null)
    internal val wakeReport = _wakeReport.asStateFlow()

    internal fun reportWake(gen: Long, report: WakeReport) = synchronized(generation) {
        if (generation.isCurrent(gen) && _status.value == EngineStatus.RUNNING) _wakeReport.value = report
    }

    @Volatile
    private var activeIndex: Int? = null

    /** 主节点文件名；界面判断「正在跑的是不是这个配置」用它，不比显示名。 */
    val primaryFileName: String?
        get() = generation.running()?.fileName

    private fun refreshRunningName() {
        _runningName.value =
            poolDisplayName(poolOrdered.map { it.name }, activeIndex)
    }

    private fun clearPool() {
        _wakeReport.value = null
        poolFileNames = emptySet()
        poolOrdered = emptyList()
        activeIndex = null
        _exit.value = SplitExit()
    }

    internal fun setExit(phase: ExitPhase, decision: ExitDecision? = null, webReply: Boolean = false,
        retry: ExitRetry? = null): Boolean = synchronized(generation) {
        if (_status.value != EngineStatus.RUNNING || generation.running() == null || poolOrdered.isEmpty()) return false
        val index = decision?.active
        val active = index?.let { poolOrdered.getOrNull(it)?.fileName }
        if ((phase == ExitPhase.VERIFIED) != (active != null)) return false
        val delays = decision?.replies.orEmpty().mapNotNull { (slot, delay) ->
            poolOrdered.getOrNull(slot)?.fileName?.let { it to delay }
        }.toMap()
        val changed = activeIndex != index || phase != _exit.value.phase
        activeIndex = index
        _exit.value = SplitExit(phase, delays, active, active != null && webReply, retry)
        if (changed) refreshRunningName()
        changed
    }

    internal fun setStopped(gen: Long) = synchronized(generation) {
        if (!generation.isCurrent(gen)) return@synchronized
        lastError = ""
        cancelPreferredWatchdog()
        staged = null
        _runningName.value = ""
        _traffic.value = null
        clearPool()
        _status.value = EngineStatus.STOPPED
    }

    internal fun setRunning(gen: Long): Boolean = synchronized(generation) {
        val prepared = staged ?: return false
        if (!generation.accept(gen, prepared.adBlock, prepared.limitedFilter)) return false
        _wakeReport.value = null
        staged = null
        lastError = ""
        poolOrdered = prepared.pool
        poolFileNames = prepared.pool.map { it.fileName }.toSet()
        activeIndex = null
        _exit.value = SplitExit()
        _runningName.value = prepared.displayName
        _traffic.value = null
        appliedPreferredHosts = prepared.preferredHosts
        appliedLanDns = prepared.lanDns
        _status.value = EngineStatus.RUNNING
        true
    }

    internal fun setFailed(gen: Long, error: String): Boolean = synchronized(generation) {
        if (!generation.fail(gen)) return false
        staged = null
        lastError = error
        _runningName.value = ""
        _traffic.value = null
        clearPool()
        cancelPreferredWatchdog()
        _status.value = if (generation.target() != null) EngineStatus.STARTING else EngineStatus.FAILED
        true
    }

    internal fun onReloadRejected(gen: Long, error: String): Boolean = synchronized(generation) {
        if (!generation.reject(gen)) return false
        staged = null
        lastError = error
        _status.value = EngineStatus.RUNNING
        true
    }

    /** 已下发进 sing-box 配置的 Watt 优选表；测完变化才补载。 */
    @Volatile
    private var appliedPreferredHosts: Map<String, String> = emptyMap()

    /** 已下发进配置的路由器 DNS；切网后变了必须重载，旧网地址不能沿用。 */
    @Volatile
    private var appliedLanDns: String = ""

    // 优选 IP 烘进配置后不会自己过期：30 分钟查一次还连不连得上，
    // 活着绝不重载（重载断连接），真死了才重测+重载换掉/撤掉。
    private val watchdogExecutor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "watt-watchdog").apply { isDaemon = true }
    }
    @Volatile
    private var watchdogFuture: ScheduledFuture<*>? = null

    private fun cancelPreferredWatchdog() {
        watchdogFuture?.cancel(false)
        watchdogFuture = null
    }

    private fun schedulePreferredWatchdog(context: Context, gen: Long) {
        cancelPreferredWatchdog()
        if (!EnginePrefs.preferDirectSites(context)) return
        val appContext = context.applicationContext
        watchdogFuture = watchdogExecutor.scheduleWithFixedDelay({
            runCatching {
                if (!generation.isCurrent(gen)) return@runCatching
                if (_status.value != EngineStatus.RUNNING) return@runCatching
                val applied = appliedPreferredHosts
                if (applied.isEmpty()) return@runCatching
                // 连两次都连不上才算死，弱网抖一下不折腾重载
                val dead = applied.values.any { ip ->
                    !WattRoute.isReachable(ip) && !WattRoute.isReachable(ip)
                }
                if (dead) {
                    WattRoute.probeAllAsync { reloadIfRunning(appContext, gen) }
                }
            }
        }, 30, 30, TimeUnit.MINUTES)
    }

    private class Prepared(
        val error: String?,
        val displayName: String,
        val pool: List<VpnConfig>,
        val preferredHosts: Map<String, String> = emptyMap(),
        val lanDns: String = "",
        val adBlock: Boolean = false,
        val limitedFilter: Boolean = false,
        /** 准备期间代次变了（点了停止/新启动）：放弃，不算失败。 */
        val aborted: Boolean = false
    )

    /**
     * 生成 sing-box 配置并写入私有目录。广告拦截开关现读。
     * WireGuard 主节点带上其余 WireGuard 配置作备胎（主节点挂了自动切），
     * 备胎配置读不了就跳过那一个，不拖垮整次开启；主节点读不了才失败。
     * 失败原因给用户看（配置含私钥，原因里不带原文）。
     */
    private fun prepareConfig(
        context: Context,
        config: VpnConfig,
        gen: Long
    ): Prepared {
        fun failed(reason: String) = Prepared(reason, config.name, emptyList())
        val text = VpnConfigStore.openStream(context, config.fileName)
            ?.use { readConfigTextCapped(it) } ?: return failed("配置读不了")
        val adBlock = EnginePrefs.adBlockEnabled(context)
        val ruleSetDir = extractRuleSets(context, adBlock)
        // 66 万表规则集就绪才下发；提取/校验失败就退回 geosite+cn，
        // 不让一张广告表拖垮全开开启
        val bigAdBlock = adBlock && ruleSetDir.isNotEmpty() &&
            extractRuleSet(context, File(ruleSetDir), "adblock.srs")
        val directSites = EnginePrefs.preferDirectSites(context)
        val options = SingBoxOptions(
            adBlock = adBlock,
            localAdDomains = cnRuleDomains(context, exception = false),
            exactAdHosts = assetDomainList(
                context, "adblock-extra.txt", { extraHostsCache }, { extraHostsCache = it }
            ) + assetDomainList(
                context, "ad-media.txt", { mediaHostsCache }, { mediaHostsCache = it }
            ),
            // 内置例外（cn 支付/图源 + AdGuard 例外）全开也要带：
            // 以前只在直连 AdBlock 生效，全开 geosite 误杀没人救
            builtinAllowDomains = cnRuleDomains(context, exception = true) +
                adGuardAllowDomains(context),
            userAllowDomains = UserRules.allowDomains(context),
            userBlockDomains = UserRules.blockDomains(context),
            directPackages = DirectApps.packages(context).toList(),
            directDomains = if (directSites) DirectRules.suffixes else emptyList(),
            // 只下发新鲜优选；没测过先不带，start 后测完变化再补载
            preferredHosts = if (directSites) WattRoute.freshPreferredHosts() else emptyMap(),
            ruleSetDir = ruleSetDir,
            bigAdBlockRuleSet = bigAdBlock,
            bigAdBlockExceptDomains = if (bigAdBlock) {
                bigAdBlockExceptDomains(context)
            } else {
                emptyList()
            },
            // 内网名只问当前网络的路由器；读不到留空，core 改 reject
            lanDns = LanDns.currentServers(context).firstOrNull().orEmpty()
        )
        var poolOrdered = listOf(config)
        val json = when (config.protocol) {
            VpnProtocol.WIREGUARD -> {
                val primary = parseWgParams(text) ?: return failed("配置读不了")
                val pool = wireGuardPool(VpnConfigStore.list(context), config, latencies = NodeProbe.latencies.value)
                val usable = mutableListOf(config to primary)
                for (backup in pool.drop(1)) {
                    val backupText = VpnConfigStore.openStream(context, backup.fileName)
                        ?.use { readConfigTextCapped(it) } ?: continue
                    val params = parseWgParams(backupText) ?: continue
                    usable += backup to params
                }
                poolOrdered = usable.map { it.first }
                SingBoxConfig.generateWgPool(usable.map { it.second }, options)
            }
            VpnProtocol.OPENVPN -> when (val parsed = parseOpenVpnParams(text)) {
                is OpenVpnParse.Ok -> SingBoxConfig.generateOpenVpn(parsed.params, options)
                is OpenVpnParse.Err -> return failed(parsed.reason)
            }
        }
        // 写含私钥的配置前查代次，与 stop 的删除同一把锁：
        // 已点停止就不写，写了 stop 的删除也排在后面能删掉
        synchronized(configFileLock) {
            if (!generation.isCurrent(gen)) {
                return Prepared(
                    null, config.name, emptyList(), aborted = true
                )
            }
            val dir = File(context.filesDir, "sing-box").apply { mkdirs() }
            // 原子换名：写失败（磁盘满等）旧配置还在，重载保旧通道
            // 的承诺才成立；原 writeText 抛异常还会直接崩调用方
            if (!writeTextAtomically(File(dir, "config.json"), json)) {
                return failed("开启失败")
            }
        }
        // 内核还没报实际节点前只说池子大小，报回来再换成真节点
        val displayName = poolDisplayName(poolOrdered.map { it.name }, null)
        return Prepared(null, displayName, poolOrdered, options.preferredHosts, options.lanDns, adBlock,
            limitedFilter = adBlock && !bigAdBlock)
    }

    fun start(context: Context, config: VpnConfig) {
        generation.begin(config)?.let { enqueue(context.applicationContext, it) }
    }

    internal fun selectNode(context: Context, config: VpnConfig) {
        val gen = generation.current()
        if (generation.target()?.fileName == config.fileName) return
        generation.begin(config, gen)?.let { enqueue(context.applicationContext, it) }
    }

    internal fun onNodeRemoved(context: Context, removed: String, replacement: VpnConfig?, sameSelection: Boolean) {
        val gen = generation.current()
        if (EnginePrefs.vpnDisabled(context) || !anyEngineActive(status.value)) return
        when (generation.afterRemoval(removed, removed in poolFileNames, sameSelection, replacement)) {
            AfterRemoval.NONE -> Unit
            AfterRemoval.RELOAD -> reloadIfRunning(context, gen)
            AfterRemoval.REPLACE -> generation.begin(replacement, gen)?.let { enqueue(context.applicationContext, it) }
            AfterRemoval.DIRECT -> if (generation.isCurrent(gen)) AutoOptimize.startDirect(context)
        }
    }

    private fun enqueue(appContext: Context, request: SplitRequest) {
        val (gen, config) = request
        synchronized(generation) {
            if (!generation.isCurrent(gen)) return
            staged = null
            lastError = ""
            if (generation.running() == null) _status.value = EngineStatus.STARTING
        }
        NetworkWatch.ensureStarted(appContext)
        startExecutor.execute {
            if (!generation.isCurrent(gen)) return@execute
            RuleSetUpdate.maybeUpdate(appContext)
            val prepared = try {
                prepareConfig(appContext, config, gen)
            } catch (_: Exception) {
                Prepared("无法读取线路或规则", config.name, emptyList())
            }
            if (prepared.aborted || !generation.isCurrent(gen)) return@execute
            if (prepared.error != null) {
                preparationFailed(appContext, gen, prepared.error)
                return@execute
            }
            if (prepared.adBlock != EnginePrefs.adBlockEnabled(appContext)) {
                reloadIfRunning(appContext, gen)
                return@execute
            }
            synchronized(generation) {
                if (!generation.isCurrent(gen)) return@execute
                staged = prepared
            }
            try {
                SingBoxVpnService.start(appContext, prepared.displayName, gen)
            } catch (_: Exception) {
                preparationFailed(appContext, gen, "开启失败")
                return@execute
            }
            schedulePreferredWatchdog(appContext, gen)
            if (EnginePrefs.preferDirectSites(appContext)) WattRoute.probeAllAsync {
                if (generation.isCurrent(gen) && preferredHostsChanged(
                        prepared.preferredHosts, WattRoute.freshPreferredHosts()
                    )
                ) reloadIfRunning(appContext, gen)
            }
        }
    }

    private fun preparationFailed(context: Context, gen: Long, error: String) {
        deleteConfigFileIfGeneration(context, gen)
        if (onReloadRejected(gen, error)) {
            schedulePreferredWatchdog(context, gen)
        } else if (setFailed(gen, error)) {
            AutoOptimize.fallbackToDirect(context, gen)
        }
    }

    fun stop(context: Context, preserveFailure: Boolean = false) {
        val appContext = context.applicationContext
        val stoppedAt = invalidateGeneration()
        EnginePrefs.clearLastEngineIf(appContext, LastEngine.SINGBOX)
        val previous = synchronized(generation) {
            if (!generation.isCurrent(stoppedAt)) return
            val status = _status.value
            if (anyEngineActive(status) || !preserveFailure) setStopped(stoppedAt)
            appliedPreferredHosts = emptyMap()
            appliedLanDns = ""
            status
        }
        deleteConfigFileIfGeneration(appContext, stoppedAt)
        if (anyEngineActive(previous)) SingBoxVpnService.stop(appContext, stoppedAt)
        else if (previous == EngineStatus.FAILED && !preserveFailure && generation.isCurrent(stoppedAt)) {
            SingBoxVpnService.retireFailed(appContext)
        }
    }

    /**
     * 切网：配置里烘的优选 IP 和路由器 DNS 都是上一张网的，
     * 在新网重测/重读，任一变了（包括全测失败变空）就重载换掉，
     * 不拿旧网的优选 IP 和路由器地址硬撑。
     */
    fun onNetworkChanged(context: Context) {
        if (_status.value != EngineStatus.RUNNING &&
            _status.value != EngineStatus.STARTING
        ) return
        val gen = generation.current()
        val appContext = context.applicationContext
        val preferDirect = EnginePrefs.preferDirectSites(appContext)
        fun checkRoutes() {
            if (generation.isCurrent(gen) &&
                (_status.value == EngineStatus.RUNNING ||
                    _status.value == EngineStatus.STARTING) &&
                ((preferDirect && WattRoute.freshPreferredHosts() != appliedPreferredHosts) ||
                    LanDns.currentServers(appContext).firstOrNull().orEmpty() !=
                    appliedLanDns)
            ) {
                reloadIfRunning(appContext, gen)
            }
        }
        if (preferDirect) WattRoute.probeAllAsync(::checkRoutes) else startExecutor.execute(::checkRoutes)
    }

    /** 拦截开关等设置变了：运行中就用当前配置重新生成并重载。 */
    fun reloadIfRunning(context: Context, expected: Long? = null) {
        generation.begin(expected = expected)?.let { enqueue(context.applicationContext, it) }
    }

    /**
     * 新导入的 WireGuard 节点加入运行中的池子当备胎，不等下次开启。
     * OpenVPN 临时连接不重载——它不在池子里，白断一次没意义。
     */
    fun joinPoolIfRunning(context: Context) {
        val gen = generation.current()
        if (generation.target()?.protocol == VpnProtocol.WIREGUARD) {
            reloadIfRunning(context, gen)
        }
    }

    /**
     * 规则集拷到私有目录供 sing-box 读：已下载的更新版优先
     * （RuleSetUpdate 每周无感更新，校验不过当不存在），
     * 否则用内置 assets 版。拷失败返回空串退回远程下载，
     * 不让全开因为规则集文件问题直接开不了。
     */
    private fun extractRuleSets(context: Context, ads: Boolean): String = runCatching {
        val dir = File(context.filesDir, "sing-box/rulesets").apply { mkdirs() }
        for (name in listOf(
            "geoip-cn.srs", "geosite-cn.srs", "geosite-category-ads-all.srs"
        )) {
            if (!ads && name == "geosite-category-ads-all.srs") continue
            check(extractRuleSet(context, dir, name)) { name }
        }
        dir.absolutePath
    }.getOrDefault("")

    /**
     * 一个规则集拷到私有目录。戳记对得上就跳过：66 万表 5.4MB，
     * 每次重载（优选补载/切网/改规则）都重拷纯属浪费闪存；
     * assets 版戳记用 APK 更新时间（装新版自动重拷），更新版
     * 用文件大小+修改时间。先写临时文件再换名，拷一半被杀
     * 不留半个文件给内核读。
     */
    private fun extractRuleSet(context: Context, dir: File, name: String): Boolean =
        runCatching {
            val apkUpdated = RuleSetUpdate.apkUpdatedAt(context)
            val updated = RuleSetUpdate.updatedFile(context, name, apkUpdated)
            val stamp = if (updated != null) {
                "upd:${updated.length()}:${updated.lastModified()}"
            } else {
                "apk:$apkUpdated"
            }
            val out = File(dir, name)
            val stampFile = File(dir, ".$name.stamp")
            val stampNow = runCatching { stampFile.readText().trim() }.getOrNull()
            val big = name == "adblock.srs"
            if (!RuleSetUpdate.extractNeeded(stampNow, RuleSetUpdate.extractionStamp(stamp, out), out.length()) &&
                RuleSetUpdate.validExtractedFile(out, big)) {
                return@runCatching true
            }
            val tmp = File(dir, ".$name.tmp")
            // 落盘后才换名、写戳记：戳记走 writeTextAtomically 是
            // fsync 的，规则集不落盘时断电可能留下「戳记对得上、
            // 文件半份」，之后每次都跳过重拷、内核一直读坏表
            FileOutputStream(tmp).use { output ->
                if (updated != null) {
                    updated.inputStream().use { it.copyTo(output) }
                } else {
                    context.assets.open("rulesets/$name").use {
                        it.copyTo(output)
                    }
                }
                output.flush()
                output.fd.sync()
            }
            check(RuleSetUpdate.validExtractedFile(tmp, big)) { name }
            Files.move(
                tmp.toPath(), out.toPath(), StandardCopyOption.REPLACE_EXISTING
            )
            syncDirBestEffort(dir)
            // 戳记只是免重拷的优化：写不成下次重拷即可，
            // 不该让已拷好的规则集整次提取判失败退回远程
            writeTextAtomically(stampFile, RuleSetUpdate.extractionStamp(stamp, out))
            true
        }.getOrDefault(false)

    // assets 里的名单随 APK 不变，进程内解析一次就够：原先每次
    // 启动/重载都重开重解析三份文件，cn 表还按拦截/例外各解析一遍。
    // 解析失败不缓存，下次再试，不把一次失败烘死整个进程。
    @Volatile private var cnDomainsCache: Pair<List<String>, List<String>>? = null
    @Volatile private var extraHostsCache: List<String>? = null
    @Volatile private var mediaHostsCache: List<String>? = null
    @Volatile private var adGuardAllowCache: List<String>? = null
    @Volatile private var bigExceptCache: List<String>? = null

    /**
     * cn-platform-rules.txt 里的整域规则（拦截或例外）提取成域名
     * 列表，内联进 sing-box 配置。解析与直连 AdBlock 同口径
     * （FilterEngine.parse），带路径的规则不进域名层。
     */
    private fun cnRuleDomains(context: Context, exception: Boolean): List<String> {
        val cached = cnDomainsCache ?: synchronized(this) {
            cnDomainsCache ?: runCatching {
                val parsed = context.assets.open("cn-platform-rules.txt")
                    .bufferedReader().useLines { lines ->
                        lines.mapNotNull { FilterEngine.parse(it) }
                            .filter { it.pathPrefix == null }
                            .toList()
                    }
                parsed.filter { !it.exception }.map { it.host }.distinct() to
                    parsed.filter { it.exception }.map { it.host }.distinct()
            }.getOrNull()?.also { cnDomainsCache = it }
        }
        return cached?.let { if (exception) it.second else it.first }
            ?: emptyList()
    }

    /** 一行一个域名的 assets 名单，解析一次缓存（失败不缓存）。 */
    private fun assetDomainList(
        context: Context,
        name: String,
        cached: () -> List<String>?,
        store: (List<String>) -> Unit
    ): List<String> {
        cached()?.let { return it }
        return synchronized(this) {
            cached() ?: runCatching {
                context.assets.open(name).bufferedReader().useLines { lines ->
                    lines.map { it.trim().lowercase() }
                        .filter { it.isNotEmpty() && !it.startsWith("#") }
                        .distinct()
                        .toList()
                }
            }.getOrNull()?.also(store) ?: emptyList()
        }
    }

    /** AdGuard 例外白名单（adblock-allow.txt），与直连 AdBlock 同一份。 */
    private fun adGuardAllowDomains(context: Context): List<String> =
        assetDomainList(
            context, "adblock-allow.txt",
            { adGuardAllowCache }, { adGuardAllowCache = it }
        )

    /**
     * 66 万表规则集的挖洞名单（adblock-allow-singbox.txt，
     * scripts/build-adblock-ruleset.py 与 adblock.srs 一起生成）：
     * 内置例外里表内无广告子域的才在名单里，父域名例外整段
     * 挖洞会放行其下广告子域，不进名单。
     */
    private fun bigAdBlockExceptDomains(context: Context): List<String> =
        assetDomainList(
            context, "adblock-allow-singbox.txt",
            { bigExceptCache }, { bigExceptCache = it }
        )
}
