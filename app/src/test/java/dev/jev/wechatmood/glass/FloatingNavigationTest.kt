package dev.jev.wechatmood.glass

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FloatingNavigationTest {
    @Test fun capsuleInsetsAndScrollClearanceScaleWithDensity() {
        assertEquals(16, FloatingNavigationGeometry.bottomMarginPx(1f, 0))
        assertEquals(40, FloatingNavigationGeometry.bottomMarginPx(1f, 24))
        assertEquals(120, FloatingNavigationGeometry.bottomMarginPx(3f, 72))
        assertEquals(108, FloatingNavigationGeometry.contentBottomPaddingPx(1f, 0))
        assertEquals(132, FloatingNavigationGeometry.contentBottomPaddingPx(1f, 24))
        assertEquals(348, FloatingNavigationGeometry.contentBottomPaddingPx(3f, 24))
        assertEquals(48, FloatingNavigationGeometry.pageBottomPaddingPx(1f, 24))
        assertEquals(16, FloatingNavigationGeometry.bottomMarginPx(1f, -24))
    }

    @Test fun selectedIndicatorMotionEasesAndClampsSelectionProgress() {
        assertEquals(2f, NavigationIndicatorMotion.interpolate(2f, 4f, 0f), 0f)
        assertEquals(3f, NavigationIndicatorMotion.interpolate(2f, 4f, .5f), 0f)
        assertEquals(4f, NavigationIndicatorMotion.interpolate(2f, 4f, 1f), 0f)
        assertEquals(2f, NavigationIndicatorMotion.interpolate(2f, 4f, -1f), 0f)
        assertEquals(4f, NavigationIndicatorMotion.interpolate(2f, 4f, 2f), 0f)
        assertEquals(220L, NavigationIndicatorMotion.DURATION_MS)
        assertEquals(58f, NavigationIndicatorMotion.WIDTH_DP, 0f)
        assertEquals(34f, NavigationIndicatorMotion.HEIGHT_DP, 0f)
    }

    @Test fun mainNavigationKeepsOnlyTheFiveRootTabsAndFloatsAtAnyMaterialOpacity() {
        val layout = File("src/main/res/layout/activity_main.xml").readText()
        val navigation = Regex("<dev\\.jev\\.wechatmood\\.glass\\.LiquidGlassBottomNavigationView\\b[^>]*>")
            .find(layout)?.value
        assertNotNull(navigation)
        assertTrue(navigation!!.contains("android:id=\"@+id/navigation\""))
        assertTrue(navigation.contains("android:layout_height=\"72dp\""))
        assertTrue(navigation.contains("android:layout_marginStart=\"16dp\""))
        assertTrue(navigation.contains("android:layout_marginEnd=\"16dp\""))
        assertTrue(navigation.contains("android:layout_marginBottom=\"16dp\""))
        assertTrue(navigation.contains("@menu/settings_navigation"))
        assertTrue(layout.contains("android:paddingBottom=\"108dp\""))

        val activity = File("src/main/java/dev/jev/wechatmood/MainActivity.kt").readText()
        assertTrue(activity.contains("binding.navigation.updateSystemBottomInset(bars.bottom)"))
        assertTrue(activity.contains("geometry.contentBottomPaddingPx"))
        assertTrue(activity.contains("geometry.pageBottomPaddingPx"))
        assertTrue(activity.contains("MainPageNavigationPolicy.isPrimaryTab(id, setOf("))
        assertTrue(activity.contains("binding.navigation.visibility = if (primaryTab) View.VISIBLE else View.GONE"))
        assertTrue(activity.contains("binding.toolbar.navigationIcon = if (primaryTab) null else"))
        assertTrue(activity.contains("backToHome.isEnabled = id != R.id.tabHome"))
        assertTrue(activity.contains("binding.toolbar.setNavigationOnClickListener { backToHome.handleOnBackPressed() }"))
        assertTrue(activity.contains("binding.navigation.setMaterial(value)"))
        val primary = setOf(1, 2, 3, 4, 5)
        primary.forEach { assertTrue(dev.jev.wechatmood.MainPageNavigationPolicy.isPrimaryTab(it, primary)) }
        for (child in listOf(6, 7, 100, -1))
            assertFalse(dev.jev.wechatmood.MainPageNavigationPolicy.isPrimaryTab(child, primary))
        assertEquals(.62f, FloatingNavigationGeometry.tintAlpha(.92f, 0), 0f)
        assertEquals(.62f, FloatingNavigationGeometry.tintAlpha(.68f, 19), 0f)
        assertEquals(.62f, FloatingNavigationGeometry.tintAlpha(.40f, 100), 0f)
        assertEquals(1f, FloatingNavigationGeometry.tintAlpha(.40f, 250), 0f)
        assertEquals(1f, FloatingNavigationGeometry.tintAlpha(.92f, 200), 0f)

        val views = File("src/main/java/dev/jev/wechatmood/glass/LiquidGlassViews.kt").readText()
        assertTrue(views.contains("liquidLens = true"))
        assertTrue(views.contains("tintAlpha = .40f, liquidLens = true"))
        assertTrue(views.contains("minimumTintAlpha = FloatingNavigationGeometry.MIN_TINT_ALPHA"))
        assertTrue(views.contains("excludeTarget = true"))
        assertTrue(views.contains("LiquidGlass.liveBackdrop(this, it, glass, intervalMs = 120L)"))
        assertTrue(views.contains("setItemActiveIndicatorEnabled(false)"))
        assertTrue(views.contains("animateIndicatorTo(item.itemId)"))
        assertTrue(views.contains("glass::currentMaterial"))
        assertTrue(views.contains("minimumTintAlpha = FloatingNavigationGeometry.MIN_TINT_ALPHA"))
        assertTrue(views.contains("translationZ = density * 3f"))

        val gpu = File("src/main/java/dev/jev/wechatmood/glass/GpuGlassBackdrop.kt").readText()
        assertTrue(gpu.contains("withTargetExcluded(source, target)"))
        assertTrue(gpu.contains("target.alpha = 0f"))
        val cpu = File("src/main/java/dev/jev/wechatmood/glass/LiveGlassBackdropBinding.kt").readText()
        assertTrue(cpu.contains("addOnScrollChangedListener(scrollListener)"))
        assertFalse(File("src/main/java").walkTopDown().filter { it.isFile && it.extension == "kt" }
            .any { it.readText().contains("FLAG_BLUR_BEHIND") })
    }
}
