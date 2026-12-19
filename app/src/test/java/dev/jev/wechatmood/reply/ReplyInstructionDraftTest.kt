package dev.jev.wechatmood.reply

import dev.jev.wechatmood.core.AnalysisCacheKey
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Properties
import java.util.concurrent.TimeUnit

class ReplyInstructionDraftTest {
    @get:Rule val folder = TemporaryFolder()
    private val account = AnalysisCacheKey.digest("account-a")
    private val context = ReplyContext("wxid_alice", listOf(ReplyMessage(1, "对方", 1, "周末有空吗？")))

    // Reload the file on every read, so reopening cannot accidentally pass through an in-memory cache.
    private class DiskPrefs(private val file: File) {
        var failWrites = false
        var writes = 0
        private fun values() = Properties().apply { file.inputStream().use(::load) }
        fun read(key: String): String? = values().getProperty(key)
        fun write(key: String, text: String?): Boolean {
            writes++
            if (failWrites) return false
            val values = values()
            if (text == null) values.remove(key) else values.setProperty(key, text)
            file.outputStream().use { values.store(it, null) }
            return true
        }
    }

    private fun open(prefs: DiskPrefs, account: String? = this.account, talker: String = context.talker) =
        ReplyInstructionDraft(account, talker, prefs::read, prefs::write)

    @Test fun savedInstructionIsRestoredWhenPanelStateReopens() {
        val file = folder.newFile()
        val original = open(DiskPrefs(file))
        original.text = "  委婉拒绝\n别太正式  "
        assertTrue(original.hasChanges)
        original.save()
        assertFalse(original.hasChanges)

        val reopened = open(DiskPrefs(file))
        assertEquals(original.text, reopened.text)
        assertFalse(reopened.hasChanges)
        assertTrue(reopened.hasContent)
    }

    @Test fun clearedInstructionIsNotRestoredEvenWhenPreviousReplyRemainsCached() {
        val file = folder.newFile()
        val prefs = DiskPrefs(file)
        val original = open(prefs)
        original.text = "委婉拒绝"
        original.save()
        val history = ReplyHistory().apply {
            remember(RememberedReply(context, ReplySuggestion(listOf("下次吧"), "回应邀约"), original.text))
        }

        val current = open(DiskPrefs(file))
        current.text = ""
        assertTrue(current.hasContent) // The saved value still needs confirmation even if the editor is empty.
        current.clear()
        assertEquals("", current.text)
        assertFalse(current.hasChanges)
        assertFalse(current.hasContent)
        assertNull(prefs.read(requireNotNull(ReplyInstructionDraft.storageKey(account, context.talker))))
        assertEquals("", open(DiskPrefs(file)).text)
        assertEquals("委婉拒绝", history.recall(context.talker)!!.direction)
    }

    @Test fun unsavedEditsReachGenerationWithoutChangingSavedInstruction() = runBlocking {
        val file = folder.newFile()
        val current = open(DiskPrefs(file))
        current.text = "自然一点"
        current.save()
        current.text = "这次委婉拒绝，不要答应邀约"

        MockWebServer().use { server ->
            val reply = JSONObject().put("replies", JSONArray(listOf("这周有安排了，下次吧"))).put("reason", "回应邀约")
            val envelope = JSONObject().put("choices", JSONArray().put(JSONObject().put("finish_reason", "stop")
                .put("message", JSONObject().put("content", reply.toString()))))
            server.enqueue(MockResponse().setBody(envelope.toString()))
            val config = ReplySettings.fromInput(server.url("/v1").toString(), "key", "test-model", variants = 1)
            ReplyHttpClient().generate(config, context, "", current.text, "")
            val request = requireNotNull(server.takeRequest(5, TimeUnit.SECONDS))
            val messages = JSONObject(request.body.readUtf8()).getJSONArray("messages")
            val evidence = JSONObject(messages.getJSONObject(messages.length() - 1).getString("content"))
            assertEquals(current.text, evidence.getString("direction"))
        }

        assertTrue(current.hasChanges)
        assertEquals("自然一点", open(DiskPrefs(file)).text)
    }

    @Test fun saveAvailabilityTracksExactEditsAndReturningToSavedText() {
        val current = open(DiskPrefs(folder.newFile()))
        assertFalse(current.hasChanges)
        current.text = "简短一点"
        current.save()
        current.text = "简短一点 "
        assertTrue(current.hasChanges)
        current.text = "简短一点"
        assertFalse(current.hasChanges)
        current.text = ""
        assertTrue(current.hasChanges)
        current.save()
        assertFalse(current.hasChanges)
        assertFalse(current.hasContent)
    }

    @Test fun instructionsAreIsolatedByAccountTalkerAndGroup() {
        val prefs = DiskPrefs(folder.newFile())
        val otherAccount = AnalysisCacheKey.digest("account-b")
        open(prefs).apply { text = "给甲的补充"; save() }
        open(prefs, talker = "wxid_bob").apply { text = "给乙的补充"; save() }
        open(prefs, account = otherAccount).apply { text = "另一个账号的补充"; save() }
        open(prefs, talker = "123@chatroom").apply { text = "群聊的补充"; save() }

        open(prefs).clear()
        assertEquals("", open(prefs).text)
        assertEquals("给乙的补充", open(prefs, talker = "wxid_bob").text)
        assertEquals("另一个账号的补充", open(prefs, account = otherAccount).text)
        assertEquals("群聊的补充", open(prefs, talker = "123@chatroom").text)
        assertTrue(requireNotNull(ReplyInstructionDraft.storageKey(account, context.talker))
            .matches(Regex("reply_instruction_[0-9a-f]{64}")))
    }

    @Test fun failedSaveAndClearKeepEditsAndLastSavedContentForRetry() {
        val prefs = DiskPrefs(folder.newFile())
        val current = open(prefs)
        current.text = "已保存"
        current.save()
        current.text = "未保存的修改"
        prefs.failWrites = true
        val saveError = assertThrows(IllegalStateException::class.java) { current.save() }
        assertTrue(saveError.message.orEmpty().contains("写入本地存储失败"))
        assertTrue(current.hasChanges)
        assertEquals("已保存", open(prefs).text)

        val clearError = assertThrows(IllegalStateException::class.java) { current.clear() }
        assertTrue(clearError.message.orEmpty().contains("删除本地存储失败"))
        assertEquals("未保存的修改", current.text)
        assertTrue(current.hasChanges)
        assertEquals("已保存", open(prefs).text)
        current.text = "已保存"
        assertFalse(current.hasChanges)

        prefs.failWrites = false
        current.clear()
        assertEquals("", open(prefs).text)
    }

    @Test fun unverifiedAccountKeepsDraftLocalAndCanStillClearIt() {
        val prefs = DiskPrefs(folder.newFile())
        val current = open(prefs, account = null)
        assertEquals("", current.text)
        current.text = "本次仍可使用"
        val error = assertThrows(IllegalStateException::class.java) { current.save() }
        assertTrue(error.message.orEmpty().contains("尚未确认"))
        assertEquals("本次仍可使用", current.text)
        assertTrue(current.hasChanges)
        current.clear()
        assertEquals("", current.text)
        assertFalse(current.hasChanges)
        assertEquals(0, prefs.writes)
    }
}
