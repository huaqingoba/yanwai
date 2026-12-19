package dev.jev.wechatmood.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MomentsActionOptionsTest {
    @Test fun secondRowContainsOnlyAnalysisAndReply() {
        assertEquals(
            listOf(
                MomentsActionOption(MomentsAction.ANALYZE, "分析意图"),
                MomentsActionOption(MomentsAction.REPLY, "帮我评论"),
            ),
            MOMENTS_ACTION_OPTIONS,
        )
    }

    @Test fun extensionLeavesNativeLikeAndCommentLabelsInPlace() {
        assertTrue(MomentsMenu.isNativeActionLabels("赞", "评论"))
        assertTrue(MomentsMenu.isNativeActionLabels("点赞", "评论"))
        assertTrue(MomentsMenu.isNativeActionLabels("取消", "评论"))
        assertTrue(MomentsMenu.isNativeActionLabels("Unlike", "Comment"))
        assertFalse(MomentsMenu.isNativeActionLabels("分析意图", "帮我评论"))
        assertFalse(MomentsMenu.isNativeActionLabels("赞", "回复"))
        assertFalse(MomentsMenu.isNativeActionLabels("任意文案", "评论"))
        assertFalse(MOMENTS_ACTION_OPTIONS.any {
            it.label in setOf("赞", "点赞", "评论", "取消", "Like", "Unlike", "Comment")
        })
        assertFalse(MOMENTS_ACTION_OPTIONS.any { it.action.name in setOf("PARAMETERS", "CLOSE") })
    }
}
