package dev.jev.wechatmood.core

import dev.jev.wechatmood.reply.ReplySettings
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator

/** Exercise real encryption with a queued disk backend, independently of Android's Keystore. */
class SettingsSnapshotPersistenceTest {
    private data class Wire(val generation: String, val revision: Long, val roles: Long, val key: String,
        val variants: Int = 1)

    private fun candidate(revision: Long = 1, generation: String = "a", key: String = "old-key",
        roles: Long = 0, localVariants: Int? = null): SettingsCandidate<Wire> {
        val raw = Wire(generation, revision, roles, key)
        val settings = RuntimeSettings(revision, false, generation,
            ReplySettings.fromInput("https://api.openai.com/v1", "reply-key", "gpt-5"),
            intent = if (key.isBlank()) IntentSettings() else IntentSettings(
                ReplySettings.fromInput("https://analysis.test/v1", key, "analysis-model")), rolesRevision = roles)
        return SettingsCandidate(localVariants?.let(settings::withReplyVariants) ?: settings, raw)
    }

    private class Disk {
        val tasks = ArrayDeque<() -> Unit>()
        val results = mutableListOf<SettingsSnapshotWriteResult>()
        private val cipher = AesGcmCipher(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().let { key -> { key } })
        var encrypted: String? = null
        var encryptions = 0
        var commits = 0
        var clears = 0
        var allowEncryption = true
        var allowCommit = true
        var allowClear = true
        var callbackThread: Thread? = null
        var callbackWrites = 0
        val writer = SettingsSnapshotWriter<Wire>(tasks::addLast, { a, b -> a == b }, { raw ->
            if (Thread.currentThread() === callbackThread) callbackWrites++
            encryptions++
            check(allowEncryption) { "Injected encryption failure" }
            val sealed = cipher.seal("${raw.generation}|${raw.revision}|${raw.roles}|${raw.key}|${raw.variants}".toByteArray())
            commits++
            if (allowCommit) encrypted = sealed
            allowCommit
        }, {
            if (Thread.currentThread() === callbackThread) callbackWrites++
            clears++
            if (allowClear) encrypted = null
            allowClear
        }, results::add)

        fun drain() { while (tasks.isNotEmpty()) tasks.removeFirst().invoke() }
        fun plain() = encrypted?.let { cipher.unseal(it).toString(Charsets.UTF_8) }
    }

    @Test fun repeatedIdenticalReadsEncryptAndCommitOnlyOnce() {
        val disk = Disk()
        val session = SettingsSession()
        val bridge = SettingsBridge(session, {}, { 0L }, { candidate() }, {}, disk.writer)
        repeat(20) { bridge.reload(force = true) }
        assertEquals(0, disk.encryptions)
        assertEquals(1, disk.tasks.size)
        disk.drain()
        repeat(20) { bridge.reload(force = true); disk.drain() }
        assertEquals(1, disk.encryptions)
        assertEquals(1, disk.commits)
        assertEquals(1, disk.results.count { it.status == SettingsSnapshotWriteStatus.SAVED })
        assertEquals(SettingsSnapshotWriteStatus.UNCHANGED, disk.writer.lastResult!!.status)
        assertEquals("old-key", session.current!!.intent.llm.apiKey)
    }

    @Test fun keyRevocationBroadcastThenLateReadCannotRestoreDiskCredentials() {
        val disk = Disk()
        val session = SettingsSession()
        val tasks = ArrayDeque<() -> Unit>()
        var response = candidate()
        var overlap = false
        lateinit var bridge: SettingsBridge<Wire>
        bridge = SettingsBridge(session, tasks::addLast, { 0L }, {
            if (overlap) {
                overlap = false
                bridge.receive(candidate(2, key = ""))
            }
            response
        }, {}, disk.writer)
        bridge.reload(force = true)
        disk.drain()
        overlap = true
        bridge.reload(force = true)
        assertEquals("", session.current!!.intent.llm.apiKey)
        response = candidate(2, key = "")
        tasks.removeFirst().invoke()
        disk.drain()
        assertFalse(disk.plain().orEmpty().contains("old-key"))
        assertEquals("a|2|0||1", disk.plain())
        // A later read with a newly captured epoch is still rejected by revision.
        response = candidate()
        bridge.reload(force = true)
        disk.drain()
        assertEquals(2L, session.current!!.revision)
        assertEquals("a|2|0||1", disk.plain())
    }

    @Test fun newInstallationAtSameRevisionRejectsRetiredReadsAndLateDiskRestore() {
        val disk = Disk()
        var response = candidate(7)
        val session = SettingsSession()
        val bridge = SettingsBridge(session, {}, { 0L }, { response }, {}, disk.writer)
        bridge.reload(force = true)
        disk.drain()
        response = candidate(7, generation = "b", key = "")
        bridge.reload(force = true)
        assertEquals(SettingsAcceptance.IGNORED, bridge.receive(candidate(7)))
        assertEquals(SettingsAcceptance.IGNORED, bridge.restore(candidate(7)))
        response = candidate(7)
        bridge.reload(force = true)
        disk.drain()
        assertEquals("b", session.current!!.generation)
        assertEquals("b|7|0||1", disk.plain())
        assertEquals("b", disk.writer.lastResult!!.order.generation)
    }

    @Test fun oldRolesRevisionWithEqualSettingsRevisionNeverReachesDisk() {
        val disk = Disk()
        var response = candidate(5, roles = 2, key = "")
        val session = SettingsSession()
        val bridge = SettingsBridge(session, {}, { 0L }, { response }, {}, disk.writer)
        bridge.reload(force = true)
        assertEquals(SettingsAcceptance.IGNORED, bridge.receive(candidate(5, roles = 1)))
        response = candidate(5, roles = 1)
        bridge.reload(force = true)
        disk.drain()
        assertEquals(1, disk.encryptions)
        assertEquals("a|5|2||1", disk.plain())
    }

    @Test fun encryptionAndCommitFailuresAreObservableRetryableAndPreserveAdoptedMemory() {
        for (failEncryption in listOf(true, false)) {
            val disk = Disk()
            var response = candidate()
            val session = SettingsSession()
            val bridge = SettingsBridge(session, {}, { 0L }, { response }, {}, disk.writer)
            bridge.reload(force = true)
            disk.drain()
            disk.allowEncryption = !failEncryption
            disk.allowCommit = failEncryption
            response = candidate(2, key = "")
            bridge.reload(force = true)
            val adopted = session.current
            disk.drain()
            assertSame(adopted, session.current)
            assertFalse(session.current!!.canAnalyze)
            assertNull("old credentials must be revoked before replacement encryption", disk.plain())
            assertEquals(SettingsSnapshotWriteStatus.FAILED, disk.writer.lastResult!!.status)
            assertNotNull(disk.writer.lastResult!!.error)
            assertTrue(disk.results.any { it.status == SettingsSnapshotWriteStatus.FAILED })
            disk.allowEncryption = true
            disk.allowCommit = true
            bridge.reload(force = true)
            disk.drain()
            assertEquals(SettingsSnapshotWriteStatus.SAVED, disk.writer.lastResult!!.status)
            assertEquals("a|2|0||1", disk.plain())
        }
    }

    @Test fun broadcastCallbackPerformsZeroEncryptionAndCommits() {
        val disk = Disk()
        val session = SettingsSession()
        val bridge = SettingsBridge(session, {}, { 0L }, { candidate() }, {}, disk.writer)
        disk.callbackThread = Thread.currentThread()
        assertEquals(SettingsAcceptance.ADOPTED, bridge.receive(candidate()))
        assertEquals(0, disk.encryptions)
        assertEquals(0, disk.commits)
        assertEquals(0, disk.clears)
        val worker = Executors.newSingleThreadExecutor()
        try { worker.submit { disk.drain() }.get(2, TimeUnit.SECONDS) }
        finally { worker.shutdown() }
        assertEquals(1, disk.encryptions)
        assertEquals(0, disk.callbackWrites)
    }

    @Test fun invalidationClearsThroughSameQueueWhileProviderIsOffline() {
        val disk = Disk()
        val tasks = ArrayDeque<() -> Unit>()
        val session = SettingsSession()
        var response: SettingsCandidate<Wire>? = candidate()
        val bridge = SettingsBridge(session, tasks::addLast, { 0L }, { response }, {}, disk.writer)
        bridge.reload(force = true)
        assertEquals(SettingsAcceptance.NEEDS_VERIFICATION, bridge.receive(candidate(generation = "b", key = "")))
        response = null
        tasks.removeFirst().invoke()
        disk.drain()
        assertNull(session.current)
        assertNull(disk.plain())
        assertEquals(listOf(SettingsSnapshotWriteStatus.SAVED, SettingsSnapshotWriteStatus.CLEARED),
            disk.results.map { it.status })
    }

    @Test fun localVariantOverlayDoesNotChangeRawPersistedSnapshot() {
        val disk = Disk()
        var variants = 3
        val session = SettingsSession()
        val bridge = SettingsBridge(session, {}, { 0L }, { candidate(localVariants = variants) }, {}, disk.writer)
        bridge.reload(force = true)
        disk.drain()
        variants = 5
        bridge.reload(force = true)
        disk.drain()
        assertEquals(5, session.current!!.reply.variants)
        assertEquals(1, disk.encryptions)
        assertEquals("a|1|0|old-key|1", disk.plain())
    }

    @Test fun restoredSnapshotSeedsDedupWithoutAnotherEncryption() {
        val disk = Disk()
        val bridge = SettingsBridge(SettingsSession(), {}, { 0L }, { candidate() }, {}, disk.writer)
        assertEquals(SettingsAcceptance.ADOPTED, bridge.restore(candidate()))
        repeat(10) { bridge.reload(force = true) }
        disk.drain()
        assertEquals(0, disk.encryptions)
        assertEquals(0, disk.commits)
    }

    @Test fun writerRejectsOutOfOrderSubmissionsAndRetriesFailedRevocation() {
        val disk = Disk()
        val raw = candidate().raw
        assertTrue(disk.writer.save(SettingsSnapshotOrder("a", 1, 0, 1), raw))
        disk.drain()
        disk.allowClear = false
        assertTrue(disk.writer.clear(SettingsSnapshotOrder("b", 1, 0, 3)))
        disk.drain()
        assertEquals(SettingsSnapshotWriteStatus.FAILED, disk.writer.lastResult!!.status)
        assertFalse(disk.writer.save(SettingsSnapshotOrder("a", 1, 0, 2), raw))
        disk.allowClear = true
        assertTrue(disk.writer.clear(SettingsSnapshotOrder("b", 1, 0, 4)))
        disk.drain()
        assertNull(disk.plain())
        assertEquals(SettingsSnapshotWriteStatus.CLEARED, disk.writer.lastResult!!.status)
    }

    @Test fun nextReadRetriesFailedRevocationEvenIfReplacementEncryptionStillFails() {
        val disk = Disk()
        var response = candidate()
        val bridge = SettingsBridge(SettingsSession(), {}, { 0L }, { response }, {}, disk.writer)
        bridge.reload(force = true)
        disk.drain()
        disk.allowClear = false
        disk.allowEncryption = false
        response = candidate(2, key = "")
        bridge.reload(force = true)
        disk.drain()
        assertTrue(disk.plain().orEmpty().contains("old-key"))
        assertEquals(SettingsSnapshotWriteStatus.FAILED, disk.writer.lastResult!!.status)
        disk.allowClear = true
        bridge.reload(force = true)
        disk.drain()
        assertNull(disk.plain())
        assertEquals(SettingsSnapshotWriteStatus.FAILED, disk.writer.lastResult!!.status)
    }

    @Test fun inFlightOldWriteFinishesBeforeQueuedRevocation() {
        val executor = Executors.newFixedThreadPool(2)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cleared = CountDownLatch(1)
        var stored: Wire? = null
        val writer = SettingsSnapshotWriter<Wire>({ executor.execute(it) }, { a, b -> a == b }, {
            entered.countDown()
            check(release.await(3, TimeUnit.SECONDS))
            stored = it
            true
        }, { stored = null; cleared.countDown(); true })
        try {
            writer.save(SettingsSnapshotOrder("a", 1, 0, 1), candidate().raw)
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            writer.clear(SettingsSnapshotOrder("b", 1, 0, 2))
            release.countDown()
            assertTrue(cleared.await(2, TimeUnit.SECONDS))
            assertNull(stored)
        } finally { release.countDown(); executor.shutdown() }
    }
}
