package com.pod.app.feature.profile

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import kotlin.math.roundToInt
import java.io.ByteArrayOutputStream
import java.util.Base64

/** Android 位图裁剪/编码：圆形取景最终输出方形 JPEG data URL（显示时圆形裁切）。 */
object AvatarImageCodec {
    const val OUTPUT_SIZE: Int = 128
    const val INITIAL_QUALITY: Int = 85
    private val qualities = intArrayOf(85, 80, 70, 60, 50, 40, 30, 20, 10)

    /** 读取相册选择结果；失败返回 null（由页面显示 notice，不崩溃）。 */
    fun decodePicked(resolver: ContentResolver, uri: Uri): Bitmap? =
        try {
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
        } catch (_: RuntimeException) {
            null
        }

    /**
     * 把 [source] 的 [crop] 源坐标方块画到 128×128，先按旧 Web 头像的 JPEG q=0.85；
     * 超出 65535 字节时逐级降质，仍超限/失败返回 null（不保存坏数据）。
     */
    fun encodeJpegDataUrl(source: Bitmap, crop: AvatarCropRect): String? {
        if (source.isRecycled || crop.size <= 0f) return null
        val width = source.width
        val height = source.height
        if (width <= 0 || height <= 0) return null
        val left = crop.left.coerceIn(0f, width.toFloat())
        val top = crop.top.coerceIn(0f, height.toFloat())
        val right = (crop.left + crop.size).coerceIn(left, width.toFloat())
        val bottom = (crop.top + crop.size).coerceIn(top, height.toFloat())
        if (right <= left || bottom <= top) return null
        val output = try {
            Bitmap.createBitmap(OUTPUT_SIZE, OUTPUT_SIZE, Bitmap.Config.ARGB_8888)
        } catch (_: RuntimeException) {
            return null
        }
        return try {
            val canvas = Canvas(output)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
            canvas.drawBitmap(
                source,
                Rect(left.roundToInt(), top.roundToInt(), right.roundToInt(), bottom.roundToInt()),
                RectF(0f, 0f, OUTPUT_SIZE.toFloat(), OUTPUT_SIZE.toFloat()),
                paint,
            )
            for (quality in qualities) {
                val bytes = ByteArrayOutputStream()
                val compressed = output.compress(Bitmap.CompressFormat.JPEG, quality, bytes)
                if (!compressed) continue
                val encoded = Base64.getEncoder().encodeToString(bytes.toByteArray())
                val dataUrl = AvatarDataUrl.JPEG_PREFIX + encoded
                if (dataUrl.toByteArray(Charsets.UTF_8).size <= AvatarDataUrl.MAX_BYTES) return dataUrl
            }
            null
        } catch (_: RuntimeException) {
            null
        } finally {
            output.recycle()
        }
    }
}
