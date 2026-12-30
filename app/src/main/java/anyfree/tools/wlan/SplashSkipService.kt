package anyfree.tools.wlan

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal object SplashSkip {
    private val timer = Regex("(?:[1-9]|1[0-5])(?:秒|[sS])?")
    private val labelPattern = Regex("(?:${timer.pattern}[|｜·]?)?跳过(?:广告)?(?:[|｜·]?${timer.pattern})?")
    private val adId = Regex("(?:^|_)(?:splash|ad_skip|skip_ad|skipad|adskip|gdt_skip)(?:_|$)")

    fun matches(label: String, id: String, splashWindow: Boolean): Boolean {
        if (label.length !in 2..24) return false
        val compact = label.filterNot { it.isWhitespace() }
        if (!labelPattern.matches(compact)) return false
        val view = id.substringAfterLast('/').lowercase()
        if (adId.containsMatchIn(view) && ("skip" in view || "跳过广告" in compact)) return true
        return splashWindow && ("跳过广告" in compact || timer.containsMatchIn(compact))
    }

    fun nearCorner(width: Int, height: Int, left: Int, top: Int, right: Int, bottom: Int): Boolean =
        width > 0 && height > width && left >= width * 0.55 && right <= width && top >= 0 && bottom <= height &&
            right > left && bottom > top && right - left <= width * 0.4 && bottom - top <= height * 0.11 &&
            (bottom <= height * 0.22 || top >= height * 0.78)
}

class SplashSkipService : AccessibilityService() {
    private val packages by lazy { getString(R.string.splash_skip_apps).split(',').toSet() }
    private var window = -1
    private var owner = ""
    private var splashWindow = false
    private var deadline = 0L
    private var lastCheck = 0L
    private var lastClick = -30_000L

    override fun onServiceConnected() {
        connected.value = true
    }

    override fun onDestroy() {
        connected.value = false
        super.onDestroy()
    }

    override fun onInterrupt() {
        deadline = 0L
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        val name = event.packageName?.toString() ?: return
        if (name !in packages || !EnginePrefs.adBlockEnabled(this)) return
        val now = SystemClock.elapsedRealtime()
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val screen = event.className?.toString().orEmpty().lowercase()
            if (screen.startsWith("android.") || "dialog" in screen || "popup" in screen) {
                deadline = 0L
                return
            }
            owner = name
            window = event.windowId
            splashWindow = "splash" in screen || "launchad" in screen || "adlaunch" in screen
            deadline = now + 8_000L
        }
        if (name != owner || event.windowId != window || now > deadline || now - lastCheck < 200L ||
            now - lastClick < 12_000L) return
        lastCheck = now
        runCatching {
            val root = rootInActiveWindow ?: return
            try {
                if (root.windowId != window || root.packageName?.toString() != name) return
                val nodes = root.findAccessibilityNodeInfosByText("跳过").orEmpty()
                try {
                    val button = nodes.singleOrNull { eligible(it, name) } ?: return
                    if (button.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        deadline = 0L
                        lastClick = now
                        requests.value++
                    }
                } finally {
                    nodes.forEach { it.recycle() }
                }
            } finally {
                root.recycle()
            }
        }
    }

    private fun eligible(node: AccessibilityNodeInfo, name: String): Boolean {
        if (node.packageName?.toString() != name || node.windowId != window || !node.isVisibleToUser ||
            !node.isEnabled || !node.isClickable || node.isEditable || node.isPassword || node.isCheckable) return false
        val label = node.text?.toString()?.ifBlank { null } ?: node.contentDescription?.toString() ?: return false
        if (!SplashSkip.matches(label, node.viewIdResourceName.orEmpty(), splashWindow)) return false
        val area = Rect().also(node::getBoundsInScreen)
        val display = resources.displayMetrics
        return SplashSkip.nearCorner(display.widthPixels, display.heightPixels, area.left, area.top, area.right, area.bottom)
    }

    companion object {
        private val connected = MutableStateFlow(false)
        private val requests = MutableStateFlow(0)
        internal val active = connected.asStateFlow()
        internal val skipRequests = requests.asStateFlow()
    }
}
