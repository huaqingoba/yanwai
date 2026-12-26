package dev.jev.wechatmood.report

import dev.jev.wechatmood.core.Mood
import org.junit.Assert.*
import org.junit.Test

class AnalysisCardImagePlanTest {
    @Test fun contentHasThreeInterpretationSectionsAndCapsContextAndOriginalTextByCodePoint() {
        val mood = Mood("平静", 0.0, 0, "", "意图解析：询问安排\n可能在意：需要明确时间\n情绪倾向：平和")
        val data = AnalysisCardImagePlan.content(mood, AnalysisExportContent(text = "😀".repeat(3200),
            context = (0..13).map { ExportEntry("合成发言方", "上下文 $it") }))
        assertEquals(listOf("意图解析", "可能在意", "情绪倾向"), data.sections.map { it.title })
        assertEquals("询问安排", data.sections.first().text)
        assertEquals(3000, data.original!!.codePointCount(0, data.original.length))
        assertTrue(data.original.endsWith(ExportText.MARKER))
        assertEquals(12, data.context.size)
        assertEquals("另有 2 条未展示", data.contextNote)
    }

    @Test fun pngIdentityUsesEnrichedNicknameAndShowsAliasDirectlyBelowWxid() {
        val saved = AnalysisExportContent.fromJson("{\"talker\":\"wxid_demo_contact\",\"speaker\":\"对方\"}")!!
        val content = AnalysisExportOrigin.enrichIdentity(saved, "合成微信昵称", "demo_alias")
        val data = AnalysisCardImagePlan.content(Mood("平静", 0.0, 0, "", ""), content)
        assertEquals(listOf("发言方：合成微信昵称", "对象：wxid_demo_contact", "微信号：demo_alias"), data.identity)
        val renderer = java.io.File("src/main/java/dev/jev/wechatmood/report/AnalysisCardImage.kt").readText()
        assertTrue(renderer.contains("data.identity.forEach { text(it, 24f, muted, maxLines = 2) }"))
    }

    @Test fun pngIdentityOmitsBlankAliasAndMissingObjectAndBoundsEveryValue() {
        val mood = Mood("平静", 0.0, 0, "", "")
        listOf("", " ", "\t").forEach { alias ->
            assertEquals(listOf("发言方：合成发言方", "对象：wxid_demo_contact"),
                AnalysisCardImagePlan.content(mood, AnalysisExportContent(talker = "wxid_demo_contact",
                    speaker = "合成发言方", alias = alias)).identity)
        }
        assertEquals(listOf("发言方：合成发言方"), AnalysisCardImagePlan.content(mood,
            AnalysisExportContent(speaker = "合成发言方", alias = "demo_alias")).identity)
        assertTrue(AnalysisCardImagePlan.content(mood, null).identity.isEmpty())
        val long = AnalysisCardImagePlan.content(mood, AnalysisExportContent(talker = "x".repeat(600),
            speaker = "😀".repeat(600), alias = "😀".repeat(300))).identity
        assertEquals(listOf(504, 503, 204), long.map { it.codePointCount(0, it.length) })
        assertTrue(long.all { it.endsWith(ExportText.MARKER) })
    }

    @Test fun pngGroupIdentityUsesParticipantNamesAndIdsAndCapsMemberPreviewWithoutRoomIds() {
        val content = AnalysisExportContent(talker = "synthetic-chat@chatroom", groupName = "合成群名", speaker = "wxid_demo_a",
            alias = "room_alias", participants = listOf(ExportIdentity("wxid_demo_a", "合成成员甲", "demo_a", "合成群昵称甲"),
                ExportIdentity("wxid_demo_b", "合成成员乙")) + (3..7).map {
                ExportIdentity("wxid_demo_$it", "合成成员$it", "demo_$it") },
            context = listOf(ExportEntry("wxid_demo_b", "合成前文"), ExportEntry("我", "合成我的前文")))
        val data = AnalysisCardImagePlan.content(Mood("平静", 0.0, 0, "", ""), content)
        assertEquals("群聊：合成群名", data.identity.first())
        assertEquals("群聊 ID：synthetic-chat@chatroom", data.identity[1])
        assertEquals("发言方：合成成员甲", data.identity[2])
        assertTrue(data.identity.contains("对象：成员（共 7 人）"))
        assertTrue(data.identity.contains("成员：合成群昵称甲 · 合成成员甲"))
        assertTrue(data.identity.contains("微信 ID：wxid_demo_a"))
        assertTrue(data.identity.contains("成员：合成成员乙"))
        assertTrue(data.identity.contains("微信 ID：wxid_demo_b"))
        assertTrue(data.identity.contains("微信号：demo_a"))
        assertEquals(5, data.identity.count { it.startsWith("成员：") })
        assertEquals("等 7 人", data.identity.last())
        assertTrue(data.identity.contains("群聊 ID：synthetic-chat@chatroom"))
        assertFalse(data.identity.any { "room_alias" in it || "wxid_demo_6" in it })
        assertEquals(listOf("合成成员乙", "我"), data.context.map { it.speaker })
    }

    @Test fun pngLegacyGroupFallsBackToSpeakingIdsAndOmitsObjectsWithoutMemberIds() {
        val mood = Mood("平静", 0.0, 0, "", "")
        val origin = AnalysisExportContent(talker = "synthetic-chat@chatroom", speaker = "wxid_demo_a",
            context = listOf(ExportEntry("wxid_demo_b", "合成前文"), ExportEntry("我", "合成我的前文")))
        val data = AnalysisCardImagePlan.content(mood, origin)
        assertEquals(listOf("群聊：synthetic-chat@chatroom", "发言方：wxid_demo_a", "对象：成员（共 2 人）",
            "成员：群成员", "微信 ID：wxid_demo_a", "成员：群成员", "微信 ID：wxid_demo_b"), data.identity)
        val named = AnalysisCardImagePlan.content(mood, origin.copy(speaker = "合成群昵称", context = emptyList()))
        assertEquals(listOf("群聊：synthetic-chat@chatroom", "发言方：合成群昵称"), named.identity)
        assertTrue(data.identity.any { "@chatroom" in it })
    }

    @Test fun mediaFitKeepsAspectRatioAndHonorsWidthAndHeightCaps() {
        assertEquals(AnalysisCardImagePlan.Size(920, 460), AnalysisCardImagePlan.fitMedia(2000, 1000))
        assertEquals(AnalysisCardImagePlan.Size(120, 1200), AnalysisCardImagePlan.fitMedia(300, 3000))
        assertEquals(AnalysisCardImagePlan.Size(0, 0), AnalysisCardImagePlan.fitMedia(0, 200))
        assertTrue(AnalysisCardImagePlan.fitMedia(4, 7).width <= AnalysisCardImagePlan.MEDIA_WIDTH)
    }

    @Test fun rendererUsesNativeCanvasStaticLayoutAndBitmapFactoryWithoutWebView() {
        val renderer = java.io.File("src/main/java/dev/jev/wechatmood/report/AnalysisCardImage.kt").readText()
        assertTrue(renderer.contains("Canvas("))
        assertTrue(renderer.contains("StaticLayout"))
        assertTrue(renderer.contains("BitmapFactory.decodeByteArray"))
        assertFalse(renderer.contains("WebView"))
        val export = java.io.File("src/main/java/dev/jev/wechatmood/report/AnalysisCardExport.kt").readText()
        assertTrue(export.contains("AnalysisCardImage.render"))
        assertTrue(export.contains("ReportImages.saveAnalysis"))
    }

    @Test fun allocationAttemptsRespectMemoryAndHeightAndUseWholePageFallbackScales() {
        assertEquals(listOf(1080, 810, 540), AnalysisCardImagePlan.attempts(14000, Long.MAX_VALUE).map { it.width })
        assertTrue(AnalysisCardImagePlan.attempts(30000, 64L * 1024 * 1024).all { it.height <= AnalysisCardImagePlan.MAX_HEIGHT })
        assertTrue(AnalysisCardImagePlan.attempts(20000, 0).isEmpty())
        assertEquals(64L * 1024 * 1024, AnalysisCardImagePlan.memoryBudget(1024L * 1024 * 1024, 0))
        assertEquals(0L, AnalysisCardImagePlan.memoryBudget(100, 101))
    }
}
