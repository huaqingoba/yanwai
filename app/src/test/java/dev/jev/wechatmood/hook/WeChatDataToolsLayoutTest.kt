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

    @Test fun replyDrawerUsesTransparentRoundedOutlineAndWindowBlurWithoutBackdropCapture() {
        val drawer = File("src/main/java/dev/jev/wechatmood/hook/ReplyDrawerView.kt").readText()
        assertTrue(drawer.contains("GradientDrawable()"))
        assertTrue(drawer.contains("PanelStyleSettings.BLUR_MAX_WINDOW_DP"))
        assertTrue(drawer.contains("value.windowBlurRadiusPx(density, maximum)"))
        assertTrue(drawer.contains("isCrossWindowBlurEnabled"))
        assertTrue(drawer.contains("PANEL_BLUR_FAILED"))
        assertTrue(drawer.contains("PANEL_BLUR_APPLY"))
        assertTrue(drawer.contains("backgroundSet="))
        assertTrue(drawer.contains("getBlurBehindRadius()"))
        assertTrue(drawer.contains("attributes.setBlurBehindRadius(0)"))
        assertTrue(drawer.contains("FLAG_BLUR_BEHIND.inv()"))
        assertFalse(drawer.contains("attributes.setBlurBehindRadius(radius)"))
        assertFalse(drawer.contains("window.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)"))
        assertTrue(drawer.contains("window.setBackgroundBlurRadius(radius)"))
        assertTrue(drawer.contains("window.setBackgroundDrawable(panelBlurMask())"))
        assertTrue(drawer.contains("window.setClipToOutline(true)"))
        assertTrue(drawer.contains("blurScope=rounded-window-background"))
        val outline = drawer.substringAfter("private fun panelBackground() = GradientDrawable().apply {")
            .substringBefore("    val windowContent")
        assertTrue(outline.contains("cornerRadius = dp(24).toFloat()"))
        assertTrue(outline.contains("setColor(Color.TRANSPARENT)"))
        assertTrue(outline.contains("setStroke(dp(1), theme.border)"))
        assertFalse(outline.contains("theme.dialogSurface"))
        assertFalse(outline.contains("surfaceAlpha"))
        assertTrue(drawer.contains("background = panelBackground()"))
        assertFalse(drawer.contains("recordSource"))
        assertFalse(drawer.contains("PixelCopy"))
    }
}
