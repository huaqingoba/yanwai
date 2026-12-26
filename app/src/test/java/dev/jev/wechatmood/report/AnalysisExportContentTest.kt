package dev.jev.wechatmood.report

import dev.jev.wechatmood.core.AnalysisInput
import dev.jev.wechatmood.core.ContextMessage
import dev.jev.wechatmood.core.MomentsCommentEntry
import dev.jev.wechatmood.core.MomentsCommentKind
import dev.jev.wechatmood.hook.ContactIdentity
import dev.jev.wechatmood.hook.MomentsContext
import dev.jev.wechatmood.hook.MomentsInteractions
import dev.jev.wechatmood.hook.MomentsLikeUser
import dev.jev.wechatmood.hook.MomentsVisibility
import dev.jev.wechatmood.core.QuotedMessage
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Base64

class AnalysisExportContentTest {
    @get:Rule val temp = TemporaryFolder()
    private val png = "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+j7QAAAABJRU5ErkJggg=="

    @Test fun chatOriginKeepsDescriptionsQuoteContextAndOriginalImages() {
        val input = AnalysisInput("[视频] 12秒\n[链接] 标题 · 描述 · example.com\n[表情]\n[文件] a.pdf · 1.2 MB",
            "synthetic-chat", context = listOf(ContextMessage("合成发言方", "上下文原文", isAfterTarget = true,
                quoted = QuotedMessage("上下文引用", null, null, null))), speaker = "合成发言方",
            quoted = QuotedMessage("原文引用", "合成引用名", 1, "synthetic-id", "不可读取"),
            imageKey = "synthetic-image", imageIsEmoji = true, analysisScope = "最近 12 条", supplement = "合成补充")
        val content = AnalysisExportOrigin.fromChat(input, listOf(png))
        assertEquals(input.text, content.text)
        assertEquals("合成引用名", content.quotedName)
        assertEquals("原文引用", content.quotedText)
        assertEquals("不可读取", content.quotedUnavailable)
        assertEquals("上下文原文", content.context.single().text)
        assertEquals("上下文引用", content.context.single().quoted)
        assertTrue(content.context.single().after)
        assertEquals("最近 12 条", content.scope)
        assertEquals("合成补充", content.supplement)
        assertEquals(ExportMedia("emoji", "表情", png), content.media.single())
    }

    @Test fun missingChatPixelsAndMomentsMediaInteractionsKeepExplicitDescriptions() {
        val chat = AnalysisExportOrigin.fromChat(AnalysisInput("[图片] 说明", "synthetic-chat", imageKey = "image"), emptyList())
        assertEquals("missing", chat.media.single().kind)
        assertTrue(chat.media.single().caption.contains("原图未能保存"))
        val post = MomentsContext("synthetic-sns", "合成作者", "[位置] 合成地点", listOf("旧评论"), 100,
            true, "wxid_synthetic", imageCount = 1, commentImageCount = 1,
            commentEntries = listOf(MomentsCommentEntry("synthetic-text", MomentsCommentKind.TEXT, "合成评论"),
                MomentsCommentEntry("synthetic-image", MomentsCommentKind.IMAGE, "图片评论")),
            interactions = MomentsInteractions(listOf(MomentsLikeUser("wxid_synthetic_like", "合成点赞")),
                MomentsVisibility("部分可见"), 1), hasVideo = true)
        val moments = AnalysisExportOrigin.fromMoments(post, "正文+评论+图2", "合成补充", listOf(png, null), alias = " demo_alias ")
        assertEquals("demo_alias", moments.alias)
        assertEquals("合成作者", moments.speaker)
        assertEquals("[位置] 合成地点", moments.text)
        assertTrue(moments.extraLines.contains("[视频]"))
        assertTrue(moments.extraLines.contains("点赞：合成点赞"))
        assertTrue(moments.extraLines.contains("可见范围：部分可见"))
        assertTrue(moments.extraLines.contains("评论：合成评论"))
        assertTrue(moments.extraLines.contains("评论：[图片评论]"))
        assertEquals(listOf("配图 1", "评论图片 1（原图未能保存，仅保留描述）"), moments.media.map { it.caption })
        val videoOnly = AnalysisExportOrigin.fromMoments(post.copy(text = "", imageCount = 0, commentImageCount = 0,
            commentEntries = emptyList()), "仅文字", "", hasVideo = true)
        assertEquals("[视频]", videoOnly.text)
        assertEquals("", videoOnly.alias)
    }

    @Test fun jsonRoundTripIsBoundedAndLegacyOrInvalidJsonIsSafe() {
        val source = AnalysisExportContent(text = "前文😀[链接] · example.com", alias = "demo_alias", media = listOf(ExportMedia("image", "合成", png)),
            context = listOf(ExportEntry("合成", "之后", 10, true, "引用")), extraLines = listOf("点赞：合成"))
        assertEquals(source, AnalysisExportContent.fromJson(source.toJson()))
        assertNull(AnalysisExportContent.fromJson(null))
        assertNull(AnalysisExportContent.fromJson("  "))
        assertNull(AnalysisExportContent.fromJson("{not-json"))
        assertEquals(AnalysisExportContent(), AnalysisExportContent.fromJson("{}"))
        val huge = AnalysisExportContent(text = "😀".repeat(9000), context = (0..62).map { ExportEntry(text = "x".repeat(1100)) },
            extraLines = (0..42).map { "x".repeat(600) }, media = (0..14).map { ExportMedia(caption = "x".repeat(600)) }).bounded()
        assertEquals(8000, huge.text.codePointCount(0, huge.text.length))
        assertTrue(huge.text.endsWith(ExportText.MARKER))
        assertEquals(60, huge.context.size)
        assertTrue(huge.context.last().text.endsWith(ExportText.MARKER))
        assertEquals(40, huge.extraLines.size)
        assertTrue(huge.extraLines.last().endsWith(ExportText.MARKER))
        assertEquals(12, huge.media.size)
        assertTrue(huge.extraLines.any { "媒体" in it })
        val oversizedUri = AnalysisExportContent(media = listOf(ExportMedia("image", "大图",
            "data:image/png;base64," + "A".repeat(AnalysisExportContent.MAX_DATA_URI_CHARACTERS + 1)))).bounded()
        assertEquals("missing", oversizedUri.media.single().kind)
        assertNull(oversizedUri.media.single().dataUri)
    }

    @Test fun groupAndMemberNamesRoundTripAndOldJsonDefaultsThemToEmpty() {
        val content = AnalysisExportContent(talker = "synthetic-chat@chatroom", groupName = "合成群名",
            participants = listOf(ExportIdentity("wxid_demo_a", "合成微信昵称", "demo_a", "合成群昵称")))
        assertEquals(content, AnalysisExportContent.fromJson(content.toJson()))
        val json = org.json.JSONObject(content.toJson())
        assertEquals("合成群名", json.getString("groupName"))
        assertEquals("合成群昵称", json.getJSONArray("participants").getJSONObject(0).getString("groupName"))
        assertEquals("", AnalysisExportContent.fromJson("{}")!!.groupName)
        assertEquals("", AnalysisExportContent.fromJson("""{"groupName":null,"participants":[{"id":"wxid_demo_a"}]}""")!!
            .participants.single().groupName)
        val bounded = AnalysisExportContent(talker = "synthetic-chat@chatroom", groupName = "😀".repeat(220), participants = listOf(
            ExportIdentity("wxid_demo_a", "合成微信昵称", groupName = "群昵称😀".repeat(60)))).bounded()
        assertEquals(200, bounded.groupName.codePointCount(0, bounded.groupName.length))
        assertEquals(200, bounded.participants.single().groupName.codePointCount(0, bounded.participants.single().groupName.length))
        assertTrue(bounded.groupName.endsWith(ExportText.MARKER))
        assertTrue(bounded.participants.single().groupName.endsWith(ExportText.MARKER))
        assertEquals("", AnalysisExportContent(kind = "moments", groupName = "合成非群名").bounded().groupName)
    }

    @Test fun aliasJsonAcceptsLegacyNullAndInvalidTypesAndBoundsUnicodeWithoutSplittingIt() {
        listOf("{}", "{\"alias\":null}", "{\"alias\":123}", "{\"alias\":false}").forEach { json ->
            assertEquals("", AnalysisExportContent.fromJson(json)!!.alias)
        }
        val alias = "😀".repeat(220)
        val bounded = AnalysisExportContent(alias = alias).bounded()
        assertEquals(200, bounded.alias.codePointCount(0, bounded.alias.length))
        assertTrue(bounded.alias.endsWith(ExportText.MARKER))
        assertEquals(bounded.alias, AnalysisExportContent.fromJson(AnalysisExportContent(alias = alias).toJson())!!.alias)
        assertEquals(bounded.alias, AnalysisExportContent.fromJson(org.json.JSONObject().put("alias", alias).toString())!!.alias)
        assertEquals("demo_alias", org.json.JSONObject(AnalysisExportContent(alias = "demo_alias").toJson()).getString("alias"))
    }

    @Test fun chatIdentityUsesNicknameAndAliasWithoutChangingTheAnalysisInput() {
        val context = listOf(ContextMessage("对方", "合成前文", 10), ContextMessage("我", "合成后文", 30,
            isAfterTarget = true), ContextMessage("合成其他发言方", "合成独立前文", 5))
        val input = AnalysisInput("合成原文", "wxid_demo_contact", context = context, createdAt = 20,
            zoneId = "UTC", quoted = QuotedMessage("合成引用", "合成引用方", 1, "demo-id"))
        val content = AnalysisExportOrigin.fromChat(input, speakerName = " 合成微信昵称 ", alias = " demo_alias ")
        assertEquals("合成微信昵称", content.speaker)
        assertEquals("demo_alias", content.alias)
        assertEquals(listOf("合成微信昵称", "我", "合成其他发言方"), content.context.map { it.speaker })
        assertEquals(input.text, content.text)
        assertEquals(input.createdAt, content.createdAt)
        assertEquals(input.quoted!!.text, content.quotedText)
        assertEquals(listOf(10L, 30L, 5L), content.context.map { it.createdAt })
        assertTrue(content.context[1].after)
        assertEquals("对方", input.speaker)
        assertEquals("对方", input.context.first().speaker)
    }

    @Test fun defaultChatOriginKeepsGenericRolesAndExplicitSpeakerWinsOverLookup() {
        val input = AnalysisInput("合成原文", "wxid_demo_contact", context = listOf(ContextMessage("对方", "合成前文")))
        val legacy = AnalysisExportOrigin.fromChat(input)
        assertEquals("对方", legacy.speaker)
        assertEquals("对方", legacy.context.single().speaker)
        assertEquals("", legacy.alias)
        val explicit = AnalysisExportOrigin.fromChat(input.copy(speaker = "合成指定发言方"),
            speakerName = "合成微信昵称", alias = "demo_alias")
        assertEquals("合成指定发言方", explicit.speaker)
        assertEquals("合成指定发言方", explicit.context.single().speaker)
        val missing = AnalysisExportOrigin.fromChat(input, speakerName = "  ", alias = "\n")
        assertEquals(legacy, missing)
    }

    @Test fun enrichmentFillsBlankChatIdentityAndSynchronizesGenericContextWithoutChangingOtherFields() {
        val original = AnalysisExportContent(talker = "wxid_demo_contact", speaker = "对方", alias = " ",
            text = "合成原文", createdAt = 20, zoneId = "UTC", quotedText = "合成引用", scope = "合成范围",
            supplement = "合成补充", media = listOf(ExportMedia("image", "合成图片", png)),
            context = listOf(ExportEntry("对方", "合成前文", 10, quoted = "合成上下文引用"),
                ExportEntry("我", "合成后文", 30, true)))
        val expected = original.copy(speaker = "合成微信昵称", alias = "demo_alias",
            context = listOf(original.context.first().copy(speaker = "合成微信昵称"), original.context.last()))
        listOf("对方", "", " \n").forEach { speaker ->
            assertEquals(expected, AnalysisExportOrigin.enrichIdentity(original.copy(speaker = speaker),
                " 合成微信昵称 ", " demo_alias "))
        }
        assertEquals(original, AnalysisExportOrigin.enrichIdentity(original))
        assertEquals("对方", original.context.first().speaker)
    }

    @Test fun enrichmentPreservesStoredSpeakerAndAliasAndMomentsOnlyReceivesAlias() {
        val chat = AnalysisExportContent(talker = "wxid_demo_contact", speaker = "合成历史昵称", alias = "saved_alias",
            context = listOf(ExportEntry("对方", "合成前文")))
        val enriched = AnalysisExportOrigin.enrichIdentity(chat, "合成当前昵称", "current_alias")
        assertEquals(chat.copy(context = listOf(chat.context.single().copy(speaker = "合成历史昵称"))), enriched)
        val moments = chat.copy(kind = "moments", alias = "", speaker = "对方")
        assertEquals(moments.copy(alias = "demo_alias"), AnalysisExportOrigin.enrichIdentity(moments,
            "合成微信昵称", "demo_alias"))
        assertEquals(chat.copy(kind = "moments"), AnalysisExportOrigin.enrichIdentity(chat.copy(kind = "moments"),
            "合成当前昵称", "current_alias"))
    }

    @Test fun outgoingRolesAndExplicitGroupNamesRemainStableWithGenericGroupContextLabels() {
        val context = listOf(ContextMessage("对方", "合成前文"), ContextMessage("我", "合成后文"))
        listOf("wxid_demo_contact" to "我", "demo_group@chatroom" to "合成群成员").forEach { (talker, speaker) ->
            val content = AnalysisExportOrigin.fromChat(AnalysisInput("合成原文", talker, context, speaker = speaker),
                speakerName = "合成微信昵称", alias = "demo_alias")
            assertEquals(speaker, content.speaker)
            assertEquals(listOf("对方", "我"), content.context.map { it.speaker })
            assertTrue(content.participants.isEmpty())
            assertEquals(listOf("对方", "我"), context.map { it.speaker })
        }
    }

    @Test fun imageUriValidationRequiresAnAllowedImageSignatureAndCapsDecodedBytes() {
        assertTrue(AnalysisExportMediaStore.validImageDataUri(png))
        assertArrayEquals(Base64.getDecoder().decode(png.substringAfter(',')), AnalysisExportMediaStore.dataUriBytes(png))
        assertFalse(AnalysisExportMediaStore.validImageDataUri("data:text/plain;base64,SGVsbG8="))
        assertFalse(AnalysisExportMediaStore.validImageDataUri("data:image/png;base64,SGVsbG8="))
        assertFalse(AnalysisExportMediaStore.validImageDataUri("data:image/png;base64,\"iVBORw0KGgo=\""))
        assertFalse(AnalysisExportMediaStore.validImageDataUri("javascript:alert(1)"))
        assertFalse(AnalysisExportMediaStore.validImageDataUri("data:image/png;base64,${"A".repeat(AnalysisExportMediaStore.MAX_IMAGE_BYTES * 2)}"))
        assertTrue(AnalysisExportMediaStore.validImageDataUri("data:image/PNG;base64,iVBORw0KGgo="))
    }

    @Test fun mediaFilesUseHashNamesResolveSafelyAndDeleteOnlyUnreferencedFiles() {
        val directory = temp.newFolder("media")
        val content = AnalysisExportContent(media = listOf(ExportMedia("image", "1", png),
            ExportMedia("missing", "占位")))
        val persisted = AnalysisExportMediaStore.persist(directory, content)
        val fileName = persisted.media.first().file
        assertNotNull(fileName)
        assertNull(persisted.media.first().dataUri)
        assertTrue(requireNotNull(fileName).matches(Regex("[a-f0-9]{64}\\.png")))
        assertEquals(content.media.first().dataUri, AnalysisExportMediaStore.resolve(directory, persisted).media.first().dataUri)
        AnalysisExportMediaStore.deleteFiles(directory, persisted, setOf(requireNotNull(fileName)))
        assertTrue(directory.resolve(fileName).exists())
        AnalysisExportMediaStore.deleteFiles(directory, persisted)
        assertFalse(directory.resolve(fileName).exists())
        val traversal = AnalysisExportMediaStore.resolve(directory,
            AnalysisExportContent(media = listOf(ExportMedia(file = "../outside.png"))))
        assertEquals("missing", traversal.media.single().kind)
    }

    private val groupIdentities = linkedMapOf(
        "wxid_demo_a" to ContactIdentity("合成成员甲", "合成备注甲", "demo_a"),
        "wxid_demo_b" to ContactIdentity("", "合成备注乙", "demo_b"),
    )

    @Test fun participantsJsonRoundTripsAndLegacyNullAndInvalidValuesRemainCompatible() {
        val participants = listOf(ExportIdentity("wxid_demo_a", "合成成员甲", "demo_a"),
            ExportIdentity("wxid_demo_b", "合成成员乙"))
        val content = AnalysisExportContent(talker = "synthetic-chat@chatroom", speaker = "合成成员甲",
            participants = participants)
        assertEquals(content, AnalysisExportContent.fromJson(content.toJson()))
        assertEquals("wxid_demo_a", org.json.JSONObject(content.toJson()).getJSONArray("participants")
            .getJSONObject(0).getString("id"))
        listOf("{}", "{\"participants\":null}", "{\"participants\":123}", "{\"participants\":{}}").forEach {
            assertTrue(AnalysisExportContent.fromJson(it)!!.participants.isEmpty())
        }
        val invalid = AnalysisExportContent.fromJson("""{"participants":[null,12,{},
            {"id":false,"name":null,"alias":42},{"id":"wxid_demo_a","name":"合成成员甲"}]}""")!!
        assertEquals(listOf(ExportIdentity(), ExportIdentity(), participants.first().copy(alias = "")), invalid.participants)
    }

    @Test fun participantsBoundEveryFieldByUnicodeCodePointAndCapAtSixtyForDirectAndJsonInputs() {
        val members = (0..65).map { ExportIdentity("😀".repeat(230), "😀".repeat(240), "😀".repeat(250)) }
        val bounded = AnalysisExportContent(participants = members).bounded()
        assertEquals(60, bounded.participants.size)
        bounded.participants.forEach { member -> listOf(member.id, member.name, member.alias).forEach {
            assertEquals(200, it.codePointCount(0, it.length))
            assertTrue(it.endsWith(ExportText.MARKER))
            assertFalse(it.any { char -> char == '\uFFFD' })
        } }
        assertEquals(bounded, AnalysisExportContent.fromJson(AnalysisExportContent(participants = members).toJson()))
        val json = org.json.JSONObject().put("participants", org.json.JSONArray().also { array ->
            members.forEach { array.put(org.json.JSONObject().put("id", it.id).put("name", it.name).put("alias", it.alias)) }
        })
        assertEquals(bounded, AnalysisExportContent.fromJson(json.toString()))
    }

    @Test fun groupOriginResolvesAllSpeakingMembersInTargetThenContextOrderWithoutChangingAnalysisInput() {
        val input = AnalysisInput("合成原文", "synthetic-chat@chatroom", speaker = "wxid_demo_b", createdAt = 20,
            context = listOf(ContextMessage("我", "合成我的前文", 1), ContextMessage("wxid_demo_a", "合成前文", 10,
                quoted = QuotedMessage("合成引用", null, null, null)), ContextMessage("wxid_demo_b", "合成后文", 30,
                isAfterTarget = true), ContextMessage("合成群昵称", "合成其他前文", 5),
                ContextMessage("对方（群成员未知）", "合成未知前文", 6), ContextMessage("wxid_demo_a", "合成重复", 7)))
        assertEquals(listOf("wxid_demo_b", "wxid_demo_a"), AnalysisExportOrigin.groupUsernames(input).toList())
        val origin = AnalysisExportOrigin.fromChat(input, identities = groupIdentities, groupName = " 合成群名 ",
            memberGroupNames = mapOf("wxid_demo_a" to " 合成群昵称甲 ", "wxid_demo_b" to "\n"))
        assertEquals("合成群名", origin.groupName)
        assertEquals("合成备注乙", origin.speaker)
        assertEquals(listOf(ExportIdentity("wxid_demo_b", "合成备注乙", "demo_b"),
            ExportIdentity("wxid_demo_a", "合成成员甲", "demo_a", "合成群昵称甲")), origin.participants)
        assertEquals(listOf("我", "合成成员甲", "合成备注乙", "合成群昵称", "对方（群成员未知）", "合成成员甲"),
            origin.context.map { it.speaker })
        assertEquals("synthetic-chat@chatroom", origin.talker)
        assertEquals("", origin.participants.first().groupName)
        assertEquals(input.context.map { it.createdAt }, origin.context.map { it.createdAt })
        assertEquals(input.context.map { it.isAfterTarget }, origin.context.map { it.after })
        assertEquals("合成引用", origin.context[1].quoted)
        assertEquals("wxid_demo_b", input.speaker)
        assertEquals("wxid_demo_a", input.context[1].speaker)
        assertEquals(origin, AnalysisExportContent.fromJson(origin.toJson()))
        assertEquals(origin, AnalysisExportOrigin.enrichIdentity(origin))
    }

    @Test fun legacyGroupSnapshotsBackfillParticipantsNicknameAliasAndContextWhilePreservingSelfAndEvidence() {
        val legacy = AnalysisExportContent.fromJson("""{"talker":"synthetic-chat@chatroom","speaker":"wxid_demo_a",
            "text":"合成原文","context":[{"speaker":"wxid_demo_b","text":"合成前文"},
            {"speaker":"我","text":"合成我的后文","after":true},{"speaker":"wxid_demo_a","text":"合成目标前文"}]}""")!!
        assertTrue(legacy.participants.isEmpty())
        val enriched = AnalysisExportOrigin.enrichIdentity(legacy, identities = groupIdentities)
        assertEquals("合成成员甲", enriched.speaker)
        assertEquals(listOf("合成备注乙", "我", "合成成员甲"), enriched.context.map { it.speaker })
        assertEquals(listOf("wxid_demo_a", "wxid_demo_b"), enriched.participants.map { it.id })
        assertEquals(listOf("demo_a", "demo_b"), enriched.participants.map { it.alias })
        assertEquals("", enriched.groupName)
        assertEquals(listOf("", ""), enriched.participants.map { it.groupName })
        assertEquals(legacy.context.map { it.text }, enriched.context.map { it.text })
        assertEquals(legacy.context.map { it.after }, enriched.context.map { it.after })
        assertEquals("wxid_demo_a", legacy.speaker)
        assertEquals(enriched, AnalysisExportOrigin.enrichIdentity(enriched))
    }

    @Test fun groupIdentityEnrichmentFillsNamesWithoutReplacingSavedGroupNamesAndIgnoresWhitespace() {
        val snapshot = AnalysisExportContent(talker = "synthetic-chat@chatroom", speaker = "wxid_demo_a",
            participants = listOf(ExportIdentity("wxid_demo_a", "合成旧昵称", "demo_a", " "),
                ExportIdentity("wxid_demo_b", "合成旧昵称乙", groupName = "合成已存群昵称")))
        val enriched = AnalysisExportOrigin.enrichIdentity(snapshot, identities = groupIdentities,
            groupName = " 合成群名 ", memberGroupNames = mapOf(
                "wxid_demo_a" to " 合成新群昵称 ", "wxid_demo_b" to " 不应覆盖 "))
        assertEquals("合成群名", enriched.groupName)
        assertEquals("合成成员甲", enriched.participants[0].name)
        assertEquals("合成新群昵称", enriched.participants[0].groupName)
        assertEquals("合成已存群昵称", enriched.participants[1].groupName)
        val blankNames = AnalysisExportOrigin.enrichIdentity(snapshot.copy(groupName = " 合成原群名 "),
            groupName = "后备群名", memberGroupNames = mapOf("wxid_demo_a" to "\n"))
        assertEquals("合成原群名", blankNames.groupName)
        assertEquals("", blankNames.participants[0].groupName)
        assertEquals("合成已存群昵称", blankNames.participants[1].groupName)
    }

    @Test fun groupFallbackRetainsUnknownIdsAndNamesButNeverIncludesSelfPlaceholdersOrRoomsAsParticipants() {
        val input = AnalysisInput("合成原文", "synthetic-chat@chatroom", speaker = "wxid_demo_a", context = listOf(
            ContextMessage("wxid_demo_b", "合成无昵称"), ContextMessage("我", "合成我的前文"),
            ContextMessage("合成群昵称", "合成已知昵称"), ContextMessage("对方（群成员未知）", "合成未知"),
            ContextMessage("", "合成空发言方"), ContextMessage("对方", "合成通用发言方")))
        val origin = AnalysisExportOrigin.fromChat(input, identities = mapOf(
            "wxid_demo_b" to ContactIdentity(alias = "demo_b")))
        assertEquals("wxid_demo_a", origin.speaker)
        assertEquals(listOf(ExportIdentity("wxid_demo_a", "wxid_demo_a"),
            ExportIdentity("wxid_demo_b", "wxid_demo_b", "demo_b")), origin.participants)
        assertEquals(listOf("wxid_demo_b", "我", "合成群昵称", "对方（群成员未知）", "", "对方"),
            origin.context.map { it.speaker })
        val named = AnalysisExportOrigin.fromChat(input.copy(speaker = "合成群昵称", context = emptyList()),
            identities = groupIdentities)
        assertTrue(named.participants.isEmpty())
        assertEquals("合成群昵称", named.speaker)
    }

    @Test fun outgoingGroupTargetsRetainSelfWhileOtherSpeakersAreResolvedAndListed() {
        val input = AnalysisInput("合成我的原文", "synthetic-chat@chatroom", speaker = "我", context = listOf(
            ContextMessage("wxid_demo_b", "合成前文"), ContextMessage("我", "合成我的前文"),
            ContextMessage("wxid_demo_a", "合成后文", isAfterTarget = true), ContextMessage("对方", "合成通用前文")))
        val origin = AnalysisExportOrigin.fromChat(input, speakerName = "合成不应替换", identities = groupIdentities)
        assertEquals("我", origin.speaker)
        assertEquals(listOf("合成备注乙", "我", "合成成员甲", "对方"), origin.context.map { it.speaker })
        assertEquals(listOf("wxid_demo_b", "wxid_demo_a"), origin.participants.map { it.id })
        assertFalse(origin.participants.any { it.id == "我" || it.name == "我" })
        val onlySelf = AnalysisExportOrigin.fromChat(input.copy(context = listOf(ContextMessage("我", "合成"))))
        assertTrue(onlySelf.participants.isEmpty())
    }

    @Test fun savedParticipantsSurviveWithoutDatabaseAndDoNotTurnAsciiNicknamesIntoNewIds() {
        val content = AnalysisExportContent(talker = "synthetic-chat@chatroom", speaker = "DemoName",
            participants = listOf(ExportIdentity("wxid_demo_a", "DemoName", "demo_a"),
                ExportIdentity("wxid_demo_b", "合成成员乙", "demo_b")),
            context = listOf(ExportEntry("DemoName", "合成前文"), ExportEntry("wxid_demo_b", "合成后文", after = true)))
        val enriched = AnalysisExportOrigin.enrichIdentity(content)
        assertEquals(listOf("wxid_demo_a", "wxid_demo_b"), AnalysisExportOrigin.groupUsernames(content).toList())
        assertEquals(content.participants, enriched.participants)
        assertEquals(listOf("DemoName", "合成成员乙"), enriched.context.map { it.speaker })
        assertEquals("DemoName", enriched.speaker)
        assertEquals(enriched, AnalysisExportOrigin.enrichIdentity(enriched))
        val refreshed = AnalysisExportOrigin.enrichIdentity(content, identities = mapOf(
            "wxid_demo_b" to ContactIdentity("合成当前昵称乙")))
        assertEquals("合成当前昵称乙", refreshed.participants.last().name)
        assertEquals("demo_b", refreshed.participants.last().alias)
    }

    @Test fun groupUsernameCollectionReusesNormalizedIdsRejectsUnsafeRoomAndPlaceholderValuesAndPreservesOrder() {
        val speakers = listOf("我", "", "对方", "对方（群成员未知）", "未知成员", "synthetic-chat@chatroom",
            "bad:id", "bad id", "<bad>", "abc", "a".repeat(65), "wxid_demo_b", "wxid_demo_a", "demo_member@openim")
        val content = AnalysisExportContent(talker = "synthetic-chat@chatroom", speaker = " wxid_demo_a ",
            context = speakers.map { ExportEntry(it) })
        assertEquals(listOf("wxid_demo_a", "wxid_demo_b", "demo_member@openim"),
            AnalysisExportOrigin.groupUsernames(content).toList())
        assertEquals(emptySet<String>(), AnalysisExportOrigin.groupUsernames(content.copy(kind = "moments")))
        assertEquals(emptySet<String>(), AnalysisExportOrigin.groupUsernames(content.copy(talker = "synthetic-chat")))
        val enriched = AnalysisExportOrigin.enrichIdentity(content)
        assertEquals(listOf("wxid_demo_a", "wxid_demo_b", "demo_member@openim"), enriched.participants.map { it.id })
    }

    @Test fun singleChatAndMomentsNeverCollectGroupParticipantsEvenWhenGivenGroupIdentityMap() {
        val input = AnalysisInput("合成原文", "wxid_demo_a", context = listOf(ContextMessage("对方", "合成前文")))
        val content = AnalysisExportOrigin.fromChat(input, speakerName = "合成单聊昵称", alias = "demo_a",
            identities = groupIdentities)
        assertTrue(content.participants.isEmpty())
        assertEquals("合成单聊昵称", content.speaker)
        assertEquals("demo_a", content.alias)
        assertEquals("合成单聊昵称", content.context.single().speaker)
        assertTrue(AnalysisExportOrigin.enrichIdentity(content.copy(kind = "moments"),
            identities = groupIdentities).participants.isEmpty())
    }


    @Test fun groupDisplayNameAndMemberNamesAreWiredThroughHistoryAndWorkerExports() {
        val history = java.io.File("src/main/java/dev/jev/wechatmood/hook/ReplyDatabaseHistory.kt").readText()
        assertTrue(history.contains("internal fun groupDisplayName(talker: String, account: String = "))
        assertTrue(history.contains("SELECT conRemark, nickname FROM rcontact WHERE username = ? LIMIT 1"))
        assertTrue(history.contains("internal fun groupMemberNames(account: String, talker: String, usernames: Set<String>)"))
        assertTrue(history.contains("groupMemberLabels(account, talker, usernames).mapNotNull"))
        assertTrue(history.contains("onFailure(::contactIdentityFailed).getOrDefault(emptyMap())"))
        val saved = java.io.File("src/main/java/dev/jev/wechatmood/hook/ChatAnalysisHistory.kt").readText()
        assertTrue(saved.contains("ReplyDatabaseHistory.groupDisplayName("))
        assertTrue(saved.contains("groupName = groupName"))
        assertFalse(saved.contains("ReplyDatabaseHistory.groupMemberNames("))
        val export = java.io.File("src/main/java/dev/jev/wechatmood/report/AnalysisCardExport.kt").readText()
        assertTrue(export.contains("ReplyDatabaseHistory.groupDisplayName(input.talker, input.accountScope)"))
        assertTrue(export.contains("ReplyDatabaseHistory.groupMemberNames(account, talker, usernames)"))
        assertTrue(export.contains("AnalysisExportOrigin.enrichIdentity(snapshot"))
    }
}
