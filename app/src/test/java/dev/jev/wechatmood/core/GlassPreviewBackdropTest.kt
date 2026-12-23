package dev.jev.wechatmood.core

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GlassPreviewBackdropTest {
    @Test fun chatCaptureSizeIsProportionalAndNeverExceeds720PixelsWide() {
        assertEquals(GlassPreviewBackdrop.CaptureSize(720, 1584), GlassPreviewBackdrop.captureSize(1440, 3168))
        assertEquals(GlassPreviewBackdrop.CaptureSize(720, 405), GlassPreviewBackdrop.captureSize(1920, 1080))
        assertEquals(GlassPreviewBackdrop.CaptureSize(320, 600), GlassPreviewBackdrop.captureSize(320, 600))
        assertNull(GlassPreviewBackdrop.captureSize(0, 600))
        assertNull(GlassPreviewBackdrop.captureSize(320, -1))
    }

    @Test fun uploadPayloadRequiresBoundedJpegAndCarriesCaptureMetadata() {
        val jpeg = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0x12, 0xff.toByte(), 0xd9.toByte())
        val payload = GlassPreviewBackdropPayload(jpeg, 1_800_000_000_000L, 720, 1584)
        assertTrue(payload.isValid())
        assertTrue(GlassPreviewBackdropPayload(byteArrayOf(1, 2, 3, 4), payload.at, 720, 1584).isValid().not())
        assertFalse(GlassPreviewBackdropPayload(ByteArray(GlassPreviewBackdrop.MAX_JPEG_BYTES + 1),
            payload.at, 720, 1584).isValid())
        assertFalse(GlassPreviewBackdropPayload(jpeg, payload.at, 721, 1584).isValid())
        assertFalse(GlassPreviewBackdropPayload(jpeg, 0L, 720, 1584).isValid())

        val source = File("src/main/java/dev/jev/wechatmood/core/GlassPreviewBackdrop.kt").readText()
        for (field in listOf("putByteArray(GlassPreviewBackdrop.KEY_JPEG, jpeg)",
            "putLong(GlassPreviewBackdrop.KEY_AT, at)", "putInt(GlassPreviewBackdrop.KEY_WIDTH, width)",
            "putInt(GlassPreviewBackdrop.KEY_HEIGHT, height)")) assertTrue(source.contains(field))
    }

    @Test fun providerAndAppPreviewShareThePersistedImageAndCaptureTimestamp() {
        val provider = File("src/main/java/dev/jev/wechatmood/core/SettingsProvider.kt").readText()
        val preview = File("src/main/java/dev/jev/wechatmood/glass/GlassMaterialPreviewView.kt").readText()
        assertTrue(provider.contains("File(context.filesDir, GlassPreviewBackdrop.FILE_NAME)"))
        assertTrue(provider.contains("GlassPreviewBackdrop.METADATA_PREFS"))
        assertTrue(provider.contains("putLong(GlassPreviewBackdrop.KEY_AT, payload.at)"))
        assertTrue(preview.contains("File(context.filesDir, GlassPreviewBackdrop.FILE_NAME)"))
        assertTrue(preview.contains("微信聊天背景 · \$time"))
        assertTrue(preview.contains("onDetachedFromWindow"))
        assertTrue(preview.contains("recycle()"))
    }
}
