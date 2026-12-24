package dev.jev.wechatmood.glass

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GlassIntegrationTest {
    @Test fun mainSceneOwnsTheTopSafeAreaToolbarAndSystemBarsAreTransparent() {
        val main = File("src/main/res/layout/activity_main.xml").readText()
        val root = main.substringAfter("?>").substringBefore(">")
        assertTrue(root.contains("LiquidGlassSceneLayout"))
        assertFalse(root.contains("android:background"))
        assertTrue(main.contains("<dev.jev.wechatmood.glass.LiquidGlassToolbar"))
        assertFalse(main.contains("<com.google.android.material.appbar.MaterialToolbar"))
        assertFalse(main.contains("android:background=\"@color/page_background\""))

        val activity = File("src/main/java/dev/jev/wechatmood/MainActivity.kt").readText()
        assertTrue(activity.contains("WindowCompat.setDecorFitsSystemWindows(window, false)"))
        assertTrue(activity.contains("window.statusBarColor = Color.TRANSPARENT"))
        assertTrue(activity.contains("window.navigationBarColor = Color.TRANSPARENT"))
        assertTrue(activity.contains("isStatusBarContrastEnforced = false"))
        assertTrue(activity.contains("isNavigationBarContrastEnforced = false"))
    }

    @Test fun everyXmlMaterialTextFieldUsesTheSharedGlassContainerAndDropdownTreatment() {
        val layouts = File("src/main/res/layout").walkTopDown().filter { it.extension == "xml" }.toList()
        val contents = layouts.associateWith { it.readText() }
        val all = contents.values.joinToString("\n")
        assertFalse(all.contains("<com.google.android.material.textfield.TextInputLayout"))
        assertTrue(all.contains("<dev.jev.wechatmood.glass.LiquidGlassTextInputLayout"))

        val autocompleteTags = Regex("<com\\.google\\.android\\.material\\.textfield\\.MaterialAutoCompleteTextView\\b[^>]*>")
            .findAll(all).map { it.value }.toList()
        assertTrue(autocompleteTags.isNotEmpty())
        assertTrue(autocompleteTags.all { it.contains("android:popupBackground=\"@drawable/glass_dropdown_popup\"") })
        val dropdown = File("src/main/res/drawable/glass_dropdown_popup.xml").readText()
        assertTrue(dropdown.contains("@color/glass_popup_fill"))
        assertTrue(dropdown.contains("<corners android:radius=\"16dp\""))
        assertTrue(dropdown.contains("<stroke"))
        assertTrue(File("src/main/res/values/styles.xml").readText()
            .contains("name=\"boxBackgroundColor\">@android:color/transparent"))
    }

    @Test fun glassViewsKeepRealSamplingOn31And33WithReadableFallbacksOn28To30() {
        assertTrue(GlassMaterial.supportsBlur(31))
        assertFalse(GlassMaterial.supportsBlur(30))
        assertTrue(GlassMaterial.supportsRefraction(33))
        assertFalse(GlassMaterial.supportsRefraction(32))
        assertTrue(GlassMaterial.TOP_BAR_TINT_ALPHA in 0.5f..0.8f)
        assertTrue(GlassMaterial.SURFACE_TINT_ALPHA in 0.5f..0.8f)
        assertTrue(GlassMaterial.DIALOG_TINT_ALPHA in 0.7f..0.9f)

        val fields = File("src/main/java/dev/jev/wechatmood/glass/LiquidGlassViews.kt").readText()
        assertTrue(fields.contains("class LiquidGlassToolbar"))
        assertTrue(fields.contains("class LiquidGlassTextInputLayout"))
        assertTrue(fields.contains("setBoxBackgroundColor(Color.TRANSPARENT)"))
        assertTrue(fields.contains("GlassMaterial.SURFACE_TINT_ALPHA"))
        assertTrue(fields.contains("background = glass"))
    }

    @Test fun gpuFactoryIsTheOnlyNewGlassBindingAndKeepsTheCpuFactoryAvailable() {
        val views = File("src/main/java/dev/jev/wechatmood/glass/LiquidGlassViews.kt").readText()
        val backdrop = File("src/main/java/dev/jev/wechatmood/glass/GpuGlassBackdrop.kt").readText()
        assertTrue(views.contains("fun gpuBackdrop("))
        assertTrue(views.contains("GpuGlassBackdrop("))
        assertTrue(views.contains("if (android.os.Build.VERSION.SDK_INT < 33) return null"))
        assertTrue(backdrop.contains("MIN_CAPTURE_BLEED_DP = 24f"))
        assertTrue(backdrop.contains("source.draw(recordingCanvas)"))
        assertTrue(backdrop.contains("if (source.isDirty && !settlingTarget)"))
        assertTrue(backdrop.contains("targetTree.addOnPreDrawListener(targetPreDrawListener)"))
        assertFalse(backdrop.contains("targetTree.addOnScrollChangedListener"))
        assertTrue(backdrop.contains("RECORD_THROTTLE_MS = 150L"))
        assertTrue(backdrop.contains("GLASS_GPU_RECORD count="))
        assertTrue(views.contains("fun liveBackdrop("))
    }

    @Test fun appCardsAndMaterialDialogsDoNotFallBackToOpaqueStockComponents() {
        val sources = File("src/main/java").walkTopDown().filter { it.extension == "kt" }.toList()
        val code = sources.associateWith { it.readText() }
        assertFalse(code.values.any { it.contains("MaterialCardView(activity)") || it.contains("MaterialCardView(this)") })
        val dialogBuilder = File("src/main/java/dev/jev/wechatmood/glass/LiquidGlassDialogBuilder.kt")
        assertFalse(code.filterKeys { it != dialogBuilder }.values.any {
            it.contains("import com.google.android.material.dialog.MaterialAlertDialogBuilder")
        })
        val dialogCallSites = code.filterKeys { it.path.replace('\\', '/').contains("/ui/") }.values.joinToString("\n")
        assertTrue(dialogCallSites.contains("LiquidGlassDialogBuilder"))
        val builder = code.getValue(dialogBuilder)
        assertTrue(builder.contains("GlassMaterial.DIALOG_TINT_ALPHA"))
        assertTrue(builder.contains("LiquidGlass.frozenBackdrop"))

        val stockSpinner = Regex("(?<!LiquidGlass)Spinner\\((activity|this)\\)")
        assertFalse(code.values.any { stockSpinner.containsMatchIn(it) })
        val spinner = File("src/main/java/dev/jev/wechatmood/glass/LiquidGlassViews.kt").readText()
        assertTrue(spinner.contains("class LiquidGlassSpinner"))
        assertTrue(spinner.contains("setPopupBackgroundDrawable"))
        assertTrue(spinner.contains("LiquidGlass.bindActivityBackdrop(this, glass)"))
        val hostDialog = File("src/main/java/dev/jev/wechatmood/hook/AppDialog.kt").readText()
        assertTrue(hostDialog.contains("LiquidGlass.surface(view"))
        assertTrue(hostDialog.contains("LiquidGlass.frozenBackdrop(view"))
        assertTrue(hostDialog.contains("AppDialog(context).builder(destructive)"))
        assertTrue(File("src/main/java/dev/jev/wechatmood/hook/ReplyDrawerView.kt").readText()
            .contains("private fun glassInput(view: EditText)"))
    }
}
