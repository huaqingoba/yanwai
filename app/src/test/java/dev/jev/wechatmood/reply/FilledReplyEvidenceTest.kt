package dev.jev.wechatmood.reply

import dev.jev.wechatmood.support.replyDrawerSources
import dev.jev.wechatmood.hook.MessageMetadata
import dev.jev.wechatmood.memory.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class FilledReplyEvidenceTest {
    private val talker = "chat-one"
    private val at = 100_000L
    private fun sent(id: Long, text: String = "嗯", time: Long = at + id) =
        MessageMetadata(1, 1, text, talker, id, time, serverId = 200 + id)

    @Test fun oneFillBindsOnceAcrossPagesAndRetries() {
        val records = JSONArray()
        val evidence = FilledReplyEvidence(records)
        evidence.filled(talker, "嗯", at)
        assertFalse(records.toString().contains(talker) || records.toString().contains("嗯"))
        val rows = listOf(sent(1, time = at - 1), sent(2).copy(isSend = 0), sent(3).copy(serverId = 0),
            sent(4).copy(type = 34), sent(5).copy(talker = "chat-two"), sent(0), sent(7), sent(6))
        assertEquals(mapOf(6L to FilledReplyEvidence.Match(null)), evidence.match(talker, 1, rows))
        val restored = FilledReplyEvidence(JSONArray(records.toString()))
        assertEquals(setOf(6L), restored.match(talker, 1, listOf(sent(6), sent(7))).keys)
        assertTrue(restored.match(talker, 1, listOf(sent(7))).isEmpty())
        assertTrue(restored.match("chat-two", 1, rows).isEmpty())
        assertTrue(FilledReplyEvidence().match(talker, 1, rows).isEmpty())
    }

    @Test fun timeWindowConsentAndBoundedHistory() {
        val records = JSONArray()
        val evidence = FilledReplyEvidence(records)
        evidence.filled(talker, "旧", at)
        repeat(256) { evidence.filled(talker, "候选$it", at + it) }
        assertEquals(256, records.length())
        assertTrue(evidence.match(talker, 1, listOf(sent(1, "旧"))).isEmpty())
        val last = sent(2, "候选255", at + 255 + FilledReplyEvidence.WINDOW_MS)
        assertTrue(evidence.match(talker, at + 256, listOf(last)).isEmpty())
        assertTrue(evidence.match(talker, 0, listOf(last)).isEmpty())
        assertTrue(evidence.match(talker, at, listOf(last.copy(createdAt = last.createdAt + 1))).isEmpty())
        assertEquals(setOf(2L), evidence.match(talker, at, listOf(last)).keys)
    }

    @Test fun onlyObservedEditsOfThePastedCandidateReachStyleLearning() {
        val candidate = "当然可以，周六见。"
        val actual = "行呀 周六见～"
        val records = JSONArray()
        val evidence = FilledReplyEvidence(records)
        val watcher = FilledReplyEvidence.DraftWatcher(candidate, { evidence.filled(talker, candidate, at) },
            { final -> evidence.edited(talker, candidate, at, final) })
        watcher.onTextChanged("无关草稿", 0, 0, 4)
        watcher.beforeTextChanged("无关草稿", 0, 4, 0)
        assertEquals(0, records.length())
        watcher.onTextChanged(candidate, 0, 0, candidate.length)
        watcher.onTextChanged(actual, 0, candidate.length, actual.length)
        watcher.beforeTextChanged(actual, 0, actual.length, 0)
        watcher.beforeTextChanged("另写的一句", 0, 5, 0)
        assertFalse(records.toString().contains(actual))
        assertTrue(evidence.match(talker, 1, listOf(sent(2, actual).copy(serverId = 0))).isEmpty())
        evidence.filled(talker, "原样采用", at + 2)
        val rows = listOf(sent(1, candidate), sent(2, actual), sent(3, "原样采用"), sent(4, "自己写的"))
        assertTrue(evidence.confirmedEdits(talker).isEmpty())
        val matches = evidence.match(talker, 1, rows)
        assertEquals(mapOf(2L to FilledReplyEvidence.Match(candidate), 3L to FilledReplyEvidence.Match(null)), matches)
        assertEquals(FilledReplyEvidence.ConfirmedEdit(candidate, actual, rows[1].createdAt, 2L),
            evidence.confirmedEdits(talker).single())
        assertTrue(records.toString().contains("sentText"))
        assertFalse(records.toString().contains(talker))
        val captured = ConversationCapture.encode(talker, "", rows.mapIndexed { i, m -> ConversationCapture.Row(i, m) },
            1, rows.map { it.messageId }.toSet(), at + 100, matches)
        val samples = (0 until captured.length()).map { ContactSample.read(captured.getJSONObject(it), 1)!! }
        val style = ContactLearning.styleOnlyRows(samples)
        assertEquals(listOf(1L, 2L, 4L), style.map { it.sent.id })
        val queue = ConversationQueue.read(ConversationQueue().append(4, style).json())
        val config = ReplySettings.fromInput("https://example.test/v1", "fake", "model")
        fun request(track: LearningTrack) = ContactModelRequest.prepare(config, queue.batch(), emptyList(), "", track = track).payload
        val messages = request(LearningTrack.STYLE).getJSONArray("messages")
        val batch = JSONObject(messages.getJSONObject(1).getString("content")).getJSONArray("messages")
        assertEquals(candidate, batch.getJSONObject(1).getString("candidate_before_edit"))
        assertEquals(actual, batch.getJSONObject(1).getString("text"))
        assertFalse(batch.getJSONObject(0).has("candidate_before_edit"))
        assertFalse(request(LearningTrack.PROFILE).toString().contains("candidate_before_edit"))
    }

    @Test fun unusedEvidencePreservesTheOriginalCaptureAndQueueBytes() {
        val rows = listOf(ConversationCapture.Row(0, sent(1)))
        val original = ConversationCapture.encode(talker, "", rows, 1, setOf(1), at + 10)
        val empty = FilledReplyEvidence().match(talker, 1, rows.map { it.message })
        val actual = ConversationCapture.encode(talker, "", rows, 1, setOf(1), at + 10, empty)
        assertArrayEquals(original.toString().toByteArray(), actual.toString().toByteArray())
        val row = actual.getJSONObject(0)
        assertTrue(row.getBoolean("authored"))
        assertFalse(row.has("candidateBeforeEdit"))
        val legacy = ContactSample.read(row, 1)!!
        assertEquals(listOf(legacy), ContactLearning.styleOnlyRows(listOf(legacy)))
        val queue = ConversationQueue().append(1, listOf(legacy)).json()
        assertFalse(queue.toString().contains("candidateBeforeEdit"))
        assertArrayEquals(queue.toString().toByteArray(), ConversationQueue.read(queue).json().toString().toByteArray())
    }

    @Test fun copiedVariantProducesStyleEvidenceOnlyWhenItsConfirmedTextChanged() {
        val original = "周六下午见。"
        val actual = "行呀 周六见～"
        val other = "那周日呢？"
        val records = JSONArray()
        val ledger = FilledReplyEvidence(records)
        var filledAt = 0L
        val candidates = FilledReplyEvidence.Candidates(listOf(other, original)) { candidate, time, finalText ->
            if (finalText == null) {
                filledAt = time
                ledger.filled(talker, candidate, time)
            } else ledger.edited(talker, candidate, time, finalText)
        }
        assertNull(candidates.watchCopy("不在生成结果里"))
        val selected = requireNotNull(candidates.watchCopy(original))
        selected.onTextChanged(other, 0, 0, other.length)
        assertEquals(0, records.length())

        fun send(watcher: FilledReplyEvidence.DraftWatcher, id: Long, text: String): ContactSample {
            watcher.onTextChanged(original, 0, 0, original.length)
            if (text != original) watcher.onTextChanged(text, 0, original.length, text.length)
            watcher.beforeTextChanged(text, 0, text.length, 0)
            val bubble = sent(id, text, filledAt + 1)
            val matches = ledger.match(talker, 1, listOf(bubble))
            val row = ConversationCapture.encode(talker, "", listOf(ConversationCapture.Row(0, bubble)),
                1, setOf(id), bubble.createdAt, matches).getJSONObject(0)
            return requireNotNull(ContactSample.read(row, 1))
        }
        val edited = send(selected, 1, actual)
        val verbatim = send(requireNotNull(candidates.watchCopy(original)), 2, original)
        assertEquals(original, edited.sent.candidateBeforeEdit)
        assertEquals(actual, edited.sent.text)
        assertNull(verbatim.sent.candidateBeforeEdit)
        assertEquals(listOf(edited), ContactLearning.styleOnlyRows(listOf(edited, verbatim)))
    }

    @Test fun hostConnectsAcceptedGenerationAndClipboardSelectionToDraftCapture() {
        val ui = replyDrawerSources()
        val accepted = ui.substringAfter("if (!accepted) return@launch").substringBefore("} catch")
        assertTrue(accepted.contains("registerCandidates(composition.result)"))
        val copy = ui.substringAfter(".setPrimaryClip(").substringBefore("val footerActions")
        assertTrue(copy.contains("candidates?.watchCopy(text)"))
        assertTrue(copy.contains("input.addTextChangedListener(watcher)"))
        assertTrue(ui.contains("VisibleChatCapture.recordDraft(activity, account, owner.talker, candidate, filledAt, finalText)"))
    }
}
