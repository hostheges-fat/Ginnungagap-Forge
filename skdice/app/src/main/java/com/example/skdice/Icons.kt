package com.example.skdice

import android.content.Context
import android.graphics.*
import java.io.File
import kotlin.math.abs

object Icons {
    fun dir(c: Context, slot: Int) = File(c.filesDir, "icons/$slot").apply { mkdirs() }
    fun files(c: Context, slot: Int) = dir(c, slot).listFiles()?.sortedBy { it.name } ?: emptyList()
    fun load(f: File): Bitmap = BitmapFactory.decodeFile(f.path)
    fun same(a: Bitmap, b: Bitmap): Boolean {
        val x = Bitmap.createScaledBitmap(a, 24, 24, true)
        val y = Bitmap.createScaledBitmap(b, 24, 24, true)
        var d = 0
        for (i in 0 until 24) for (j in 0 until 24) {
            val p = x.getPixel(i, j); val q = y.getPixel(i, j)
            d += abs(Color.red(p) - Color.red(q)) + abs(Color.green(p) - Color.green(q)) + abs(Color.blue(p) - Color.blue(q))
        }
        return d / (24 * 24 * 3) < 8
    }
    // 四个格子合并成一个去重列表
    fun all(c: Context): List<File> {
        val kept = mutableListOf<Pair<File, Bitmap>>()
        for (f in (0..3).flatMap { files(c, it) }) {
            val b = load(f)
            if (kept.none { same(it.second, b) }) kept.add(f to b)
        }
        return kept.map { it.first }
    }
    fun interval(c: Context) = c.getSharedPreferences("s", 0).getFloat("ms", 0f)
    fun setInterval(c: Context, v: Float) = c.getSharedPreferences("s", 0).edit().putFloat("ms", v).apply()
    fun selected(c: Context): Set<String> =
        c.getSharedPreferences("s", 0).getStringSet("sel", emptySet())!!.toSet()
    fun toggle(c: Context, key: String) {
        val s = selected(c).toMutableSet()
        if (!s.remove(key) && s.size < 4) s.add(key)
        c.getSharedPreferences("s", 0).edit().putStringSet("sel", s).apply()
    }
}
