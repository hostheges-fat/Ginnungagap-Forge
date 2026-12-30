package anyfree.tools.wlan.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import anyfree.tools.wlan.AlwaysOnInfo
import anyfree.tools.wlan.AlwaysOnState
import anyfree.tools.wlan.AutoOptimize
import anyfree.tools.wlan.EnginePrefs
import anyfree.tools.wlan.EngineStatus
import anyfree.tools.wlan.ExitRetry
import anyfree.tools.wlan.GuardHint
import anyfree.tools.wlan.guardHint
import anyfree.tools.wlan.HostsState
import anyfree.tools.wlan.KeepAlive
import anyfree.tools.wlan.KeepAliveState
import anyfree.tools.wlan.LastEngine
import anyfree.tools.wlan.NoticePermission
import anyfree.tools.wlan.NoticePermissionState
import anyfree.tools.wlan.RecoveryEvent
import anyfree.tools.wlan.RootBlock
import anyfree.tools.wlan.RootHosts
import anyfree.tools.wlan.RootStage
import anyfree.tools.wlan.RootStatus
import anyfree.tools.wlan.RootTools
import anyfree.tools.wlan.SingBoxEngine
import anyfree.tools.wlan.SingBoxVpnService
import anyfree.tools.wlan.SplashSkipService
import anyfree.tools.wlan.StandbyPolicy
import anyfree.tools.wlan.TunnelState
import anyfree.tools.wlan.WakeReport
import anyfree.tools.wlan.WireGuardEngine
import anyfree.tools.wlan.alwaysOnLabel
import anyfree.tools.wlan.restoreLabel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

@Composable
internal fun RunSummary(mode: String, duration: String?, restore: LastEngine, running: Boolean) {
    AppCard(contentPadding = 15.dp) {
        Row(Modifier.fillMaxWidth().animateContentSize(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                if (duration != null) {
                    Text("$mode · 本次运行", color = Muted, fontWeight = FontWeight.Medium, fontSize = 14.sp, lineHeight = 20.sp)
                    Spacer(Modifier.height(4.dp))
                }
                AnimatedContent(duration ?: mode, transitionSpec = { contentMotion() }, label = "sessionAge") { value ->
                    Text(value, color = if (running) Primary else Ink, fontWeight = FontWeight.Bold, fontSize = 21.sp, lineHeight = 27.sp)
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        HorizontalDivider(color = Line)
        Spacer(Modifier.height(12.dp))
        AdaptivePair(leading = { Text("开机与更新后", color = Ink, fontSize = 14.sp) },
            trailing = { Text(restoreLabel(restore), color = if (restore == LastEngine.NONE) Muted else Primary, fontSize = 14.sp) })
    }
}

@Composable
private fun LiveSummary(active: Boolean, restore: LastEngine) {
    val context = LocalContext.current
    val live by AlwaysOnState.session.collectAsState()
    val local by TunnelState.status.collectAsState()
    val split by SingBoxEngine.status.collectAsState()
    val vpn by WireGuardEngine.status.collectAsState()
    val deciding by AutoOptimize.deciding.collectAsState()
    val fallback by EnginePrefs.fallbackState(context).collectAsState()
    val panel = connectionPanel(split, vpn, local, deciding, false, false)
    val running = panel.status == EngineStatus.RUNNING
    val session = live?.takeIf { running && when (it.engine) {
        LastEngine.LOCAL -> local == EngineStatus.RUNNING
        LastEngine.SINGBOX -> split == EngineStatus.RUNNING
        else -> false
    } }
    var age by remember(session) { mutableStateOf(session?.age(SystemClock.elapsedRealtime())) }
    val started = rememberStarted()
    LaunchedEffect(session, active, started) {
        if (!shouldCollect(active, started) || session == null) return@LaunchedEffect
        while (true) {
            val now = SystemClock.elapsedRealtime()
            age = session.age(now)
            delay(60_000L - (now - session.sinceMs).coerceAtLeast(0L) % 60_000L)
        }
    }
    val mode = when (panel.status) {
        EngineStatus.RUNNING -> when {
            split == EngineStatus.RUNNING -> "智能分流"
            vpn == EngineStatus.RUNNING -> "WireGuard 已连接"
            fallback -> "临时直连"
            else -> "仅用直连"
        }
        EngineStatus.STARTING -> "正在连接"
        EngineStatus.FAILED -> "连接未成功"
        EngineStatus.STOPPED -> "通道未开启"
    }
    RunSummary(mode, age, restore, running)
    AnimatedVisibility(running && fallback && local == EngineStatus.RUNNING && split != EngineStatus.RUNNING) {
        RetryPlan(retryDisplay(active))
    }
    if (running && split == EngineStatus.RUNNING) {
        val exit by SingBoxEngine.exit.collectAsStateWhenActive(active)
        val report by SingBoxEngine.wakeReport.collectAsStateWhenActive(active)
        exit.retry?.let { plan -> ExitRetryPlan(plan, active) { SingBoxVpnService.retest(context) } }
        report?.let { WakeSummary(it) }
    }
    val events by AutoOptimize.history.recent.collectAsStateWhenActive(active)
    AnimatedContent(events, transitionSpec = { contentMotion() }, contentKey = { it.isNotEmpty() }, label = "historyCard") { snapshot ->
        if (snapshot.isNotEmpty()) RecoveryTimeline(snapshot, onClear = AutoOptimize.history::clear)
    }
}

@Composable
internal fun WakeSummary(report: WakeReport) {
    Spacer(Modifier.height(12.dp))
    AppCard(contentPadding = 16.dp) {
        AdaptivePair(leading = {
            Text("上次长息屏 ${report.asleepMs / 60_000L} 分钟", color = Ink, fontWeight = FontWeight.SemiBold,
                fontSize = 16.sp, lineHeight = 22.sp)
        }, trailing = {
            report.blocks?.let { Text("拦截 $it 条", color = if (it > 0L) Primary else Muted, fontSize = 14.sp) }
        })
        Spacer(Modifier.height(12.dp))
        @Composable fun Timing(label: String, time: Long?) {
            Column(Modifier.semantics(mergeDescendants = true) {}) {
                SectionCaption(label)
                AnimatedContent(report.timing(time), transitionSpec = { contentMotion() }, label = "wakeTiming") { value ->
                    Text(value, color = if (value == "—") Muted else Ink, fontWeight = FontWeight.Bold,
                        fontSize = 21.sp, lineHeight = 29.sp)
                }
            }
        }
        AdaptivePair(equalColumns = true, leading = { Timing("出口验证", report.verifiedMs) },
            trailing = { Timing("VPN 首次下行", report.downlinkMs) })
        Spacer(Modifier.height(8.dp))
        SectionCaption("从亮屏起观察 90 秒。横线表示未观察到，不代表掉线。")
    }
}

@Composable
internal fun HonorSleepHelp(initiallyOpen: Boolean = false, settings: () -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(initiallyOpen) }
    RowItem("荣耀息屏设置", if (expanded) "收起" else "断线时检查") { expanded = !expanded }
    AnimatedVisibility(expanded) {
        Column {
            SectionCaption("在系统设置中搜索「休眠时始终保持网络连接」。开启后可能增加耗电，离开 Wi-Fi 时可能使用流量。")
            Spacer(Modifier.height(8.dp))
            SectionCaption("若应用被清理，在「应用启动管理」找到 AnyFREE，改为手动管理，允许后台活动、自启动和关联启动。")
            TextButton(onClick = settings, modifier = Modifier.align(Alignment.End)) { Text("打开系统设置") }
        }
    }
}

@Composable
internal fun exitRetryNow(plan: ExitRetry, active: Boolean): Long {
    val started = rememberStarted()
    val resumed = rememberResumeTick()
    var now by remember(plan, resumed) { mutableStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(plan, active, started, resumed) {
        if (!shouldCollect(active, started)) return@LaunchedEffect
        while (true) {
            now = SystemClock.elapsedRealtime()
            val wait = plan.timer.nextTick(now)
            if (wait == 0L) break
            delay(wait)
        }
    }
    return now
}

@Composable
internal fun ExitRetryPlan(plan: ExitRetry, active: Boolean, retest: () -> Boolean) {
    val now = exitRetryNow(plan, active)
    var message by remember(plan) { mutableStateOf("") }
    AppCard(Modifier.padding(top = 12.dp), contentPadding = 18.dp) {
        Text("出口未回复 · 自动复测 ${plan.attempt}/3", color = Muted, fontSize = 14.sp)
        AdaptivePair(leading = {
            Text(plan.label(now), color = Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        }, trailing = {
            TextButton(onClick = { message = if (retest()) "" else "未能复测，请检查通道状态" }) {
                Text("立即复测", color = Primary, fontWeight = FontWeight.SemiBold)
            }
        })
        if (now < plan.timer.deadlineMs) {
            LinearProgressIndicator(progress = { plan.timer.progress(now) },
                modifier = Modifier.fillMaxWidth().height(4.dp), color = Primary, trackColor = Track)
        }
        Notice(message)
    }
}

@Composable
internal fun RetryPlan(display: RetryDisplay) {
    var message by remember(display.progress != null) { mutableStateOf("") }
    AppCard(Modifier.padding(top = 12.dp), contentPadding = 18.dp) {
        AdaptivePair(leading = {
            Text(display.label, color = Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        }, trailing = { RetrySplitButton { message = it } })
        display.progress?.let { fraction ->
            val progress = animateFloatAsState(fraction, ValueMotion, label = "recoveryProgress")
            LinearProgressIndicator(progress = { progress.value },
                modifier = Modifier.fillMaxWidth().padding(top = 10.dp).height(4.dp), color = Primary, trackColor = Track)
        }
        Notice(message)
    }
}

@Composable
internal fun RecoveryTimeline(events: List<RecoveryEvent>, initiallyOpen: Boolean = false, onClear: () -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(initiallyOpen) }
    val rotation = animateFloatAsState(if (expanded) -90f else 90f, PageMotion, label = "historyArrow")
    val presses = remember { MutableInteractionSource() }
    val latest = events.firstOrNull() ?: return
    val ripple = remember { Animatable(1f) }
    LaunchedEffect(latest, expanded) {
        if (expanded) {
            ripple.snapTo(0f)
            ripple.animateTo(1f, spring(1f, 190f, 0.001f))
        }
    }
    AppCard(Modifier.padding(top = 12.dp)) {
        Row(Modifier.fillMaxWidth().bouncy(presses, 0.985f)
            .semantics { stateDescription = if (expanded) "已展开" else "已收起" }
            .clickable(interactionSource = presses, indication = null) { expanded = !expanded }
            .heightIn(min = 64.dp).padding(horizontal = 18.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("恢复动态", color = Ink, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                AnimatedContent(if (expanded) "最近 ${events.size} 条 · 仅存于内存" else latest.kind.label,
                    transitionSpec = { contentMotion() }, label = "latestRecovery") {
                    SectionCaption(it)
                }
            }
            Text("›", Modifier.graphicsLayer { rotationZ = rotation.value }, fontSize = 24.sp, color = Primary)
        }
        AnimatedVisibility(expanded) {
            Column(Modifier.padding(horizontal = 18.dp).animateContentSize()) {
                HorizontalDivider(color = Line)
                Spacer(Modifier.height(10.dp))
                val time = remember(ZoneId.systemDefault()) {
                    DateTimeFormatter.ofPattern("MM/dd HH:mm:ss", Locale.ROOT).withZone(ZoneId.systemDefault())
                }
                val stem = Track
                events.forEachIndexed { index, event ->
                    val tint = if (event.kind.attention) Orange else Primary
                    AdaptivePair(modifier = Modifier.drawBehind {
                        val point = Offset(7.dp.toPx(), center.y)
                        if (index > 0) drawLine(stem, Offset(point.x, 0f), point, 1.5.dp.toPx())
                        if (index < events.lastIndex) drawLine(stem, point, Offset(point.x, size.height), 1.5.dp.toPx())
                        if (index == 0) {
                            drawCircle(tint.copy(alpha = 0.16f), 7.dp.toPx(), point)
                            val pulse = ripple.value
                            drawCircle(tint.copy(alpha = 0.2f * (1f - pulse)), (5f + 8f * pulse).dp.toPx(), point)
                        }
                        drawCircle(tint, 4.dp.toPx(), point)
                    }.padding(start = 25.dp, top = 9.dp, bottom = 9.dp), leading = {
                        Text(event.kind.label, color = Ink, fontSize = 14.sp, lineHeight = 20.sp,
                            fontWeight = if (index == 0) FontWeight.SemiBold else FontWeight.Normal)
                    }, trailing = {
                        Text(time.format(Instant.ofEpochMilli(event.timeMs)), fontSize = 12.sp, color = Muted)
                    })
                }
                TextButton(onClick = onClear, modifier = Modifier.align(Alignment.End)) { Text("清空动态") }
            }
        }
    }
}

@Composable
internal fun RootPanel(
    active: Boolean,
    resumeTick: Int,
    alwaysOn: AlwaysOnInfo?,
    notification: NoticePermissionState,
    refresh: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var wifi by remember { mutableStateOf(RootTools.autoWifi(context)) }
    var panel by remember { mutableStateOf(RootTools.panelOnOpen(context)) }
    var managed by remember { mutableStateOf(RootTools.batteryManaged(context)) }
    var battery by remember { mutableStateOf<KeepAliveState>(KeepAliveState.Unknown) }
    var restricted by remember { mutableStateOf<Boolean?>(null) }
    var standby by remember { mutableStateOf<StandbyPolicy?>(null) }
    var restore by remember(context) { mutableStateOf(EnginePrefs.lastEngine(context)) }
    DisposableEffect(context, active) {
        val unsubscribe = if (active) EnginePrefs.observeLastEngine(context) { restore = it } else null
        onDispose { unsubscribe?.invoke() }
    }
    var hosts by remember { mutableStateOf<RootHosts?>(null) }
    var state by remember { mutableStateOf<HostsState?>(null) }
    var busy by remember { mutableStateOf(false) }
    var chooseBattery by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf("") }
    var exportNotice by remember { mutableStateOf("") }
    val protection by RootBlock.status.collectAsStateWhenActive(active)
    LaunchedEffect(active, resumeTick, protection.stage) {
        if (!active) {
            chooseBattery = false
            return@LaunchedEffect
        }
        wifi = RootTools.autoWifi(context)
        panel = RootTools.panelOnOpen(context)
        managed = RootTools.batteryManaged(context)
        battery = KeepAlive.read(context)
        restricted = KeepAlive.backgroundRestricted(context)
        standby = KeepAlive.standby(context)
        val result = withContext(Dispatchers.IO) {
            runCatching { RootHosts.load(context).let { it to it.deviceState() } }.getOrNull()
        }
        hosts = result?.first
        state = result?.second ?: HostsState.UNKNOWN
    }
    fun runRoot(operation: suspend () -> Boolean) {
        if (busy) return
        busy = true
        notice = "等待 Root 授权…"
        scope.launch {
            try {
                notice = if (operation()) "" else "没有完成，请检查 Root 授权和系统限制"
            } finally {
                busy = false
                refresh()
            }
        }
    }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val snapshot = hosts ?: return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            try {
                val ok = withContext(Dispatchers.IO) {
                    runCatching {
                        snapshot.writeTo(requireNotNull(context.contentResolver.openOutputStream(uri, "wt")))
                    }.isSuccess
                }
                exportNotice = if (ok) "已导出，尚未安装" else "导出失败，请换个位置"
            } finally {
                busy = false
            }
        }
    }
    if (chooseBattery && active) {
        AlertDialog(
            onDismissRequest = { chooseBattery = false },
            title = { Text(if (managed) "恢复电池限制？" else "允许后台运行") },
            text = { Text(if (managed) "移除本应用添加的电池白名单。" else "只为 AnyFREE 放行，可随时恢复。") },
            confirmButton = {
                TextButton(onClick = {
                    chooseBattery = false
                    runRoot { RootTools.changeBattery(context.applicationContext, !managed) }
                }) { Text(if (managed) "恢复限制" else "用 Root 放行") }
            },
            dismissButton = {
                TextButton(onClick = {
                    chooseBattery = false
                    if (!managed && !KeepAlive.openSettings(context)) notice = "打不开电池设置"
                }) { Text(if (managed) "取消" else "系统设置") }
            }
        )
    }
    fun settings(target: GuardHint) {
        val opened = when (target) {
            GuardHint.BACKGROUND -> KeepAlive.openAppSettings(context)
            GuardHint.BATTERY -> KeepAlive.openSettings(context, battery == KeepAliveState.NotExempt)
            GuardHint.NOTICE -> NoticePermission.openSettings(context)
            GuardHint.LOCKDOWN -> runCatching { context.startActivity(Intent(Settings.ACTION_VPN_SETTINGS)) }.isSuccess
        }
        notice = if (opened) "" else "无法打开系统设置"
    }
    LiveSummary(active, restore)
    GuardTip(guardHint(alwaysOn, restricted, battery, notification), ::settings)
    Section("后台运行") {
        if (restricted != null) {
            RowItem("后台活动", if (restricted == true) "受限" else "未限制") { settings(GuardHint.BACKGROUND) }
            HorizontalDivider(color = Line)
        }
        RowItem("电池优化", when (battery) {
            KeepAliveState.Exempt -> if (managed) "Root 已放行" else "已放行"
            KeepAliveState.NotExempt -> "受限 · 去放行"
            KeepAliveState.Unknown -> "系统设置"
        }) {
            settings(GuardHint.BATTERY)
        }
        HorizontalDivider(color = Line)
        standby?.let { policy ->
            RowItem("低功耗待机", policy.label, if (policy == StandbyPolicy.LIMITED) Orange else Ink)
            if (policy == StandbyPolicy.LIMITED || policy == StandbyPolicy.ENABLED) {
                SectionCaption("这项限制与电池优化分开。息屏后，系统可能暂停联网；亮屏后再看出口是否恢复。",
                    Modifier.padding(bottom = 10.dp))
            }
            HorizontalDivider(color = Line)
        }
        RowItem("系统常开 VPN", if (alwaysOn?.lockdown == true) "已锁定" else alwaysOnLabel(alwaysOn).ifBlank { "系统设置" }) {
            settings(GuardHint.LOCKDOWN)
        }
        HorizontalDivider(color = Line)
        RowItem("通道通知", when (notification) {
            NoticePermissionState.Granted -> "已允许"
            NoticePermissionState.Denied -> "未开启"
            NoticePermissionState.Unknown -> "系统设置"
        }) { settings(GuardHint.NOTICE) }
        if (Build.BRAND.equals("honor", true) || Build.MANUFACTURER.equals("honor", true)) {
            HorizontalDivider(color = Line)
            HonorSleepHelp {
                notice = if (runCatching { context.startActivity(Intent(Settings.ACTION_SETTINGS)) }.isSuccess) ""
                    else "无法打开系统设置"
            }
        }
    }
    Section("桌面启动") {
        SettingSwitch("自动打开 Wi-Fi", "Root · 飞行模式跳过", wifi, enabled = !busy) { enabled ->
            runRoot { RootTools.setAutoWifi(context.applicationContext, enabled) }
        }
        AnimatedVisibility(!wifi) {
            Column {
                HorizontalDivider(color = Line)
                SettingSwitch("打开系统面板", "关闭时弹出 · 免 Root", panel, enabled = !busy && !wifi) { enabled ->
                    RootTools.setPanelOnOpen(context, enabled)
                    panel = RootTools.panelOnOpen(context)
                }
            }
        }
    }
    Notice(notice)
    if (managed || battery == KeepAliveState.NotExempt) {
        Section("进阶") {
            RowItem("Root 电池放行", if (managed) "恢复限制" else "申请授权") {
                if (!busy) chooseBattery = true
            }
        }
    }
    Spacer(Modifier.height(22.dp))
    Group { RootProtection(protection, EnginePrefs.adBlockEnabled(context)) }
    Spacer(Modifier.height(16.dp))
    if (state != HostsState.LIVE) HostsCard(state, hosts?.size, busy, exportNotice) {
        exportNotice = ""
        runCatching { export.launch("AnyFREE-Hosts.zip") }.onFailure { exportNotice = "打不开文件选择器" }
    }
}

@Composable
internal fun RootProtection(status: RootStatus, filtering: Boolean) {
    val context = LocalContext.current
    val stage = status.stage
    val working = stage == RootStage.WORKING
    SettingSwitch("Root 拦截", if (stage == RootStage.ACTIVE) "${status.count} 个域名 · ${stage.label}" else stage.label,
        status.enabled, enabled = !working && (filtering || status.enabled)) { RootBlock.setEnabled(context, it) }
    val info = when (stage) {
        RootStage.ACTIVE -> "系统 Hosts 和测试解析均通过。上方是规则数，不是拦截次数。到「自定义规则」输入域名，可查是否命中 Root。"
        RootStage.DENIED -> "请在 Root 管理器中允许本应用，再打开此开关。通道拦截仍可单独使用。"
        RootStage.CONFLICT -> "已有其他 Hosts 或模块，未覆盖。请停用原模块并重启后重试。"
        RootStage.UNVERIFIED -> "挂载命令已完成，但未同时验证文件和解析结果。请检查全局挂载权限。"
        RootStage.UNSUPPORTED -> "未完成系统 Hosts 挂载，请检查 Root 管理器是否支持全局挂载。"
        RootStage.REMOVE_FAILED -> "请恢复 Root 授权后重试撤销。临时挂载也会在重启时解除。"
        RootStage.UNREADABLE -> "无法核实系统文件或规则，未应用新设置。"
        RootStage.PAUSED -> "开启广告拦截后，按上次选择恢复。"
        RootStage.WORKING -> "正在检查授权、系统 Hosts 和解析结果…"
        else -> "授权后默认开启。临时挂载系统 Hosts，不改系统分区。关闭时撤销，重启后按设置恢复。"
    }
    SectionCaption(info, Modifier.padding(bottom = 12.dp))
    if (stage == RootStage.ACTIVE || stage == RootStage.UNSUPPORTED || stage == RootStage.UNVERIFIED ||
        stage == RootStage.REMOVE_FAILED || stage == RootStage.UNREADABLE || stage == RootStage.CONFLICT) {
        HorizontalDivider(color = Line)
        RowItem(if (stage == RootStage.REMOVE_FAILED) "重试撤销" else "重新核验", "系统 Hosts", tone = Primary) {
            RootBlock.refresh(context, retry = true)
        }
    }
}

@Composable
internal fun SplashProtection(filtering: Boolean) {
    val context = LocalContext.current
    val connected by SplashSkipService.active.collectAsState()
    val requests by SplashSkipService.skipRequests.collectAsState()
    var notice by remember { mutableStateOf("") }
    RowItem("跳过开屏广告", when {
        !connected -> "去授权"
        !filtering -> "已暂停"
        else -> "已启用"
    }, tone = Primary) {
        runCatching { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            .onFailure { notice = "请在系统无障碍设置中找到 AnyFREE" }
    }
    SectionCaption("可选。需单独开启系统无障碍服务。只在支持的 13 款应用中查找并点击明确的广告跳过按钮，不截图、不保存界面内容。",
        Modifier.padding(bottom = 12.dp))
    if (requests > 0) SectionCaption("本次运行已请求跳过 $requests 次", Modifier.padding(bottom = 10.dp))
    Notice(notice)
}

@Composable
internal fun HostsCard(state: HostsState?, size: Int?, busy: Boolean, notice: String, onExport: () -> Unit) {
    SummaryCard("系统 Hosts", state?.label ?: "检查中", state == HostsState.CURRENT) {
        Spacer(Modifier.height(16.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            NetworkIcon(NetworkSymbol.Shield, Primary, Primary, Modifier.size(26.dp))
            Text(size?.let { "$it 个域名" } ?: if (state == null) "读取内置规则…" else "规则读取失败",
                color = Ink, fontSize = 18.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(start = 10.dp))
        }
        Spacer(Modifier.height(10.dp))
        val tip = when (state) {
            HostsState.OTHER -> "请先停用其他 Hosts 模块，以免覆盖。"
            HostsState.OLD -> "重新导出并安装，重启后应用新规则。"
            HostsState.CURRENT -> "独立于应用开关。停用模块后重启即可恢复。"
            HostsState.LIVE -> "当前由 Root 拦截管理，不必再安装模块。"
            HostsState.UNKNOWN -> "无法检查系统 Hosts，安装前请确认没有其他模块。"
            HostsState.STOCK -> "用 Magisk 或 KernelSU 安装后重启。KernelSU 需支持系统挂载的元模块。"
            null -> ""
        }
        if (tip.isNotEmpty()) Text(tip, fontSize = 15.sp, lineHeight = 22.sp, color = Muted)
        if (state != HostsState.OTHER && state != HostsState.LIVE) {
            Spacer(Modifier.height(16.dp))
            ActionButton("导出 Hosts 模块", onExport, enabled = !busy && size != null)
            Notice("已放行的域名不会导出。")
        }
        Notice(notice)
    }
}
