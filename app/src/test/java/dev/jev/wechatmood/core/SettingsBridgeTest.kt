package dev.jev.wechatmood.core

import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class SettingsBridgeTest {
    @get:Rule val folder = TemporaryFolder()
    private fun snapshot(revision: Long = 1, generation: String = "a", key: String = "key") =
        RuntimeSettings(revision, false, generation,
            intent = if (key.isBlank()) IntentSettings() else IntentSettings(dev.jev.wechatmood.reply.ReplySettings.fromInput(
                "https://analysis.test/v1", key, "analysis-model")))
            .let { SettingsCandidate(it, it) }

    @Test fun `scan requests are deferred coalesced and rate limited`() {
        val tasks = ArrayDeque<() -> Unit>()
        val session = SettingsSession()
        var reads = 0
        var time = 0L
        val bridge = SettingsBridge(session, tasks::addLast, { time }, { reads++; snapshot() }, {})
        repeat(20) { bridge.requestReload() }
        assertEquals(0, reads)
        assertEquals(1, tasks.size)
        tasks.removeFirst().invoke()
        assertEquals(1, reads)
        assertNotNull(session.current)
        bridge.requestReload()
        tasks.removeFirst().invoke()
        assertEquals(1, reads)
        time = 1000
        bridge.requestReload()
        tasks.removeFirst().invoke()
        assertEquals(2, reads)
    }

    @Test fun `new installation broadcast invalidates credentials before blocked provider returns`() {
        val tasks = java.util.concurrent.ConcurrentLinkedQueue<() -> Unit>()
        val session = SettingsSession().apply { accept(snapshot(100).settings) }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        val bridge = SettingsBridge(session, { tasks.add(it) }, { 0L }, {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            snapshot(100)
        }, {})
        try {
            val read = pool.submit { bridge.reload(force = true) }
            assertTrue("provider read must start", entered.await(2, TimeUnit.SECONDS))
            pool.submit { bridge.receive(snapshot(1, "b", "")) }.get(2, TimeUnit.SECONDS)
            assertNull("broadcast must pause old credentials immediately", session.current)
            release.countDown()
            read.get(2, TimeUnit.SECONDS)
            assertNull("in-flight old read must not restore credentials", session.current)
            assertEquals(1, tasks.size)
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test fun `read overlapping a reset is discarded then new installation is verified`() {
        val tasks = ArrayDeque<() -> Unit>()
        val session = SettingsSession().apply { accept(snapshot(100).settings) }
        var reads = 0
        lateinit var bridge: SettingsBridge<RuntimeSettings>
        bridge = SettingsBridge(session, tasks::addLast, { 0L }, {
            reads++
            if (reads == 1) {
                bridge.receive(snapshot(1, "b", ""))
                snapshot(100)
            } else snapshot(1, "b", "")
        }, {})
        bridge.requestReload()
        tasks.removeFirst().invoke()
        assertEquals(2, reads)
        assertEquals("b", session.current!!.generation)
        assertFalse(session.current!!.canAnalyze)
        assertTrue(tasks.isEmpty())
    }

    @Test fun `delayed cleared key broadcast is not overwritten by an older provider read`() {
        val tasks = ArrayDeque<() -> Unit>()
        val session = SettingsSession().apply { accept(snapshot().settings) }
        var reads = 0
        lateinit var bridge: SettingsBridge<RuntimeSettings>
        bridge = SettingsBridge(session, tasks::addLast, { 0L }, {
            reads++
            if (reads == 1) { bridge.receive(snapshot(2, key = "")); snapshot() }
            else snapshot(2, key = "")
        }, {})
        bridge.reload(force = true)
        assertFalse(session.current!!.canAnalyze)
        tasks.removeFirst().invoke()
        assertFalse(session.current!!.canAnalyze)
    }

    @Test fun `transport failure preserves verified configuration`() {
        val session = SettingsSession().apply { accept(snapshot().settings) }
        val bridge = SettingsBridge<RuntimeSettings>(session, {}, { 0L }, { null }, {})
        bridge.reload(force = true)
        assertTrue(session.current!!.canAnalyze)
    }

    @Test fun `same revision revocation takes effect immediately and survives disconnection`() {
        val session = SettingsSession()
        session.accept(snapshot(7).settings)
        val bridge = SettingsBridge<RuntimeSettings>(session, { error("no verification needed for the same installation") },
            { 0L }, { null }, {})
        bridge.receive(snapshot(7, key = ""))
        assertEquals(7L, session.current!!.revision)
        assertFalse(session.current!!.canAnalyze)
        bridge.reload(force = true)
        assertEquals("", session.current!!.intent.llm.apiKey)
        assertFalse(session.current!!.canAnalyze)
    }

    @Test fun `rejected overlapping read can overwrite disk until verification repairs it`() {
        diskRace(snapshot(8, key = "").settings)
    }

    @Test fun `installation reset rejects old memory but cannot undo a disk write inside the read`() {
        diskRace(snapshot(1, generation = "new-installation", key = "").settings)
    }

    /**
     * Characterizes the remaining ModulePrefs.readSettings ordering bug, not a safety guarantee:
     * its save happens inside read(), before SettingsBridge can reject a stale response.
     * Real files let a new SettingsSession stand in for a host cold start between these operations.
     */
    private fun diskRace(revoked: RuntimeSettings) {
        val disk = folder.newFile()
        fun persist(value: RuntimeSettings) {
            java.util.Properties().apply {
                setProperty("revision", value.revision.toString())
                setProperty("generation", value.generation)
                setProperty("key", value.intent.llm.apiKey)
            }.let { values -> disk.outputStream().use { values.store(it, null) } }
        }
        fun restore(): RuntimeSettings = java.util.Properties().apply {
            disk.inputStream().use(::load)
        }.let { snapshot(it.getProperty("revision").toLong(), it.getProperty("generation"), it.getProperty("key")).settings }
        val old = snapshot(7).settings
        persist(old)
        val session = SettingsSession().apply { accept(old) }
        val tasks = ArrayDeque<() -> Unit>()
        var reads = 0
        lateinit var bridge: SettingsBridge<RuntimeSettings>
        bridge = SettingsBridge<RuntimeSettings>(session, tasks::addLast, { 0L }, {
            if (reads++ == 0) {
                bridge.receive(SettingsCandidate(revoked, revoked))
                persist(revoked) // The latest broadcast has already written the cleared snapshot.
                persist(old) // The old provider read then commits its side effect before returning.
                SettingsCandidate(old, old)
            } else SettingsCandidate(revoked, revoked).also { persist(revoked) }
        }, {})
        bridge.reload(force = true)
        assertFalse("The running session rejects the stale credential", session.current?.canAnalyze == true)
        val coldStart = SettingsSession().apply { accept(restore()) }
        assertTrue("Known gap: rejecting a read cannot roll back its earlier disk side effect", coldStart.current!!.canAnalyze)
        assertEquals(1, tasks.size)
        tasks.removeFirst().invoke()
        assertFalse(session.current!!.canAnalyze)
        val afterVerification = SettingsSession().apply { accept(restore()) }
        assertFalse(afterVerification.current!!.canAnalyze)
        assertEquals(revoked.generation, afterVerification.current!!.generation)
        assertTrue(tasks.isEmpty())
    }

    @Test fun `reports are deferred and only latest queued status is sent`() {
        val tasks = ArrayDeque<() -> Unit>()
        val sent = mutableListOf<String>()
        lateinit var bridge: SettingsBridge<RuntimeSettings>
        bridge = SettingsBridge<RuntimeSettings>(SettingsSession(), tasks::addLast, { 0L }, { null }, {
            sent.add(it)
            if (it == "latest") { bridge.report("during-1"); bridge.report("during-2") }
        })
        bridge.report("old")
        bridge.report("latest")
        assertTrue(sent.isEmpty())
        assertEquals(1, tasks.size)
        tasks.removeFirst().invoke()
        assertEquals(listOf("latest", "during-2"), sent)
        bridge.report("after")
        tasks.removeFirst().invoke()
        assertEquals(listOf("latest", "during-2", "after"), sent)
    }
}
