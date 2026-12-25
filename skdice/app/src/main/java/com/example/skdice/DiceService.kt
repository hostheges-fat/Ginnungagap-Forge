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
        val id = ++run
        handler.postDelayed({ step(id, collect) }, 300)
    }

    private fun step(id: Int, collect: Boolean) {
        if (id != run) return
        takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(r: ScreenshotResult) {
                val hw = Bitmap.wrapHardwareBuffer(r.hardwareBuffer, r.colorSpace)!!
                val shot = hw.copy(Bitmap.Config.ARGB_8888, false)
                r.hardwareBuffer.close()
                if (id == run) handle(shot, id, collect)
            }
            override fun onFailure(code: Int) { run++; say("截屏失败 $code") }
        })
    }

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
        if (collect) {
            crops.forEachIndexed { i, c ->
                val old = Icons.files(this, i)
                if (old.none { Icons.same(Icons.load(it), c) }) {
                    java.io.File(Icons.dir(this, i), "${System.currentTimeMillis()}.png")
                        .outputStream().use { c.compress(Bitmap.CompressFormat.PNG, 100, it) }
                }
            }
        } else {
            val sel = Icons.selected(this)
            val hit = crops.indices.all { i ->
                val want = Icons.files(this, i).filter { "$i/${it.name}" in sel }
                want.isEmpty() || want.any { Icons.same(Icons.load(it), crops[i]) }
            }
            if (hit) {
                run++
                getSystemService(Vibrator::class.java).vibrate(VibrationEffect.createOneShot(800, -1))
                return say("刷到了，共掷 $count 次")
            }
        }
        if (count >= if (collect) 150 else 1000) { run++; return say("到达次数上限 $count") }
        count++
        val path = Path().apply { moveTo(x(1517f), y(468f)) }
        dispatchGesture(GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 60)).build(), null, null)
        handler.postDelayed({ step(id, collect) }, 900)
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
