package dev.jev.wechatmood.hook

import java.io.File
import org.junit.Assert.assertEquals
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

    @Test fun replyDrawerUsesLocalWashAndLogsBackdropEvidence() {
        val drawer = File("src/main/java/dev/jev/wechatmood/hook/ReplyDrawerView.kt").readText()
        val drawable = File("src/main/java/dev/jev/wechatmood/glass/LiquidGlassDrawable.kt").readText()
        val gpu = File("src/main/java/dev/jev/wechatmood/glass/GpuGlassBackdrop.kt").readText()

        assertEquals(.60f, REPLY_DRAWER_WASH_ALPHA, 0f)
        assertEquals(.80f, REPLY_DRAWER_MIN_HIGHLIGHT_ALPHA, 0f)
        assertTrue(drawer.contains("minimumHighlightAlpha = REPLY_DRAWER_MIN_HIGHLIGHT_ALPHA"))
        assertTrue(drawer.contains("washAlphaOverride = REPLY_DRAWER_WASH_ALPHA"))
        assertTrue(drawer.contains("source = activity.window.decorView"))
        assertTrue(drawer.contains("GLASS_DIALOG"))
        assertTrue(drawable.contains("logDrawDiagnostics(gpuDrawn, visibleWashAlpha)"))
        assertTrue(drawable.contains("DRAW_DIAGNOSTIC_INTERVAL_MS = 10_000L"))
        assertTrue(gpu.contains("sourceDiagnostic()"))
        assertTrue(gpu.contains("describeSource(source)"))
    }
}
