package anyfree.tools.wlan.ui

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import anyfree.tools.wlan.AdBlock
import anyfree.tools.wlan.AdBlockHealth
import anyfree.tools.wlan.RootBlock
import anyfree.tools.wlan.AlwaysOnState
import anyfree.tools.wlan.anyEngineActive
import anyfree.tools.wlan.AppBackup
import anyfree.tools.wlan.AutoOptimize
import anyfree.tools.wlan.BlockStats
import anyfree.tools.wlan.DirectApp
import anyfree.tools.wlan.DirectApps
import anyfree.tools.wlan.EnginePrefs
import anyfree.tools.wlan.EngineStatus
import anyfree.tools.wlan.EngineTraffic
import anyfree.tools.wlan.ExitPhase
import anyfree.tools.wlan.FilterRoute
import anyfree.tools.wlan.HealthCheck
import anyfree.tools.wlan.HealthReport
import anyfree.tools.wlan.HttpsFilter
import anyfree.tools.wlan.KeepAlive
import anyfree.tools.wlan.KeepAliveState
import anyfree.tools.wlan.LatestWinsGate
import anyfree.tools.wlan.LocalVpnService
import anyfree.tools.wlan.MitmProxy
import anyfree.tools.wlan.NodeProbe
import anyfree.tools.wlan.NodePick
import anyfree.tools.wlan.NoticePermission
import anyfree.tools.wlan.NoticePermissionState
import anyfree.tools.wlan.ParseResult
import anyfree.tools.wlan.PrivateDns
import anyfree.tools.wlan.PrivateDnsState
import anyfree.tools.wlan.QrImport
import anyfree.tools.wlan.SingBoxEngine
import anyfree.tools.wlan.SingBoxVpnService
import anyfree.tools.wlan.SplitExit
import anyfree.tools.wlan.TunnelState
import anyfree.tools.wlan.UserRule
import anyfree.tools.wlan.UserRuleAction
import anyfree.tools.wlan.UserRules
import anyfree.tools.wlan.VpnConfig
import anyfree.tools.wlan.VpnConfigStore
import anyfree.tools.wlan.VpnProtocol
import anyfree.tools.wlan.WattRoute
import anyfree.tools.wlan.WireGuardEngine
import anyfree.tools.wlan.adBlockDetailStatus
import anyfree.tools.wlan.blockStatsLabel
import anyfree.tools.wlan.defaultVpnConfig
import anyfree.tools.wlan.filterDirectApps
import anyfree.tools.wlan.nodeCandidates
import anyfree.tools.wlan.nodeLatencyLabel
import anyfree.tools.wlan.pickFastestNode
import anyfree.tools.wlan.readConfigTextCapped
import anyfree.tools.wlan.sortDirectApps
import anyfree.tools.wlan.trafficSuffix
import anyfree.tools.wlan.userRulesSummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

@Composable
private fun AdBlockStatusText(
    active: Boolean,
    adBlock: Boolean,
    route: FilterRoute,
    sbStatus: EngineStatus,
    adBlockHealth: AdBlockHealth,
    ruleCount: Int,
    engineStatus: EngineStatus
) {
    val blockStats by BlockStats.state.collectAsStateWhenActive(active)
    val label = blockStatsLabel(blockStats, blockToday(active))
    Text(
        route.notice(adBlock) ?: if (adBlock && engineStatus == EngineStatus.STOPPED && sbStatus == EngineStatus.STOPPED)
            "通道未开启 · Root 状态见下方" else adBlockDetailStatus(
            adBlock = adBlock,
            sbRunning = sbStatus == EngineStatus.RUNNING,
            health = adBlockHealth,
            ruleCount = ruleCount,
            blockLabel = label,
            engineRunning = engineStatus == EngineStatus.RUNNING,
            engineStarting = engineStatus == EngineStatus.STARTING
        ),
        fontSize = 13.sp, color = if (route.mismatch(adBlock)) WarmText else Muted,
        modifier = Modifier.padding(end = 8.dp)
    )
}

@Composable
internal fun FilterRetry(route: FilterRoute, preferred: Boolean, retry: () -> Unit) {
    AnimatedVisibility(route.mismatch(preferred) && !route.updating) {
        Column {
            HorizontalDivider(color = Line)
            RowItem("重新应用", when {
                route.limited && preferred -> "修复规则"
                preferred -> "开启拦截"
                else -> "关闭拦截"
            }, tone = Primary, onClick = retry)
        }
    }
}

private class NodeMeasurement {
    val completed = MutableStateFlow(0)
    var job: Job? = null
    var maySelect = true
}

@Composable
internal fun NodeProbeRow(total: Int, completed: Int?, onClick: () -> Unit) {
    val measuring = completed != null
    RowItem(if (measuring) "停止测速" else "选低延迟入口",
        if (measuring) "$completed / $total" else "$total 个候选",
        tone = if (measuring) Primary else Ink, onClick = onClick)
    AnimatedVisibility(measuring) {
        val progress = animateFloatAsState((completed ?: total).toFloat() / total.coerceAtLeast(1), PageMotion, label = "nodeProgress")
        LinearProgressIndicator(progress = { progress.value.coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth().padding(bottom = 14.dp).height(4.dp), color = Primary, trackColor = Track)
    }
}

@Composable
internal fun ExitCheckRow(exit: SplitExit, retry: () -> Unit) {
    val pending = exit.phase == ExitPhase.CHECKING || exit.phase == ExitPhase.RETRYING
    val disabled = pending || exit.phase == ExitPhase.OFFLINE || exit.phase == ExitPhase.DISCONNECTED ||
        exit.phase == ExitPhase.STANDBY
    val label = when {
        disabled -> exit.phase.title
        exit.activeFile != null -> "${exit.delays.size} 个出口有回复"
        else -> exit.phase.title
    }
    if (disabled) {
        SectionCaption(label, Modifier.padding(vertical = 12.dp))
    } else {
        RowItem(label, "复测出口", tone = Primary, onClick = retry)
    }
    SectionCaption("出口测隧道内的 HTTPS 回复。入口仅测到服务器的延迟，不能证明分流可用。",
        Modifier.padding(bottom = 12.dp))
}

@Composable
private fun ConnectTrafficNotice(
    active: Boolean,
    sbStatus: EngineStatus,
    sbName: String,
    wgStatus: EngineStatus,
    wgName: String
) {
    val context = LocalContext.current
    val sbTraffic by SingBoxEngine.traffic.collectAsStateWhenActive(active)
    var wgTraffic by remember { mutableStateOf<Pair<Long, Long>?>(null) }
    // WireGuard 流量轮询只在连接页可见时跑：进后台/息屏还每 2 秒
    // 问一次内核纯耗电，回前台立刻重问；停轮询不清旧数，
    // 免得回前台先闪一下没数字
    val started = rememberStarted()
    LaunchedEffect(wgStatus, active, started) {
        if (!shouldCollect(active, started)) return@LaunchedEffect
        while (wgStatus == EngineStatus.RUNNING) {
            wgTraffic = withContext(Dispatchers.IO) { WireGuardEngine.trafficBytes(context) }
            delay(2000)
        }
        wgTraffic = null
    }
    if (sbStatus == EngineStatus.RUNNING) {
        SplitRoutes(sbName)
        Notice(trafficSuffix(sbTraffic).trim().removePrefix("·").trim())
    } else if (wgStatus == EngineStatus.RUNNING) {
        val traffic = trafficSuffix(
            wgTraffic?.let { EngineTraffic(it.first, it.second) }
        )
        Notice("$wgName$traffic")
    }
}

private const val DIRECT_EXCEPTIONS = "直连例外"

@Composable
fun ConnectScreen(
    active: Boolean = true,
    initialSub: String? = null,
    initialConfigs: List<VpnConfig>? = null,
    homeSheet: MutableState<String?>? = null,
    showHome: Boolean = false
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val adBlock by EnginePrefs.filterState(context).collectAsState()
    val vpnDisabled by EnginePrefs.directState(context).collectAsState()
    val fallback by EnginePrefs.fallbackState(context).collectAsState()
    val engineStatus by TunnelState.status.collectAsState()
    // 拦截计数/流量是高频流，只在对应行叶子收集，不陪整页重组
    val alwaysOn by AlwaysOnState.info.collectAsState()
    val connectionSheet = rememberSaveable { mutableStateOf(initialSub) }
    var sub by (if (showHome) requireNotNull(homeSheet) else connectionSheet)
    val homeNotice = remember { mutableStateOf("") }
    val connectionNotice = remember { mutableStateOf("") }
    var notice by (if (showHome) homeNotice else connectionNotice)
    var configs by remember { mutableStateOf(initialConfigs.orEmpty()) }
    var selectedFile by remember { mutableStateOf<String?>(null) }
    val adBlockHealth by AdBlock.health.collectAsState()
    // 条数只读已加载的表：为显示数字强行加载 13MB 大表常驻内存，
    // 全开/没开直连时纯属白耗；表真被引擎加载后健康状态变化会重读
    val ruleCount = remember(adBlockHealth) { AdBlock.loadedRuleCount() ?: -1 }
    val wgStatus by WireGuardEngine.status.collectAsState()
    val wgName by WireGuardEngine.runningName.collectAsState()
    val sbStatus by SingBoxEngine.status.collectAsState()
    val sbName by SingBoxEngine.runningName.collectAsState()
    val exit by SingBoxEngine.exit.collectAsStateWhenActive(active)
    val sbActiveFile = exit.activeFile
    fun retestExit() {
        notice = if (SingBoxVpnService.retest(context)) "" else "未能复测，请检查通道状态"
    }
    var confirmDelete by remember { mutableStateOf(false) }
    val routeResults by WattRoute.results.collectAsStateWhenActive(active && sub == "连接自检")
    val routeProbing by WattRoute.probing.collectAsStateWhenActive(active && sub == "连接自检")
    var health by remember { mutableStateOf<HealthReport?>(null) }
    var healthRunning by remember { mutableStateOf(false) }
    var privateDnsStrict by remember { mutableStateOf(false) }
    var keepAliveMissing by remember { mutableStateOf(false) }
    var backgroundRestricted by remember { mutableStateOf(false) }
    var notification by remember { mutableStateOf<NoticePermissionState>(NoticePermissionState.Unknown) }
    val session by AlwaysOnState.session.collectAsState()
    var resumeTick by remember { mutableIntStateOf(0) }
    var myRules by remember { mutableStateOf<List<UserRule>>(emptyList()) }
    var myRuleInput by remember { mutableStateOf("") }
    val nodeLatencies by NodeProbe.latencies.collectAsStateWhenActive(active && sub == "节点管理")
    var measurement by remember { mutableStateOf<NodeMeasurement?>(null) }
    fun stopMeasuring() {
        measurement?.job?.cancel()
        measurement = null
    }
    var directApps by remember { mutableStateOf<List<DirectApp>>(emptyList()) }
    var directLoading by remember { mutableStateOf(false) }
    var directSelected by remember { mutableStateOf(DirectApps.packages(context)) }
    var directSites by remember { mutableStateOf(EnginePrefs.preferDirectSites(context)) }
    var directQuery by remember { mutableStateOf("") }
    var directDirty by remember { mutableStateOf(false) }
    fun applyDirectChanges() {
        if (!directDirty) return
        directDirty = false
        SingBoxEngine.reloadIfRunning(context.applicationContext)
    }
    // 直连应用排序只在进二级页时按已选排一次（见 sub 里 directOrder）
    var directEntryTick by remember { mutableIntStateOf(0) }
    LaunchedEffect(connectionSheet.value, active, showHome) {
        if (!active || showHome || connectionSheet.value != DIRECT_EXCEPTIONS) return@LaunchedEffect
        directLoading = true
        directApps = withContext(Dispatchers.IO) { DirectApps.installed(context) }
        directLoading = false
    }
    var confirmExport by remember { mutableStateOf(false) }
    var credentialFormOpen by remember { mutableStateOf(false) }
    var credentialUser by remember { mutableStateOf("") }
    var credentialPass by remember { mutableStateOf("") }
    // 配置列表/我的规则的多次 IO 读并发在途时只认最后发起的，
    // 旧结果晚回来不许盖新列表；手动点选另记一代，刷新期间
    // 用户点过的节点（删除目标）不许被刷新结果换回去
    val refreshGate = remember { LatestWinsGate() }
    val selectionGate = remember { LatestWinsGate() }
    val ruleGate = remember { LatestWinsGate() }
    var ruleSaving by remember { mutableStateOf(false) }

    fun chooseNode(config: VpnConfig) {
        stopMeasuring()
        if (config.protocol == VpnProtocol.WIREGUARD || configs.none { it.protocol == VpnProtocol.WIREGUARD }) {
            VpnConfigStore.select(context, config.fileName)
        }
        selectionGate.invalidate()
        confirmDelete = false
        if (selectedFile != config.fileName) {
            credentialPass = ""
            credentialUser = ""
        }
        selectedFile = config.fileName
        credentialFormOpen = config.needsCredentials && !config.hasCredentials
        notice = if (credentialFormOpen) "缺账号密码" else ""
        if (credentialFormOpen || EnginePrefs.vpnDisabled(context)) return
        if (anyEngineActive(SingBoxEngine.status.value) || TunnelState.status.value == EngineStatus.RUNNING) {
            SingBoxEngine.selectNode(context, config)
        }
    }

    // 配置列表首次/导入后要重读重解析几十份文件（含私钥原文），
    // 放主线程就是点开连接页/导入完卡一下；读盘解析走 IO，
    // 回主线程只换状态
    suspend fun refresh(selectionAtStart: Long = selectionGate.currentToken()) {
        val token = refreshGate.begin()
        val (list, picked) = withContext(Dispatchers.IO) {
            val list = VpnConfigStore.list(context)
            // selectedFile 是删除目标；「已选」显示默认配置（WireGuard 优先）
            val picked = list.firstOrNull {
                it.fileName == VpnConfigStore.selected(context)
            }?.fileName ?: defaultVpnConfig(list, null)?.fileName
            list to picked
        }
        // 已有更新的刷新在途：这份是旧账，写回会把已删配置盖回
        // 列表、延迟也按旧名单剪，整份丢弃等新的那份
        if (!refreshGate.isCurrent(token)) return
        // 删掉的配置别留着旧延迟，新导入的同名配置不能继承
        NodeProbe.pruneLatencies(list.map { it.fileName }.toSet())
        configs = list
        // 刷新期间用户手动点过节点就保留他的选择（删除目标不能
        // 被换回去）；他点的那份已不在列表里才退回默认
        if (selectionGate.isCurrent(selectionAtStart) ||
            list.none { it.fileName == selectedFile }
        ) {
            if (picked != selectedFile) confirmDelete = false
            selectedFile = picked
        }
    }

    // 我的规则重读走 IO+最新赢：点入口时主线程同步读，备份恢复
    // 进上万条后首次解析就卡在点击上；旧读晚回来也不许盖新规则
    fun reloadMyRules(force: Boolean = false) {
        // 保存中不另起重读抢令牌：保存完成自己会写回最新规则，
        // 抢了只会让它误判被接管、输入框不清。force 是保存被
        // 备份恢复接管后主动收敛，那次必须读
        if (ruleSaving && !force) return
        val token = ruleGate.begin()
        scope.launch {
            val rules = withContext(Dispatchers.IO) { UserRules.all(context) }
            if (ruleGate.isCurrent(token)) myRules = rules
        }
    }

    fun saveRule(host: String, action: UserRuleAction?) {
        if (ruleSaving) return
        ruleSaving = true
        notice = ""
        val input = myRuleInput
        val token = ruleGate.begin()
        scope.launch {
            try {
                val saved = withContext(Dispatchers.IO) {
                    runCatching { if (UserRules.set(context, host, action)) UserRules.all(context) else null }.getOrNull()
                }
                if (saved != null) SingBoxEngine.reloadIfRunning(context)
                if (!ruleGate.isCurrent(token)) {
                    reloadMyRules(force = true)
                } else if (saved == null) {
                    if (sub == CUSTOM_RULES) notice = "保存失败，原规则未变"
                } else {
                    myRules = saved
                    if (sub == CUSTOM_RULES && myRuleInput == input) {
                        if (action != null) myRuleInput = ""
                        notice = when (action) {
                            null -> "已删除"
                            UserRuleAction.BLOCK -> "已加入拦截"
                            UserRuleAction.ALLOW -> "已加入放行"
                        }
                    }
                }
            } finally {
                ruleSaving = false
            }
        }
    }

    LaunchedEffect(Unit) { BlockStats.ensureLoaded(context) }
    LaunchedEffect(active, sub) {
        if (active && (sub == "广告拦截" || sub == CUSTOM_RULES)) reloadMyRules()
    }

    // 私人 DNS 严格模式会绕过拦截、没放行保活可能被后台清掉，
    // 都只在真有问题时露一行。引擎状态变了重读，回前台也重读：
    // 从系统设置改完直接回来，提示能自己消失，不用等下次开关引擎
    val activity = context as? ComponentActivity
    DisposableEffect(activity) {
        val lifecycle = activity?.lifecycle
        if (lifecycle == null) {
            onDispose { }
        } else {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) resumeTick++
                if (event == Lifecycle.Event.ON_STOP) applyDirectChanges()
            }
            lifecycle.addObserver(observer)
            onDispose { lifecycle.removeObserver(observer) }
        }
    }
    LaunchedEffect(active, engineStatus, sbStatus, wgStatus, resumeTick, session) {
        // 预热组合/隐藏页不查外部状态，切回来时 active 变化会重查
        if (!active) return@LaunchedEffect
        privateDnsStrict =
            PrivateDns.read(context) is PrivateDnsState.Strict
        keepAliveMissing =
            KeepAlive.read(context) is KeepAliveState.NotExempt
        backgroundRestricted = KeepAlive.backgroundRestricted(context) == true
        notification = NoticePermission.read(context)
    }

    // 切页/进后台/息屏清掉没保存的密码、解除删除与导出的待确认，
    // 保活不等于把密码和已武装的危险动作一直留着（见 shouldDisarm）
    val started = rememberStarted()
    LaunchedEffect(started) {
        if (!started) {
            stopMeasuring()
            myRuleInput = ""
        }
    }
    LaunchedEffect(active, started, showHome) {
        if (shouldDisarm(active, started) || showHome) {
            measurement?.maySelect = false
            applyDirectChanges()
            credentialPass = ""
            confirmDelete = false
            confirmExport = false
        }
    }

    // 首次数据等真切到连接页再读：四页预热组合时就读，
    // 只看首页也要白解析几十份配置和上万条规则。
    // 切页取消加载时不标记已加载，下次切回来重读，不留空列表
    var initialLoaded by remember { mutableStateOf(initialConfigs != null) }
    LaunchedEffect(active, showHome) {
        if (!shouldLoadOnActive(active && !showHome, initialLoaded)) return@LaunchedEffect
        refresh()
        initialLoaded = true
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                val name = queryDisplayName(context, uri) ?: "配置"
                // 封顶读：误选大文件不整份读进内存，超限走下面「读不了」
                val text = runCatching {
                    context.contentResolver.openInputStream(uri)
                        ?.use { readConfigTextCapped(it) }
                }.getOrNull()
                val imported = if (text == null) ParseResult.Err("读不了这个文件")
                else VpnConfigStore.import(context, name, text)
                // 选默认要扫配置列表，留在 IO 不回主线程
                if (imported is ParseResult.Ok) {
                    VpnConfigStore.selectOnImport(context, imported.config)
                }
                imported
            }
            notice = when (result) {
                is ParseResult.Ok -> {
                    SingBoxEngine.joinPoolIfRunning(context)
                    ""
                }
                is ParseResult.Err -> result.reason
            }
            refresh()
        }
    }

    val qrLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            // 解出的原文含私钥：直接导入，不显示、不记日志
            val result = withContext(Dispatchers.IO) {
                val text = QrImport.decodeImage(context, uri)
                val imported = if (text == null) ParseResult.Err("没认出二维码")
                else VpnConfigStore.importUnique(context, "二维码配置", text)
                if (imported is ParseResult.Ok) {
                    VpnConfigStore.selectOnImport(context, imported.config)
                }
                imported
            }
            notice = when (result) {
                is ParseResult.Ok -> {
                    SingBoxEngine.joinPoolIfRunning(context)
                    ""
                }
                is ParseResult.Err -> result.reason
            }
            refresh()
        }
    }

    val backupExportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val count = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        AppBackup.export(context, out)
                    } ?: -1
                }.getOrDefault(-1)
            }
            notice = if (count >= 0) "已备份 $count 个配置" else "备份失败"
        }
    }

    val backupRestoreLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        AppBackup.restore(context, input)
                    }
                }.getOrNull()
            }
            if (result == null) {
                notice = "不是备份文件"
            } else {
                // 恢复是最新真相：在途的规则旧读/旧写回来不许盖它
                // （旧写真落了盘时由它自己触发重读收敛，见规则增删）
                ruleGate.invalidate()
                myRules = UserRules.all(context)
                directSelected = DirectApps.packages(context)
                directSites = EnginePrefs.preferDirectSites(context)
                SingBoxEngine.reloadIfRunning(context)
                LocalVpnService.restartIfRunning(context, force = true)
                notice = "已恢复 ${result.configsAdded} 个配置" +
                    if (result.configsSkipped > 0) {
                        "，跳过 ${result.configsSkipped} 个已有的"
                    } else ""
            }
            refresh()
        }
    }

    fun closeSheet() {
        if (sub == DIRECT_EXCEPTIONS) applyDirectChanges()
        if (sub == "节点管理") stopMeasuring()
        if (sub == CUSTOM_RULES) {
            myRuleInput = ""
            sub = "广告拦截"
            notice = ""
            return
        }
        if (showHome) notice = ""
        sub = null
            credentialPass = ""
            confirmExport = false
            confirmDelete = false
    }
    val connectionMain: @Composable () -> Unit = {
    Page("连接") {
        val deciding by AutoOptimize.deciding.collectAsState()
        val panel = connectionPanel(sbStatus, wgStatus, engineStatus, deciding,
            !vpnDisabled && configs.isNotEmpty(), initialLoaded)
        ModePicker(vpnDisabled) { direct ->
            notice = AutoOptimize.changeMode(context, direct).orEmpty()
        }
        Spacer(Modifier.height(12.dp))
        AppCard(contentPadding = 18.dp) {
            SectionCaption(when {
                panel.status == EngineStatus.FAILED -> SingBoxEngine.lastError.ifEmpty { "未能建立通道" }
                panel.status == EngineStatus.STARTING -> "正在准备通道"
                sbStatus == EngineStatus.RUNNING -> exit.detail
                wgStatus == EngineStatus.RUNNING -> "全部流量走 VPN"
                engineStatus == EngineStatus.RUNNING && alwaysOn?.lockdown == true -> "系统锁定会阻止直连"
                engineStatus == EngineStatus.RUNNING && fallback -> retryLabel(active && sub == null)
                panel.status == EngineStatus.RUNNING || vpnDisabled -> "所有流量直接访问"
                !initialLoaded -> "正在读取节点"
                configs.isEmpty() -> "没有节点，连接时使用直连"
                else -> SPLIT_POLICY
            })
            ConnectTrafficNotice(active && sub == null, sbStatus,
                if (sbActiveFile != null) sbName else "尚未验证", wgStatus, wgName)
            if (engineStatus == EngineStatus.RUNNING && panel.status == EngineStatus.RUNNING &&
                !anyEngineActive(sbStatus, wgStatus) && fallback && !vpnDisabled) {
                Notice(listOf(SingBoxEngine.lastError, "点上方分流选项重试").filter { it.isNotBlank() }.joinToString(" · "))
            }
        }
        Notice(notice)
        Section("线路与分流") {
            RowItem("节点管理", when {
                !initialLoaded -> "读取中"
                configs.isEmpty() -> "添加节点"
                else -> "${configs.size} 个"
            }, sheet = "节点管理") {
                sub = "节点管理"
                notice = ""
            }
            HorizontalDivider(color = Line)
            RowItem(
                DIRECT_EXCEPTIONS,
                listOfNotNull(if (directSites) "优选站点" else null,
                    if (directSelected.isEmpty()) null else "${directSelected.size} 个应用").joinToString(" · ").ifEmpty { "无" },
                sheet = DIRECT_EXCEPTIONS
            ) {
                sub = DIRECT_EXCEPTIONS
                notice = ""
                directEntryTick++
            }
            HorizontalDivider(color = Line)
            SplitExplanation()
        }
        Section("运行与维护") {
            RowItem("备份与恢复", if (configs.isEmpty()) "" else "${configs.size} 个配置", sheet = "备份") {
                confirmExport = false
                sub = "备份"
                notice = ""
            }
            HorizontalDivider(color = Line)
            RowItem(
                "连接自检",
                when {
                    healthRunning -> "检测中"
                    health == null -> "未测"
                    else -> health!!.verdict
                }, sheet = "连接自检"
            ) {
                sub = "连接自检"
                notice = ""
            }
            HorizontalDivider(color = Line)
            RowItem("后台保活", when {
                backgroundRestricted -> "后台受限"
                keepAliveMissing -> "电池受限"
                notification == NoticePermissionState.Denied && (session != null || NoticePermission.askedBefore(context)) -> "通知未开"
                alwaysOn?.alwaysOn == true -> "系统常开"
                else -> "Wi-Fi · Hosts"
            }, sheet = "后台保活") {
                sub = "后台保活"
                notice = ""
            }
        }
        var report by remember { mutableStateOf("") }
        LaunchedEffect(active, sub) {
            if (active && sub == null) report = withContext(Dispatchers.IO) { anyfree.tools.wlan.lastFailure(context) }
        }
        if (report.isNotBlank()) {
            val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
            RowItem("复制异常记录", "") {
                clipboard.setText(androidx.compose.ui.text.AnnotatedString(report))
                notice = "已复制"
            }
        }
    }
    }
    val sheetContent: @Composable (String, Boolean) -> Unit = { title, foreground ->
            when (title) {
                "后台保活" -> RootPanel(foreground && started, resumeTick, alwaysOn, notification) {
                    resumeTick++
                }
                "节点管理" -> {
                    val hasNodes = configs.isNotEmpty()
                    var showImport by rememberSaveable { mutableStateOf(false) }
                    val change by SingBoxEngine.nodeChange.collectAsState()
                    val feedback = notice.ifEmpty { change?.notice(selectedFile).orEmpty() }
                    AnimatedContent(feedback, transitionSpec = { contentMotion() }, label = "nodeFeedback") { message ->
                        if (message.isNotEmpty()) Column {
                            Notice(message)
                            Spacer(Modifier.height(12.dp))
                        }
                    }
                    Group {
                        val total = remember(configs) { nodeCandidates(configs).size }
                        if (sbStatus == EngineStatus.RUNNING) {
                            ExitCheckRow(exit, ::retestExit)
                            HorizontalDivider(color = Line)
                        }
                        if (total >= 2) {
                            NodeProbeRow(total, measurement?.completed?.collectAsStateWhenActive(foreground)?.value) {
                                if (measurement != null) {
                                    stopMeasuring()
                                    return@NodeProbeRow
                                }
                                notice = ""
                                val snapshot = configs
                                val pick = NodePick(selectionGate.currentToken())
                                val task = NodeMeasurement()
                                measurement = task
                                task.job = scope.launch {
                                    val latencies = try {
                                        runInterruptible(Dispatchers.IO) {
                                            NodeProbe.probeAll(snapshot, pick.network) { task.completed.value = it }
                                        }
                                    } finally {
                                        if (measurement === task) measurement = null
                                    }
                                    if (!pick.current(selectionGate.currentToken()) || snapshot != configs) return@launch
                                    if (latencies.isEmpty() || pick.network != NodeProbe.currentGeneration()) {
                                        // 测速中途切了网，这批是上一张网的答案
                                        notice = "网络变了，再测一次"
                                        return@launch
                                    }
                                    val winner = pickFastestNode(
                                        snapshot, latencies, VpnConfigStore.selected(context)
                                    )
                                    if (winner == null) {
                                        notice = "都测不通，没换"
                                        return@launch
                                    }
                                    if (!task.maySelect) {
                                        notice = "入口测速已完成，切页后保留原线路"
                                        return@launch
                                    }
                                    chooseNode(winner)
                                }
                            }
                            HorizontalDivider(color = Line)
                        }
                        if (hasNodes) {
                            RowItem("添加节点", if (showImport) "收起" else "") { showImport = !showImport }
                        }
                        AnimatedVisibility(visible = showImport || !hasNodes) {
                            Column {
                                RowItem("导入配置", "") {
                                    importLauncher.launch(arrayOf("*/*"))
                                }
                                HorizontalDivider(color = Line)
                                RowItem("粘贴导入", "") {
                                    // 剪贴板里的配置含私钥：直接导入，不显示、不记日志
                                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE)
                                        as? ClipboardManager
                                    val text = clipboard?.primaryClip
                                        ?.takeIf { it.itemCount > 0 }
                                        ?.getItemAt(0)?.coerceToText(context)?.toString()
                                    if (text.isNullOrBlank()) {
                                        notice = "剪贴板是空的"
                                    } else {
                                        scope.launch {
                                            val result = withContext(Dispatchers.IO) {
                                                val imported = VpnConfigStore.importUnique(
                                                    context, "粘贴配置", text
                                                )
                                                if (imported is ParseResult.Ok) {
                                                    VpnConfigStore.selectOnImport(
                                                        context, imported.config
                                                    )
                                                }
                                                imported
                                            }
                                            notice = when (result) {
                                                is ParseResult.Ok -> {
                                                    SingBoxEngine.joinPoolIfRunning(context)
                                                    ""
                                                }
                                                is ParseResult.Err -> result.reason
                                            }
                                            refresh()
                                        }
                                    }
                                }
                                HorizontalDivider(color = Line)
                                RowItem("二维码导入", "") {
                                    qrLauncher.launch(arrayOf("image/*"))
                                }
                                HorizontalDivider(color = Line)
                                RowItem("Proton 配置", "") {
                                    // 官网下载要登录，绕不过；下完回来点导入就行
                                    val intent = Intent(
                                        Intent.ACTION_VIEW,
                                        Uri.parse("https://account.protonvpn.com/downloads#wireguard-configuration")
                                    )
                                    notice = runCatching { context.startActivity(intent) }
                                        .fold({ "" }, { "打不开" })
                                }
                            }
                        }
                    }
                    if (hasNodes) {
                        Section("节点列表") {
                            // 「已选」是默认配置：WireGuard 优先，OpenVPN 备胎不抢
                            val defaultFile = remember(configs, selectedFile) {
                                defaultVpnConfig(configs, VpnConfigStore.selected(context))?.fileName
                            }
                            configs.forEachIndexed { index, config ->
                                if (index > 0) HorizontalDivider(color = Line)
                                RowItem(
                                    config.name,
                                    exit.delays[config.fileName]?.let { delay ->
                                        if (config.fileName == sbActiveFile) "在用 · $delay ms" else "出口 · $delay ms"
                                    } ?: nodeLatencyLabel(
                                        when {
                                            // 内核实际在用的节点（含自动切到的备胎）
                                            config.fileName == sbActiveFile -> "在用"
                                            config.fileName == defaultFile -> "已选"
                                            else -> config.protocol.label
                                        },
                                        measured = config.fileName in nodeLatencies,
                                        latencyMs = nodeLatencies[config.fileName]
                                    ),
                                    tone = if (config.fileName == sbActiveFile || config.fileName == defaultFile) Primary else Ink
                                ) {
                                    chooseNode(config)
                                }
                            }
                        }
                        if (selectedFile != null) {
                            Section("所选配置") {
                                val credentialTarget = configs.firstOrNull { it.fileName == selectedFile }
                                if (credentialTarget != null) {
                                    RowItem(if (confirmDelete) "确认删除" else "删除配置", credentialTarget.name, tone = Danger) {
                                        if (!confirmDelete) { confirmDelete = true; notice = ""; return@RowItem }
                                        confirmDelete = false
                                        val targetName = credentialTarget.name
                                        stopMeasuring()
                                        if (wgStatus == EngineStatus.RUNNING && wgName == targetName) {
                                            WireGuardEngine.stop(context)
                                        }
                                        val targetFile = credentialTarget.fileName
                                        // 先从列表拿掉立刻反馈，删文件/重读剩下的走 IO 不卡点击；
                                        // 在途旧刷新作废，不许把刚删的盖回来
                                        refreshGate.invalidate()
                                        val deletion = selectionGate.begin()
                                        configs = configs.filter { it.fileName != targetFile }
                                        selectedFile = null
                                        credentialPass = ""
                                        credentialUser = ""
                                        credentialFormOpen = false
                                        notice = ""
                                        scope.launch {
                                            // delete 内部只清被删配置自己的已选记录，不误清默认
                                            val (deleted, next) = withContext(Dispatchers.IO) {
                                                val deleted = VpnConfigStore.delete(context, targetFile)
                                                deleted to VpnConfigStore.defaultConfig(context)
                                            }
                                            val sameSelection = selectionGate.isCurrent(deletion)
                                            if (deleted) SingBoxEngine.onNodeRemoved(context, targetFile, next, sameSelection)
                                            else if (sameSelection && sub == "节点管理") notice = "删除失败，配置仍保留"
                                            refresh(deletion)
                                        }
                                    }
                                }
                                if (credentialTarget != null && credentialTarget.protocol == VpnProtocol.OPENVPN &&
                                    (credentialTarget.needsCredentials || credentialTarget.hasCredentials)
                                ) {
                                    HorizontalDivider(color = Line)
                                    RowItem(
                                        "OpenVPN 账号",
                                        if (credentialTarget.hasCredentials) "已填" else "未填"
                                    ) {
                                        credentialFormOpen = !credentialFormOpen
                                        notice = ""
                                    }
                                    if (credentialFormOpen) {
                                        OutlinedTextField(
                                            value = credentialUser,
                                            onValueChange = { credentialUser = it },
                                            label = { Text("账号") },
                                            singleLine = true,
                                            modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)
                                        )
                                        OutlinedTextField(
                                            value = credentialPass,
                                            onValueChange = { credentialPass = it },
                                            label = { Text("密码") },
                                            singleLine = true,
                                            visualTransformation = PasswordVisualTransformation(),
                                            modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)
                                        )
                                        ActionButton(
                                            label = "保存",
                                            onClick = {
                                                val user = credentialUser
                                                val pass = credentialPass
                                                val editing = selectionGate.currentToken()
                                                scope.launch {
                                                    val ok = withContext(Dispatchers.IO) {
                                                        VpnConfigStore.saveCredentials(
                                                            context, credentialTarget.fileName, user, pass
                                                        )
                                                    }
                                                    if (!selectionGate.isCurrent(editing)) return@launch
                                                    if (ok) {
                                                        credentialUser = ""
                                                        credentialPass = ""
                                                        credentialFormOpen = false
                                                        notice = ""
                                                        refresh()
                                                        // 正在跑这个配置就重连，立刻用新账号
                                                        if (selectionGate.isCurrent(editing) &&
                                                            SingBoxEngine.primaryFileName == credentialTarget.fileName) {
                                                            SingBoxEngine.reloadIfRunning(context)
                                                        }
                                                    } else {
                                                        notice = "保存失败"
                                                    }
                                                }
                                            },
                                            enabled = credentialUser.isNotBlank() && credentialPass.isNotBlank(),
                                            modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                DIRECT_EXCEPTIONS -> {
            Group {
                SettingSwitch("国际站点优选直连", "GitHub、Steam 等", directSites) { enabled ->
                    directSites = enabled
                    EnginePrefs.setPreferDirectSites(context, enabled)
                    directDirty = true
                }
                HorizontalDivider(color = Line)
                if (directDirty && anyEngineActive(sbStatus)) {
                    RowItem("立即应用", "或离开时应用", onClick = ::applyDirectChanges)
                } else if (directDirty) Notice("下次分流时使用")
                OutlinedTextField(
                    value = directQuery,
                    onValueChange = { directQuery = it },
                    placeholder = { Text("搜索应用或包名") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)
                )
                // 已选排前面，但只在进页/列表重读完时排一次：勾选当场
                // 重排的话，刚点的行飞到顶上、下一行滑到手指底下，
                // 连点同一位置就误勾了别的应用。勾选只改「直连」标记，
                // 行原地不动；退出再进来才按已选重新排前。
                // 一次最多画 80 行，搜一下就窄了，免得展开卡
                val directOrder = remember(directApps, directEntryTick) {
                    sortDirectApps(directApps, directSelected)
                }
                val directShown = remember(directOrder, directQuery) {
                    filterDirectApps(directOrder, directQuery)
                }
                if (directShown.isEmpty()) {
                    Notice(when {
                        directLoading -> "正在读取应用…"
                        directQuery.isNotBlank() -> "没有匹配的应用"
                        else -> "暂无可选应用"
                    })
                }
                directShown.take(80).forEach { app ->
                    // 按包名认行：勾选后已选排前整行上移复用，不全表重组
                    key(app.packageName) {
                        val selected = app.packageName in directSelected
                        HorizontalDivider(color = Line)
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable {
                                    DirectApps.setSelected(
                                        context, app.packageName, !selected
                                    )
                                    directSelected = DirectApps.packages(context)
                                    directDirty = true
                                    notice = ""
                                }
                                .padding(vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                app.label, fontSize = 15.sp, color = Ink,
                                modifier = Modifier.weight(1f)
                            )
                            if (selected) {
                                Text(
                                    "直连", fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold, color = Ink
                                )
                            }
                        }
                    }
                }
                if (directShown.size > 80) {
                    HorizontalDivider(color = Line)
                    RowItem("还有 ${directShown.size - 80} 个", "搜应用缩小")
                }
            }
                    Notice(notice)
                }
                CUSTOM_RULES -> RuleEditor(myRules, myRuleInput, ruleSaving, notice, {
                    myRuleInput = it
                    notice = ""
                }, ::saveRule)
                "广告拦截" -> {
        Group {
            val route = currentFilterRoute()
            if (privateDnsStrict) {
                RowItem("私人 DNS", "开着，拦截会漏") {
                    // 没有公开的私人 DNS 设置入口，跳无线设置再点进去
                    runCatching {
                        context.startActivity(
                            Intent(Settings.ACTION_WIRELESS_SETTINGS)
                        )
                    }
                }
                HorizontalDivider(color = Line)
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("广告拦截", fontSize = 16.sp, color = Ink)
                    AdBlockStatusText(
                        foreground, adBlock, route, sbStatus, adBlockHealth, ruleCount, engineStatus
                    )
                }
                Switch(
                    checked = adBlock,
                    onCheckedChange = {
                        AutoOptimize.changeFilter(context, it)
                    },
                    colors = SwitchDefaults.colors(checkedTrackColor = Primary, checkedThumbColor = OnPrimary, uncheckedTrackColor = Chip, uncheckedThumbColor = Muted, uncheckedBorderColor = Color.Transparent)
                )
            }
            FilterRetry(route, adBlock) { AutoOptimize.applyFilter(context) }
            HorizontalDivider(color = Line)
            val root by RootBlock.status.collectAsState()
            RootProtection(root, adBlock)
            HorizontalDivider(color = Line)
            SplashProtection(adBlock)
            HorizontalDivider(color = Line)
            RowItem(CUSTOM_RULES, if (myRules.isEmpty()) "拦截与放行" else userRulesSummary(myRules), sheet = CUSTOM_RULES) {
                sub = CUSTOM_RULES
                notice = ""
            }
            HorizontalDivider(color = Line)
            BrowserFiltering(adBlock)
            BlockWeek(foreground)
        }
        Spacer(Modifier.height(16.dp))
        HttpsFilterGroup(foreground) { notice = it }
                    Notice(notice)
                }
                "备份" -> {
            Group {
                HorizontalDivider(color = Line)
                RowItem("导出备份", "") {
                    // 备份含全部配置私钥，导出前必须明说一次
                    confirmExport = true
                    notice = ""
                }
                if (confirmExport) {
                    Text(
                        "含私钥，别发给别人",
                        fontSize = 14.sp, color = Muted,
                        modifier = Modifier.padding(vertical = 6.dp)
                    )
                    ActionButton(
                        label = "确认导出",
                        onClick = {
                            confirmExport = false
                            val day = java.text.SimpleDateFormat(
                                "yyyyMMdd", java.util.Locale.US
                            ).format(java.util.Date())
                            backupExportLauncher.launch("anyfree-backup-$day.zip")
                        },
                        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)
                    )
                }
                HorizontalDivider(color = Line)
                RowItem("恢复备份", "") {
                    backupRestoreLauncher.launch(arrayOf("*/*"))
                }
            }
                    Notice(notice)
                }
                else -> {
        Group {
            RowItem(
                "选路测速",
                when {
                    routeProbing -> "测速中"
                    routeResults.isEmpty() -> "未测"
                    else -> "已优选 ${routeResults.size} 个"
                }
            ) {
                if (!routeProbing) {
                    notice = ""
                    WattRoute.probeAllAsync()
                }
            }
            routeResults.forEach { result ->
                HorizontalDivider(color = Line)
                RowItem(result.host, "${result.ip} · ${result.latencyMs}ms")
            }
            HorizontalDivider(color = Line)
            RowItem(
                "连接自检",
                when {
                    healthRunning -> "检测中"
                    health == null -> "未测"
                    else -> health!!.verdict
                }
            ) {
                if (!healthRunning) {
                    healthRunning = true
                    scope.launch {
                        health = withContext(Dispatchers.IO) {
                            HealthCheck.run(context)
                        }
                        healthRunning = false
                    }
                }
            }
            health?.let { report ->
                HorizontalDivider(color = Line)
                RowItem("出口", report.exitIpv4 ?: "查不到")
                HorizontalDivider(color = Line)
                RowItem("IPv6 出口", report.exitIpv6 ?: "无")
                HorizontalDivider(color = Line)
                RowItem("国内", probeText(report.domestic))
                HorizontalDivider(color = Line)
                RowItem("国际", probeText(report.international))
                HorizontalDivider(color = Line)
                RowItem(
                    "DNS",
                    when {
                        report.privateDnsServer != null ->
                            "私人 DNS 开着，拦截会漏"
                        report.dnsSuspicious -> "解析异常"
                        report.dnsMs == null -> "查不到"
                        else -> "${report.dnsMs}ms"
                    }
                )
            }
        }
                    Notice(notice)
                }
            }
    }
    RetainedPage(1, !showHome && (active || homeSheet == null)) {
        val visible = active && !showHome
        PageWithSub(visible, connectionSheet.value, ::closeSheet, main = connectionMain) { title ->
            sheetContent(title, visible && connectionSheet.value == title)
        }
    }
    if (homeSheet != null) RetainedPage(0, showHome) {
        val visible = active && showHome
        PageWithSub(visible, homeSheet.value, ::closeSheet,
            parentTitle = if (homeSheet.value == CUSTOM_RULES) "广告拦截" else null,
            animateFirst = visible, main = {}) { title ->
            sheetContent(title, visible && homeSheet.value == title)
        }
    }
}

private fun probeText(stats: anyfree.tools.wlan.ProbeStats): String =
    if (stats.avgMs == null) "不通"
    else "${stats.avgMs}ms" +
        (stats.jitterMs?.let { " · 抖动 ${it}ms" } ?: "") +
        (if (stats.lossPercent > 0) " · 丢包 ${stats.lossPercent}%" else "")

private fun queryDisplayName(context: Context, uri: Uri): String? =
    runCatching {
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (index >= 0 && cursor.moveToFirst()) cursor.getString(index) else null
        }
    }.getOrNull()


@Composable
private fun HttpsFilterGroup(active: Boolean, onNotice: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val proxyRunning by MitmProxy.running.collectAsState()
    // 拦截计数/事件每条请求都变：切走连接页（二级页还开着）或进后台
    // 就停收，不陪着重组看不见的界面；回来立刻拿最新值
    val proxyBlocked by MitmProxy.blockedCount.collectAsStateWhenActive(active)
    val proxyEvent by MitmProxy.lastEvent.collectAsStateWhenActive(active)
    var caState by remember { mutableStateOf("检查中") }
    var preparing by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf(false) }
    val manualInstall = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
    val export = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/x-x509-ca-cert")
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        preparing = true
        scope.launch {
            try {
                saved = withContext(Dispatchers.IO) {
                    runCatching {
                        val der = HttpsFilter.ensureCa(context).encoded
                        checkNotNull(context.contentResolver.openOutputStream(uri)).use { it.write(der) }
                    }.isSuccess
                }
                onNotice(if (saved) "" else "证书未保存，请检查手机锁屏和文件权限后重试")
            } finally {
                preparing = false
            }
        }
    }
    // 去系统设置装完证书回来要重读：页面保活后只读一次，
    // 装好了还写「未装」，用户只能反复点。回前台/切回本页都重读
    val started = rememberStarted()
    val resumed = rememberResumeTick()
    LaunchedEffect(active, started, resumed) {
        if (!shouldCollect(active, started)) return@LaunchedEffect
        caState = withContext(Dispatchers.IO) {
            if (HttpsFilter.caInstalled()) "已安装" else "未安装"
        }
    }
    Group {
        RowItem("HTTPS 证书", if (preparing) "处理中" else caState) {
            if (preparing) return@RowItem
            onNotice("")
            if (manualInstall) {
                runCatching { export.launch("AnyFREE-WLAN.crt") }.onFailure { onNotice("无法打开文件选择器") }
            } else {
                preparing = true
                scope.launch {
                    try {
                        val intent = withContext(Dispatchers.IO) { runCatching { HttpsFilter.installIntent(context) }.getOrNull() }
                        if (intent == null) onNotice("无法生成证书，请检查手机锁屏后重试")
                        else if (active) runCatching { context.startActivity(intent) }.onFailure { onNotice("无法打开证书安装器") }
                    } finally {
                        preparing = false
                    }
                }
            }
        }
        SectionCaption("域名拦截不需要证书。仅在需要 HTTPS 过滤并信任本机代理时安装。" +
            if (manualInstall && caState != "已安装") "点上方保存证书，再到系统安全设置选择「安装 CA 证书」。" else "",
            Modifier.padding(bottom = 10.dp))
        if (saved && caState != "已安装") {
            RowItem("已保存证书", "打开安全设置") {
                runCatching { context.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS)) }
                    .onFailure { onNotice("请手动打开系统安全设置") }
            }
        }
        HorizontalDivider(color = Line)
        RowItem(
            "过滤代理",
            if (proxyBlocked > 0) "已拦截 $proxyBlocked 条" else if (proxyRunning) "运行中" else "未开启"
        ) {
            if (proxyRunning) MitmProxy.stop() else MitmProxy.start(context)
        }
        if (proxyEvent.contains("开不了") || proxyEvent.contains("连不上") ||
            proxyEvent.contains("失败") || proxyEvent.contains("不信任")) Notice(proxyEvent)
    }
}
