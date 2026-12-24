package dev.jev.wechatmood.hook

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WeChatTabBarGlassWiringTest {
    private val hook = File("src/main/java/dev/jev/wechatmood/hook/WeChatTabBarGlassHooks.kt").readText()
    private val view = File("src/main/java/dev/jev/wechatmood/glass/WeChatTabBarGlassView.kt").readText()

    @Test fun hookLocatesTheVerifiedLauncherTabAndPagerAndUsesRateLimitedLogs() {
        assertTrue(hook.contains("com.tencent.mm.ui.LauncherUI"))
        assertTrue(hook.contains("com.tencent.mm.ui.LauncherUIBottomTabView"))
        assertTrue(hook.contains("com.tencent.mm.ui.base.CustomViewPager"))
        assertTrue(hook.contains("setTo"))
        assertTrue(hook.contains("getCurIdx"))
        assertTrue(hook.contains("WECHAT_TABBAR_GLASS"))
        assertTrue(hook.contains("LOG_INTERVAL_MS = 10_000L"))
    }

    @Test fun disabledAndDetachedPathsRestoreOriginalAppearanceWithoutTouchHooks() {
        val disabled = hook.indexOf("if (!ModulePrefs.wechatTabBarGlassEnabled)")
        val attach = hook.indexOf("attach(bar, source, forceCpu)")
        assertTrue(disabled >= 0 && attach > disabled)
        assertTrue(hook.contains("bar.background = state.background"))
        assertTrue(hook.contains("bar.backgroundTintList = state.backgroundTint"))
        assertTrue(hook.contains("bar.elevation = state.elevation"))
        assertTrue(hook.contains("row.background = state.rowBackground"))
        assertTrue(view.contains("override fun onDetachedFromWindow()"))
        assertTrue(view.contains("releaseBackend()"))
        assertFalse(hook.contains("FLAG_BLUR_BEHIND"))
        assertFalse(hook.contains("setBackgroundBlurRadius"))
        assertFalse(view.contains("FLAG_BLUR_BEHIND"))
        assertFalse(view.contains("setBackgroundBlurRadius"))
    }

    @Test fun glassUsesTheSiblingBackdropGpuWithCpuFallbackAndDrawsBelowNativeTabs() {
        assertTrue(hook.contains("val forceCpu = isDescendant(bar, source)"))
        assertTrue(hook.contains("pager-source-contains-target-cpu-fallback"))
        assertTrue(hook.contains("bar.addView(overlay, 0,"))
        assertTrue(view.contains("LiquidGlass.surface(this, radiusDp = WeChatTabBarGlassGeometry.CORNER_RADIUS_DP"))
        assertTrue(view.contains("LiquidGlass.gpuBackdrop(target = this, source = content"))
        assertTrue(view.contains("LiquidGlass.liveBackdrop(this, it, glass, intervalMs = 800L)"))
        assertTrue(view.contains("WeChatTabBarGlassGeometry.INDICATOR_DURATION_MS"))
    }
}
