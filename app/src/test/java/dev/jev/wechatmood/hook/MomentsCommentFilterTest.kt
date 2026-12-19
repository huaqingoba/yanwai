package dev.jev.wechatmood.hook

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MomentsCommentFilterTest {
    @Test fun preservesNaturalCommentText() {
        assertTrue(MomentsCommentFilter.isVisibleComment("小周：照片拍得真好", "作者", "正文内容"))
        assertTrue(MomentsCommentFilter.isVisibleComment(
            "蟑螂水我喝过很多，学名叫康复新液", "作者", "正文内容",
        ))
    }

    @Test fun rejectsDateAndRelativeTimeLabelsIncludingCombinedMetadata() {
        listOf(
            "2026-12-19 21:48:05 | 昨天",
            "2026-12-20 00:55:31|2小时前",
            "2026-12-19 21:48:05",
            "2小时前",
            "昨天 12:30",
            "12:30",
            "昨天",
            "星期一",
        ).forEach { value ->
            assertFalse("should reject time label: $value",
                MomentsCommentFilter.isVisibleComment(value, "作者", "正文内容"))
            assertTrue("should recognize time label: $value", MomentsCommentFilter.isTimeText(value))
        }
    }

    @Test fun rejectsAuthorBodyAndActionLabels() {
        assertFalse(MomentsCommentFilter.isVisibleComment("小周", "小周", "正文内容"))
        assertFalse(MomentsCommentFilter.isVisibleComment("正文内容", "小周", "正文内容"))
        listOf("点赞", "评论", "删除", "转发", "全文", "收起", "展开").forEach { label ->
            assertFalse("should reject action label: $label",
                MomentsCommentFilter.isVisibleComment(label, "小周", "正文内容"))
        }
    }
}
