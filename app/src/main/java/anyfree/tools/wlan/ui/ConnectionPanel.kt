package anyfree.tools.wlan.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import anyfree.tools.wlan.EngineStatus
import anyfree.tools.wlan.anyEngineActive

internal data class ConnectionPanel(val mode: String, val status: EngineStatus)

@Composable
internal fun SplitRoutes(node: String) {
    Spacer(Modifier.height(16.dp))
    @Composable fun Route(label: String, value: String) {
        Column {
            Text(label, color = Muted, fontSize = 14.sp)
            Text(value, color = Primary, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
        }
    }
    AdaptivePair(leading = { Route("中国内地", "直连") }, trailing = { Route("国际 · VPN", node.ifBlank { "等待节点" }) })
}

@Composable
internal fun SplitExplanation() {
    var expanded by rememberSaveable { mutableStateOf(false) }
    RowItem("选路说明", if (expanded) "收起" else "查看") { expanded = !expanded }
    AnimatedVisibility(expanded) {
        Text("局域网和指定例外直连。其余请求先看域名，没有域名才看 IP：内地直连，国际走 VPN。放行只取消拦截，不改变路线。",
            color = Muted, fontSize = 15.sp, lineHeight = 23.sp, modifier = Modifier.padding(bottom = 14.dp))
    }
}

@Composable
internal fun BrowserFiltering(enabled: Boolean) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    RowItem("浏览器去广告", if (expanded) "收起" else "检查设置") { expanded = !expanded }
    AnimatedVisibility(expanded) {
        val message = if (enabled) {
            "浏览器跟随系统 DNS 即可。若网页打不开或广告仍在，请关闭浏览器自选的安全 DNS。与正文同域的广告可能仍会显示。"
        } else "先打开广告拦截，再让浏览器跟随系统 DNS。"
        Text(message, color = Muted, fontSize = 15.sp, lineHeight = 22.sp, modifier = Modifier.padding(bottom = 14.dp))
    }
}

internal fun connectionPanel(
    split: EngineStatus,
    vpn: EngineStatus,
    direct: EngineStatus,
    deciding: Boolean,
    willUseVpn: Boolean,
    loaded: Boolean
): ConnectionPanel {
    if (anyEngineActive(split)) return ConnectionPanel("智能分流", split)
    if (anyEngineActive(vpn)) return ConnectionPanel("VPN", vpn)
    if (anyEngineActive(direct)) return ConnectionPanel("直连", direct)
    if (deciding) return ConnectionPanel("选择线路", EngineStatus.STARTING)
    val mode = when {
        !loaded -> "网络通道"
        willUseVpn -> "智能分流"
        else -> "直连"
    }
    val failed = split == EngineStatus.FAILED || vpn == EngineStatus.FAILED || direct == EngineStatus.FAILED
    return ConnectionPanel(mode, if (failed) EngineStatus.FAILED else EngineStatus.STOPPED)
}
