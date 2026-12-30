package anyfree.tools.wlan

import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import anyfree.tools.wlan.ui.AnyFreeTheme
import anyfree.tools.wlan.ui.WlanShell
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal fun firstConnectionOffer(
    freshInstall: Boolean,
    alreadyOffered: Boolean,
    restore: RestoreDecision,
    busy: Boolean,
    otherVpn: Boolean?
): Boolean = freshInstall && !alreadyOffered && restore == RestoreDecision.NOTHING_TO_RESTORE &&
    !busy && otherVpn == false

class MainActivity : ComponentActivity() {
    private var offer: RestoreDecision? = null
    private var fromTile = false
    private var panelOffered = false
    private var rootOffer = false
    private val permission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK && vpnAuthorized(this) && !AutoOptimize.busy()) {
            AutoOptimize.start(this)
            NoticePermission.askIfNeeded(this)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(R.style.Theme_AnyFREE)
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        NetworkWatch.ensureStarted(this)
        val restore = EngineRestore.restoreIfNeeded(this)
        if (savedInstanceState == null) handleOpen(restore)
        setContent {
            AnyFreeTheme {
                WlanShell()
            }
        }
        RuleSetUpdate.maybeUpdate(this)
    }

    override fun onRestart() {
        super.onRestart()
        if (!AutoOptimize.busy()) EngineRestore.restoreIfNeeded(this)
    }

    override fun onPostResume() {
        super.onPostResume()
        AlwaysOnState.refresh()
        AutoOptimize.resumeRetryClock(recheckLink = true)
        window.decorView.post { settleLaunch() }
        lifecycleScope.launch {
            delay(900)
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                RootBlock.refresh(applicationContext, offer = rootOffer)
                rootOffer = false
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleOpen(EngineRestore.restoreIfNeeded(this))
    }

    private fun Intent.fromHistory() = flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0

    private fun handleOpen(restore: RestoreDecision) {
        fromTile = OptimizeLaunch.consume()
        val launcher = intent.action == Intent.ACTION_MAIN && intent.hasCategory(Intent.CATEGORY_LAUNCHER) && !intent.fromHistory()
        if (!fromTile && !launcher) return
        rootOffer = launcher
        panelOffered = false
        if (launcher && RootTools.autoWifi(this)) lifecycleScope.launch {
            if (!RootTools.onOpen(applicationContext)) {
                Toast.makeText(this@MainActivity, "未能打开 Wi-Fi，请检查 Root 授权", Toast.LENGTH_LONG).show()
            }
        }
        offer = restore
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) window.decorView.post { settleLaunch() }
    }

    private fun settleLaunch() {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        val restore = offer
        if (restore != null && !fromTile && !panelOffered && RootTools.needsPanel(this)) {
            panelOffered = true
            if (openWifiPanel(this)) return
        }
        offer = null
        if (AutoOptimize.busy()) {
            if (!AutoOptimize.deciding.value) NoticePermission.askIfNeeded(this)
            return
        }
        if (restore == null) return
        val prefs = getSharedPreferences("launch", MODE_PRIVATE)
        if (!fromTile) {
            if (prefs.getBoolean("offered", false)) return
            prefs.edit().putBoolean("offered", true).apply()
            val info = packageManager.getPackageInfo(packageName, 0)
            val vpn = runCatching {
                val manager = getSystemService(ConnectivityManager::class.java) ?: return@runCatching null
                manager.allNetworks.any { manager.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true }
            }.getOrNull()
            if (!firstConnectionOffer(info.firstInstallTime == info.lastUpdateTime, false, restore, AutoOptimize.busy(), vpn)) return
        }
        runCatching {
            val request = VpnService.prepare(this)
            if (request == null) AutoOptimize.start(this) else permission.launch(request)
        }.onFailure { Toast.makeText(this, "无法打开 VPN 授权", Toast.LENGTH_SHORT).show() }
    }

}
