package com.example.skdice

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.*
import android.hardware.display.DisplayManager
import android.media.ImageReader
import android.media.projection.*
import android.os.*
import android.view.WindowManager

class CaptureService : Service() {
    companion object {
        var active = false
        var onFrame: ((Bitmap) -> Unit)? = null
    }
    private var projection: MediaProjection? = null
    private var buffer: Bitmap? = null

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, flags: Int, startId: Int): Int {
        val data = i?.getParcelableExtra<Intent>("data") ?: return START_NOT_STICKY
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("c", "录屏", NotificationManager.IMPORTANCE_LOW))
        startForeground(1, Notification.Builder(this, "c").setContentTitle("因子骰子正在取帧")
            .setSmallIcon(android.R.drawable.ic_menu_view).build(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        projection?.stop()
        val pr = getSystemService(MediaProjectionManager::class.java)
            .getMediaProjection(i.getIntExtra("code", 0), data) ?: return START_NOT_STICKY
        val main = Handler(Looper.getMainLooper())
        val b = getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        val w = maxOf(b.width(), b.height())   // 按横屏建，游戏是横屏
        val h = minOf(b.width(), b.height())
        val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
        reader.setOnImageAvailableListener({ r ->
            val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            val use = onFrame
            if (use == null) { img.close(); return@setOnImageAvailableListener }
            val plane = img.planes[0]
            val full = plane.rowStride / plane.pixelStride
            val bmp = buffer?.takeIf { it.width == full }
                ?: Bitmap.createBitmap(full, h, Bitmap.Config.ARGB_8888).also { buffer = it }
            bmp.copyPixelsFromBuffer(plane.buffer)
            img.close()
            use(if (full == w) bmp else Bitmap.createBitmap(bmp, 0, 0, w, h))
        }, main)
        pr.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { if (projection === pr) active = false; reader.close() }
        }, main)
        pr.createVirtualDisplay("dice", w, h, resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.surface, null, null)
        projection = pr
        active = true
        return START_NOT_STICKY
    }

    override fun onDestroy() { projection?.stop(); active = false }
}
