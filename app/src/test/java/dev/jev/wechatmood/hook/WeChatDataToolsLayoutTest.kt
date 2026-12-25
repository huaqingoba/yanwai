package dev.jev.wechatmood.hook

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WeChatDataToolsLayoutTest {
    @Test fun scrollRootHasExactlyOneDirectChildContainingNavigationAndContent() {
        val source = File("src/main/java/dev/jev/wechatmood/hook/WeChatDataToolsView.kt").readText()
        val initialization = source.substringAfter("    init {").substringBefore("    private fun input(")

        assertEquals(1, Regex("\\broot\\.addView\\(").findAll(source).count())
        assertTrue(initialization.contains("val outer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }"))
        assertTrue(initialization.contains("outer.addView(navigation)"))
        assertTrue(initialization.contains("outer.addView(container)"))
        assertTrue(initialization.contains("root.addView(outer)"))
    }

    @Test fun replyDrawerRendersAnAlignedRoundedCpuBackdropWithTintOnly() {
        val drawer = File("src/main/java/dev/jev/wechatmood/hook/ReplyDrawerView.kt").readText()
        val backdrop = File("src/main/java/dev/jev/wechatmood/hook/ReplyPanelBackdrop.kt").readText()
        assertTrue(drawer.contains("ReplyPanelBackdropDrawable(theme.dialogSurface,"))
        assertTrue(drawer.contains("window.setBackgroundDrawable(panelBlurMask())"))
        assertTrue(drawer.contains("window.setClipToOutline(true)"))
        assertTrue(drawer.contains("clipToOutline = true"))
        assertTrue(drawer.contains("background = panelBackdropDrawable"))
        assertFalse(drawer.contains("windowBlurRadiusPx"))
        assertFalse(drawer.contains("window.setBackgroundBlurRadius(radius)"))
        assertFalse(drawer.contains("window.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)"))
        val draw = backdrop.substringAfter("override fun draw(canvas: Canvas)").substringBefore("override fun getOutline")
        assertTrue(draw.indexOf("canvas.clipPath(clip)") < draw.indexOf("canvas.drawBitmap(image"))
        assertTrue(draw.indexOf("canvas.drawBitmap(image") < draw.indexOf("paint.color = dialogSurface"))
        assertFalse(draw.contains("Paint.Style.STROKE"))
        assertFalse(draw.contains("borderColor"))
        assertTrue(draw.contains("offsetForPanel(decorOrigin, panelOrigin, scaleX, scaleY)"))
        assertTrue(backdrop.contains("Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG"))
        assertTrue(backdrop.contains("FrostedAnalysisView.withCaptureExcluded { rootDecor.draw(canvas) }"))
        assertTrue(backdrop.contains("PanelBlur.boxBlur("))
        assertTrue(backdrop.contains("panel.postOnAnimation(captureFrame)"))
        assertTrue(backdrop.contains("isDaemon = true"))
        assertTrue(backdrop.contains("worker?.shutdown()"))
    }
}
