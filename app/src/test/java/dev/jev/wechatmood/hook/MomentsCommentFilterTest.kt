package dev.jev.wechatmood.hook

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MomentsCommentFilterTest {
    @Test fun rejectsStandaloneCompanySuffixesAndMatchingAuthorCompanyLabels() {
        listOf("@合成企业", "@示例公司", "@A", "@Demo_1.示例·部门-2", "  @合成企业  ",
            "@" + "企".repeat(32)).forEach { label ->
            assertFalse("company suffix must not become a comment: $label",
                MomentsCommentFilter.isVisibleComment(label, "合成作者", "合成正文"))
        }
        listOf("合成作者", "合成 作者", "合成作者😀").forEach { author ->
            assertFalse(MomentsCommentFilter.isVisibleComment("$author@合成企业", author, "合成正文"))
        }
    }

    @Test fun preservesMentionsWithBodiesAndAuthorCommentsWithCompanySuffixes() {
        listOf("@合成同事 你看下这个", "@合成同事：你看下这个", "合成作者@合成企业：照片拍得真好",
            "合成作者😀@合成企业 今天这张很漂亮", "回复X: 内容").forEach { comment ->
            assertTrue("a mention or company name followed by a body is still a comment: $comment",
                MomentsCommentFilter.isVisibleComment(comment, "合成作者", "合成正文"))
        }
    }

    @Test fun preservesNaturalCommentText() {
        assertTrue(MomentsCommentFilter.isVisibleComment("合成同事：照片拍得真好", "作者", "正文内容"))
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
        assertFalse(MomentsCommentFilter.isVisibleComment("合成同事", "合成同事", "正文内容"))
        assertFalse(MomentsCommentFilter.isVisibleComment("正文内容", "合成同事", "正文内容"))
        assertFalse(MomentsCommentFilter.isVisibleComment("合成联系人_123", "帖子作者", "正文内容"))
        listOf("点赞", "评论", "删除", "转发", "全文", "收起", "展开").forEach { label ->
            assertFalse("should reject action label: $label",
                MomentsCommentFilter.isVisibleComment(label, "合成同事", "正文内容"))
        }
    }

    @Test fun rejectsLikesSummaryAndKeepsAuthorPrefixedComments() {
        assertFalse(MomentsCommentFilter.isVisibleComment(
            "合成联系人_123，合成点赞者 demo_123 等 2 人觉得很赞", "帖子作者", "正文内容",
        ))
        listOf("昵称：正文", "昵称: 正文", "回复X: 内容").forEach { comment ->
            assertTrue("should keep structured comment: $comment",
                MomentsCommentFilter.isVisibleComment(comment, "帖子作者", "正文内容"))
        }
    }

    @Test fun rejectsInlineAnalysisCardLabelsButKeepsRealComments() {
        listOf(
            "评论 1 · 朋友圈 · 合成作者 demo_456",
            "评论 2 · 仅文字 · 已选0图",
            "评论 3 · 开心 平静 失落 委屈 生气 缓和…",
            "评论 4 · 展开全文",
        ).forEach { value ->
            assertFalse("analysis card text must not become a comment: $value",
                MomentsCommentFilter.isVisibleComment(value, "合成作者", "正文内容"))
        }
        assertTrue(MomentsCommentFilter.isVisibleComment("周末一起吃饭吗？", "合成作者", "正文内容"))
        assertTrue(MomentsCommentFilter.isVisibleComment("这张照片拍得真好", "合成作者", "正文内容"))
    }
}
