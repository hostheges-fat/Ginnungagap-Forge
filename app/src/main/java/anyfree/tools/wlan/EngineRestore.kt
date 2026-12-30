package anyfree.tools.wlan

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executor
import java.util.concurrent.Executors

internal fun vpnAuthorized(context: Context): Boolean =
    runCatching { VpnService.prepare(context) == null }.getOrDefault(false)

internal fun restoreTarget(last: LastEngine, directOnly: Boolean, fallback: Boolean = false): LastEngine = when {
    directOnly && last != LastEngine.NONE -> LastEngine.LOCAL
    last == LastEngine.LOCAL && fallback -> LastEngine.SINGBOX
    else -> last
}

/** 恢复决策，纯函数方便单测。 */
enum class RestoreDecision {
    /** 已经在跑，不用恢复。 */
    ALREADY_RUNNING,

    /** 上次没开着任何通道，或记录已失效。 */
    NOTHING_TO_RESTORE,

    /** 还没拿到系统授权，静默恢复不了，等用户自己点开。 */
    NEEDS_AUTHORIZATION,

    RESTORE_LOCAL,
    RESTORE_WIREGUARD,
    RESTORE_SINGBOX,

    /**
     * 配置列表还没加载，恢复决定在后台做（播种/解析不占主线程）。
     * 恢复不了时走 restoreIfNeeded 的 onUnavailable 回调，
     * 调用方别再按同步结果兜底，免得兜底两次。
     */
    RESTORE_PENDING
}

fun restoreDecision(
    last: LastEngine,
    alreadyRunning: Boolean,
    authorized: Boolean,
    hasVpnConfig: Boolean
): RestoreDecision = when {
    alreadyRunning -> RestoreDecision.ALREADY_RUNNING
    last == LastEngine.NONE -> RestoreDecision.NOTHING_TO_RESTORE
    last == LastEngine.WIREGUARD && !hasVpnConfig -> RestoreDecision.NOTHING_TO_RESTORE
    !authorized -> RestoreDecision.NEEDS_AUTHORIZATION
    last == LastEngine.LOCAL || !hasVpnConfig -> RestoreDecision.RESTORE_LOCAL
    last == LastEngine.SINGBOX -> RestoreDecision.RESTORE_SINGBOX
    else -> RestoreDecision.RESTORE_WIREGUARD
}

/**
 * 这次恢复要不要先在后台加载配置列表：只有全开/WireGuard 恢复
 * 需要挑默认配置，冷缓存意味着播种内置节点（26 份原子写带
 * fsync）+逐份解析。恢复入口全在主线程（界面 onCreate、开机
 * 广播、系统拉起服务的 onStartCommand），且恰恰是冷进程才
 * 需要恢复——原先这笔账全压在主线程上，冷启动先冻一下才出
 * 界面，开机广播还白占广播时限。直连/无记录/已在跑/缓存已
 * 热都不用加载，同步决定。纯函数。
 */
internal fun restoreNeedsConfigLoad(
    last: LastEngine,
    alreadyRunning: Boolean,
    configCacheWarm: Boolean
): Boolean = !alreadyRunning && !configCacheWarm &&
    (last == LastEngine.SINGBOX || last == LastEngine.WIREGUARD)

/**
 * 后台保活：记住上一次开着的通道，开机或重开 app 时自动恢复。
 * 用户手动关掉后记录就清了，不会自己又开起来。
 * 没授权时不弹系统框（开机时弹不了），等用户进 app 自己点。
 */
object EngineRestore {

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "anyfree-restore").apply { isDaemon = true }
    }

    // 在途异步恢复的状态，与 unavailableCallbacks 同锁：
    // 多个入口（界面/广播/系统拉起）同时来恢复只跑一遍，
    // 各自的兜底回调都登记着，恢复不了时一起叫，不丢兜底。
    private val lock = Any()
    private var attempt = 0L
    private var pendingToken = 0L
    private val unavailableCallbacks = mutableListOf<() -> Unit>()

    private fun anyEngineActive(): Boolean =
        TunnelState.status.value == EngineStatus.RUNNING ||
            TunnelState.status.value == EngineStatus.STARTING ||
            WireGuardEngine.status.value == EngineStatus.RUNNING ||
            WireGuardEngine.status.value == EngineStatus.STARTING ||
            SingBoxEngine.status.value == EngineStatus.RUNNING ||
            SingBoxEngine.status.value == EngineStatus.STARTING

    /** 恢复也走默认：WireGuard 优先，OpenVPN 备胎；WireGuard 单独引擎只能恢复 WireGuard 配置。 */
    private fun selectedFrom(
        configs: List<VpnConfig>,
        selectedFileName: String?,
        last: LastEngine
    ): VpnConfig? = when (last) {
        LastEngine.SINGBOX -> defaultVpnConfig(configs, selectedFileName)
        LastEngine.WIREGUARD -> defaultVpnConfig(configs, selectedFileName)
            ?.takeIf { it.protocol == VpnProtocol.WIREGUARD }
        else -> null
    }

    /**
     * 同步决定并执行（配置已加载或不用配置时）。返回决策；
     * NOTHING/NEEDS 时调用方自己兜底，[onUnavailable] 不叫。
     */
    private fun restoreNow(
        appContext: Context,
        last: LastEngine,
        selected: VpnConfig?
    ): RestoreDecision {
        val decision = restoreDecision(
            last = last,
            alreadyRunning = anyEngineActive(),
            authorized = vpnAuthorized(appContext),
            hasVpnConfig = selected != null
        )
        when (decision) {
            RestoreDecision.RESTORE_LOCAL ->
                runCatching { LocalVpnService.start(appContext, last == LastEngine.SINGBOX || EnginePrefs.inFallback(appContext)) }
            RestoreDecision.RESTORE_WIREGUARD ->
                selected?.let { WireGuardEngine.start(appContext, it) }
            RestoreDecision.RESTORE_SINGBOX ->
                selected?.let { SingBoxEngine.start(appContext, it) }
            RestoreDecision.NOTHING_TO_RESTORE ->
                // 配置被删了之类，记录失效就清掉，别每次开机都试
                if (last == LastEngine.WIREGUARD || last == LastEngine.SINGBOX) {
                    EnginePrefs.clearLastEngineIf(appContext, last)
                }
            else -> Unit
        }
        return decision
    }

    /**
     * 恢复上次的通道。冷缓存要加载配置时搬后台并返回
     * [RestoreDecision.RESTORE_PENDING]：界面照常先出；
     * 恢复不了（记录失效/没授权/读配置异常）时叫
     * [onUnavailable] 给系统拉起的入口兜底（常开还在，按自动选
     * 起一条），同步决定时不叫、调用方看返回值兜底。
     * 在途恢复与一键优化共用待定门：界面报开启中，用户回滚/
     * 磁贴关/切直连/新点一键优化都能取消或取代它，决定回来
     * 认领不到就不开、兜底也不叫（取消的人自有安排）。
     */
    fun restoreIfNeeded(
        context: Context,
        onUnavailable: (() -> Unit)? = null
    ): RestoreDecision {
        val appContext = context.applicationContext
        if (anyEngineActive()) return RestoreDecision.ALREADY_RUNNING
        val saved = EnginePrefs.lastEngine(appContext)
        val last = restoreTarget(saved, EnginePrefs.vpnDisabled(appContext), EnginePrefs.inFallback(appContext))

        val warmSelected = synchronized(lock) {
            if (pendingToken != 0L && AutoOptimize.isPendingStart(pendingToken)) {
                // 已有恢复在途：登记兜底等它，不重复加载
                onUnavailable?.let { unavailableCallbacks += it }
                return RestoreDecision.RESTORE_PENDING
            }
            if (AutoOptimize.deciding.value) return RestoreDecision.ALREADY_RUNNING
            if (last == LastEngine.NONE) return RestoreDecision.NOTHING_TO_RESTORE
            if (last == LastEngine.LOCAL) return@synchronized null
            val cached = VpnConfigStore.cachedList(appContext)
            if (!restoreNeedsConfigLoad(last, alreadyRunning = false, cached != null)) {
                // 缓存已热：同步决定，不占后台也不闪开启中
                selectedFrom(
                    cached.orEmpty(), VpnConfigStore.selected(appContext), last
                )
            } else {
                val token = AutoOptimize.beginPendingRestore(saved)
                pendingToken = token
                val myAttempt = ++attempt
                unavailableCallbacks.clear()
                onUnavailable?.let { unavailableCallbacks += it }
                executor.execute {
                    val loaded = runCatching {
                        selectedFrom(VpnConfigStore.list(appContext), VpnConfigStore.selected(appContext), last)
                    }
                    Handler(Looper.getMainLooper()).post {
                        finishAsyncRestore(appContext, saved, last, myAttempt, token, loaded)
                    }
                }
                return RestoreDecision.RESTORE_PENDING
            }
        }
        return restoreNow(appContext, last, warmSelected)
    }

    internal fun restoreOrSelect(context: Context) {
        val app = context.applicationContext
        fun select() {
            if (vpnAuthorized(app) && !anyEngineActive() && !AutoOptimize.deciding.value) AutoOptimize.start(app)
        }
        if (restoreIfNeeded(app, ::select) == RestoreDecision.NOTHING_TO_RESTORE) select()
    }

    internal suspend fun restoreForBroadcast(context: Context) {
        val decision = restoreIfNeeded(context)
        awaitRestoreStart(decision, executor, channelStarting())
    }

    /** 后台加载完配置再决定：认领不到/已被取代/用户已自己开或关，都不开不兜底。 */
    private fun finishAsyncRestore(
        appContext: Context,
        saved: LastEngine,
        last: LastEngine,
        myAttempt: Long,
        token: Long,
        loaded: Result<VpnConfig?>
    ) {
        val callbacks: List<() -> Unit>
        val decision: RestoreDecision
        synchronized(lock) {
            if (myAttempt != attempt) return // 已被新一轮恢复取代，回调归新一轮
            pendingToken = 0L
            if (!AutoOptimize.claimPendingStart(token)) {
                // 用户取消了或一键优化取代了：不开，兜底也不叫
                unavailableCallbacks.clear()
                return
            }
            callbacks = unavailableCallbacks.toList()
            unavailableCallbacks.clear()
            decision = when {
                // 加载期间用户自己开了通道或关了恢复记录：不抢不兜底
                anyEngineActive() -> RestoreDecision.ALREADY_RUNNING
                EnginePrefs.lastEngine(appContext) != saved ->
                    RestoreDecision.ALREADY_RUNNING
                EnginePrefs.vpnDisabled(appContext) -> restoreDecision(
                    LastEngine.LOCAL, alreadyRunning = false,
                    authorized = vpnAuthorized(appContext), hasVpnConfig = false
                )
                loaded.isFailure && last != LastEngine.SINGBOX -> RestoreDecision.NEEDS_AUTHORIZATION
                else -> restoreDecision(
                    last = last,
                    alreadyRunning = false,
                    authorized = vpnAuthorized(appContext),
                    hasVpnConfig = loaded.getOrNull() != null
                )
            }
        }
        when (decision) {
            RestoreDecision.RESTORE_LOCAL -> LocalVpnService.start(appContext,
                fallback = last == LastEngine.SINGBOX && !EnginePrefs.vpnDisabled(appContext))
            RestoreDecision.RESTORE_WIREGUARD ->
                loaded.getOrNull()?.let { WireGuardEngine.start(appContext, it) }
            RestoreDecision.RESTORE_SINGBOX ->
                loaded.getOrNull()?.let { SingBoxEngine.start(appContext, it) }
            RestoreDecision.NOTHING_TO_RESTORE -> {
                // 先清失效记录再兜底，免得兜底开起来的新记录被清掉
                EnginePrefs.clearLastEngineIf(appContext, last)
                callbacks.forEach { runCatching { it() } }
            }
            RestoreDecision.NEEDS_AUTHORIZATION ->
                callbacks.forEach { runCatching { it() } }
            else -> Unit
        }
    }
}

internal fun channelStarting(
    deciding: StateFlow<Boolean> = AutoOptimize.deciding,
    local: StateFlow<EngineStatus> = TunnelState.status,
    vpn: StateFlow<EngineStatus> = WireGuardEngine.status,
    split: StateFlow<EngineStatus> = SingBoxEngine.status
): Flow<Boolean> = combine(deciding, local, vpn, split) { _, _, _, _ ->
    deciding.value || local.value == EngineStatus.STARTING || vpn.value == EngineStatus.STARTING ||
        split.value == EngineStatus.STARTING
}

internal suspend fun awaitRestoreStart(
    decision: RestoreDecision,
    restoreQueue: Executor,
    starting: Flow<Boolean>
) {
    when (decision) {
        RestoreDecision.RESTORE_PENDING -> {
            val loaded = CompletableDeferred<Unit>()
            restoreQueue.execute { loaded.complete(Unit) }
            loaded.await()
        }
        RestoreDecision.NOTHING_TO_RESTORE, RestoreDecision.NEEDS_AUTHORIZATION -> return
        else -> Unit
    }
    starting.first { !it }
}

/**
 * 哪些系统广播该恢复上次的通道：开机、快速开机、以及本应用被
 * 覆盖更新。更新时系统杀进程，通道跟着断，原先只能等用户重开
 * app 才恢复，装完新版不打开就一直裸奔，拦截/全开静默停着还
 * 看不出来。MY_PACKAGE_REPLACED 与 BOOT_COMPLETED 同为前台
 * 服务后台启动的豁免场景（Android 官方文档），恢复口径与开机
 * 一致：上次没开不恢复、没授权不弹框。纯函数。
 */
internal fun isRestoreBroadcastAction(action: String?): Boolean =
    action == Intent.ACTION_BOOT_COMPLETED ||
        action == "android.intent.action.QUICKBOOT_POWERON" ||
        action == Intent.ACTION_MY_PACKAGE_REPLACED

/** 开机/覆盖更新后恢复上次的通道（判定见 isRestoreBroadcastAction）。 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (!isRestoreBroadcastAction(intent?.action)) return
        val appContext = context.applicationContext
        val broadcast = goAsync()
        CoroutineScope(Dispatchers.Main.immediate).launch {
            try {
                val root = RootBlock.refresh(appContext)
                withTimeoutOrNull(8_000L) {
                    EngineRestore.restoreForBroadcast(appContext)
                    root.join()
                }
            } finally {
                broadcast.finish()
            }
        }
    }
}
