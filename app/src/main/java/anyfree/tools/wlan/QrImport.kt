package anyfree.tools.wlan

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.InvertedLuminanceSource
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer

/**
 * 二维码图片导入：从相册选一张 WireGuard 配置二维码图，解出原文直接导入。
 * 解出的原文含私钥：只走导入落私有目录，不显示、不记日志。
 * 相机扫码以后再说，选图不用相机权限，截图保存的二维码也能用。
 */
object QrImport {

    /** 读图并解码；读不了或图里没有二维码返回 null。大图先降采样防爆内存。 */
    fun decodeImage(context: Context, uri: Uri): String? {
        val bitmap = runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, bounds)
            }
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 2048) sample *= 2
            val options = BitmapFactory.Options().apply { inSampleSize = sample }
            context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, options)
            }
        }.getOrNull() ?: return null
        return try {
            decodeBitmap(bitmap)
        } finally {
            bitmap.recycle()
        }
    }

    fun decodeBitmap(bitmap: Bitmap): String? {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        return decodePixels(bitmap.width, bitmap.height, pixels)
    }

    /** 纯像素解码，可单测。正常和反色各试一次，深色模式截图也能认。 */
    fun decodePixels(width: Int, height: Int, pixels: IntArray): String? {
        if (width <= 0 || height <= 0 || pixels.size < width * height) return null
        val source = RGBLuminanceSource(width, height, pixels)
        val hints = mapOf(
            DecodeHintType.TRY_HARDER to true,
            DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE)
        )
        for (candidate in listOf(source, InvertedLuminanceSource(source))) {
            val text = runCatching {
                MultiFormatReader().decode(
                    BinaryBitmap(HybridBinarizer(candidate)), hints
                ).text
            }.getOrNull()
            if (!text.isNullOrBlank()) return text
        }
        return null
    }
}
