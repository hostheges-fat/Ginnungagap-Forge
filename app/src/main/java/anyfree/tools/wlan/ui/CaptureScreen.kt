package anyfree.tools.wlan.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import anyfree.tools.wlan.AutoOptimize
import anyfree.tools.wlan.BlockStats
import anyfree.tools.wlan.CaptureEntry
import anyfree.tools.wlan.CaptureExport
import anyfree.tools.wlan.CaptureResult
import anyfree.tools.wlan.DomainRecord
import anyfree.tools.wlan.domainRecords
import anyfree.tools.wlan.EnginePrefs
import anyfree.tools.wlan.EngineStatus
import anyfree.tools.wlan.SingBoxEngine
import anyfree.tools.wlan.TrafficSplitStats
import anyfree.tools.wlan.TunnelState
import anyfree.tools.wlan.UserRuleAction
import anyfree.tools.wlan.UserRules
import anyfree.tools.wlan.WireGuardEngine
import anyfree.tools.wlan.anyEngineActive
import anyfree.tools.wlan.filterCaptureEntries
import anyfree.tools.wlan.formatBytes
import anyfree.tools.wlan.normalizeUserHost
import anyfree.tools.wlan.topCaptureApp
import anyfree.tools.wlan.trafficSplitLabel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun RecordSummary(entry: CaptureEntry, count: Int = 1) {
    val outcome = entry.result
    AdaptivePair(leading = {
        Text(entry.host, fontSize = 16.sp, lineHeight = 21.sp, color = Ink, fontWeight = FontWeight.SemiBold)
    }, trailing = {
        SectionCaption(if (count > 1) "$count 次 · ${entry.timeText}" else entry.timeText)
    })
    Spacer(Modifier.height(7.dp))
    AdaptivePair(leading = {
        Surface(shape = RoundedCornerShape(7.dp), color = Chip) {
            Text(entry.route, modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
                fontSize = 14.sp, fontWeight = FontWeight.Medium, color = Ink)
        }
    }, trailing = {
        Text(outcome.label, color = Ink, fontWeight = FontWeight.Medium, fontSize = 15.sp)
    })
    val kind = if (entry.dnsResult != null) "DNS" else entry.qtype
    val reason = listOfNotNull(kind.takeIf { it.isNotBlank() }, entry.reason.takeIf { it.isNotBlank() },
        entry.app.takeIf { it.isNotBlank() }).joinToString(" · ")
    if (reason.isNotEmpty()) {
        Spacer(Modifier.height(5.dp))
        Text(reason, color = Muted, fontSize = 14.sp, lineHeight = 20.sp)
    }
}

@Composable
private fun CaptureRow(
    entry: CaptureEntry,
    count: Int,
    picked: Boolean,
    ruleSaving: Boolean,
    rulesVersion: Int,
    onPick: (Long) -> Unit,
    onHistory: (String) -> Unit,
    onRule: (String, UserRuleAction?, Long) -> Unit
) {
    val context = LocalContext.current
    Column(Modifier.fillMaxWidth().clickable { onPick(entry.id) }.padding(vertical = 14.dp)) {
        RecordSummary(entry, count)
        if (picked) {
            Spacer(Modifier.height(8.dp))
            Text(
                buildString {
                    append("${entry.qtype} · ${entry.upstream}")
                    if (entry.latencyMs >= 0) append(" · ${entry.latencyMs}ms")
                    if (entry.downBytes > 0 || entry.upBytes > 0) {
                        append(
                            " · ↓${formatBytes(entry.downBytes)}" +
                                " ↑${formatBytes(entry.upBytes)}"
                        )
                    }
                },
                fontSize = 14.sp, color = Muted
            )
            if (entry.answers.isNotEmpty()) {
                Text(
                    entry.answers.take(3).joinToString("  "),
                    fontSize = 14.sp, color = Muted
                )
            }
        }
    }
    if (picked) {
        val host = normalizeUserHost(entry.host)
        // 规则判定只在换域名/规则变了重算，不逐批扫规则表
        val mine = remember(host, rulesVersion) {
            if (host == null) null else UserRules.all(context)
                .firstOrNull { it.host == host }?.action
        }
        val label: String
        val next: UserRuleAction?
        when {
            host == null -> { label = "IP 不能这样拦"; next = null }
            mine == UserRuleAction.ALLOW -> { label = "取消放行"; next = null }
            mine == UserRuleAction.BLOCK -> { label = "取消拦截"; next = null }
            entry.action == "已拦截" -> {
                label = "放行这个域名"; next = UserRuleAction.ALLOW
            }
            else -> { label = "拦截这个域名"; next = UserRuleAction.BLOCK }
        }
        if (count > 1) {
            RowItem("查看该域名的请求", "$count 次", tone = Primary) { onHistory(entry.host) }
        }
        Row(
            Modifier.fillMaxWidth().padding(bottom = 12.dp),
            horizontalArrangement = Arrangement.End
        ) {
            Surface(
                onClick = {
                    if (host != null && !ruleSaving) onRule(host, next, entry.id)
                },
                shape = RoundedCornerShape(15.dp),
                color = Primary
            ) {
                Text(
                    label,
                    fontSize = 13.sp,
                    color = OnPrimary,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                )
            }
        }
    }
}

@Composable
fun CaptureScreen(active: Boolean = true, initialSub: String? = null) {
    val context = LocalContext.current
    var notice by remember { mutableStateOf("") }
    var sub by rememberSaveable { mutableStateOf(initialSub) }
    var keyword by remember { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf("全部") }
    // 高频流（entries/计数）不在整页顶层收集：原先每批流量事件
    // 都陪着标题、主按钮、搜索框、筛选行整页重组。现下沉到
    // 状态行/列表/统计三个叶子段，整页只留用户操作级的状态；
    // 统计二级页开着时主页被盖住，叶子段停收、回来拿最新值
    val mainActive = active && sub == null
    LaunchedEffect(Unit) { TrafficSplitStats.ensureLoaded(context) }
    val scope = rememberCoroutineScope()
    var pickedId by remember { mutableLongStateOf(0L) }
    var ruleSaving by remember { mutableStateOf(false) }
    var rulesVersion by remember { mutableIntStateOf(0) }
    // 回调记住一份：每批流量事件重组时新造 lambda 会让每行
    // 参数都算变了、跳过重组白搭。状态读写走同一批 state 对象，
    // 记住的 lambda 读到的始终是当前值
    val pickRecord = remember {
        { id: Long -> pickedId = if (pickedId == id) 0L else id }
    }
    val applyCaptureRule = remember {
        { host: String, next: UserRuleAction?, entryId: Long ->
            if (!ruleSaving) {
                // 规则整份原子重写带 fsync，上万条时占主线程点完就卡；
                // 与连接页我的规则同口径走 IO，保存中连点不重复写、
                // 不让两次重载乱序
                ruleSaving = true
                scope.launch {
                    val ok = withContext(Dispatchers.IO) {
                        UserRules.set(context, host, next)
                    }
                    ruleSaving = false
                    if (ok) {
                        rulesVersion++
                        if (pickedId == entryId) pickedId = 0L
                        SingBoxEngine.reloadIfRunning(context)
                        notice = when {
                            next == UserRuleAction.ALLOW -> "已添加放行规则：$host"
                            next == UserRuleAction.BLOCK -> "已添加拦截规则：$host"
                            else -> "已取消 $host"
                        }
                    } else {
                        notice = "保存失败"
                    }
                }
            }
        }
    }
    val onKeyword = remember { { value: String -> keyword = value } }
    val onFilter = remember { { value: String -> filter = value } }
    val onNotice = remember { { value: String -> notice = value } }
    val onOpenStats = remember { { sub = "统计" } }
    val onBack = remember { { sub = null } }

    PageWithSub(
        active = active,
        subTitle = sub,
        onBack = onBack,
        main = {
            Page("请求记录") {
                CaptureStatusSection(mainActive, onNotice)
                // 结果提示放按钮下：原在长列表最底，点完放行/拦截根本看不见
                Notice(notice)
                CaptureRecordsSection(
                    active = mainActive,
                    keyword = keyword,
                    onKeyword = onKeyword,
                    filter = filter,
                    onFilter = onFilter,
                    pickedId = pickedId,
                    ruleSaving = ruleSaving,
                    rulesVersion = rulesVersion,
                    onPick = pickRecord,
                    onRule = applyCaptureRule,
                    onOpenStats = onOpenStats
                )
            }
        },
        sub = {
            // 二级页关着不组合（PageWithSub），统计只在打开时算、
            // 分流只在打开时收集，主列表挂着刷流量不陪跑
            CaptureStatsSection(
                active = active && sub != null,
                keyword = keyword,
                filter = filter,
                notice = notice,
                onNotice = onNotice
            )
        }
    )
}

@Composable
private fun CaptureStatusSection(active: Boolean, onNotice: (String) -> Unit) {
    val context = LocalContext.current
    val recording by EnginePrefs.recordingState(context).collectAsState()
    val deciding by AutoOptimize.deciding.collectAsState()
    fun setRecording(enabled: Boolean) {
        EnginePrefs.setCaptureEnabled(context, enabled)
        onNotice("")
    }
    val status by TunnelState.status.collectAsState()
    val hasEntries by TunnelState.hasEntries.collectAsStateWhenActive(active)
    val wgStatus by WireGuardEngine.status.collectAsState()
    val sbStatus by SingBoxEngine.status.collectAsState()
    val fallback by EnginePrefs.fallbackState(context).collectAsState()
    val running = status == EngineStatus.RUNNING || sbStatus == EngineStatus.RUNNING
    val captureStatus = when {
        anyEngineActive(wgStatus) -> "VPN 占用，已暂停"
        running && !recording -> "已暂停"
        running -> "记录中"
        deciding || anyEngineActive(status, sbStatus) -> "开启中"
        hasEntries -> "已停止"
        else -> "未开始"
    }
    AppCard(contentPadding = 18.dp) {
        AdaptivePair(leading = { Text(captureStatus, color = Ink, fontSize = 17.sp, fontWeight = FontWeight.SemiBold) }, trailing = {
            if (running) TextButton(onClick = { setRecording(!recording) }) {
                Text(if (recording) "暂停记录" else "继续记录")
            }
        })
        Spacer(Modifier.height(16.dp))
        CaptureCounters(active)
        if (running) {
            Spacer(Modifier.height(12.dp))
            SectionCaption(when {
                sbStatus == EngineStatus.RUNNING -> "记录 DNS 和连接。DNS 应答不代表连接有回包。"
                fallback -> "临时直连 · 仅记录 DNS 查询"
                else -> "直连 · 仅记录 DNS 查询"
            })
        }
        if (!running && !anyEngineActive(wgStatus)) {
            val control = rememberChannelControl(onNotice) { setRecording(true) }
            Spacer(Modifier.height(18.dp))
            ActionButton(if (control.active) "取消连接" else "连接并开始记录", control.toggle)
        }
        if (!running || !recording) Notice(if (anyEngineActive(wgStatus)) "此通道不支持记录" else "明细仅存本机，暂停后仍统计通道请求。")
    }
}

@Composable
private fun CaptureCounters(active: Boolean) {
    val queryCount by TunnelState.queryCount.collectAsStateWhenActive(active)
    val blockedCount by TunnelState.blockedCount.collectAsStateWhenActive(active)
    CaptureTotals(queryCount, blockedCount)
}

@Composable
internal fun CaptureTotals(queryCount: Int, blockedCount: Int) {
    AdaptivePair(
        equalColumns = true,
        leading = { CaptureTotal("通道请求", queryCount) },
        trailing = { CaptureTotal("已拦截", blockedCount) }
    )
}

@Composable
private fun CaptureTotal(label: String, count: Int) {
    Column {
        Text(label, color = Muted, fontSize = 14.sp)
        Text("$count", fontSize = 30.sp, fontWeight = FontWeight.Bold, color = Ink)
    }
}

@Composable
private fun EmptyRecords(filtered: Boolean) {
    Column(
        Modifier.fillMaxWidth().padding(vertical = 42.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        NetworkIcon(NetworkSymbol.Pulse, Faint, Faint, Modifier.size(36.dp))
        Spacer(Modifier.height(12.dp))
        Text(if (filtered) "没有匹配的记录" else "还没有请求记录", color = Muted, fontSize = 15.sp)
    }
}

/** 搜索框+筛选行：参数没变就跳过重组，不陪流量批次。 */
@Composable
private fun CaptureSearchAndFilters(
    keyword: String,
    onKeyword: (String) -> Unit,
    filter: String,
    onFilter: (String) -> Unit
) {
    OutlinedTextField(
        value = keyword,
        onValueChange = onKeyword,
        placeholder = { Text("搜域名或应用") },
        singleLine = true,
        shape = RoundedCornerShape(18.dp),
        modifier = Modifier.fillMaxWidth()
    )
    Spacer(Modifier.height(12.dp))
    // 六个筛选一排塞不下窄屏，原 Row 直接把后面的裁掉
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.horizontalScroll(rememberScrollState())
    ) {
        listOf("全部", "VPN", "直连", "已拦截", "DNS", "本地缓存", "未见回包", "连接有回复").forEach { item ->
            val selected = filter == item
            val presses = remember { MutableInteractionSource() }
            val fill by animateColorAsState(if (selected) Primary else Card, InkMotion, label = "filter")
            Surface(
                selected = selected,
                onClick = { onFilter(item) },
                interactionSource = presses,
                modifier = Modifier.bouncy(presses, 0.94f),
                shape = RoundedCornerShape(15.dp),
                color = fill
            ) {
                Text(
                    item,
                    fontSize = 13.sp,
                    color = if (selected) OnPrimary else Muted,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
                )
            }
        }
    }
}

/**
 * 抓包列表叶子：entries 只在这里收集，每批流量事件只重组
 * 这一段（行本身参数没变的照样跳过），整页其余部分不动。
 */
@Composable
private fun CaptureRecordsSection(
    active: Boolean,
    keyword: String,
    onKeyword: (String) -> Unit,
    filter: String,
    onFilter: (String) -> Unit,
    pickedId: Long,
    ruleSaving: Boolean,
    rulesVersion: Int,
    onPick: (Long) -> Unit,
    onRule: (String, UserRuleAction?, Long) -> Unit,
    onOpenStats: () -> Unit
) {
    val entries by TunnelState.entries.collectAsStateWhenActive(active)
    var grouped by rememberSaveable { mutableStateOf(true) }
    val history = remember(onKeyword) { { host: String -> onKeyword(host); grouped = false } }
    if (entries.isEmpty()) {
        EmptyRecords(filtered = false)
        return
    }
    // 计数/分流数字变化也会触发重组，筛选只在输入真变了才重算，
    // 不陪着每秒几十次的流量事件把 500 条反复过筛
    val shown = remember(entries, filter, keyword) {
        filterCaptureEntries(entries, filter, keyword)
    }
    val rows = remember(shown, grouped) {
        if (grouped) domainRecords(shown) else shown.map { DomainRecord(it, 1) }
    }
    Spacer(Modifier.height(16.dp))
    RowItem("统计与导出", "${shown.size} 条", tone = Primary, sheet = "统计", onClick = onOpenStats)
    Spacer(Modifier.height(8.dp))
    CaptureSearchAndFilters(keyword, onKeyword, filter, onFilter)
    AdaptivePair(leading = {
        SectionCaption(if (grouped) "每个域名显示最近一次" else "按时间逐条显示")
    }, trailing = {
        TextButton(onClick = { grouped = !grouped }) { Text(if (grouped) "逐条查看" else "按域名合并") }
    })
    if (shown.isEmpty()) {
        EmptyRecords(filtered = true)
    } else {
        Group {
            rows.take(100).forEachIndexed { index, record ->
                val entry = record.latest
                // 按序号认行：新记录插到头时旧行整组下移复用，
                // 不把 100 行全当新行重组（流量事件每秒几十次）。
                // 行抽成独立 composable 且记录标了不可变：
                // 流量只变了几条时其余行参数没变、直接跳过重组，
                // 不陪着每批事件把 100 行文字全重排一遍
                key(entry.id) {
                    if (index > 0) HorizontalDivider(color = Line)
                    CaptureRow(
                        entry = entry,
                        count = record.count,
                        picked = pickedId == entry.id,
                        ruleSaving = ruleSaving,
                        rulesVersion = rulesVersion,
                        onPick = onPick,
                        onHistory = history,
                        onRule = onRule
                    )
                }
            }
            if (rows.size > 100) {
                HorizontalDivider(color = Line)
                RowItem("还有 ${rows.size - 100} 条", "搜域名缩小")
            }
        }
    }
}

/** 统计二级页叶子：打开才组合、才收集 entries 和分流。 */
@Composable
private fun CaptureStatsSection(
    active: Boolean,
    keyword: String,
    filter: String,
    notice: String,
    onNotice: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val entries by TunnelState.entries.collectAsStateWhenActive(active)
    val trafficSplit by TrafficSplitStats.state
        .collectAsStateWhenActive(active)
    val shown = remember(entries, filter, keyword) {
        filterCaptureEntries(entries, filter, keyword)
    }
    val topHost = remember(shown) {
        shown.groupingBy { it.host.lowercase().trimEnd('.') }.eachCount()
            .maxByOrNull { it.value }
    }
    val topApp = remember(shown) { topCaptureApp(shown) }
    var pendingExport by remember { mutableStateOf("") }
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/csv")
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val text = pendingExport
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(text.toByteArray(Charsets.UTF_8))
                    } ?: error("打不开")
                }.isSuccess
            }
            onNotice(if (ok) "已导出" else "导出失败")
        }
    }
    val traffic = trafficSplitLabel(trafficSplit, BlockStats.todayKey())
    val frequent = topHost?.takeIf { it.value > 1 }
    if (traffic.isNotEmpty() || frequent != null || topApp != null) {
        Group {
            if (traffic.isNotEmpty()) RowItem("今日总流量", traffic)
            frequent?.let { RowItem("请求最多", "${it.key} · ${it.value} 次") }
            topApp?.let { RowItem("流量最多", "${it.first} · ${formatBytes(it.second)}") }
        }
    }
    Section("记录管理") {
        RowItem("复制记录", "${shown.size} 条") {
            val text = shown.joinToString("\n") { entry ->
                buildString {
                    append("${entry.timeText} ${entry.host} ")
                    if (entry.app.isNotEmpty()) append("${entry.app} ")
                    append("${entry.qtype} ${entry.route} ${entry.reason} ${entry.result.label} ${entry.upstream}")
                    if (entry.answers.isNotEmpty()) {
                        append(" ${entry.answers.joinToString(",")}")
                    }
                    if (entry.downBytes > 0 || entry.upBytes > 0) {
                        append(
                            " ↓${formatBytes(entry.downBytes)}" +
                                " ↑${formatBytes(entry.upBytes)}"
                        )
                    }
                }
            }
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE)
                as? ClipboardManager
            clipboard?.setPrimaryClip(ClipData.newPlainText("抓包记录", text))
            onNotice("")
        }
        RowItem("导出记录", "CSV") {
            pendingExport = CaptureExport.toCsv(shown)
            exportLauncher.launch(CaptureExport.fileName(System.currentTimeMillis()))
        }
        RowItem("清空记录", "", tone = Danger) {
            TunnelState.clearEntries()
            TunnelState.resetCounters()
            onNotice("")
        }
    }
    Notice(notice)
}
