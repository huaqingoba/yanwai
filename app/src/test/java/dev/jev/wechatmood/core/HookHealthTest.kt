package dev.jev.wechatmood.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HookHealthTest {
    @Test
    fun snapshotCodecRoundTripsProcessAndEntryState() {
        val snapshot = HookHealthSnapshot(
            wechatVersionName = "8.0.78",
            wechatVersionCode = 3180L,
            processPid = 1234,
            processStartedAt = 100L,
            updatedAt = 200L,
            entries = listOf(
                HookHealthEntry(
                    key = HookHealth.KEY_MOMENTS_IMPROVE,
                    label = "朋友圈菜单 · IMPROVE",
                    ok = true,
                    detail = "LOCATE_MATCH；hook 已安装",
                    method = "gk4.j0.a(View)",
                    updatedAt = 200L,
                ),
            ),
        )

        val decoded = HookHealth.decode(HookHealth.encode(snapshot))

        assertEquals(snapshot, decoded)
    }

    @Test
    fun missingExpectedEntriesAreExplicitlyUnmatched() {
        val snapshot = HookHealthSnapshot(entries = listOf(
            HookHealthEntry(
                HookHealth.KEY_MESSAGE_MENU,
                "聊天菜单",
                true,
                "已安装",
                "MessageMenu",
                20L,
            ),
        ))

        val rows = snapshot.displayEntries()

        assertEquals(HookHealth.expected.size, rows.size)
        assertTrue(rows.first { it.key == HookHealth.KEY_MESSAGE_MENU }.ok)
        val missing = rows.first { it.key == HookHealth.KEY_MOMENTS_DETAIL }
        assertFalse(missing.ok)
        assertEquals("微信进程尚未上报", missing.detail)
    }

    @Test
    fun presentationMapsPassFailAndHomeSummary() {
        val passed = HookHealthEntry(HookHealth.KEY_MOMENTS_IMPROVE, "已命中入口", true, "hook 已安装", "a(View)", 1L)
        val failed = HookHealthEntry("fail", "缺失入口", false, "未命中", "b(View)", 2L)

        assertEquals("✓", HookHealthPresentation.row(passed).icon)
        assertEquals("已命中", HookHealthPresentation.row(passed).state)
        assertEquals("✗", HookHealthPresentation.row(failed).icon)
        assertEquals("未命中", HookHealthPresentation.row(failed).state)
        assertTrue(HookHealthPresentation.homeSummary(HookHealthSnapshot(entries = listOf(passed)))
            .contains("有 10 项未适配"))
        assertEquals("微信适配自检 · 尚未收到微信上报", HookHealthPresentation.homeSummary(HookHealthSnapshot()))
    }
}
