package dev.jev.wechatmood.core

import android.os.Bundle
import kotlin.math.roundToInt

internal object GlassPreviewBackdrop {
    const val FILE_NAME = "glass_preview_bg.jpg"
    const val TEMP_FILE_NAME = "glass_preview_bg.jpg.tmp"
    const val METADATA_PREFS = "glass_preview_bg_meta"
    const val KEY_AT = "at"
    const val KEY_WIDTH = "w"
    const val KEY_HEIGHT = "h"
    const val KEY_JPEG = "jpeg"
    const val MAX_WIDTH = 720
    const val MAX_JPEG_BYTES = 900 * 1024

    data class CaptureSize(val width: Int, val height: Int)

    fun captureSize(width: Int, height: Int): CaptureSize? {
        if (width <= 0 || height <= 0) return null
        val scale = minOf(1f, MAX_WIDTH / width.toFloat())
        return CaptureSize(
            (width * scale).roundToInt().coerceIn(1, MAX_WIDTH),
            (height * scale).roundToInt().coerceAtLeast(1),
        )
    }
}

internal data class GlassPreviewBackdropPayload(
    val jpeg: ByteArray,
    val at: Long,
    val width: Int,
    val height: Int,
) {
    fun isValid(): Boolean = jpeg.size in 4..GlassPreviewBackdrop.MAX_JPEG_BYTES &&
        (jpeg[0].toInt() and 0xff) == 0xff && (jpeg[1].toInt() and 0xff) == 0xd8 &&
        (jpeg[jpeg.lastIndex - 1].toInt() and 0xff) == 0xff && (jpeg.last().toInt() and 0xff) == 0xd9 &&
        at > 0 && width in 1..GlassPreviewBackdrop.MAX_WIDTH && height > 0

    fun toBundle(): Bundle = Bundle().apply {
        putByteArray(GlassPreviewBackdrop.KEY_JPEG, jpeg)
        putLong(GlassPreviewBackdrop.KEY_AT, at)
        putInt(GlassPreviewBackdrop.KEY_WIDTH, width)
        putInt(GlassPreviewBackdrop.KEY_HEIGHT, height)
    }
}
