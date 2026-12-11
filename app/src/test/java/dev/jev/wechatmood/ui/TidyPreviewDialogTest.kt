package dev.jev.wechatmood.ui

import dev.jev.wechatmood.memory.MemoryFact
import dev.jev.wechatmood.memory.TidyDiffEntry
import dev.jev.wechatmood.memory.TidyResultPreview
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TidyPreviewDialogTest {
    @Test fun previewDescribesEveryChangeAndIncludesSupportOnPendingConflicts() {
        val old = MemoryFact("饮食", "不吃辣", "我不吃辣", "对方", 1, 1000, support = 3)
        val new = old.copy(text = "可以吃辣", messageId = 2, time = 2000, support = 1)
        val preview = TidyResultPreview("preview", listOf(TidyDiffEntry("add", null, new), TidyDiffEntry("update", old, new),
            TidyDiffEntry("delete", old, null), TidyDiffEntry("pending", old, new, true)))
        val restored = TidyResultPreview.read(JSONObject(preview.json().toString()))
        assertEquals("新增 1 条 / 更新 1 条 / 删除 1 条", restored.summary)
        assertEquals("（无） → 可以吃辣", restored.entries[0].description())
        assertEquals("不吃辣 → （删除）", restored.entries[2].description())
        assertEquals("不吃辣（3 条消息支持） → 可以吃辣（1 条消息支持）", restored.entries[3].description())
        assertTrue(restored.entries[3].pending)
    }
}
