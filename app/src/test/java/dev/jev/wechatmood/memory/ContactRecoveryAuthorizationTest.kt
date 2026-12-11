package dev.jev.wechatmood.memory

import kotlinx.coroutines.Job
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class ContactRecoveryAuthorizationTest {
    private val global = 100L

    private fun queued(): ConversationQueue {
        val samples = (1L..ConversationQueue.MIN_THRESHOLD.toLong()).map {
            ContactSample(MemoryMessage(it, 1000 + it, "我", "我计划周末出去走走$it"), true, null, null)
        }
        return ConversationQueue().append(samples.last().sent.id, samples).failed(1000, "网络错误")
    }

    private fun contact() = JSONObject().apply {
        for (track in LearningTrack.entries) put(track.captureField, global).put(track.queueField, queued().json())
    }

    @Test fun clearingOneTrackPreservesOtherContactsAndTracksTheirGenerationsAndRecoveryOpportunity() {
        val gate = MemoryTaskGate()
        val rows = linkedMapOf("book.a" to contact(), "book.b" to contact())
        val jobs = rows.keys.flatMap { key -> LearningTrack.entries.map { (key to it) to Job() } }.toMap()
        val tickets = jobs.mapValues { (pair, job) -> gate.begin(pair.first, pair.second, global, job) }
        val preserved = JSONObject(rows.getValue("book.b").toString())
        var arms = 0
        var disarms = 0
        val logs = mutableListOf<String>()
        fun hasWork() = rows.values.any { row -> LearningTrack.entries.any { track ->
            ContactLearning.hasWork(track, global, row, ConversationQueue.read(row.optJSONObject(track.queueField)),
                ConversationQueue.MIN_THRESHOLD)
        } }
        try {
            MemoryStorage.clearTrack(rows.getValue("book.a"), LearningTrack.STYLE)
            gate.revoke("book.a", LearningTrack.STYLE)
            assertTrue(jobs.getValue("book.a" to LearningTrack.STYLE).isCancelled)
            assertTrue(runCatching { gate.requireCurrent(tickets.getValue("book.a" to LearningTrack.STYLE), global) }
                .exceptionOrNull() is kotlinx.coroutines.CancellationException)
            for ((pair, ticket) in tickets) if (pair != ("book.a" to LearningTrack.STYLE)) {
                assertTrue(jobs.getValue(pair).isActive)
                gate.requireCurrent(ticket, global)
            }
            assertEquals(preserved.toString(), rows.getValue("book.b").toString())
            assertEquals(RecoveryScheduleResult.ARMED, RecoveryScheduling.reconcile(::hasWork,
                { arms++; RecoveryScheduleResult.ARMED }, { disarms++ }, logs::add))
            assertEquals(1, arms)
            assertEquals(0, disarms)
            for (track in LearningTrack.entries) {
                val row = rows.getValue("book.b")
                val queue = ConversationQueue.read(row.getJSONObject(track.queueField))
                assertTrue(ContactLearning.hasWork(track, global, row, queue, ConversationQueue.MIN_THRESHOLD))
                assertFalse(queue.ready(1000))
                assertTrue(queue.ready(61_000))
                val resumed = queue.started(ConversationQueue.MIN_THRESHOLD).batch(ConversationQueue.MIN_THRESHOLD)
                assertEquals(ConversationQueue.MIN_THRESHOLD, resumed.samples.size)
            }
            for ((key, row) in rows) for (track in LearningTrack.entries) {
                MemoryStorage.clearTrack(row, track)
                gate.revoke(key, track)
            }
            assertEquals(RecoveryScheduleResult.IDLE, RecoveryScheduling.reconcile(::hasWork,
                { arms++; RecoveryScheduleResult.ARMED }, { disarms++ }, logs::add))
            assertEquals(1, disarms)
            assertEquals(1, arms)
            assertTrue(logs.isEmpty())
        } finally { jobs.values.forEach { it.cancel() } }
    }

    @Test fun scheduleRefusalPermissionDenialAndQueueFailureHaveDifferentCodesAndLogs() {
        val logs = mutableListOf<String>()
        val rejected = RecoveryScheduling.schedule({ false }, logs::add)
        val permission = RecoveryScheduling.schedule({ throw SecurityException("missing permission") }, logs::add)
        val queue = RecoveryScheduling.reconcile({ error("unreadable queue") },
            { error("Must not schedule when queue state is unknown") }, { error("Must not disarm on queue read failure") }, logs::add)
        assertEquals(RecoveryScheduleResult.SCHEDULE_REJECTED, rejected)
        assertEquals(RecoveryScheduleResult.PERMISSION_DENIED, permission)
        assertEquals(RecoveryScheduleResult.QUEUE_ERROR, queue)
        assertEquals(3, setOf(rejected.code, permission.code, queue.code).size)
        assertTrue(logs[0].startsWith("CONTACT_LEARNING_WAKEUP_SCHEDULE_REJECTED"))
        assertTrue(logs[1].startsWith("CONTACT_LEARNING_WAKEUP_PERMISSION_DENIED"))
        assertTrue(logs[2].startsWith("CONTACT_LEARNING_WAKEUP_QUEUE_ERROR"))
        assertEquals(RecoveryScheduleResult.ARMED, RecoveryScheduling.schedule({ true }, logs::add))
        assertEquals(3, logs.size)
    }

    @Test fun persistedNetworkRecoveryDeclaresBothRequiredNormalPermissionsExactlyOnce() {
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val manifest = factory.newDocumentBuilder().parse(File("src/main/AndroidManifest.xml"))
        val declarations = manifest.getElementsByTagName("uses-permission")
        val permissions = (0 until declarations.length).map {
            declarations.item(it).attributes.getNamedItemNS("http://schemas.android.com/apk/res/android", "name").nodeValue
        }
        for (permission in listOf("android.permission.RECEIVE_BOOT_COMPLETED", "android.permission.ACCESS_NETWORK_STATE")) {
            assertEquals(permission, 1, permissions.count { it == permission })
        }
        val scheduler = File("src/main/java/dev/jev/wechatmood/memory/ContactRecoveryJob.kt").readText()
        assertTrue(scheduler.contains(".setPersisted(true).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)"))
        assertTrue(scheduler.contains("private const val INTERVAL = 15 * 60_000L"))
    }

    @Test fun trackClearRevokesOnlyThatJobKeyAndTrackGenerationBeforeReconcilingSharedRecovery() {
        val learning = File("src/main/java/dev/jev/wechatmood/memory/ContactLearning.kt").readText()
        val clear = learning.substringAfter("internal fun trackCleared(").substringBefore("internal suspend fun recover(")
        assertTrue(clear.contains("MemoryStorage.taskGate.revoke(key, track)"))
        assertTrue(clear.contains("runs.remove(jobKey(key, track))?.job?.cancel()"))
        assertTrue(clear.contains("refreshRecovery(ctx)"))
        assertFalse(clear.contains("cancelAll"))
        assertFalse(clear.contains("disarm"))
        assertTrue(learning.contains("historyEpoch(since, key, track)"))
        val storage = File("src/main/java/dev/jev/wechatmood/memory/MemoryStorage.kt").readText()
        val clearStorage = storage.substringAfter("@Synchronized fun clear(").substringBefore("internal fun clearTrack(")
        assertTrue(clearStorage.contains("ContactLearning.trackCleared(ctx, key, track)"))
        assertFalse(clearStorage.contains("cancelAll"))
    }
}
