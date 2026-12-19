package dev.jev.wechatmood.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import dev.jev.wechatmood.core.ReplyContextScope
import dev.jev.wechatmood.core.ReplyContextSwitches

class ArchiveContactExportTest {
    @Test fun exportContainsOnlySelectedContactFactsAndMarksGeneralStyleFallback() {
        val selected = ArchiveContact("a", "林晓", "小林", "林晓原名", "wxid_linxiao",
            listOf(ArchiveFact("偏好", "喜欢咖啡")), "")
        val result = ArchiveContactExport.text(selected, "语气简短，自然回应。")

        assertTrue(result.contains("联系人：林晓"))
        assertTrue(result.contains("偏好：喜欢咖啡"))
        assertTrue(result.contains("没有单独设置口吻"))
        assertTrue(result.contains("通用口吻兜底"))
        assertTrue(result.contains("语气简短，自然回应。"))
        assertFalse(result.contains("周然"))
        assertFalse(result.contains("wxid_zhou"))
    }

    @Test fun exportPrefersPersonalStyleAndExplainsMissingFallback() {
        val selected = ArchiveContact("a", "林晓", "林晓", "", "", emptyList(), "表达直接。")
        val result = ArchiveContactExport.text(selected, "这段通用口吻不应导出")
        assertTrue(result.contains("专属口吻"))
        assertTrue(result.contains("表达直接。"))
        assertFalse(result.contains("这段通用口吻不应导出"))

        val noStyle = ArchiveContactExport.text(selected.copy(personalStyle = ""), "")
        assertTrue(noStyle.contains("当前也没有可用的通用口吻兜底"))
    }

    @Test fun anonymizedExportIncludesValidityUsageAndTimeWithoutContactIdentifiersOrCredentials() {
        val selected = ArchiveContact("opaque-contact-key", "林晓", "小林", "林晓原名", "wxid_linxiao",
            listOf(ArchiveFact("偏好", "喜欢咖啡", 1_700_000_000_000L)), "表达直接。")
        val result = buildArchiveContactExport(
            contact = selected,
            generalStyle = "不应覆盖专属口吻",
            facts = listOf(ArchiveContactExportFact("偏好", "喜欢咖啡", "PREFERENCE · 已确认有效 · 长期", 1_700_000_000_000L)),
            styleUsage = ReplyContextSwitches.DEFAULT_STYLE,
            profileUsage = ReplyContextSwitches.DEFAULT_PROFILE,
            generatedAt = 1_700_000_000_000L,
        )

        assertTrue(result.contains("联系人标识：联系人-"))
        assertTrue(result.contains("已脱敏"))
        assertTrue(result.contains("偏好"))
        assertTrue(result.contains("有效性：PREFERENCE · 已确认有效 · 长期"))
        assertTrue(result.contains("当前全局用途：口吻：聊天回复、朋友圈回复 · 档案：全部开启"))
        assertTrue(result.contains("2023-11-14T22:13:20Z"))
        assertTrue(result.contains("表达直接。"))
        assertFalse(result.contains("林晓"))
        assertFalse(result.contains("小林"))
        assertFalse(result.contains("wxid_linxiao"))
        assertFalse(result.contains("opaque-contact-key"))
        assertFalse(result.contains("apiKey"))
        assertFalse(result.contains("API Key:"))
        assertFalse(result.contains("不应覆盖专属口吻"))
    }

    @Test fun usageSummaryListsEnabledScenesAndGlobalSavePersistsBothTracksOnce() {
        assertEquals(listOf("聊天分析", "聊天回复", "朋友圈分析", "朋友圈回复"),
            ReplyContextScope.entries.map { it.label })
        val style = ReplyContextSwitches.of(setOf(ReplyContextScope.CHAT_REPLY, ReplyContextScope.MOMENTS_REPLY))
        val profile = ReplyContextSwitches.ALL

        val writes = mutableListOf<Pair<ReplyContextSwitches, ReplyContextSwitches>>()
        val result = saveGlobalContextUsage(style, profile) { selectedStyle, selectedProfile ->
            writes += selectedStyle to selectedProfile
            true
        }

        assertTrue(result.saved)
        assertEquals(2, result.updatedSettingCount)
        assertEquals(listOf(style to profile), writes)
        assertEquals("口吻：聊天回复、朋友圈回复 · 档案：全部开启", globalUsageSummary(style, profile))
    }

    @Test fun failedGlobalUsageSaveReportsZeroUpdatedSettings() {
        val result = saveGlobalContextUsage(ReplyContextSwitches.NONE, ReplyContextSwitches.DEFAULT_STYLE) { _, _ -> false }

        assertFalse(result.saved)
        assertEquals(0, result.updatedSettingCount)
    }
}
