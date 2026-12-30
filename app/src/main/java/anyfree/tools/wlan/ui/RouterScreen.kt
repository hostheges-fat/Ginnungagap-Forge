package anyfree.tools.wlan.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import anyfree.tools.wlan.ApInfo
import anyfree.tools.wlan.ChannelAdvice
import anyfree.tools.wlan.LanDevice
import anyfree.tools.wlan.NetTools
import anyfree.tools.wlan.RouterProbe
import anyfree.tools.wlan.TraceHop
import anyfree.tools.wlan.WifiState
import anyfree.tools.wlan.ZteRouter
import anyfree.tools.wlan.frequencyOfChannel
import anyfree.tools.wlan.readWifiState
import anyfree.tools.wlan.recommendChannel
import anyfree.tools.wlan.scanWifi
import anyfree.tools.wlan.spectrumOverlap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun RouterScreen(active: Boolean = true, initialSub: String? = null) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var notice by remember { mutableStateOf("") }
    var sub by rememberSaveable { mutableStateOf(initialSub) }
    var scanning by remember { mutableStateOf(false) }
    var aps by remember { mutableStateOf<List<ApInfo>>(emptyList()) }
    var advice24 by remember { mutableStateOf<ChannelAdvice?>(null) }
    var advice5 by remember { mutableStateOf<ChannelAdvice?>(null) }
    var scanned by remember { mutableStateOf(false) }
    // 当前连的 WiFi 跟扫描结果同快照：切完信道/换了网络重扫，
    // 「你现在在哪个信道」和占用图排除自家 AP 都按新扫描算。
    // 原先 remember{} 只读第一次，页面保活后永远是旧信道旧 AP
    var scanWifiState by remember { mutableStateOf<WifiState?>(null) }
    var probing by remember { mutableStateOf(false) }
    var probes by remember { mutableStateOf<List<RouterProbe>>(emptyList()) }
    var routerPassword by remember { mutableStateOf("") }
    var applying by remember { mutableStateOf(false) }
    var confirmChannels by remember { mutableStateOf(false) }
    var rebooting by remember { mutableStateOf(false) }
    var confirmReboot by remember { mutableStateOf(false) }
    var lanScanning by remember { mutableStateOf(false) }
    var lanDevices by remember { mutableStateOf<List<LanDevice>>(emptyList()) }
    var lanScanned by remember { mutableStateOf(false) }
    var pinging by remember { mutableStateOf(false) }
    var pingResult by remember { mutableStateOf("") }
    var dnsDomain by remember { mutableStateOf("") }
    var dnsResult by remember { mutableStateOf("") }
    var dnsLoading by remember { mutableStateOf(false) }
    var traceTarget by remember { mutableStateOf("223.5.5.5") }
    var traceHops by remember { mutableStateOf<List<TraceHop>>(emptyList()) }
    var tracing by remember { mutableStateOf(false) }
    var traceVerdict by remember { mutableStateOf("") }
    val traceCancelled = remember { AtomicBoolean(false) }

    // 切页/进后台/息屏清管理密码、解除重启待确认，
    // 扫描/追踪结果留着不用重跑（见 shouldDisarm）
    val started = rememberStarted()
    LaunchedEffect(active, started) {
        if (shouldDisarm(active, started)) {
            routerPassword = ""
            confirmReboot = false
            confirmChannels = false
        }
    }

    fun runScan() {
        if (scanning || applying) return
        confirmChannels = false
        scanning = true
        notice = ""
        scope.launch {
            val outcome = withContext(Dispatchers.IO) { scanWifi(context) }
            val result = outcome.aps
            aps = result
            val current = readWifiState(context)
            scanWifiState = current
            advice24 = recommendChannel(result, "2.4GHz", current.bssid)
            advice5 = recommendChannel(result, "5GHz", current.bssid)
            scanned = true
            scanning = false
            notice = when {
                result.isNotEmpty() && outcome.fromCache -> "用的最近一次扫描"
                result.isNotEmpty() -> ""
                outcome.cacheTooOld -> "没扫到新的，稍后再试"
                else -> "没扫到，查定位和 WiFi"
            }
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) runScan() else notice = "无定位权限"
    }

    fun startOptimize() {
        val granted = ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) runScan()
        else permissionLauncher.launch(Manifest.permission.ACCESS_FINE_LOCATION)
    }

    PageWithSub(
        active = active,
        subTitle = sub,
        onBack = {
            sub = null
            routerPassword = ""
            confirmReboot = false
            confirmChannels = false
        },
        main = {
    Page("网络工具") {
        val current = scanWifiState
        SummaryCard(
            "信道分析",
            when {
                scanning -> "扫描中"
                !scanned -> "未扫描"
                aps.isEmpty() -> "未发现网络"
                else -> "${aps.size} 个网络"
            },
            scanning || aps.isNotEmpty()
        ) {
            Spacer(Modifier.height(10.dp))
            if (!scanned) SectionCaption("扫描附近的 Wi-Fi，找出干扰较少的信道。")
            if (current != null && current.connected && current.channel > 0) {
                val best = if (current.band == "5GHz") advice5 else advice24
                Notice(listOfNotNull(
                    current.ssid.takeIf { it.isNotBlank() },
                    "${current.band} 信道 ${current.channel}",
                    "已是推荐信道".takeIf { best?.bestChannel == current.channel }
                ).joinToString(" · "))
            }
            Spacer(Modifier.height(16.dp))
            ActionButton(
                label = when { scanning -> "扫描中…"; scanned -> "重新扫描"; else -> "扫描附近 Wi-Fi" },
                onClick = { startOptimize() },
                enabled = !scanning && !applying
            )
        }
        Notice(notice)
        if (scanned && aps.isNotEmpty()) {
            Section("推荐信道") {
                advice5?.let { advice ->
                    RowItem("5GHz · ${advice.bestChannel}", advice.reason, tone = Primary) {
                        copyText(context, advice.bestChannel.toString())
                        notice = "已复制 ${advice.bestChannel}"
                    }
                }
                if (advice5 != null && advice24 != null) {
                    HorizontalDivider(color = Line)
                }
                advice24?.let { advice ->
                    RowItem("2.4GHz · ${advice.bestChannel}", advice.reason, tone = Primary) {
                        copyText(context, advice.bestChannel.toString())
                        notice = "已复制 ${advice.bestChannel}"
                    }
                }
                HorizontalDivider(color = Line)
                RowItem("信道占用", "查看图表", sheet = "信道占用") {
                    confirmChannels = false
                    sub = "信道占用"
                }
            }
            Spacer(Modifier.height(16.dp))
            OutlinedTextField(
                value = routerPassword,
                onValueChange = { routerPassword = it; confirmChannels = false },
                placeholder = { Text("管理密码") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                shape = RoundedCornerShape(15.dp),
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(12.dp))
            ActionButton(
                label = when {
                    applying -> "切换中…"
                    confirmChannels -> "确认切换，WiFi 可能短暂断开"
                    else -> "切到推荐信道"
                },
                onClick = {
                    if (applying || scanning || routerPassword.isEmpty()) return@ActionButton
                    if (!confirmChannels) {
                        confirmChannels = true
                        return@ActionButton
                    }
                    confirmChannels = false
                    applying = true
                    notice = ""
                    val password = routerPassword
                    val channel24 = advice24?.bestChannel
                    val channel5 = advice5?.bestChannel
                    scope.launch {
                        val result = withContext(Dispatchers.IO) {
                            ZteRouter.applyChannels(context, password, channel24, channel5)
                        }
                        applying = false
                        if (result.ok) routerPassword = ""
                        notice = result.message
                    }
                },
                enabled = !applying && !scanning && routerPassword.isNotEmpty(),
                container = if (confirmChannels) Orange.copy(alpha = 0.18f) else Primary,
                foreground = if (confirmChannels) WarmText else OnPrimary
            )
            Spacer(Modifier.height(12.dp))
            ActionButton(
                label = "复制并打开路由器",
                onClick = {
                    confirmChannels = false
                    val gateway = probes.firstOrNull { it.isGateway }?.address
                        ?: ZteRouter.gatewayCandidates(context).firstOrNull()
                    if (gateway == null) {
                        notice = "没找到，确认连着家里 WiFi"
                        return@ActionButton
                    }
                    val text = listOfNotNull(
                        advice5?.let { "5GHz 信道 ${it.bestChannel}" },
                        advice24?.let { "2.4GHz 信道 ${it.bestChannel}" }
                    ).joinToString("，")
                    copyText(context, text)
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse("http://$gateway/"))
                    runCatching { context.startActivity(intent) }
                        .onSuccess {
                            notice = "已复制"
                        }
                        .onFailure { notice = "已复制，手动打开 http://$gateway" }
                },
                container = Chip, foreground = Primary
            )
        }
        Section("家庭网络") {
            RowItem(
                "巡天 BE3600 Pro",
                when {
                    probing -> "探测中"
                    probes.any { it.reachable } -> "已找到"
                    probes.isNotEmpty() -> "没找到"
                    else -> "探测设备"
                }
            ) {
                if (!probing) {
                    probing = true
                    notice = ""
                    scope.launch {
                        probes = withContext(Dispatchers.IO) { ZteRouter.probe(context) }
                        probing = false
                        notice = if (probes.any { it.reachable }) "" else "没找到，确认连着家里 WiFi"
                    }
                }
            }
            probes.filter { it.isGateway }.forEach { probe ->
                HorizontalDivider(color = Line)
                RowItem(probe.address, "已找到")
            }
            HorizontalDivider(color = Line)
            RowItem("局域网工具", when {
                lanScanning -> "扫描中"
                lanScanned -> "${lanDevices.size} 台"
                else -> ""
            }, sheet = "局域网工具") {
                confirmChannels = false
                sub = "局域网工具"
            }
            HorizontalDivider(color = Line)
            RowItem("重启路由器", if (rebooting) "重启中" else "", tone = Danger, sheet = "重启路由器") {
                if (!rebooting) {
                    sub = "重启路由器"
                    confirmChannels = false
                    confirmReboot = false
                    notice = ""
                }
            }
        }
    }
        },
        sub = { title ->
            when (title) {
                "重启路由器" -> {
            Group {
                OutlinedTextField(
                    value = routerPassword,
                    onValueChange = {
                        routerPassword = it
                        confirmReboot = false
                    },
                    placeholder = { Text("管理密码") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    shape = RoundedCornerShape(15.dp),
                    modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)
                )
                ActionButton(
                    label = when {
                        rebooting -> "重启中…"
                        confirmReboot -> "确认重启，WiFi 会断几分钟"
                        else -> "重启"
                    },
                    onClick = {
                        if (rebooting) return@ActionButton
                        if (!confirmReboot) {
                            confirmReboot = true
                            return@ActionButton
                        }
                        rebooting = true
                        notice = ""
                        val password = routerPassword
                        scope.launch {
                            val result = withContext(Dispatchers.IO) {
                                ZteRouter.reboot(context, password)
                            }
                            rebooting = false
                            confirmReboot = false
                            if (result.ok) {
                                routerPassword = ""
                                sub = null
                            }
                            notice = result.message
                        }
                    },
                    enabled = !rebooting && routerPassword.isNotEmpty(),
                    container = Danger, foreground = OnInk,
                    modifier = Modifier.padding(vertical = 8.dp)
                )
            }
                    Notice(notice)
                }
                "局域网工具" -> {
        Group {
            RowItem(
                "局域网设备",
                when {
                    lanScanning -> "扫描中"
                    lanScanned -> "${lanDevices.size} 台"
                    else -> "未扫"
                }
            ) {
                if (!lanScanning) {
                    val wifi = readWifiState(context)
                    if (!wifi.connected || wifi.ip.isEmpty()) {
                        notice = "先连家里 WiFi"
                    } else {
                        lanScanning = true
                        notice = ""
                        scope.launch {
                            val gateway = probes.firstOrNull { it.isGateway }?.address
                                ?: ZteRouter.gatewayCandidates(context).firstOrNull()
                            lanDevices = withContext(Dispatchers.IO) {
                                NetTools.scanLan(wifi.ip, gateway)
                            }
                            lanScanned = true
                            lanScanning = false
                            notice = if (lanDevices.isEmpty()) "没扫到" else ""
                        }
                    }
                }
            }
            lanDevices.forEach { device ->
                HorizontalDivider(color = Line)
                RowItem(
                    if (device.tag.isEmpty()) device.ip else "${device.ip} · ${device.tag}",
                    "${device.latencyMs}ms"
                )
            }
            HorizontalDivider(color = Line)
            RowItem("延迟", if (pinging) "测中" else pingResult) {
                if (!pinging) {
                    pinging = true
                    scope.launch {
                        val gateway = ZteRouter.gatewayCandidates(context).firstOrNull()
                        val (gatewayMs, netMs) = withContext(Dispatchers.IO) {
                            (gateway?.let { NetTools.pingMs(it) }) to NetTools.pingMs("223.5.5.5")
                        }
                        pinging = false
                        pingResult = listOfNotNull(
                            gatewayMs?.let { "路由器 ${it}ms" },
                            netMs?.let { "外网 ${it}ms" }
                        ).joinToString(" · ").ifEmpty { "都测不通" }
                        notice = when {
                            gatewayMs != null && gatewayMs > 30 ->
                                "家里段慢"
                            gatewayMs != null && netMs != null && netMs > 80 ->
                                "外网慢"
                            gatewayMs != null -> ""
                            else -> "路由器不通"
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        Group {
            Column(Modifier.padding(vertical = 14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = dnsDomain,
                        onValueChange = { dnsDomain = it },
                        placeholder = { Text("域名") },
                        singleLine = true,
                        // 查的途中不让改：结果不带域名，改了就对不上
                        // （与路由追踪输入框同口径）
                        enabled = !dnsLoading,
                        shape = RoundedCornerShape(15.dp),
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.padding(horizontal = 6.dp))
                    val lookupPresses = remember { MutableInteractionSource() }
                    Button(
                        interactionSource = lookupPresses,
                        modifier = Modifier.bouncy(lookupPresses),
                        onClick = {
                            if (dnsLoading) return@Button
                            if (!NetTools.isValidDomain(dnsDomain)) {
                                dnsResult = "域名不对"
                                return@Button
                            }
                            dnsLoading = true
                            val domain = dnsDomain
                            scope.launch {
                                val result = withContext(Dispatchers.IO) {
                                    NetTools.lookup(domain)
                                }
                                dnsLoading = false
                                dnsResult = result?.let {
                                    "${it.addresses.joinToString("  ")} · ${it.latencyMs}ms"
                                } ?: "解析失败"
                            }
                        },
                        shape = RoundedCornerShape(15.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Primary, contentColor = OnPrimary
                        )
                    ) {
                        Text(if (dnsLoading) "查中" else "查 DNS", fontWeight = FontWeight.SemiBold)
                    }
                }
                if (dnsResult.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    Text(dnsResult, fontSize = 14.sp, color = Muted)
                }
                Spacer(Modifier.height(14.dp))
                HorizontalDivider(color = Line)
                Spacer(Modifier.height(14.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = traceTarget,
                        onValueChange = { traceTarget = it },
                        placeholder = { Text("域名或 IP") },
                        singleLine = true,
                        enabled = !tracing,
                        shape = RoundedCornerShape(15.dp),
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.padding(horizontal = 6.dp))
                    val tracePresses = remember { MutableInteractionSource() }
                    Button(
                        interactionSource = tracePresses,
                        modifier = Modifier.bouncy(tracePresses),
                        onClick = {
                            if (tracing) {
                                traceCancelled.set(true)
                                return@Button
                            }
                            val target = traceTarget.trim()
                            if (!NetTools.isValidDomain(target) &&
                                !NetTools.isValidIpv4(target)
                            ) {
                                traceVerdict = "域名或 IP 不对"
                                traceHops = emptyList()
                                return@Button
                            }
                            tracing = true
                            traceHops = emptyList()
                            traceVerdict = ""
                            traceCancelled.set(false)
                            scope.launch {
                                val hops = withContext(Dispatchers.IO) {
                                    NetTools.traceroute(
                                        target,
                                        shouldContinue = { !traceCancelled.get() }
                                    ) { hop ->
                                        scope.launch(Dispatchers.Main) {
                                            traceHops = traceHops + hop
                                        }
                                    }
                                }
                                tracing = false
                                traceHops = hops
                                traceVerdict = if (traceCancelled.get()) {
                                    "已停下"
                                } else {
                                    NetTools.traceVerdict(hops)
                                }
                            }
                        },
                        shape = RoundedCornerShape(15.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (tracing) Chip else Primary,
                            contentColor = if (tracing) Primary else OnPrimary
                        )
                    ) {
                        Text(
                            if (tracing) "停下" else "路由追踪",
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
                traceHops.forEach { hop ->
                    Spacer(Modifier.height(8.dp))
                    Row(Modifier.fillMaxWidth()) {
                        Text(
                            "${hop.ttl}",
                            fontSize = 14.sp, color = Muted,
                            modifier = Modifier.padding(end = 12.dp)
                        )
                        Text(
                            hop.ip ?: "没回话",
                            fontSize = 14.sp,
                            color = if (hop.ip == null) Muted else Ink,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            listOfNotNull(
                                hop.latencyMs?.let { "${it}ms" },
                                if (hop.reached) "到达" else null
                            ).joinToString(" · "),
                            fontSize = 14.sp, color = Muted
                        )
                    }
                }
                if (traceVerdict.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        traceVerdict, fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold, color = Ink
                    )
                }
            }
        }
                    Notice(notice)
                }
                else -> {
                    val current = scanWifiState ?: WifiState()
            Group {
                Column(Modifier.padding(vertical = 16.dp)) {
                    Text("2.4GHz 信道占用", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Ink)
                    Spacer(Modifier.height(10.dp))
                    ChannelChart(
                        aps.filter {
                            it.band == "2.4GHz" && (current.bssid.isBlank() ||
                                !it.bssid.equals(current.bssid, ignoreCase = true))
                        },
                        (1..13).toList(), "2.4GHz"
                    )
                    Spacer(Modifier.height(16.dp))
                    Text("5GHz 信道占用", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Ink)
                    Spacer(Modifier.height(10.dp))
                    ChannelChart(
                        aps.filter {
                            it.band == "5GHz" && (current.bssid.isBlank() ||
                                !it.bssid.equals(current.bssid, ignoreCase = true))
                        },
                        listOf(36, 40, 44, 48, 52, 56, 60, 64, 149, 153, 157, 161, 165),
                        "5GHz"
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
            Group {
                aps.take(12).forEachIndexed { index, ap ->
                    if (index > 0) HorizontalDivider(color = Line)
                    RowItem(
                        ap.ssid.ifBlank { "隐藏网络" },
                        "${ap.band} · 信道 ${ap.channel}" +
                            (if (ap.widthMhz > 20) " · ${ap.widthMhz}MHz" else "") +
                            " · ${ap.rssi}dBm"
                    )
                }
                if (aps.size > 12) {
                    HorizontalDivider(color = Line)
                    RowItem("还有 ${aps.size - 12} 个", "")
                }
            }
                    Notice(notice)
                }
            }
        }
    )
}

private fun copyText(context: Context, text: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    clipboard?.setPrimaryClip(ClipData.newPlainText("信道", text))
}

/**
 * 每条信道一根柱，高度按压住该信道的最强信号算（宽信道压一片，
 * 不只压主信道），空信道留一截底。自家 AP 已在调用处排除。
 */
@Composable
private fun ChannelChart(aps: List<ApInfo>, channels: List<Int>, band: String) {
    val ink = Primary
    val crowded = Orange
    val track = Track
    // 每条信道扫一遍全部 AP，路由器页状态一变就陪着重算；
    // 输入没变就记住结果
    val strongest = remember(aps, channels, band) {
        channels.map { channel ->
            val center = frequencyOfChannel(channel, band)
            aps.filter { spectrumOverlap(center, 20, it.centerMhz, it.widthMhz) > 0.0 }
                .maxOfOrNull { it.rssi } ?: -100
        }
    }
    Canvas(
        Modifier
            .fillMaxWidth()
            .height(72.dp)
    ) {
        val slot = size.width / channels.size
        val barWidth = slot * 0.55f
        channels.forEachIndexed { index, _ ->
            val rssi = strongest[index]
            val fraction = ((rssi + 100) / 60f).coerceIn(0.04f, 1f)
            val barHeight = size.height * fraction
            drawRoundRect(
                color = when { rssi <= -100 -> track; rssi >= -60 -> crowded; else -> ink },
                topLeft = Offset(index * slot + (slot - barWidth) / 2, size.height - barHeight),
                size = Size(barWidth, barHeight),
                cornerRadius = CornerRadius(barWidth / 2, barWidth / 2)
            )
        }
    }
    Row(Modifier.fillMaxWidth()) {
        channels.forEach { channel ->
            Text(
                channel.toString(),
                fontSize = 10.sp,
                color = Muted,
                modifier = Modifier.weight(1f),
                textAlign = androidx.compose.ui.text.style.TextAlign.Center
            )
        }
    }
}
