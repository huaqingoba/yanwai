package dev.jev.wechatmood.ui

import dev.jev.wechatmood.memory.ProfileFactEvidence
import dev.jev.wechatmood.memory.ProfileSource
import org.junit.Assert.*
import org.junit.Test

class ContactEvidenceReadTest {
    @Test fun evidenceShowsOccurrencesDatesAndTypeWithoutProbabilityLanguage() {
        val evidence = ProfileFactEvidence("饮食偏好", listOf(
            ProfileSource(1, "对方", 1_700_000_000_000, "我喜欢清淡饮食", quote = "喜欢清淡"),
            ProfileSource(2, "对方", 1_700_086_400_000, "我还是更喜欢清淡饮食", quote = "喜欢清淡饮食")
        ), supportCount = 2, evidenceType = "直接陈述", evidenceIds = setOf(1, 2))

        val text = evidence.description()

        assertTrue(text.contains("多次提及"))
        assertTrue(text.contains("整理记录的支持数：2"))
        assertTrue(text.contains("不代表概率或置信度"))
        assertTrue(text.contains("首见 → 末见"))
        assertTrue(text.contains("证据类型：直接陈述"))
    }

    @Test fun missingOriginalAndIncompleteDateHistoryAreExplicit() {
        val evidence = ProfileFactEvidence("关系计划", listOf(
            ProfileSource(7, "对方", 1_700_000_000_000, text = null, quote = "周六见面")
        ), supportCount = 3, evidenceType = "双方约定", evidenceIds = setOf(7))

        val text = evidence.description()

        assertTrue(text.contains("双方约定"))
        assertTrue(text.contains("支持来源日期不完整"))
        assertTrue(text.contains("原聊天记录不可读取"))
        assertTrue(text.contains("已保存的引用"))
    }

    @Test fun manuallyAddedFactStatesThatItHasNoChatSource() {
        val text = ProfileFactEvidence("饮食偏好", emptyList(), supportCount = 0,
            evidenceType = "用户手动录入").description()
        assertTrue(text.contains("用户手动录入"))
        assertTrue(text.contains("聊天来源缺失"))
    }

    @Test fun evidenceDialogLetsTheBuilderAttachItsViewExactlyOnce() {
        val source = java.io.File("src/main/java/dev/jev/wechatmood/ui/ContactEditorUi.kt").readText()
        val showEvidence = source.substringAfter("fun showEvidence").substringBefore("fun input(")

        assertTrue(showEvidence.contains("val text = TextView(context)"))
        assertTrue(showEvidence.contains("val scroll = ScrollView(context).apply { addView(text) }"))
        assertTrue(showEvidence.contains(".setView(scroll)"))
        assertFalse(showEvidence.contains("style?.content(this)"))
        assertTrue(showEvidence.contains("evidenceJob?.cancel()"))
        assertTrue(showEvidence.contains("evidenceDialog?.dismiss()"))
    }
}
