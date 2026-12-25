package dev.jev.wechatmood.hook

import org.junit.Assert.*
import org.junit.Test

class CardMenuModelTest {
    private val labels = listOf("复制结果", "分享结果", "查看历史", "生成网页版解读", "导出图片", "重新分析",
        "清空本条历史", "清空全部历史", "关闭卡片")

    @Test fun `both sides share all nine labels separators and disabled availability`() {
        val unavailable = CardMenuModel.items(CardMenuAvailability(false, false, false))
        assertEquals(labels, unavailable.map { it.label })
        assertEquals(listOf(false, false, false, false, false, true, false, false, true), unavailable.map { it.enabled })
        assertEquals(listOf(false, false, false, false, false, false, true, false, true),
            CardMenuAction.entries.map { it.separatorBefore })
        assertEquals(listOf(true, true, true, true, true, true, true, true, true),
            CardMenuModel.items(CardMenuAvailability(true, true, true)).map { it.enabled })
    }

    @Test fun `result history and global history availability stay independent`() {
        val items = CardMenuModel.items(CardMenuAvailability(hasResult = true, hasHistory = false, hasAnyHistory = true))
        assertEquals(listOf(true, true, false, true, true, true, false, true, true), items.map { it.enabled })
        assertTrue(items[6].action.destructive)
        assertTrue(items[7].action.destructive)
        assertFalse(items[8].action.destructive)
    }

    @Test fun `image export follows html and is disabled without a result`() {
        val image = CardMenuModel.items(CardMenuAvailability(false, true, true))
            .single { it.action == CardMenuAction.EXPORT_IMAGE }
        assertEquals("导出图片", image.label)
        assertFalse(image.enabled)
        assertEquals(CardMenuAction.REANALYZE, CardMenuAction.entries[5])
        assertFalse(CardMenuAction.EXPORT_IMAGE.separatorBefore)
    }

    @Test fun `placement clamps horizontally and selects the available side`() {
        val safe = CardMenuPlacement.Bounds(12, 24, 988, 976)
        val below = CardMenuPlacement.place(CardMenuPlacement.Bounds(950, 100, 990, 140), safe, 280, 300, 8)
        assertEquals(708, below.left)
        assertEquals(148, below.top)
        assertFalse(below.above)
        val above = CardMenuPlacement.place(CardMenuPlacement.Bounds(400, 850, 480, 900), safe, 280, 300, 8)
        assertEquals(300, above.left)
        assertEquals(542, above.top)
        assertTrue(above.above)
    }
}
