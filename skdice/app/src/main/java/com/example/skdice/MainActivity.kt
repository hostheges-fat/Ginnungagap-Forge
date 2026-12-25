package com.example.skdice

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.ViewGroup
import android.widget.*

class MainActivity : Activity() {
    override fun onResume() { super.onResume(); draw() }

    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        if (result == RESULT_OK && data != null)
            startForegroundService(Intent(this, CaptureService::class.java).putExtra("code", result).putExtra("data", data))
    }

    private fun draw() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 64, 32, 32) }
        root.addView(Button(this).apply {
            text = "打开无障碍设置"
            setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        })
        root.addView(Button(this).apply {
            text = "授权录屏（选整个屏幕）"
            setOnClickListener {
                startActivityForResult(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent(), 1)
            }
        })
        val sel = Icons.selected(this)
        root.addView(TextView(this).apply { text = "点骰子后的额外等待（毫秒，可填 0 或小数）" })
        root.addView(EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(Icons.interval(context).toString())
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(e: Editable) { e.toString().toFloatOrNull()?.let { Icons.setInterval(context, it) } }
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })
        })
        root.addView(TextView(this).apply { text = "目标因子（最多 4 个，全部出现才停，位置不限）" })
        val grid = GridLayout(this).apply { columnCount = (resources.displayMetrics.widthPixels - 64) / 160 }
        for (f in Icons.all(this)) {
            val key = "${f.parentFile!!.name}/${f.name}"
            grid.addView(ImageView(this).apply {
                setImageBitmap(Icons.load(f))
                setPadding(12, 12, 12, 12)
                setBackgroundColor(if (key in sel) Color.rgb(90, 180, 60) else Color.TRANSPARENT)
                setOnClickListener { Icons.toggle(context, key); draw() }
            }, ViewGroup.LayoutParams(160, 160))
        }
        root.addView(grid)
        setContentView(ScrollView(this).apply { addView(root) })
    }
}
