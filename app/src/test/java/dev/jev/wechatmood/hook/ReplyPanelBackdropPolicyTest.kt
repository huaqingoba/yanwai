package dev.jev.wechatmood.hook

import dev.jev.wechatmood.core.PanelBlur
import dev.jev.wechatmood.core.PanelStyleSettings
import org.junit.Assert.*
import org.junit.Test

class ReplyPanelBackdropPolicyTest {
    @Test fun tintUsesTheFullTransparencyRangeWithoutAnOpacityFloor() {
        for ((transparency, alpha) in listOf(0 to 1f, 20 to .8f, 33 to .67f, 100 to 0f)) {
            for (blur in listOf(0, 30, 88, 100)) {
                assertEquals(alpha, ReplyPanelBackdropPolicy.tintAlpha(PanelStyleSettings(transparency, blur)), 0f)
            }
        }
        assertEquals(1f, ReplyPanelBackdropPolicy.tintAlpha(PanelStyleSettings(-1)), 0f)
        assertEquals(0f, ReplyPanelBackdropPolicy.tintAlpha(PanelStyleSettings(101)), 0f)
    }

    @Test fun blurSigmaMatchesThePreviewAtZeroEightyEightAndFullStrength() {
        val density = 3.42f
        for ((blur, sigma) in listOf(0 to 0f, 88 to 36.1152f, 100 to 41.04f)) {
            val style = PanelStyleSettings(33, blur)
            assertEquals(sigma, ReplyPanelBackdropPolicy.blurSigmaPx(style, density), .00001f)
            assertEquals(style.blurSigmaDp * density, ReplyPanelBackdropPolicy.blurSigmaPx(style, density), 0f)
        }
    }

    @Test fun capturePreservesAspectRatioAndBoundsBothPortraitAndLandscapeEdges() {
        assertEquals(327 to 720, ReplyPanelBackdropPolicy.captureSize(1440, 3168))
        assertEquals(720 to 327, ReplyPanelBackdropPolicy.captureSize(3168, 1440))
        for ((w, h) in listOf(1440 to 3168, 3168 to 1440, 1080 to 2400, 721 to 721,
            10000 to 9001, Int.MAX_VALUE to 1440, 1440 to Int.MAX_VALUE)) {
            val (cw, ch) = ReplyPanelBackdropPolicy.captureSize(w, h)
            assertTrue(cw in 1..ReplyPanelBackdropPolicy.BACKDROP_MAX_EDGE)
            assertTrue(ch in 1..ReplyPanelBackdropPolicy.BACKDROP_MAX_EDGE)
            assertEquals(ReplyPanelBackdropPolicy.BACKDROP_MAX_EDGE, maxOf(cw, ch))
            val scale = ReplyPanelBackdropPolicy.BACKDROP_MAX_EDGE.toDouble() / maxOf(w, h)
            assertEquals(w * scale, cw.toDouble(), 1.0)
            assertEquals(h * scale, ch.toDouble(), 1.0)
        }
    }

    @Test fun captureDoesNotEnlargeSmallDecorAndDefersZeroSizedLayouts() {
        assertEquals(360 to 640, ReplyPanelBackdropPolicy.captureSize(360, 640))
        assertEquals(1 to 1, ReplyPanelBackdropPolicy.captureSize(1, 1))
        for ((w, h) in listOf(0 to 3168, 1440 to 0, -1 to 10)) {
            assertEquals(0 to 0, ReplyPanelBackdropPolicy.captureSize(w, h))
        }
    }

    @Test fun bottomAlignedPanelUsesAPositiveCropOffsetAtEveryDrawerHeight() {
        val scale = 720f / 3168f
        for (height in listOf(1297, 1480, 2857)) {
            val panelTop = 3168 - height
            val offset = ReplyPanelBackdropPolicy.offsetForPanel(0 to 0, 0 to panelTop, scale)
            assertEquals(0f, offset.first, 0f)
            assertTrue(offset.second > 0f)
            assertEquals(panelTop.toFloat(), offset.second / scale, .001f)
            // Texture bottom maps to the panel bottom, not to the start of the screen.
            assertEquals(height.toFloat(), 720f / scale - offset.second / scale, .001f)
        }
    }

    @Test fun offsetsAccountForStatusBarsSplitScreenAndIndependentRoundedTextureScales() {
        val scaleX = 327f / 1440f
        val scaleY = 720f / 3074f
        val offset = ReplyPanelBackdropPolicy.offsetForPanel(80 to 94, 120 to 1688, scaleX, scaleY)
        assertEquals(40f * scaleX, offset.first, .0001f)
        assertEquals(1594f * scaleY, offset.second, .0001f)
        assertEquals(40f, offset.first / scaleX, .0001f)
        assertEquals(1594f, offset.second / scaleY, .001f)
        val moved = ReplyPanelBackdropPolicy.offsetForPanel(100 to 114, 140 to 1708, scaleX, scaleY)
        assertEquals(offset, moved)
    }

    @Test fun zeroBlurPreservesPixelsWhileFullBlurSoftensOnlyThePreparedTexture() {
        val pixels = IntArray(9 * 9) { index -> if (index % 9 < 4) 0xFF243E32.toInt() else 0xFFF0E1CD.toInt() }
        val before = pixels.copyOf()
        fun blurred(blur: Int): IntArray {
            val sigma = ReplyPanelBackdropPolicy.blurSigmaPx(PanelStyleSettings(100, blur), 3.42f)
            return PanelBlur.boxBlur(pixels, 9, 9, PanelBlur.radius(sigma, 720f / 3168f))
        }
        assertArrayEquals(pixels, blurred(0))
        assertFalse(pixels.contentEquals(blurred(100)))
        assertArrayEquals(before, pixels)
    }

    @Test fun emptyAndAllBlackFramesAreRetriedButVisibleContentIsAccepted() {
        assertFalse(ReplyPanelBackdropPolicy.hasUsableContent(intArrayOf()))
        assertFalse(ReplyPanelBackdropPolicy.hasUsableContent(intArrayOf(0, 0x00FFFFFF, 0xFF000000.toInt())))
        assertTrue(ReplyPanelBackdropPolicy.hasUsableContent(intArrayOf(0, 0xFF010000.toInt())))
        assertTrue(ReplyPanelBackdropPolicy.hasUsableContent(intArrayOf(0xFFFFFFFF.toInt())))
        assertEquals(2, ReplyPanelBackdropPolicy.CAPTURE_RETRIES)
    }
}
