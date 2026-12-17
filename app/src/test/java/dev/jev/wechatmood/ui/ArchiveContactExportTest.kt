package dev.jev.wechatmood.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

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
}
