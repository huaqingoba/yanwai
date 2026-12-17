package dev.jev.wechatmood.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MomentsActionOptionsTest {
    @Test fun inlineActionsKeepTheRequestedSingleRowOrder() {
        assertEquals(
            listOf(
                MomentsActionOption(MomentsAction.ANALYZE, "分析意图"),
                MomentsActionOption(MomentsAction.REPLY, "帮我回"),
                MomentsActionOption(MomentsAction.PARAMETERS, "参数设置"),
                MomentsActionOption(MomentsAction.CLOSE, "关闭卡片"),
            ),
            MOMENTS_ACTION_OPTIONS,
        )
    }

    @Test fun extensionLeavesNativeLikeAndCommentLabelsInPlace() {
        assertTrue(MomentsMenu.isNativeActionLabels("赞", "评论"))
        assertTrue(MomentsMenu.isNativeActionLabels("取消", "评论"))
        assertTrue(MomentsMenu.isNativeActionLabels("Unlike", "Comment"))
        assertFalse(MomentsMenu.isNativeActionLabels("分析意图", "帮我回"))
        assertFalse(MOMENTS_ACTION_OPTIONS.any { it.label in setOf("赞", "评论", "取消", "Like", "Unlike", "Comment") })
        assertEquals(MomentsAction.CLOSE, MOMENTS_ACTION_OPTIONS.last().action)
    }
}
