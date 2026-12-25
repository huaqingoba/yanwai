package dev.jev.wechatmood.memory

import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject

class ProfileFactReviewTest {
    private fun candidate() = UnconfirmedProfileFact("candidate-key", "居住地", "现居杭州", setOf(10586560L),
        ProfileEvidence.INVALID_EVIDENCE)

    @Test fun confirmWritesManualFactAndRemovesCandidate() {
        val row = JSONObject().put("account", "test")
        val pending = candidate()
        ProfileEvidenceReview.record(row, listOf(pending))
        val source = ProfileSource(10586560L, "对方", 1234L, "我现在住杭州", complete = true)
        val fact = requireNotNull(ProfileFactReview.resolve(row, pending, true, listOf(source)))

        assertTrue(fact.manual)
        assertEquals(1, fact.support)
        assertEquals(10586560L, fact.messageId)
        assertEquals("我现在住杭州", fact.quote)
        assertEquals(fact, MemoryStorage.book(row).facts[fact.key])
        assertTrue(ProfileFactReview.candidates(row).isEmpty())
        assertEquals("confirmed", row.getJSONObject(ProfileFactReview.DECISIONS).getString(pending.key))
    }

    @Test fun ignorePersistsDecisionWithoutAddingFact() {
        val row = JSONObject().put("account", "test")
        val pending = candidate()
        ProfileEvidenceReview.record(row, listOf(pending))
        assertNull(ProfileFactReview.resolve(row, pending, false))

        assertTrue(MemoryStorage.book(row).facts.isEmpty())
        assertTrue(ProfileFactReview.candidates(row).isEmpty())
        assertEquals("ignored", row.getJSONObject(ProfileFactReview.DECISIONS).getString(pending.key))
    }

    @Test fun evidenceKeepsInvalidReasonAndShowsSavedQuoteWhenOriginalIsMissing() {
        val row = JSONObject().put("account", "test")
        val pending = candidate()
        ProfileEvidenceReview.record(row, listOf(pending))
        val evidence = ProfileFactReview.evidence(row, candidate = pending)

        assertEquals(ProfileEvidence.INVALID_EVIDENCE, evidence.reason)
        assertEquals(10586560L, evidence.sources.single().id)
        assertNull(evidence.sources.single().text)
    }

    private val wxid = "wxid_member_1234"
    private fun privateRow() = JSONObject().put("account", "test").put("talker", wxid)
    private fun savedFact(text: String = "原来住苏州", manual: Boolean = false) =
        MemoryFact("居住地", text, "我住苏州", "对方", 10, 100, manual = manual,
            supportIds = setOf(10), evidenceSources = listOf(FactEvidenceSource(10, 100, "对方", "我住苏州")))
    private fun store(row: JSONObject, fact: MemoryFact) {
        MemoryStorage.storeBook(row, MemoryBook(mutableMapOf(fact.key to fact)))
    }

    @Test fun duplicateLegacyTopicUpdatesTextEvidenceHistoryAndClearsBothPendingKeys() {
        val row = privateRow()
        val old = savedFact()
        val pending = candidate()
        val book = MemoryBook(mutableMapOf(old.key to old))
        book.pending[old.key] = MemoryChange(old.copy(text = pending.text))
        book.pending[pending.key] = MemoryChange(old)
        book.processed.record(listOf(7, 8))
        MemoryStorage.storeBook(row, book)
        ProfileEvidenceReview.record(row, listOf(pending))

        val confirmed = requireNotNull(ProfileFactReview.resolve(row, pending, true,
            listOf(ProfileSource(10586560, "对方", 200, "我现在住杭州"))))
        val saved = MemoryStorage.book(row)

        assertEquals(1, saved.facts.size)
        assertEquals(old.key, confirmed.key)
        assertEquals("现居杭州", confirmed.text)
        assertTrue(confirmed.manual)
        assertEquals(setOf(10L, 10586560L), confirmed.supportIds)
        assertEquals(setOf(10L, 10586560L), confirmed.evidenceSources.map { it.id }.toSet())
        assertEquals(listOf(old.text, pending.text), confirmed.versions.map { it.text })
        assertEquals(10586560L, confirmed.messageId)
        assertEquals(200L, confirmed.time)
        assertTrue(saved.pending.isEmpty())
        assertTrue(7L in saved.processed)
        assertTrue(ProfileFactReview.candidates(row).isEmpty())
        assertEquals("confirmed", row.getJSONObject(ProfileFactReview.DECISIONS).getString(pending.key))
    }

    @Test fun matchingTopicKeepsStableFactIdAndUsesNewestReferencedMessage() {
        val row = privateRow()
        val old = savedFact().copy(factId = "home-v2")
        store(row, old)
        val pending = candidate().copy(sourceIds = setOf(11, 12))
        ProfileEvidenceReview.record(row, listOf(pending))
        val confirmed = requireNotNull(ProfileFactReview.resolve(row, pending, true, listOf(
            ProfileSource(11, "对方", 250, "现在在杭州"), ProfileSource(12, "对方", 200, "搬到杭州了"))))

        assertEquals("home-v2", confirmed.factId)
        assertEquals(old.key, confirmed.key)
        assertEquals(11L, confirmed.messageId)
        assertEquals(250L, confirmed.time)
        assertEquals("现在在杭州", confirmed.quote)
        assertEquals(1, MemoryStorage.book(row).facts.size)
    }

    @Test fun manualTextFlagsAndHistorySurviveDifferentCandidateWhileEvidenceMerges() {
        val row = privateRow()
        val manual = savedFact("用户手改：长期住杭州", true).copy(important = true, longTerm = true)
        val old = manual.copy(versions = listOf(manual.version(150)))
        store(row, old)
        val pending = candidate().copy(text = "住在成都")
        ProfileEvidenceReview.record(row, listOf(pending))
        val confirmed = requireNotNull(ProfileFactReview.resolve(row, pending, true,
            listOf(ProfileSource(10586560, "对方", 300, "我准备去成都住"))))

        assertEquals(old.text, confirmed.text)
        assertTrue(confirmed.important)
        assertEquals(true, confirmed.longTerm)
        assertEquals(old.versions, confirmed.versions.take(old.versions.size))
        assertEquals(old.text, confirmed.versions.last().text)
        assertEquals(setOf(10L, 10586560L), confirmed.supportIds)
        assertTrue(ProfileFactReview.candidates(row).isEmpty())
    }

    @Test fun emptyAndInvalidExternalSourcesKeepPrivateOwnershipAndDoNotInventQuotes() {
        for (sources in listOf(emptyList(), listOf(ProfileSource(999, "我", 900, "无关原文")),
            listOf(ProfileSource(10586560, "未知")))) {
            val row = privateRow()
            val pending = candidate()
            ProfileEvidenceReview.record(row, listOf(pending))
            val confirmed = requireNotNull(ProfileFactReview.resolve(row, pending, true, sources))
            assertEquals("对方", confirmed.speaker)
            assertEquals(wxid, confirmed.wxid)
            assertEquals("", confirmed.quote)
            assertTrue(confirmed.evidenceSources.isEmpty())
            assertEquals(0L, confirmed.time)
        }
    }

    @Test fun legacyUnknownPrivateFactIsReattributedInsteadOfDuplicated() {
        val row = privateRow()
        val old = savedFact().copy(speaker = "未知")
        store(row, old)
        val pending = candidate()
        ProfileEvidenceReview.record(row, listOf(pending))
        val confirmed = requireNotNull(ProfileFactReview.resolve(row, pending, true))
        assertEquals(old.key, confirmed.key)
        assertEquals("对方", confirmed.speaker)
        assertEquals(wxid, confirmed.wxid)
        assertEquals(1, MemoryStorage.book(row).facts.size)
    }

    @Test fun groupCandidateAttributionSurvivesMissingOriginalsAndJsonRoundTrip() {
        val row = JSONObject().put("talker", "room@chatroom").put("account", "test")
        val pending = UnconfirmedProfileFact.read(candidate().copy(speaker = "群成员 · $wxid").json())
        ProfileEvidenceReview.record(row, listOf(pending))
        val confirmed = requireNotNull(ProfileFactReview.resolve(row, pending, true))
        assertEquals("群成员 · $wxid", confirmed.speaker)
        assertEquals(wxid, confirmed.wxid)
        assertTrue(confirmed.quote.isBlank())
        assertTrue(ProfileFactReview.candidates(row).isEmpty())
    }

    @Test fun groupAttributionCanUseSourceMetadataWithoutTextOrAnExternalOriginal() {
        for (external in listOf(false, true)) {
            val row = JSONObject().put("talker", "room@chatroom").put("account", "test")
            val pending = candidate()
            ProfileEvidenceReview.record(row, listOf(pending))
            val source = ProfileSource(10586560, "群成员 · $wxid", 200)
            if (!external) row.put(LearningTrack.PROFILE.historyField, org.json.JSONArray().put(
                JSONObject().put("id", source.id).put("speaker", source.speaker).put("time", source.time)))
            val confirmed = requireNotNull(ProfileFactReview.resolve(row, pending, true, if (external) listOf(source) else emptyList()))
            assertEquals(source.speaker, confirmed.speaker)
            assertEquals(source.time, confirmed.time)
            assertEquals("", confirmed.quote)
        }
    }

    @Test fun oldGroupCandidateCanRecoverMemberFromTheSameSavedEvidenceId() {
        val row = JSONObject().put("talker", "room@chatroom").put("account", "test")
        val old = savedFact().copy(speaker = "群成员 · $wxid", messageId = 10586560,
            evidenceSources = emptyList(), supportIds = setOf(10586560))
        store(row, old)
        val pending = candidate()
        ProfileEvidenceReview.record(row, listOf(pending))
        val confirmed = requireNotNull(ProfileFactReview.resolve(row, pending, true))
        assertEquals("群成员 · $wxid", confirmed.speaker)
        assertEquals(old.key, confirmed.key)
        assertEquals(1, MemoryStorage.book(row).facts.size)
        val evidence = ProfileFactReview.evidence(row, fact = confirmed)
        assertNull(evidence.sources.first { it.id == 10586560L }.text)
    }

    @Test fun ambiguousGroupSourcesFailWithoutChangingCandidateOrPublishingUnknownOwner() {
        val row = JSONObject().put("talker", "room@chatroom").put("account", "test")
        val pending = candidate().copy(sourceIds = setOf(11, 12))
        ProfileEvidenceReview.record(row, listOf(pending))
        val before = row.toString()
        assertThrows(IllegalStateException::class.java) {
            ProfileFactReview.resolve(row, pending, true, listOf(
                ProfileSource(11, "群成员 · wxid_member_a", 100, "甲的原话"),
                ProfileSource(12, "群成员 · wxid_member_b", 200, "乙的原话")))
        }
        assertEquals(before, row.toString())
        assertEquals(listOf(pending), ProfileFactReview.candidates(row))
        assertTrue(MemoryStorage.book(row).facts.isEmpty())
    }

    @Test fun repeatingConfirmedCandidateDoesNotAddVersionsOrEvidenceAgain() {
        val row = privateRow()
        val pending = candidate()
        ProfileEvidenceReview.record(row, listOf(pending))
        ProfileFactReview.resolve(row, pending, true)
        val once = row.toString()
        ProfileFactReview.resolve(row, pending, true)
        assertEquals(once, row.toString())
    }

    @Test fun confirmationPublishesMatchingDraftWithoutResurrectingCandidateWhenDiscarded() {
        val row = privateRow()
        val old = savedFact().copy(factId = "draft-home")
        ProfileTidyPreview.begin(row, true)
        val draft = ProfileTidyPreview.working(row)
        store(draft, old)
        val pending = candidate()
        ProfileEvidenceReview.record(draft, listOf(pending))
        ProfileTidyPreview.saveWorking(row, draft)
        ProfileTidyPreview.finish(row)
        val id = requireNotNull(ProfileTidyPreview.result(row)).id

        ProfileFactReview.resolve(row, pending, true)
        assertEquals(old.key, MemoryStorage.book(row).facts.values.single().key)
        assertTrue(ProfileFactReview.candidates(row).isEmpty())
        assertTrue(ProfileEvidenceReview.read(ProfileTidyPreview.working(row)).isEmpty())
        assertTrue(MemoryStorage.book(ProfileTidyPreview.working(row)).facts.values.single().manual)
        ProfileTidyPreview.discard(row, id)
        assertTrue(ProfileFactReview.candidates(row).isEmpty())
        assertEquals("现居杭州", MemoryStorage.book(row).facts.values.single().text)
    }


    @Test fun duplicateTopicOnAnotherWxidSourceRowMergesIntoOneAggregatedFact() {
        val private = privateRow()
        val groupFact = MemoryFact("居住地", "原来住苏州", "住苏州", "群成员 · $wxid", 10, 100,
            factId = "member-home", supportIds = setOf(10))
        val group = JSONObject().put("account", "test").put("talker", "room@chatroom")
        store(group, groupFact)
        val pending = candidate().copy(speaker = "对方")
        ProfileEvidenceReview.record(private, listOf(pending))

        val changed = ProfileFactReview.change("private", private, listOf(ProfileDocument("group", group)), pending,
            confirm = true, sources = listOf(ProfileSource(10586560, "对方", 200, "我现在住杭州")))
        val savedGroup = changed.rows.getValue("group")
        val savedFact = MemoryStorage.book(savedGroup).facts.values.single()
        val savedPrivate = changed.rows.getValue("private")
        val aggregate = WxidProfiles.aggregate("private", savedPrivate,
            listOf(ProfileDocument("group", savedGroup), ProfileDocument("private", savedPrivate)))

        assertEquals(groupFact.key, savedFact.key)
        assertEquals("群成员 · $wxid", savedFact.speaker)
        assertEquals("现居杭州", savedFact.text)
        assertEquals(setOf(10L, 10586560L), savedFact.supportIds)
        assertEquals(1, aggregate.size)
        assertEquals(1, aggregate.single().origins.size)
        assertTrue(ProfileFactReview.candidates(savedPrivate).isEmpty())
        assertEquals("confirmed", savedPrivate.getJSONObject(ProfileFactReview.DECISIONS).getString(pending.key))
    }

    @Test fun batchConfirmationKeepsFailedCandidateAndCommitsOnlySuccessfulSiblings() {
        val row = privateRow()
        val good = candidate()
        val invalid = candidate().copy(key = "invalid-candidate", topic = "近期打算", text = "", sourceIds = setOf(11))
        ProfileEvidenceReview.record(row, listOf(good, invalid))

        val result = ProfileFactReview.confirmAll("local", row, emptyList(), listOf(
            ProfileFactReview.Confirmation(good, listOf(ProfileSource(10586560, "对方", 200, "我现在住杭州"))),
            ProfileFactReview.Confirmation(invalid, listOf(ProfileSource(11, "对方", 201, "去杭州")))))
        val saved = result.rows.getValue("local")

        assertEquals(listOf(good.key), result.confirmed)
        assertTrue(result.failures.containsKey(invalid.key))
        assertEquals(1, MemoryStorage.book(saved).facts.size)
        assertEquals(listOf(invalid), ProfileFactReview.candidates(saved))
        assertEquals("confirmed", saved.getJSONObject(ProfileFactReview.DECISIONS).getString(good.key))
        assertFalse(saved.getJSONObject(ProfileFactReview.DECISIONS).has(invalid.key))
    }

    @Test fun fourLegacyPreviewCandidatesConfirmTogetherAndClearTheReview() {
        val row = privateRow()
        val oldPlan = savedFact("计划下个月回家过年").copy(topic = "近期打算")
        val oldWish = savedFact("最近想休息").copy(topic = "近期想法")
        val oldPhone = savedFact("使用苹果手机").copy(topic = "手机使用近况")
        store(row, oldPlan)
        val book = MemoryStorage.book(row)
        book.facts[oldWish.key] = oldWish
        book.facts[oldPhone.key] = oldPhone
        MemoryStorage.storeBook(row, book)
        val candidates = listOf(
            UnconfirmedProfileFact("plan-a", "近期打算", "元旦去爬泰山", setOf(10640767L, 10644723L)),
            UnconfirmedProfileFact("plan-b", "近期打算", "提议一起爬山", setOf(10644724L, 10644903L)),
            UnconfirmedProfileFact("wish", "近期想法", "想赚钱", setOf(10644952L)),
            UnconfirmedProfileFact("phone", "手机使用近况", "已有全能签", setOf(10645090L, 10645093L)),
        )
        ProfileEvidenceReview.record(row, candidates)
        val result = ProfileFactReview.confirmAll("local", row, emptyList(), candidates.map(ProfileFactReview::Confirmation))
        val saved = result.rows.getValue("local")
        assertEquals(candidates.map { it.key }, result.confirmed)
        assertTrue(result.failures.isEmpty())
        assertTrue(ProfileFactReview.candidates(saved).isEmpty())
        assertEquals(3, MemoryStorage.book(saved).facts.size)
        assertTrue(MemoryStorage.book(saved).facts.values.all { it.manual })
        assertEquals(candidates.map { it.key }.toSet(), saved.getJSONObject(ProfileFactReview.DECISIONS).keys().asSequence().toSet())
    }

    @Test fun matchingIndependentManualEntryKeepsItsTextAndReceivesCandidateEvidence() {
        val row = privateRow()
        val entry = savedFact("用户手改的居住地说明", true).copy(entryId = "manual-home")
        store(row, entry)
        val pending = candidate()
        ProfileEvidenceReview.record(row, listOf(pending))

        val confirmed = requireNotNull(ProfileFactReview.resolve(row, pending, true,
            listOf(ProfileSource(10586560, "对方", 200, "我现在住杭州"))))
        val saved = MemoryStorage.book(row).facts.getValue(entry.key)

        assertEquals(entry.key, confirmed.key)
        assertEquals(entry.text, saved.text)
        assertEquals(entry.entryId, saved.entryId)
        assertEquals(setOf(10L, 10586560L), saved.supportIds)
        assertTrue(saved.manual)
        assertTrue(ProfileFactReview.candidates(row).isEmpty())
    }

}
