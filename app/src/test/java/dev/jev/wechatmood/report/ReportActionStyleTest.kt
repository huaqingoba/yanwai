package dev.jev.wechatmood.report

import android.content.res.Configuration
import dev.jev.wechatmood.hook.ReplyPalette
import dev.jev.wechatmood.support.PresentationContrast
import dev.jev.wechatmood.support.SettingsResources
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class ReportActionStyleTest {
    private val page = SettingsResources("report_page", includeHidden = true)

    @Test fun reportActionsUseTheSameMaterialControlsAndDimensionsAsSettings() {
        val settings = SettingsResources("reply_settings")
        for (id in listOf("back", "skin", "fullscreen", "save")) {
            val action = page.node(id)
            val reference = settings.node(if (id == "save") "testReply" else "saveReply")
            assertEquals("com.google.android.material.button.MaterialButton", action.type)
            assertEquals(reference.type, action.type)
            for (attribute in listOf("style", "android:layout_height", "android:minHeight", "cornerRadius",
                "android:textSize", "android:textAllCaps")) {
                assertEquals("$id/$attribute", reference.attributes[attribute], action.attributes[attribute])
            }
            assertEquals("14sp", action.attributes["android:textSize"])
            assertEquals("14dp", action.attributes["cornerRadius"])
            assertTrue(action.minimumHeight >= 48)
            assertEquals("wrap_content", action.attributes["android:layout_width"])
        }
    }

    @Test fun saveIsTheOnlyFilledPrimaryActionAndSecondaryActionsShareSpacing() {
        val actions = page.nodes.filter { it.type.endsWith("MaterialButton") }
        assertEquals(listOf("back", "skin", "fullscreen", "save"), actions.map { it.id })
        assertEquals(listOf("‹ 返回", "样式", "全屏", "保存到下载"), actions.map { it.label })
        assertEquals(listOf("save"), actions.filter { it.attributes["style"] == "@style/Yanwai.Button" }.map { it.id })
        for (action in actions) {
            assertEquals(if (action.id == "save") "@style/Yanwai.Button" else "@style/Yanwai.Button.Text",
                action.attributes["style"])
            for (attribute in listOf("android:background", "android:backgroundTint", "android:textColor")) {
                assertFalse("$attribute must come from the Material style", action.attributes.containsKey(attribute))
            }
            if (action.id != "back") assertEquals("6dp", action.attributes["android:layout_marginStart"])
        }
        assertEquals("52dp", page.node("save").attributes["android:minHeight"])
    }

    @Test fun drawerDetailUsesSharedActionTypographyPaddingAndPrimarySemantics() {
        val dialog = source("report/ReportHistoryDialog.kt")
        val helper = dialog.substringAfter("private fun detailAction(").substringBefore("private fun addFailureHeading()")
        assertTrue(helper.contains("primary: Boolean = false"))
        assertTrue(helper.contains("theme.action(label, primary = primary, onClick = click)"))
        for (assignment in listOf("textSize =", "setPadding(", "minHeight =", "setTextColor(", "background =", "quiet =")) {
            assertFalse("Detail actions must inherit $assignment from theme.action", helper.contains(assignment))
        }
        assertEquals(1, Regex("primary = true").findAll(dialog).count())
        assertTrue(dialog.contains("detailAction(\"保存到下载\", primary = true)"))
        val heading = dialog.substringAfter("val heading = LinearLayout(activity)").substringBefore("detailToolbar = heading")
        for (id in listOf("skin", "fullscreen", "save")) {
            assertTrue(heading.contains("addView($id, LinearLayout.LayoutParams(-2, -2).apply { marginStart = theme.dp(6) })"))
        }
        val action = source("hook/ReplyTheme.kt").substringAfter("fun action(")
        assertTrue(action.contains("textSize = 14f"))
        assertTrue(action.contains("minHeight = dp(48)"))
        assertTrue(action.contains("setPadding(dp(12), dp(6), dp(12), dp(6))"))
    }

    @Test fun lightAndDarkActionsUseReadableExistingBrandColorsInBothEntrypoints() {
        for (dark in listOf(false, true)) {
            val colors = page.colors(dark)
            assertTrue(PresentationContrast.ratio(colors.getValue("brand_on_primary"), colors.getValue("brand_primary")) >=
                PresentationContrast.NORMAL_TEXT)
            assertTrue(PresentationContrast.ratio(colors.getValue("brand_primary"), colors.getValue("page_background")) >=
                PresentationContrast.NORMAL_TEXT)
            val palette = ReplyPalette(if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO)
            assertEquals(colors.getValue("brand_primary"), palette.accent)
            assertTrue(PresentationContrast.ratio(palette.onAccent, palette.accent) >= PresentationContrast.NORMAL_TEXT)
            assertTrue(PresentationContrast.ratio(palette.accent, palette.card) >= PresentationContrast.NORMAL_TEXT)
        }
        val theme = File("src/main/res/values/themes.xml").readText()
        assertTrue(theme.contains("<item name=\"colorPrimary\">@color/brand_primary</item>"))
        assertTrue(theme.contains("<item name=\"colorOnPrimary\">@color/brand_on_primary</item>"))
    }

    @Test fun fullscreenKeepsTheToolbarSurfaceAndActionColorStateListsForEitherSkin() {
        val activity = source("ui/ReportViewActivity.kt")
        assertTrue(activity.contains("toolbar = binding.toolbar, labels = listOf(binding.status)"))
        val dialog = source("report/ReportHistoryDialog.kt")
        assertTrue(dialog.contains("detailLabels = listOf(loading)"))
        val heading = dialog.substringAfter("val heading = LinearLayout(activity)").substringBefore("detailToolbar = heading")
        assertTrue(heading.contains("setBackgroundColor(theme.surface)"))
        val fullscreen = source("report/ReportFullscreen.kt")
        val enter = fullscreen.substringAfter("fun enter(skin:").substringBefore("fun updateSkin(")
        val update = fullscreen.substringAfter("fun updateSkin(").substringBefore("fun restore()")
        assertFalse(enter.contains("toolbar.background ="))
        assertFalse(update.contains("toolbar.background ="))
        assertFalse(update.contains("binding.save") || update.contains("detailAction"))
    }

    private fun source(path: String) = File("src/main/java/dev/jev/wechatmood/$path").readText()
}
