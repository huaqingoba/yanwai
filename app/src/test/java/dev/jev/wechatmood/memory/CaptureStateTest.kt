package dev.jev.wechatmood.memory

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CaptureStateTest {
    private val style = LearningTrack.STYLE
    private val profile = LearningTrack.PROFILE
    private val global = 1_000L
    private val talker = "wxid_a"

    private fun row(captureSince: Long?) = JSONObject().apply {
        put("talker", talker)
        if (captureSince != null) put("captureSince", captureSince)
    }

    @Test fun missingRowIsNotAccumulating() {
        for (track in LearningTrack.entries) assertFalse(ContactLearning.captureState(track, global, null))
    }

    @Test fun positiveMarkerOrInheritedDefaultIsOn() {
        for (track in LearningTrack.entries) {
            assertTrue(ContactLearning.captureState(track, global, row(2_000L)))
            assertTrue(ContactLearning.captureState(track, global, row(null)))
        }
    }

    @Test fun zeroNegativeOrGlobalOffAreOff() {
        for (track in LearningTrack.entries) {
            assertFalse(ContactLearning.captureState(track, global, row(0L)))
            assertFalse(ContactLearning.captureState(track, global, row(-2_000L)))
            assertFalse(ContactLearning.captureState(track, 0L, row(2_000L)))
        }
    }

    @Test fun legacyCaptureSinceMigratesBothTracksOnFirstWrite() {
        for (legacy in listOf(2_000L, 0L, -2_000L)) {
            val contact = row(legacy)
            for (track in LearningTrack.entries) {
                assertEquals(legacy.coerceAtLeast(0L), MemoryStorage.captureSince(track, global, contact))
                assertFalse(contact.has(track.captureField))
            }
            val saved = JSONObject(MemoryStorage.encodeRow(contact, global))
            assertEquals(legacy, saved.getLong("styleCaptureSince"))
            assertEquals(legacy, saved.getLong("profileCaptureSince"))
            assertFalse(saved.has("captureSince"))
            assertEquals(talker, saved.getString("talker"))
        }
    }

    @Test fun firstTogglePreservesTheOtherLegacyEpochAndExplicitFieldsTakePrecedence() {
        for (track in LearningTrack.entries) {
            val other = LearningTrack.entries.single { it != track }
            val contact = row(2_000L)
            assertTrue(MemoryStorage.updateCapture(track, global, contact, false, 3_000L))
            assertFalse(ContactLearning.captureState(track, global, contact))
            val migrated = JSONObject(MemoryStorage.encodeRow(contact, global))
            assertEquals(-3_000L, migrated.getLong(track.captureField))
            assertEquals(2_000L, migrated.getLong(other.captureField))
            assertTrue(MemoryStorage.updateCapture(track, global, migrated, true, 3_000L))
            assertEquals(3_001L, MemoryStorage.captureSince(track, global, migrated))
            assertFalse(MemoryStorage.updateCapture(track, global, migrated, true, 4_000L))
            assertEquals(3_001L, migrated.getLong(track.captureField))
            assertEquals(2_000L, MemoryStorage.captureSince(other, global, migrated))
        }
    }

    private fun payload(observedAt: Long = 5_000L): String {
        val data = JSONArray()
        for (id in 1..(2 * ConversationQueue.MIN_THRESHOLD)) {
            val own = id % 2 == 0
            data.put(JSONObject().put("talker", talker).put("id", id).put("time", id)
                .put("speaker", if (own) "我" else "对方").put("authored", own)
                .put("kind", "text").put("text", "消息$id").put("observedAt", observedAt))
        }
        return data.toString()
    }

    private fun collect(track: LearningTrack, contact: JSONObject, since: Long, data: String) =
        ContactLearning.collectRows(track, global, contact, talker, since, (2 * ConversationQueue.MIN_THRESHOLD).toLong(), data) {
            error("unexpected image")
        }

    private fun verifySingleTrack(enabled: LearningTrack, disabled: LearningTrack, expectedIds: List<Long>) {
        val contact = row(0L)
        val since = 2_000L
        MemoryStorage.updateCapture(enabled, global, contact, true, since)
        val data = payload()
        val active = requireNotNull(collect(enabled, contact, since, data))
        assertEquals(expectedIds, active.acceptedIds.toList())
        assertEquals(expectedIds, active.queue.pending.map { it.sent.id })
        assertTrue(ContactLearning.hasWork(enabled, global, contact, active.queue, ConversationQueue.MIN_THRESHOLD))
        assertFalse(contact.has(disabled.queueField))
        assertNull(collect(disabled, contact, 0, data))
        assertNull(collect(disabled, contact, since, data))

        // Even a persisted, previously ready queue must stay idle when recovery or a threshold change runs.
        contact.put(disabled.queueField, active.queue.json())
        val backlog = ConversationQueue.read(contact.getJSONObject(disabled.queueField))
        assertTrue(backlog.ready(5_000L))
        assertFalse(ContactLearning.hasWork(disabled, global, contact, backlog, ConversationQueue.MIN_THRESHOLD))
    }

    @Test fun styleOnlyCollectsAndOrganizesStyle() {
        verifySingleTrack(style, profile, (2L..(2L * ConversationQueue.MIN_THRESHOLD) step 2).toList())
    }

    @Test fun profileOnlyCollectsAndOrganizesProfile() {
        verifySingleTrack(profile, style, (1L..(2L * ConversationQueue.MIN_THRESHOLD)).toList())
    }

    @Test fun retogglingStyleRejectsStaleCollectionsAndPreservesProfileCapture() {
        val contact = row(2_000L)
        val data = payload(observedAt = 3_000L)
        MemoryStorage.updateCapture(style, global, contact, false, 3_500L)
        MemoryStorage.updateCapture(style, global, contact, true, 4_000L)
        assertNull(collect(style, contact, 2_000L, data))
        assertEquals(ConversationQueue(), requireNotNull(collect(style, contact, 4_000L, data)).queue)
        assertEquals(2 * ConversationQueue.MIN_THRESHOLD, requireNotNull(collect(profile, contact, 2_000L, data)).queue.pending.size)
    }

    @Test fun laterTrackCanCollectVisibleIdsAlreadyAcceptedByTheOtherTrack() {
        for (first in LearningTrack.entries) {
            val second = LearningTrack.entries.single { it != first }
            val contact = row(0L)
            MemoryStorage.updateCapture(first, global, contact, true, 2_000L)
            val initial = requireNotNull(collect(first, contact, 2_000L, payload(observedAt = 3_000L)))
            contact.put(first.queueField, initial.queue.json())
            MemoryStorage.updateCapture(second, global, contact, true, 4_000L)
            assertFalse(requireNotNull(collect(second, contact, 4_000L, payload(observedAt = 3_000L))).changed)
            val observedAgain = requireNotNull(collect(second, contact, 4_000L, payload(observedAt = 5_000L)))
            assertTrue(observedAgain.changed)
            assertTrue(2L in initial.acceptedIds && 2L in observedAgain.acceptedIds)
            assertEquals(initial.queue, ConversationQueue.read(contact.getJSONObject(first.queueField)))
        }
    }
}
