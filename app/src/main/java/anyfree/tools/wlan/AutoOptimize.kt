package anyfree.tools.wlan

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors

/**
 * 一键优化自动选，不让用户选模式：
 * 有 VPN 配置（WireGuard/OpenVPN）且没开「不用 VPN」就全开（内地直连、国际走 VPN、拦截全开），
 * 没配置就直连+拦截。全开启动失败时退回直连+拦截，
 * 网络不跟着一起断。调用前界面要先拿到系统授权（VpnService.prepare）。
 */
/** 备份恢复后运行中引擎该怎么跟上恢复的设置。 */
enum class RestoreEngineAction {
    /** 什么都不动：没在跑的不顺手开起来，设置没变的也不打扰。 */
    NONE,

    /** 「不用 VPN」刚恢复成开、VPN 还在跑：切直连+拦截。 */
    START_DIRECT,

    /** 「不用 VPN」刚恢复成关且直连在跑，或已选节点变了且全开在跑：按自动选重开。 */
    START_AUTO,

    /** 已选节点变了且 WireGuard 单独引擎在跑：换到新已选，不改模式。 */
    RESTART_WIREGUARD
}

/**
 * 备份恢复的引擎调和判定（纯逻辑）：只认这次恢复真正改了的东西。
 * 「不用 VPN」没翻转就不动——用户手动开的模式不能被一份同值备份
 * 冲掉；没引擎在跑恢复也不顺手把通道打开。已选节点变了才换主节点，
 * 否则新节点只是进备胎池（界面恢复后已调 joinPoolIfRunning）。
 */
fun restoreEngineAction(
    vpnDisabledBefore: Boolean,
    vpnDisabledAfter: Boolean,
    selectedChanged: Boolean,
    singBoxActive: Boolean,
    wireGuardActive: Boolean,
    localActive: Boolean,
    hasVpnConfig: Boolean
): RestoreEngineAction = when {
    vpnDisabledAfter && !vpnDisabledBefore &&
        (singBoxActive || wireGuardActive) -> RestoreEngineAction.START_DIRECT
    !vpnDisabledAfter && vpnDisabledBefore &&
        localActive && hasVpnConfig -> RestoreEngineAction.START_AUTO
    selectedChanged && !vpnDisabledAfter && singBoxActive ->
        RestoreEngineAction.START_AUTO
    selectedChanged && !vpnDisabledAfter && wireGuardActive ->
        RestoreEngineAction.RESTART_WIREGUARD
    else -> RestoreEngineAction.NONE
}

/**
 * 一键优化的待定启动门：配置列表还没加载时，决定走全开还是直连
 * 要先播种+解析几十份配置，这段在后台做；期间用户改主意（回滚/
 * 磁贴关/切直连）必须能取消，不然点完关它过一会儿自己又开起来。
 * begin 领令牌，claim 是后台做完决定后认领（认领成功才许真启动，
 * 认领即消费），cancel 作废在途令牌。deciding 给界面报「开启中」，
 * 与令牌同锁更新，不会出现界面说没在开、后台却还要开的错位。
 */
internal class PendingStartGate {
    private val _deciding = MutableStateFlow(false)
    val deciding: StateFlow<Boolean> = _deciding.asStateFlow()

    private var sequence = 0L
    private var pending = 0L
    private var restoring: LastEngine? = null

    @Synchronized
    fun begin(restore: LastEngine? = null): Long {
        pending = ++sequence
        restoring = restore
        _deciding.value = true
        return pending
    }

    /** 后台决定做完：令牌还有效才认领并返回 true，之后 cancel 取消不了已启动的。 */
    @Synchronized
    fun claim(token: Long): Boolean {
        if (token == 0L || token != pending) return false
        clearPending()
        return true
    }

    /** 这张令牌还算不算数（没被取消/取代/认领）。 */
    @Synchronized
    fun isPending(token: Long): Boolean = token != 0L && token == pending

    /** 作废在途决定；返回是否真有在途的被取消。 */
    @Synchronized
    fun cancel(): Boolean {
        val wasPending = pending != 0L
        clearPending()
        return wasPending
    }

    @Synchronized
    fun cancelByUser(): LastEngine? {
        val cancelledRestore = restoring
        clearPending()
        return cancelledRestore
    }

    private fun clearPending() {
        pending = 0L
        restoring = null
        _deciding.value = false
    }
}

/**
 * 现在开优化会不会走 VPN。配置列表还没加载（冷缓存）时是 UNKNOWN：
 * 判定方在主线程（连接页开关、本地通道 onStartCommand），不能为
 * 回答这个问题当场播种 26 份内置节点+逐份解析冻住主线程；
 * UNKNOWN 就把决定交给 AutoOptimize.start，它冷缓存时本就搬
 * 后台决定、没配置退直连，语义不变。
 */
enum class VpnUseDecision { USE_VPN, NO_VPN, UNKNOWN }

internal enum class ModeAction { KEEP, DIRECT, SPLIT, RETRY }

internal fun modeAction(direct: Boolean, fallback: Boolean, deciding: Boolean, split: EngineStatus,
    wireGuard: EngineStatus, local: EngineStatus): ModeAction = when {
    direct && (deciding || anyEngineActive(split, wireGuard) || fallback && anyEngineActive(local)) -> ModeAction.DIRECT
    direct || deciding || anyEngineActive(split) -> ModeAction.KEEP
    anyEngineActive(wireGuard) -> ModeAction.SPLIT
    fallback && local == EngineStatus.RUNNING -> ModeAction.RETRY
    anyEngineActive(local) -> ModeAction.SPLIT
    else -> ModeAction.KEEP
}

/** 纯逻辑：只看已缓存的配置列表，null 是还没加载、不是没配置。 */
fun vpnUseDecision(
    vpnDisabled: Boolean,
    cachedConfigs: List<VpnConfig>?,
    selectedFileName: String?
): VpnUseDecision = when {
    vpnDisabled -> VpnUseDecision.NO_VPN
    cachedConfigs == null -> VpnUseDecision.UNKNOWN
    defaultVpnConfig(cachedConfigs, selectedFileName) != null ->
        VpnUseDecision.USE_VPN
    else -> VpnUseDecision.NO_VPN
}

object AutoOptimize {
    internal val history = RecoveryLog()

    fun busy(): Boolean = deciding.value || anyEngineActive(
        TunnelState.status.value, SingBoxEngine.status.value, WireGuardEngine.status.value
    )

    fun changeFilter(context: Context, enabled: Boolean) {
        if (enabled == EnginePrefs.adBlockEnabled(context)) return
        EnginePrefs.setAdBlockEnabled(context, enabled)
        applyFilter(context)
    }

    internal fun applyFilter(context: Context) {
        SingBoxEngine.reloadIfRunning(context)
        LocalVpnService.restartIfRunning(context)
    }

    fun changeMode(context: Context, direct: Boolean): String? {
        val action = modeAction(direct, EnginePrefs.inFallback(context), deciding.value,
            SingBoxEngine.status.value, WireGuardEngine.status.value, TunnelState.status.value)
        if (EnginePrefs.vpnDisabled(context) != direct) EnginePrefs.setVpnDisabled(context, direct)
        when (action) {
            ModeAction.KEEP -> Unit
            ModeAction.DIRECT -> startDirect(context)
            ModeAction.RETRY -> return retrySplit(context)
            ModeAction.SPLIT -> {
                if (currentVpnUseDecision(context) == VpnUseDecision.NO_VPN) return "没有可用节点，当前线路未变"
                start(context)
            }
        }
        return null
    }

    private val pendingGate = PendingStartGate()

    /** 正在后台决定走全开还是直连（首次播种/解析配置），界面按开启中报。 */
    val deciding: StateFlow<Boolean> = pendingGate.deciding

    private val decideExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "anyfree-optimize-decide").apply { isDaemon = true }
    }

    // 恢复上次通道（EngineRestore）冷缓存时也要在后台播种/解析配置，
    // 与一键优化共用这道门：界面同样报开启中，回滚/磁贴关/切直连
    // 同样取消得了，恢复回来不会把刚关的又开起来；一键优化新决定
    // 也会取代在途恢复，不两边抢着开。
    internal fun beginPendingRestore(last: LastEngine): Long = pendingGate.begin(last)

    internal fun claimPendingStart(token: Long): Boolean =
        pendingGate.claim(token)

    internal fun isPendingStart(token: Long): Boolean =
        pendingGate.isPending(token)

    /** 这次用的 VPN 配置：默认 WireGuard，OpenVPN 只在没有 WireGuard 时顶上。 */
    fun vpnConfig(context: Context): VpnConfig? =
        VpnConfigStore.defaultConfig(context)

    /**
     * 现在开优化会不会走 VPN。只读缓存不触发加载，主线程可调；
     * 冷缓存返回 UNKNOWN，调用方把决定交给 start 后台做。
     */
    fun currentVpnUseDecision(context: Context): VpnUseDecision =
        vpnUseDecision(
            vpnDisabled = EnginePrefs.vpnDisabled(context),
            cachedConfigs = VpnConfigStore.cachedList(context),
            selectedFileName = VpnConfigStore.selected(context)
        )

    fun start(context: Context) {
        cancelRecovery()
        select(context, retry = false)
    }

    private fun select(context: Context, retry: Boolean) {
        val appContext = context.applicationContext
        if (retry && !mayRetry(appContext)) return
        if (EnginePrefs.vpnDisabled(appContext)) {
            if (retry) return
            pendingGate.cancel()
            startDirectInternal(appContext)
            return
        }
        val cached = VpnConfigStore.cachedList(appContext)
        if (cached != null) {
            // 配置已加载：同步决定，和原来一样立刻启动
            if (!retry) pendingGate.cancel()
            startWith(appContext, defaultVpnConfig(cached, VpnConfigStore.selected(appContext)), retry)
            return
        }
        // 首次点优化（或导入后缓存失效）：播种内置节点是 26 份
        // 原子写带 fsync、还要逐份解析，原先全压在点击的主线程上，
        // 点下去先冻一下才有反馈。现搬后台决定，界面先报开启中；
        // 期间回滚/磁贴关/切直连走 cancel，决定回来认领不到就不开。
        val token = pendingGate.begin()
        decideExecutor.execute {
            val config = runCatching { vpnConfig(appContext) }.getOrNull()
            Handler(Looper.getMainLooper()).post {
                if (pendingGate.claim(token) && vpnAuthorized(appContext)) {
                    startWith(appContext, config, retry)
                }
            }
        }
    }

    private fun startWith(context: Context, config: VpnConfig?, retry: Boolean) {
        if (retry && !mayRetry(context)) return
        if (config != null && !EnginePrefs.vpnDisabled(context)) {
            if (retry) history.record(RecoveryKind.SPLIT_RETRY)
            SingBoxEngine.start(context, config)
        } else if (retry) {
            onFallbackActive(context)
        } else {
            startDirectInternal(context, fallback = !EnginePrefs.vpnDisabled(context))
        }
    }

    /**
     * 关掉正在跑的那个（回滚、磁贴共用）。
     * 开启中也算：磁贴连点或刚点开就反悔，不能等它开完才关得掉。
     * 各引擎 stop 自己清恢复记录，关完开机不会自己开回来。
     */
    fun stopAll(context: Context) {
        cancelUserIntent(context)
        if (SingBoxEngine.status.value != EngineStatus.STOPPED) SingBoxEngine.stop(context)
        if (WireGuardEngine.status.value != EngineStatus.STOPPED) WireGuardEngine.stop(context)
        LocalVpnService.stop(context)
    }

    internal fun cancelUserIntent(context: Context) {
        // 还在后台决定走哪条的先取消：引擎都还没启动，
        // 只停引擎的话决定回来会把刚关掉的又开起来
        cancelRecovery()
        pendingGate.cancelByUser()?.let { EnginePrefs.clearLastEngineIf(context, it) }
        EnginePrefs.clearLastEngineIf(context, EnginePrefs.lastEngine(context))
    }

    /**
     * 直连+拦截：本地通道 + Watt 选路预热，两件都真跑。
     * 明确要直连（不用 VPN 开关、抓包）时取消在途的一键优化决定，
     * 不然决定回来又切去全开，设置与实际对不上。
     */
    fun startDirect(context: Context) {
        cancelRecovery()
        EnginePrefs.clearFallback(context)
        pendingGate.cancel()
        startDirectInternal(context)
    }

    private fun startDirectInternal(context: Context, fallback: Boolean = false) {
        LocalVpnService.start(context, fallback)
        WattRoute.probeAllAsync()
    }

    /**
     * 全开挂了退回直连+拦截。没授权时两条通道都开不了，不硬退；
     * 被其他 VPN 顶掉走的是 onRevoke，不进这里，不和新 VPN 抢。
     */
    /**
     * 备份恢复后把运行中引擎切到恢复的设置（判定见 restoreEngineAction）。
     * 原先恢复只改偏好和已选，界面随后只重载全开/重启本地通道：
     * 恢复出「不用 VPN」时全开/WireGuard 照跑、恢复出用 VPN 时直连
     * 照跑、已选换了主节点还是旧的，设置和实际对不上还看不出来。
     */
    fun reconcileAfterRestore(
        context: Context,
        vpnDisabledBefore: Boolean,
        selectedChanged: Boolean
    ) {
        val appContext = context.applicationContext
        when (
            restoreEngineAction(
                vpnDisabledBefore = vpnDisabledBefore,
                vpnDisabledAfter = EnginePrefs.vpnDisabled(appContext),
                selectedChanged = selectedChanged,
                singBoxActive = anyEngineActive(SingBoxEngine.status.value),
                wireGuardActive = anyEngineActive(WireGuardEngine.status.value),
                localActive = anyEngineActive(TunnelState.status.value),
                hasVpnConfig = vpnConfig(appContext) != null
            )
        ) {
            RestoreEngineAction.NONE -> Unit
            RestoreEngineAction.START_DIRECT -> startDirect(appContext)
            RestoreEngineAction.START_AUTO -> start(appContext)
            RestoreEngineAction.RESTART_WIREGUARD -> {
                // 默认配置是 WireGuard 才换；变成 OpenVPN 备胎顶上时
                // 不硬切模式，下次一键优化自然走它
                val config = vpnConfig(appContext)
                if (config != null && config.protocol == VpnProtocol.WIREGUARD) {
                    WireGuardEngine.start(appContext, config)
                }
            }
        }
    }

    fun fallbackToDirect(context: Context, generation: Long, interrupted: Boolean = false) {
        val appContext = context.applicationContext
        main.post {
            if (!SingBoxEngine.canFallBack(generation)) return@post
            if (SingBoxEngine.status.value == EngineStatus.FAILED) SingBoxVpnService.retireFailed(appContext)
            if (deciding.value ||
                EnginePrefs.vpnDisabled(appContext) || anyEngineActive(SingBoxEngine.status.value, WireGuardEngine.status.value)) return@post
            if (interrupted && EnginePrefs.lastEngine(appContext) != LastEngine.SINGBOX) return@post
            if (!vpnAuthorized(appContext)) {
                EnginePrefs.clearLastEngineIf(appContext, LastEngine.SINGBOX)
                return@post
            }
            if (EnginePrefs.inFallback(appContext) && TunnelState.status.value == EngineStatus.RUNNING) {
                if (TunnelState.filter.value.mismatch(EnginePrefs.adBlockEnabled(appContext))) {
                    LocalVpnService.restartIfRunning(appContext)
                }
                onFallbackActive(appContext)
                return@post
            }
            startDirectInternal(appContext, fallback = true)
        }
    }

    private val recovery = RouteRecovery()
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val delayedRetry by lazy { ElapsedTask(main) }
    private val retry = MutableStateFlow<SplitRetry>(SplitRetry.Waiting)
    internal val retryState = retry.asStateFlow()

    private fun clearTimer() {
        delayedRetry.cancel()
        retry.value = SplitRetry.Waiting
    }

    private fun cancelRecovery() {
        clearTimer()
        recovery.reset()
    }

    internal fun onLinkLost() {
        if (delayedRetry.pending) {
            history.record(RecoveryKind.LOST_LINK)
            clearTimer()
        }
    }

    internal fun onLocalStopped() {
        clearTimer()
    }

    internal fun onSplitConnected(generation: Long) {
        main.post {
            if (!SingBoxEngine.isCurrentGeneration(generation) || SingBoxEngine.status.value != EngineStatus.RUNNING) return@post
            clearTimer()
            recovery.connected(SystemClock.elapsedRealtime())
        }
    }

    internal fun onFallbackActive(context: Context) {
        if (delayedRetry.pending || !EnginePrefs.inFallback(context)) return
        history.record(RecoveryKind.FALLBACK)
        val delay = recovery.fallbackDelay(SystemClock.elapsedRealtime())
        if (currentVpnUseDecision(context) == VpnUseDecision.NO_VPN) {
            retry.value = SplitRetry.NoRoute
            return
        }
        if (!mayRetry(context)) return
        if (delay == null) {
            retry.value = SplitRetry.Paused
            history.record(RecoveryKind.SPLIT_PAUSED)
            return
        }
        scheduleRetry(context.applicationContext, delay, stable = true)
    }

    private fun scheduleRetry(app: Context, delay: Long, stable: Boolean) {
        val deadline = delayedRetry.schedule(delay, recheck = { ready -> NetworkWatch.recheck { ready() } }) {
            retry.value = SplitRetry.Waiting
            retryWhenReady(app, stable)
        } ?: return
        retry.value = SplitRetry.Scheduled(deadline, delay)
    }

    internal fun resumeRetryClock(recheckLink: Boolean = false) {
        delayedRetry.resume()
        if (recheckLink && !delayedRetry.checking) NetworkWatch.recheck {}
    }

    private fun mayRetry(context: Context): Boolean = mayRetrySplit(
        EnginePrefs.inFallback(context), EnginePrefs.vpnDisabled(context), NetworkWatch.validated,
        TunnelState.status.value, ownsLocalRecovery(EnginePrefs.lastEngine(context), vpnAuthorized(context),
            deciding.value, SingBoxEngine.status.value, WireGuardEngine.status.value)
    )

    internal fun onLinkReady(context: Context) {
        if (!EnginePrefs.inFallback(context)) return
        retryWhenReady(context.applicationContext, stable = false)
    }

    internal fun retrySplit(context: Context): String? {
        if (!NetworkWatch.validated) return "请先连接可用网络"
        if (!mayRetry(context)) return "通道状态已改变"
        if (currentVpnUseDecision(context) == VpnUseDecision.NO_VPN) return "请先在节点管理中添加线路"
        cancelRecovery()
        select(context, retry = true)
        return null
    }

    private fun retryWhenReady(app: Context, stable: Boolean) {
        if (!mayRetry(app)) return
        clearTimer()
        if (currentVpnUseDecision(app) == VpnUseDecision.NO_VPN) {
            retry.value = SplitRetry.NoRoute
            return
        }
        val now = SystemClock.elapsedRealtime()
        val delay = recovery.remaining(now)
        if (delay > 0) {
            scheduleRetry(app, delay, stable)
        } else if (recovery.claim(now, true, false, true, stable)) {
            select(app, retry = true)
        }
    }
}
