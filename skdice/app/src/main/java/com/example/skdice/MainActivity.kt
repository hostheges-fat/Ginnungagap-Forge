package com.example.skdice

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.provider.Settings
import android.widget.*

class MainActivity : Activity() {
    override fun onResume() { super.onResume(); draw() }

    private fun draw() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 64, 32, 32) }
        root.addView(Button(this).apply {
            text = "打开无障碍设置"
            setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        })
        val sel = Icons.selected(this)
        for (slot in 0..3) {
            root.addView(TextView(this).apply { text = "第 ${slot + 1} 格（不选表示任意）" })
            val row = LinearLayout(this)
            for (f in Icons.files(this, slot)) {
                val key = "$slot/${f.name}"
                row.addView(ImageView(this).apply {
                    setImageBitmap(Icons.load(f))
                    setPadding(12, 12, 12, 12)
                    setBackgroundColor(if (key in sel) Color.rgb(90, 180, 60) else Color.TRANSPARENT)
                    setOnClickListener { Icons.toggle(context, key); draw() }
                }, 160, 160)
            }
            root.addView(HorizontalScrollView(this).apply { addView(row) })
        }
        setContentView(ScrollView(this).apply { addView(root) })
    }
}
