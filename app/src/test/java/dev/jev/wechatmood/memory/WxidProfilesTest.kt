package dev.jev.wechatmood.memory

import dev.jev.wechatmood.hook.MessageMetadata
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WxidProfilesTest {
    private val wxid = "wxid_member_1234"

    private fun fact(speaker: String, text: String, time: Long, manual: Boolean = false,
        relation: FactRelation? = null) = MemoryFact("居住地", text, text, speaker, time, time,
        manual = manual, support = 2, factId = "member-home", relation = relation)

    private fun row(talker: String, name: String, book: MemoryBook) = JSONObject()
        .put("talker", talker).put("account", "account-scope").put("name", name).apply {
            MemoryStorage.storeBook(this, book)
        }

    @Test fun memberWxidAcceptsOnlyUsernameShapedGroupSpeakers() {
        assertEquals("wxid_member_1234", memberWxid("群成员 · wxid_member_1234"))
        assertEquals("custom.Name-42", memberWxid("群成员 · custom.Name-42"))
        for (speaker in listOf("对方", "群成员 · 未知", "群成员 · 未知成员", "群成员 · 小林", "群成员 · display name",
            "群成员 · 中文名字", "群成员 · abc", "群成员 · room@chatroom")) assertNull(memberWxid(speaker))
    }

    @Test fun messagePrefixRemainsTheIdentityAndLocalLabelIsOnlyDisplayMetadata() {
        val message = MessageMetadata(1, 0, "$wxid:\n刚搬到杭州", "room@chatroom", 7, 70)
        assertEquals(wxid, message.speaker())
        val encoded = ConversationCapture.encode("room@chatroom", "群聊", listOf(
            ConversationCapture.Row(0, message, speakerLabel = "阿青")), 1, emptySet(), observedAt = 80)
            .getJSONObject(0)
        assertEquals("群成员 · $wxid", encoded.getString("speaker"))
        assertEquals("阿青", encoded.getString("memberName"))
        assertEquals(wxid, memberWxid(encoded.getString("speaker")))
    }

    @Test fun groupFactsCarryWxidWhileUnknownAndDisplayNamesStayUnbound() {
        val group = JSONObject().put("talker", "room@chatroom")
        val known = fact("群成员 · $wxid", "$wxid：现居杭州", 100)
        val unknown = fact("群成员 · 未知", "未知：喜欢散步", 101)
        val displayName = fact("群成员 · 小林", "小林：在杭州", 102)
        MemoryStorage.applyProfileBatch(group, listOf(MemoryChange(known), MemoryChange(unknown), MemoryChange(displayName)),
            listOf(100, 101, 102), 200, isGroup = true)
        val saved = MemoryStorage.book(group).facts.values.associateBy { it.messageId }
        assertEquals(wxid, saved.getValue(100).wxid)
        assertNull(saved.getValue(101).wxid)
        assertNull(saved.getValue(102).wxid)
    }

    @Test fun crossGroupAndPrivateFactsAggregateOnceAndRetainEverySourceLabel() {
        val groupA = row("alpha@chatroom", "周末群", MemoryBook(mutableMapOf(
            fact("群成员 · $wxid", "$wxid：现居杭州", 100).let { it.key to it }
        )))
        val groupB = row("beta@chatroom", "读书群", MemoryBook(mutableMapOf(
            fact("群成员 · $wxid", "$wxid：现居杭州。", 110).copy(support = 1).let { it.key to it }
        )))
        val private = row(wxid, "阿青", MemoryBook(mutableMapOf(
            fact("对方", "现居杭州", 120).copy(support = 3).let { it.key to it }
        )))
        val docs = listOf(ProfileDocument("book.group-a", groupA), ProfileDocument("book.group-b", groupB),
            ProfileDocument("book.private", private))

        val merged = WxidProfiles.aggregate("book.private", private, docs)

        assertEquals(1, merged.size)
        assertEquals("现居杭州", merged.single().text)
        assertEquals(wxid, merged.single().wxid)
        assertEquals(3, merged.single().origins.size)
        assertEquals(setOf("来自群聊 · 周末群", "来自群聊 · 读书群", "来自私聊 · 阿青"),
            merged.single().origins.map { it.label }.toSet())
        val prompt = MemoryTurn(merged, emptyList()).contextPrefixJson().toString()
        assertTrue(prompt.contains("现居杭州"))
        assertTrue(prompt.contains("来自群聊 · 周末群"))
        assertTrue(MemoryTurn(merged, emptyList()).analysisContactProfile().contains("来自私聊 · 阿青"))
    }

    @Test fun aNewerAutomaticFactCannotReplaceAUserCorrectedPersonFact() {
        val manual = fact("对方", "用户修正：长期住在杭州", 200, manual = true)
        val automatic = fact("群成员 · $wxid", "$wxid：搬到成都", 300, relation = FactRelation.STATE_UPDATE)
        val private = row(wxid, "阿青", MemoryBook(mutableMapOf(manual.key to manual)))
        val group = row("room@chatroom", "同学群", MemoryBook(mutableMapOf(automatic.key to automatic)))

        val merged = WxidProfiles.aggregate("book.private", private, listOf(
            ProfileDocument("book.private", private), ProfileDocument("book.group", group))).single()

        assertTrue(merged.manual)
        assertEquals("用户修正：长期住在杭州", merged.text)
        assertTrue(merged.origins.size == 2)
    }

    @Test fun oldFactsWithoutExplicitWxidStillReadFromTheirOriginalGroupRow() {
        val legacyFact = fact("群成员 · $wxid", "$wxid：爱吃清淡", 50)
        val book = MemoryBook(mutableMapOf(legacyFact.key to legacyFact))
        val group = row("room@chatroom", "朋友群", book)
        val stored = JSONObject(group.getString("book"))
        stored.getJSONArray("facts").getJSONObject(0).remove("wxid")
        group.put("book", stored.toString())

        val restored = MemoryStorage.book(group).facts.values.single()
        val private = row(wxid, "阿青", MemoryBook())
        val aggregate = WxidProfiles.aggregate("book.private", private,
            listOf(ProfileDocument("book.group", group), ProfileDocument("book.private", private)))

        assertEquals(wxid, restored.wxid)
        assertEquals("爱吃清淡", aggregate.single().text)
        assertFalse(aggregate.single().origins.isEmpty())
    }
}
