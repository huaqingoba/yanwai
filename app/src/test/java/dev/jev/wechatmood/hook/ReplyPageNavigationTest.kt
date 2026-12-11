package dev.jev.wechatmood.hook

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class ReplyPageNavigationTest {
    @Test fun everySecondaryPageReturnsHomeAndOnlyHomeLetsBackCloseTheDrawer() {
        val navigation = ReplyPageNavigation()
        assertFalse(navigation.back())
        for (page in ReplyPage.entries.filter { it != ReplyPage.HOME }) {
            navigation.open(page)
            assertEquals(page, navigation.current)
            assertTrue(navigation.back())
            assertEquals(ReplyPage.HOME, navigation.current)
            assertFalse(navigation.back())
        }
    }

    @Test fun repeatedTopBarAndDetailNavigationNeverAccumulatesAStack() {
        val navigation = ReplyPageNavigation()
        repeat(50) {
            for (page in listOf(ReplyPage.STYLE, ReplyPage.PROFILE, ReplyPage.REPORT, ReplyPage.HISTORY, ReplyPage.DETAIL)) {
                navigation.open(page)
                navigation.open(page)
            }
        }
        assertTrue(navigation.back())
        assertEquals(ReplyPage.HOME, navigation.current)
        assertFalse(navigation.back())
    }

    @Test fun sixRetainedPagesShareOneWidthAndNavigationDoesNotDisposeWork() {
        val host = source("hook/ReplyHostUi.kt")
        for (page in ReplyPage.entries) assertEquals(1, Regex("addPage\\(ReplyPage\\.${page.name},").findAll(host).count())
        val navigation = host.substringAfter("fun showPage(").substringBefore("fun secondaryPage(")
        assertFalse(navigation.contains("cancel(") || navigation.contains("dismiss(") || navigation.contains("setLayout("))
        assertTrue(host.contains("override fun onBackPressed() { if (!pageBack()) super.onBackPressed() }"))
        val pages = source("hook/ReplyPageHost.kt")
        assertTrue(pages.contains("view.visibility = if (key == page)"))
        assertFalse(pages.substringAfter("fun show(").substringBefore("override fun onMeasure(").contains("removeView"))
        assertTrue(pages.contains("ValueAnimator.ofInt(from, target)"))
        assertFalse(pages.contains("layoutParams.width"))
    }

    @Test fun learningTracksKeepSeparateEditorsAndProgressMonitorsOutsideHome() {
        val host = source("hook/ReplyHostUi.kt")
        assertTrue(host.contains("mutableMapOf<LearningTrack, ManualTidyMenu>()"))
        assertTrue(host.contains("mutableMapOf<LearningTrack, ContactEditorUi>()"))
        assertTrue(host.contains("editor.show(track, title, button, embedded = content)"))
        assertFalse(host.contains("results.addView(learningSection"))
        val tidy = source("ui/ManualTidyMenu.kt")
        val watch = tidy.substringAfter("private fun watch(").substringBefore("private fun showNotice(")
        assertTrue(watch.contains("publish(status)"))
        assertTrue(watch.contains("run?.takeIf { onStatus == null }"))
        assertFalse(watch.contains("isShown"))
        val editor = source("ui/ContactEditorUi.kt")
        assertTrue(editor.contains("embedded != null && dialog?.hasChanges() == true"))
    }

    @Test fun knowledgeSelectorFollowsReplyCountAndUsesGlobalTransport() {
        val host = source("hook/ReplyHostUi.kt")
        val row = host.substringAfter("val generationOptions =").substringBefore("results.addView(generationOptions")
        assertTrue(row.indexOf("listOf(effortButton, variantButton)") < row.indexOf("addView(knowledgePicker"))
        assertEquals(2, Regex("LayoutParams\\(0, dp\\(38\\), 1f\\)").findAll(row).count())
        assertTrue(host.contains("KnowledgeModeProvider.putGlobal(activity, picked)"))
        val picker = source("hook/ReplyKnowledgePicker.kt")
        assertTrue(picker.contains("库：\$label ▾"))
        assertTrue(picker.contains("fits(full, 12f)"))
    }

    private fun source(path: String) = File("src/main/java/dev/jev/wechatmood/$path").readText()
}
