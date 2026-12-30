package anyfree.tools.wlan.ui

import androidx.activity.ComponentActivity
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import anyfree.tools.wlan.BlockStats
import anyfree.tools.wlan.BlockStatsState
import anyfree.tools.wlan.EngineStatus
import anyfree.tools.wlan.ExitPhase
import anyfree.tools.wlan.SplitExit
import anyfree.tools.wlan.TrafficSplitState
import anyfree.tools.wlan.blockStatsCurrent
import anyfree.tools.wlan.formatBytes
import anyfree.tools.wlan.trafficSplitCurrent
import java.util.Locale

internal const val SPLIT_POLICY = "内地直连 · 国际走 VPN"

internal fun channelAction(status: EngineStatus, direct: Boolean): String = when (status) {
    EngineStatus.STARTING -> "取消连接"
    EngineStatus.FAILED -> "重新连接"
    EngineStatus.RUNNING -> "断开通道"
    EngineStatus.STOPPED -> if (direct) "开启直连" else "开启智能分流"
}

internal fun ExitPhase.canRetestHere() = stalled || this == ExitPhase.NO_REPLY || this == ExitPhase.IDLE

@Composable
internal fun ChannelCard(active: Boolean, title: String, caption: String, route: String, control: ChannelControl,
    direct: Boolean = false, exit: SplitExit? = null, retryNotice: ((String) -> Unit)? = null,
    restricted: Boolean = false, notice: String = "", open: (String) -> Unit, retest: () -> Unit,
    traffic: @Composable () -> Unit, filter: @Composable () -> Unit) {
    AppCard(Modifier.arrive(LocalArrival.current, 0.1f, 14f), contentPadding = 20.dp) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(title, Modifier.padding(top = 4.dp), color = Ink, fontWeight = FontWeight.Bold,
                fontSize = 26.sp, lineHeight = 34.sp, textAlign = TextAlign.Center)
            if (retryNotice == null && exit?.phase?.canRetestHere() != true) {
                Text(caption, Modifier.padding(top = 5.dp), color = Muted, fontSize = 15.sp,
                    lineHeight = 22.sp, textAlign = TextAlign.Center)
            }
            PowerAction(control, direct, title)
            if (route.isNotBlank()) {
                val verified = exit?.takeIf { it.phase == ExitPhase.VERIFIED }
                val delay = verified?.let { it.delays[it.activeFile] }
                Text(listOfNotNull(route, delay?.let { "$it ms" }).joinToString("  ·  "),
                    color = Muted, textAlign = TextAlign.Center, fontSize = 14.sp, lineHeight = 20.sp,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (verified?.webReply == true) SectionCaption("VPN 网页有下行")
            }
        }
        when {
            retryNotice != null -> AdaptivePair(leading = { SectionCaption(caption) },
                trailing = { RetrySplitButton(retryNotice) })
            exit != null && exit.phase.canRetestHere() -> AdaptivePair(leading = {
                val plan = exit.retry
                val now = plan?.let { exitRetryNow(it, active) }
                SectionCaption(when {
                    plan == null || now == null -> caption
                    now >= plan.timer.deadlineMs -> "等待联网时机"
                    else -> plan.label(now)
                })
            }, trailing = {
                TextButton(onClick = retest, modifier = Modifier.heightIn(min = 48.dp),
                    colors = ButtonDefaults.textButtonColors(containerColor = Chip)) {
                    Text("立即复测", color = Ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                }
            })
        }
        if (notice.isNotBlank()) Text(notice, color = WarmText, fontSize = 14.sp, modifier = Modifier.padding(top = 8.dp))
        traffic()
        if (restricted) RowItem("后台保活受限", "去设置", tone = WarmText, sheet = "后台保活") { open("后台保活") }
    }
    filter()
}

@Composable
private fun PowerAction(control: ChannelControl, direct: Boolean, title: String) {
    val label = channelAction(control.status, direct)
    val presses = remember { MutableInteractionSource() }
    val running = control.status == EngineStatus.RUNNING
    val fill = animateColorAsState(if (running) Card else Primary, InkMotion, label = "powerFill")
    val ink by animateColorAsState(if (running) Ink else OnPrimary, InkMotion, label = "powerInk")
    val rim = animateColorAsState(if (running) Ink else Line, InkMotion, label = "powerRim")
    val position = animateFloatAsState(if (control.active) 1f else 0f, PageMotion, label = "powerSwitch")
    Column(Modifier.padding(top = 20.dp, bottom = 8.dp).bouncy(presses, 0.94f)
        .clickable(presses, indication = null, role = Role.Button, onClick = control.toggle)
        .semantics { stateDescription = title; contentDescription = label },
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.size(138.dp), contentAlignment = Alignment.Center) {
            Canvas(Modifier.matchParentSize()) {
                val stroke = Stroke((1.dp.toPx() + position.value * 1.5.dp.toPx()), cap = StrokeCap.Round)
                val inset = 2.dp.toPx()
                repeat(4) { quarter ->
                    drawArc(rim.value, quarter * 90f + 3f, 84f, false, Offset(inset, inset),
                        Size(size.width - inset * 2, size.height - inset * 2), style = stroke)
                }
            }
            Box(Modifier.size(112.dp).shadow(9.dp, CircleShape).drawBehind { drawCircle(fill.value) },
                contentAlignment = Alignment.Center) {
                Canvas(Modifier.size(44.dp)) {
                    val stroke = 3.6.dp.toPx()
                    val gap = 40f - position.value * 13f
                    drawArc(ink, -90f + gap, 360f - gap * 2, false, Offset(stroke, stroke),
                        Size(size.width - stroke * 2, size.height - stroke * 2), style = Stroke(stroke, cap = StrokeCap.Round))
                    val inset = position.value * stroke
                    drawLine(ink, Offset(center.x, stroke / 2 + inset), Offset(center.x, center.y + inset), stroke, StrokeCap.Round)
                }
            }
        }
        Crossfade(label, Modifier.clearAndSetSemantics {}, ValueMotion, label = "powerLabel") {
            Text(it, color = Ink, fontSize = 17.sp, lineHeight = 23.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

internal fun TrafficSplitState.directShare(): Float? {
    val direct = directToday.coerceAtLeast(0L).toDouble()
    val total = direct + vpnToday.coerceAtLeast(0L).toDouble()
    return if (total > 0) (direct / total).toFloat() else null
}

@Composable
internal fun TodayTraffic(stats: TrafficSplitState, day: String) {
    val today = trafficSplitCurrent(stats, day)
    val direct = Ink
    val vpn = if (Card.luminance() > 0.5f) Color(0xFF007A73) else Color(0xFF6CDED0)
    @Composable fun Lane(name: String, bytes: Long, tone: Color) {
        Column(Modifier.semantics(mergeDescendants = true) {}) {
            SectionCaption(name)
            Text(if (bytes > 0L) formatBytes(bytes) else "—", color = tone, fontWeight = FontWeight.Bold,
                fontSize = 19.sp, lineHeight = 26.sp)
        }
    }
    HorizontalDivider(Modifier.padding(vertical = 16.dp), color = Line)
    AdaptivePair(equalColumns = true, leading = { Lane("今日直连", today.directToday, direct) },
        trailing = { Lane("今日 VPN", today.vpnToday, vpn) })
    val share = today.directShare()
    val track = Chip
    val split = key(day, share == null) { animateFloatAsState(share ?: 0f, ValueMotion, label = "trafficRatio") }
    Canvas(Modifier.fillMaxWidth().padding(top = 10.dp).height(5.dp).clip(CircleShape)) {
        if (share == null) drawRect(track) else {
            val width = size.width * split.value.coerceIn(0f, 1f)
            drawRect(direct, size = Size(width, size.height))
            drawRect(vpn, topLeft = Offset(width, 0f), size = Size(size.width - width, size.height))
        }
    }
}

internal class BackgroundBlocks {
    private var before: Long? = null

    fun leave(total: Long?) {
        if (before == null) before = total?.takeIf { it >= 0L }
    }

    fun resume(total: Long?): Long {
        val start = before ?: return 0L
        before = null
        return if (total != null && total > start) total - start else 0L
    }
}

@Composable
internal fun rememberBackgroundBlocks(): Long {
    val activity = LocalContext.current as? ComponentActivity
    var count by remember(activity) { mutableLongStateOf(0L) }
    DisposableEffect(activity) {
        val session = BackgroundBlocks()
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> session.leave(BlockStats.loadedTotal)
                Lifecycle.Event.ON_START -> count = session.resume(BlockStats.loadedTotal)
                else -> Unit
            }
        }
        activity?.lifecycle?.addObserver(observer)
        onDispose { activity?.lifecycle?.removeObserver(observer) }
    }
    return count
}

@Composable
internal fun TodayBlocks(stats: BlockStatsState, day: String, hint: String?, visible: Boolean,
    open: () -> Unit, away: Long = 0L) {
    val count = blockStatsCurrent(stats, day).today
    val pulse = remember(day, visible) { Animatable(1f) }
    var lastCount by remember(day, visible) { mutableLongStateOf(count) }
    val presses = remember { MutableInteractionSource() }
    LaunchedEffect(count, pulse) {
        val increased = count > lastCount
        lastCount = count
        if (visible && increased) {
            pulse.animateTo(1f, PageMotion, initialVelocity = 3.4f)
        } else pulse.snapTo(1f)
    }
    val entry = rememberEntry("广告拦截")
    AppCard(entry.modifier.arrive(LocalArrival.current, 0.24f, 20f).bouncy(presses, 0.985f)) {
        Row(Modifier.fillMaxWidth().clickable(interactionSource = presses, indication = null,
            role = Role.Button, onClickLabel = "查看拦截统计和规则", onClick = { entry.open(open) }).padding(18.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            NetworkIcon(NetworkSymbol.Shield, Ink, Ink, Modifier.size(25.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                AdaptivePair(leading = {
                    Text("今日广告拦截", entry.heading, color = Ink, fontSize = 16.sp, fontWeight = FontWeight.Medium)
                }, trailing = {
                    val value = if (stats.dayKey.isBlank()) "—" else "${String.format(Locale.US, "%,d", count)} 条"
                    Text(value, fontSize = 22.sp, lineHeight = 29.sp, fontWeight = FontWeight.Bold, color = Ink,
                        modifier = Modifier.graphicsLayer { scaleX = pulse.value; scaleY = pulse.value })
                })
                if (hint != null) SectionCaption(hint)
                if (away > 0L) {
                    Text("离开期间拦截 ${String.format(Locale.US, "%,d", away)} 条", color = Ink,
                        fontSize = 13.sp, lineHeight = 19.sp, fontWeight = FontWeight.Medium)
                }
            }
            NetworkIcon(NetworkSymbol.Next, Muted, Muted, Modifier.size(18.dp))
        }
    }
}
