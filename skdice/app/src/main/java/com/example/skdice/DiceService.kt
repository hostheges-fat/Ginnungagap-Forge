package com.example.skdice

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.*
import android.os.*
import android.view.*
import android.view.accessibility.AccessibilityEvent
import android.widget.*

// 比例坐标，取自 2576x1163 的游戏截图
private val SLOT_X = floatArrayOf(1262f, 1433f, 1603f, 1774f)
private const val W = 2576f
private const val H = 1163f

class DiceService : AccessibilityService() {
    private val handler = Handler(Looper.getMainLooper())
    private var panel: View? = null
    private var run = 0          // 每次开始/停止都换号，旧任务自动作废
    private var count = 0
    private var last: List<Bitmap>? = null
    private var want: List<Bitmap> = emptyList()
    private val library = mutableListOf<Bitmap>()

    override fun onServiceConnected() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun button(t: String, f: () -> Unit) =
            box.addView(Button(this).apply { text = t; setOnClickListener { f() } })
        button("收集") { start(true) }
        button("开刷") { start(false) }
        button("停") { run++; say("已停止") }
        button("关闭") { run++; disableSelf() }
        val lp = WindowManager.LayoutParams(-2, -2, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT)
        lp.gravity = Gravity.START or Gravity.BOTTOM
        getSystemService(WindowManager::class.java).addView(box, lp)
        panel = box
    }

    private fun start(collect: Boolean) {
        if (!collect && Icons.selected(this).isEmpty()) return say("先打开 App 勾选目标因子")
        count = 0
        last = null
        val all = Icons.all(this)
        library.clear(); library.addAll(all.map { Icons.load(it) })
        val sel = Icons.selected(this)
        want = all.filter { "${it.parentFile!!.name}/${it.name}" in sel }.map { Icons.load(it) }
        if (!collect && want.isEmpty()) return say("请重新勾选目标因子")
        val id = ++run
        if (!CaptureService.active) return say("先在 App 里授权录屏")
        pending = null
        tapAt = 0
        CaptureService.onFrame = { if (id == run) handle(it, id, collect) }
    }

    private var pending: List<Bitmap>? = null
    private var tapAt = 0L

    private fun same(a: List<Bitmap>?, b: List<Bitmap>) = a != null && b.indices.all { Icons.same(a[it], b[it]) }

    private fun handle(shot: Bitmap, id: Int, collect: Boolean) {
        fun x(v: Float) = v / W * shot.width
        fun y(v: Float) = v / H * shot.height
        // 因子开关必须是绿色，否则认为不在建房界面
        val p = shot.getPixel(x(1475f).toInt(), y(655f).toInt())
        if (Color.green(p) < 130 || Color.green(p) < Color.red(p) + 30) {
            run++; return say("没看到已打开的挑战因子开关，已停止")
        }
        val size = x(96f).toInt()
        val crops = SLOT_X.map {
            Bitmap.createBitmap(shot, x(it).toInt() - size / 2, y(315f).toInt() - size / 2, size, size)
        }
        val now = SystemClock.uptimeMillis()
        if (same(last, crops)) {
            // 还没换图标；超过 600ms 视为点击丢失，重新走判断
            if (now - tapAt < 600) return
        } else if (!same(pending, crops)) {
            pending = crops     // 连续两帧一致才算换完
            return
        }
        pending = null
        last = crops
        if (collect) {
            crops.forEachIndexed { i, c ->
                if (library.none { Icons.same(it, c) }) {
                    library.add(c)
                    java.io.File(Icons.dir(this, i), "${System.currentTimeMillis()}.png")
                        .outputStream().use { c.compress(Bitmap.CompressFormat.PNG, 100, it) }
                }
            }
        } else if (want.all { w -> crops.any { Icons.same(w, it) } }) {
            run++
            getSystemService(Vibrator::class.java).vibrate(VibrationEffect.createOneShot(800, -1))
            return say("刷到了，共掷 $count 次")
        }
        if (count >= if (collect) 150 else 1000) { run++; return say("到达次数上限 $count") }
        count++
        tapAt = Long.MAX_VALUE / 2   // 点击发出前不处理重试
        handler.postDelayed({
            if (id != run) return@postDelayed
            tapAt = SystemClock.uptimeMillis()
            val path = Path().apply { moveTo(x(1517f), y(468f)) }
            dispatchGesture(GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 30)).build(), null, null)
        }, Icons.interval(this).toLong())
    }

    private fun say(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
    override fun onAccessibilityEvent(e: AccessibilityEvent?) {}
    override fun onInterrupt() { run++ }
    override fun onDestroy() {
        run++
        panel?.let { getSystemService(WindowManager::class.java).removeView(it) }
        super.onDestroy()
    }
}
