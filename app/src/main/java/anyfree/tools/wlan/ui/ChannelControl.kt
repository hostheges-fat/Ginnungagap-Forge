package anyfree.tools.wlan.ui

import android.app.Activity
import android.net.VpnService
import android.os.SystemClock
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import anyfree.tools.wlan.AutoOptimize
import anyfree.tools.wlan.EngineStatus
import anyfree.tools.wlan.FilterRoute
import anyfree.tools.wlan.NoticePermission
import anyfree.tools.wlan.SingBoxEngine
import anyfree.tools.wlan.SplitRetry
import anyfree.tools.wlan.TunnelState
import anyfree.tools.wlan.WireGuardEngine
import anyfree.tools.wlan.vpnAuthorized
import kotlinx.coroutines.delay

internal data class ChannelControl(val status: EngineStatus, val toggle: () -> Unit) {
    val active get() = status == EngineStatus.STARTING || status == EngineStatus.RUNNING
}

@Composable
internal fun currentFilterRoute(): FilterRoute {
    val split by SingBoxEngine.filter.collectAsState()
    val local by TunnelState.filter.collectAsState()
    return if (split.enabled != null || split.updating) split else local
}

internal data class RetryDisplay(val label: String, val progress: Float? = null)

@Composable
internal fun retryDisplay(active: Boolean): RetryDisplay {
    val state by AutoOptimize.retryState.collectAsStateWhenActive(active)
    val deciding by AutoOptimize.deciding.collectAsState()
    val started = rememberStarted()
    val resumed = rememberResumeTick()
    var now by remember(state, resumed) { mutableStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(active, started, state, deciding, resumed) {
        val timer = state as? SplitRetry.Scheduled ?: return@LaunchedEffect
        if (!active || !started || deciding) return@LaunchedEffect
        while (true) {
            now = SystemClock.elapsedRealtime()
            val wait = timer.nextTick(now)
            if (wait == 0L) break
            delay(wait)
        }
    }
    return if (deciding) RetryDisplay("正在选择线路") else
        RetryDisplay(state.label(now), (state as? SplitRetry.Scheduled)?.progress(now))
}

@Composable
internal fun retryLabel(active: Boolean): String = retryDisplay(active).label

@Composable
internal fun RetrySplitButton(onNotice: (String) -> Unit) {
    val context = LocalContext.current
    val deciding by AutoOptimize.deciding.collectAsState()
    val presses = remember { MutableInteractionSource() }
    TextButton(onClick = { onNotice(AutoOptimize.retrySplit(context).orEmpty()) }, enabled = !deciding,
        interactionSource = presses, modifier = Modifier.bouncy(presses).heightIn(min = 48.dp),
        colors = ButtonDefaults.textButtonColors(containerColor = Chip)) {
        Crossfade(deciding, animationSpec = ValueMotion, label = "retry") { loading ->
            Text(if (loading) "正在选路" else "重试分流", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
        }
    }
}

@Composable
internal fun rememberChannelControl(onNotice: (String) -> Unit, beforeStart: () -> Unit = {}): ChannelControl {
    val context = LocalContext.current
    val split by SingBoxEngine.status.collectAsState()
    val wireGuard by WireGuardEngine.status.collectAsState()
    val local by TunnelState.status.collectAsState()
    val deciding by AutoOptimize.deciding.collectAsState()
    val panel = connectionPanel(split, wireGuard, local, deciding, false, false)
    fun start() {
        if (AutoOptimize.busy()) return
        beforeStart()
        AutoOptimize.start(context)
        NoticePermission.askIfNeeded(context)
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK && vpnAuthorized(context)) start()
        else onNotice("需要允许 VPN 连接才能启用分流和拦截")
    }
    return ChannelControl(panel.status) {
        onNotice("")
        if (AutoOptimize.busy()) AutoOptimize.stopAll(context)
        else runCatching {
            val request = VpnService.prepare(context)
            if (request == null) start() else permission.launch(request)
        }.onFailure { onNotice("系统无法打开 VPN 授权") }
    }
}
