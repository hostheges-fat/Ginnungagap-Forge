package anyfree.tools.wlan.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import anyfree.tools.wlan.AutoOptimize
import anyfree.tools.wlan.AlwaysOnState
import anyfree.tools.wlan.BlockStats
import anyfree.tools.wlan.EnginePrefs
import anyfree.tools.wlan.EngineStatus
import anyfree.tools.wlan.ExitPhase
import anyfree.tools.wlan.HomeProbeSchedule
import anyfree.tools.wlan.KeepAlive
import anyfree.tools.wlan.KeepAliveState
import anyfree.tools.wlan.NetworkWatch
import anyfree.tools.wlan.PrivateDns
import anyfree.tools.wlan.PrivateDnsState
import anyfree.tools.wlan.RootBlock
import anyfree.tools.wlan.RootStage
import anyfree.tools.wlan.RootTools
import anyfree.tools.wlan.ScoreHistory
import anyfree.tools.wlan.SingBoxEngine
import anyfree.tools.wlan.SingBoxVpnService
import anyfree.tools.wlan.SpeedSession
import anyfree.tools.wlan.StandbyPolicy
import anyfree.tools.wlan.TrafficSplitStats
import anyfree.tools.wlan.TunnelState
import anyfree.tools.wlan.WifiMonitor
import anyfree.tools.wlan.WifiReading
import anyfree.tools.wlan.WifiState
import anyfree.tools.wlan.WifiAccess
import anyfree.tools.wlan.WireGuardEngine
import anyfree.tools.wlan.openWifiPanel
import anyfree.tools.wlan.speedRoute
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun HomeScreen(active: Boolean = true, initialWifi: WifiState? = null, initialDetails: Boolean = false,
    open: (String) -> Unit = {}) {
    val context = LocalContext.current
    var details by rememberSaveable { mutableStateOf(initialDetails) }
    val scope = rememberCoroutineScope()
    val started = rememberStarted()
    val resumed = rememberResumeTick()
    val monitor = remember { WifiMonitor(context.applicationContext) }
    var radioTick by remember { mutableStateOf(0) }
    DisposableEffect(active, started, monitor) {
        val stop = if (active && started) monitor.watchRadio { radioTick++ } else null
        onDispose { stop?.invoke() }
    }
    val links by NetworkWatch.wifiLinks.collectAsStateWhenActive(active)
    val opening by RootTools.openingWifi.collectAsStateWhenActive(active)
    var reading by remember { mutableStateOf(initialWifi?.let { WifiReading(it) }) }
    val wifi = reading?.wifi ?: WifiState()
    val speed = remember(HomeProbeSchedule.networkKey(wifi)) {
        SpeedSession(resolve = { speedRoute(context.applicationContext, wifi) })
    }
    DisposableEffect(speed, started) {
        onDispose { speed.stop() }
    }
    var history by remember { mutableStateOf<List<ScoreHistory.Point>>(emptyList()) }
    var notice by remember { mutableStateOf("") }
    var restricted by remember { mutableStateOf(false) }
    var promptWifi by remember { mutableStateOf(false) }
    var autoWifi by remember { mutableStateOf(false) }
    LaunchedEffect(active, started, resumed) {
        if (active && started) {
            withContext(Dispatchers.IO) {
                BlockStats.ensureLoaded(context)
                TrafficSplitStats.ensureLoaded(context)
            }
            autoWifi = RootTools.autoWifi(context)
            promptWifi = RootTools.panelOnOpen(context)
            restricted = withContext(Dispatchers.IO) {
                KeepAlive.backgroundRestricted(context) == true || KeepAlive.read(context) == KeepAliveState.NotExempt ||
                    KeepAlive.standby(context) == StandbyPolicy.LIMITED
            }
        }
    }
    LaunchedEffect(active, started, links, opening, resumed, radioTick, speed) {
        if (!active || !started) return@LaunchedEffect
        monitor.readings { !speed.state.value.running }.collect { current ->
            val updated = current.measuredAt != null && current.measuredAt != reading?.measuredAt
            reading = current
            if (updated || history.isEmpty()) history = withContext(Dispatchers.IO) { ScoreHistory.load(context) }
        }
    }
    val snapshot by speed.state.collectAsStateWhenActive(active)
    PageWithSub(active, if (details) "网络详情与测速" else null, onBack = { details = false }, main = {
        ElasticColumn(Modifier.fillMaxSize(),
            Modifier.padding(horizontal = 18.dp).padding(top = 18.dp, bottom = LocalDockInset.current + 14.dp),
            arrangement = Arrangement.spacedBy(14.dp)) {
            WifiEntry(opening, reading == null, wifi) {
                notice = if (openWifiPanel(context)) "" else "无法打开 Wi-Fi 设置"
            }
            ChannelDeck(active && !details, resumed, restricted, open, notice) { notice = it }
            NetworkDetailsEntry(snapshot.running, reading?.probe?.medianMs) { details = true }
        }
    }, sub = {
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            AppCard { SpeedPanel(snapshot) { speed.toggle(scope) } }
            if (wifi.connected) {
                if (wifi.access != WifiAccess.SIGN_IN) reading?.let { ScoreBlock(it.assessment) }
                AppCard {
                    if (wifi.ip.isNotBlank()) {
                        Column(Modifier.padding(horizontal = 15.dp)) { RowItem("IP 地址", wifi.ip) }
                        HorizontalDivider(Modifier.padding(horizontal = 15.dp), color = Line)
                    }
                    DataGrid(wifi, reading?.probe?.medianMs)
                }
            } else if (wifi.disabled && !autoWifi && !opening) {
                WifiPrompt(promptWifi) { enabled ->
                    RootTools.setPanelOnOpen(context, enabled)
                    promptWifi = RootTools.panelOnOpen(context)
                }
            }
            if (history.size >= 2) {
                SectionCaption("最近 24 小时评分")
                ScoreCurve(history)
            }
        }
    })
}

@Composable
internal fun NetworkDetailsEntry(running: Boolean, latency: Int?, onClick: () -> Unit) {
    val entry = rememberEntry("网络详情与测速")
    val presses = remember { MutableInteractionSource() }
    AppCard(entry.modifier.arrive(LocalArrival.current, 0.34f, 24f).bouncy(presses, 0.985f)) {
        Row(Modifier.fillMaxWidth().clickable(presses, indication = null, role = Role.Button, onClick = { entry.open(onClick) })
            .heightIn(min = 70.dp).padding(horizontal = 18.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            NetworkIcon(NetworkSymbol.Rate, Ink, Ink, Modifier.size(25.dp))
            AdaptivePair(Modifier.weight(1f), leading = {
                Text("网络详情与测速", entry.heading, color = Ink, fontSize = 16.sp, fontWeight = FontWeight.Medium)
            }, trailing = {
                if (running || latency != null) SectionCaption(if (running) "测速中" else "$latency ms")
            })
            NetworkIcon(NetworkSymbol.Next, Muted, Muted, Modifier.size(18.dp))
        }
    }
}

@Composable
internal fun WifiEntry(opening: Boolean, checking: Boolean, wifi: WifiState = WifiState(), onSelect: () -> Unit) {
    val largeType = LocalDensity.current.fontScale > 1.15f
    val waiting = !wifi.connected && (opening || checking || wifi.enabling)
    val status = when {
        wifi.connected && wifi.access == WifiAccess.SIGN_IN -> "需要登录"
        wifi.connected && wifi.access == WifiAccess.UNVERIFIED -> "联网未验证"
        wifi.connected -> "已连接"
        opening || wifi.enabling -> "正在打开 Wi-Fi"
        checking -> "正在检查 Wi-Fi"
        wifi.disabled -> "Wi-Fi 已关闭"
        else -> "Wi-Fi 未连接"
    }
    val action = when {
        waiting -> ""
        wifi.access == WifiAccess.SIGN_IN -> "去登录"
        wifi.connected -> "切换"
        wifi.disabled -> "打开"
        else -> "选择"
    }
    val presses = remember { MutableInteractionSource() }
    Row(Modifier.fillMaxWidth().bouncy(presses, 0.983f).clickable(presses, indication = null,
        enabled = !waiting, role = Role.Button, onClickLabel = action, onClick = onSelect)
        .heightIn(min = 68.dp).padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.size(if (largeType) 38.dp else 46.dp).background(Card, CircleShape), contentAlignment = Alignment.Center) {
            NetworkIcon(NetworkSymbol.Signal, Ink, Ink, Modifier.size(if (largeType) 22.dp else 26.dp))
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(if (wifi.connected) wifi.ssid.ifBlank { "Wi-Fi" } else status,
                color = Ink, fontSize = if (largeType) 20.sp else 23.sp, lineHeight = 28.sp, fontWeight = FontWeight.Bold,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (wifi.connected) SectionCaption(listOf(status, wifi.band).filter { it.isNotBlank() }.joinToString("  ·  "))
        }
        if (!waiting) Row(Modifier.background(Card, CircleShape).padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(action, color = Ink, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            NetworkIcon(NetworkSymbol.External, Ink, Ink, Modifier.size(15.dp))
        }
    }
}

@Composable
internal fun WifiPrompt(enabled: Boolean, change: (Boolean) -> Unit) {
    AppCard() {
        Column(Modifier.padding(horizontal = 18.dp)) {
            SettingSwitch("启动时打开面板", "仅在 Wi-Fi 关闭时", enabled, onChange = change)
        }
    }
}

@Composable
private fun ChannelDeck(active: Boolean, resumed: Int, restricted: Boolean, open: (String) -> Unit,
    notice: String, onNotice: (String) -> Unit) {
    val context = LocalContext.current
    val control = rememberChannelControl(onNotice)
    val split by SingBoxEngine.status.collectAsState()
    val vpn by WireGuardEngine.status.collectAsState()
    val local by TunnelState.status.collectAsState()
    val node by SingBoxEngine.runningName.collectAsStateWhenActive(active)
    val exit by SingBoxEngine.exit.collectAsStateWhenActive(active)
    val vpnNode by WireGuardEngine.runningName.collectAsStateWhenActive(active)
    val direct by EnginePrefs.directState(context).collectAsState()
    val fallback by EnginePrefs.fallbackState(context).collectAsState()
    val alwaysOn by AlwaysOnState.info.collectAsState()
    val running = control.status == EngineStatus.RUNNING
    val localOnly = local == EngineStatus.RUNNING && split != EngineStatus.RUNNING && vpn != EngineStatus.RUNNING
    val title = when {
        control.status == EngineStatus.STARTING -> "正在连接"
        control.status == EngineStatus.FAILED -> "连接未成功"
        split == EngineStatus.RUNNING -> exit.phase.title
        vpn == EngineStatus.RUNNING -> "WireGuard"
        localOnly && fallback -> "临时直连"
        localOnly -> "直连运行中"
        else -> "通道未开启"
    }
    val caption = when {
        control.status == EngineStatus.FAILED -> listOf(SingBoxEngine.lastError, TunnelState.lastError, WireGuardEngine.lastError)
            .firstOrNull { it.isNotBlank() } ?: "请检查网络后重试"
        control.status == EngineStatus.STARTING -> "正在准备网络通道"
        localOnly && alwaysOn?.lockdown == true -> "系统锁定会阻止直连"
        localOnly && fallback -> retryLabel(active)
        localOnly -> "所有流量直连"
        vpn == EngineStatus.RUNNING -> "全部流量走 VPN"
        split == EngineStatus.RUNNING -> if (exit.phase == ExitPhase.VERIFIED) SPLIT_POLICY else exit.detail
        direct -> "已选仅用直连 · 不走 VPN"
        else -> SPLIT_POLICY
    }
    val route = when {
        split == EngineStatus.RUNNING -> if (exit.activeFile == null) "" else node
        vpn == EngineStatus.RUNNING -> vpnNode
        else -> ""
    }
    val currentExit = exit.takeIf { split == EngineStatus.RUNNING }
    val day = blockToday(active)
    ChannelCard(active, title, caption, route, control, direct = direct, exit = currentExit,
        retryNotice = onNotice.takeIf { running && localOnly && fallback && !direct },
        restricted = restricted, notice = notice, open = open,
        retest = { onNotice(if (SingBoxVpnService.retest(context)) "" else "未能复测，请检查通道状态") },
        traffic = {
            if (currentExit != null) {
                val traffic by TrafficSplitStats.state.collectAsStateWhenActive(active)
                TodayTraffic(traffic, day)
            }
        },
        filter = { FilterRow(active, running && vpn != EngineStatus.RUNNING, resumed, day) { open("广告拦截") } })
}

@Composable
private fun FilterRow(active: Boolean, running: Boolean, resumed: Int, day: String, open: () -> Unit) {
    val context = LocalContext.current
    val filter by EnginePrefs.filterState(context).collectAsState()
    val route = currentFilterRoute()
    val stats by BlockStats.state.collectAsStateWhenActive(active)
    val root by RootBlock.status.collectAsStateWhenActive(active)
    val started = rememberStarted()
    var strict by remember(filter, running, resumed) { mutableStateOf(false) }
    LaunchedEffect(active, started, filter, running, resumed) {
        if (active && started && filter && running) strict = withContext(Dispatchers.IO) { PrivateDns.read(context) is PrivateDnsState.Strict }
    }
    val hint = route.notice(filter) ?: when {
        root.stage == RootStage.REMOVE_FAILED -> "Root 拦截未确认撤销"
        !filter -> "内置规则已关闭"
        root.stage == RootStage.ACTIVE -> if (running) "Root 已验证 · 仅计通道" else "Root 已验证 · 通道未开启"
        root.stage == RootStage.UNVERIFIED -> "Root 解析待核验"
        !running -> "通道开启后生效"
        strict -> "私人 DNS 可能绕过拦截"
        stats.dayKey.isBlank() -> "已开启 · 暂无拦截记录"
        else -> null
    }
    val away = rememberBackgroundBlocks()
    TodayBlocks(stats, day, hint, active && started, open, away)
    FilterRetry(route, filter) { AutoOptimize.applyFilter(context) }
}
