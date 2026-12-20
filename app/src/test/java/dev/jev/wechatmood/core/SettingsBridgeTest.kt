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

    @Test fun `requests are deferred coalesced and rate limited`() {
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
        assertEquals(1, reads)
        time = 30_000
        bridge.requestReload()
        tasks.removeFirst().invoke()
        assertEquals(2, reads)
    }

    @Test fun `non-forced reload requests stay throttled for thirty seconds`() {
        val tasks = ArrayDeque<() -> Unit>()
        var reads = 0
        var time = 0L
        val bridge = SettingsBridge(SettingsSession(), tasks::addLast, { time }, { reads++; snapshot() }, {})

        bridge.requestReload()
        tasks.removeFirst().invoke()
        assertEquals(1, reads)

        time = 29_999L
        bridge.requestReload()
        tasks.removeFirst().invoke()
        assertEquals(1, reads)

        time = 30_000L
        bridge.requestReload()
        tasks.removeFirst().invoke()
        assertEquals(2, reads)
    }

    @Test fun `reload policy exposes skip reason and remaining delay`() {
        assertEquals(
            SettingsReloadSkip(SettingsReloadSkipReason.THROTTLE, 1L),
            SettingsReloadPolicy.skip(29_999L, 0L, 0),
        )
        assertEquals(
            SettingsReloadSkip(SettingsReloadSkipReason.BACKOFF, 1L),
            SettingsReloadPolicy.skip(4_999L, 0L, 1),
        )
        assertNull(SettingsReloadPolicy.skip(30_000L, 0L, 0))
        assertNull(SettingsReloadPolicy.skip(5_000L, 0L, 1))
    }

    @Test fun `failed reloads back off from five seconds to a sixty second cap`() {
        val tasks = ArrayDeque<() -> Unit>()
        var reads = 0
        var time = 0L
        val bridge = SettingsBridge(SettingsSession(), tasks::addLast, { time }, {
            reads++
            if (reads <= 4) null else snapshot()
        }, {})

        fun requestAndDrain(expectedReads: Int) {
            bridge.requestReload()
            tasks.removeFirst().invoke()
            assertEquals(expectedReads, reads)
        }

        requestAndDrain(1)
        time = 4_999L
        requestAndDrain(1)
        time = 5_000L
        requestAndDrain(2)
        time = 14_999L
        requestAndDrain(2)
        time = 15_000L
        requestAndDrain(3)
        time = 44_999L
        requestAndDrain(3)
        time = 45_000L
        requestAndDrain(4)
        time = 104_999L
        requestAndDrain(4)
        time = 105_000L
        requestAndDrain(5)
    }

    @Test fun `failure backoff starts after the provider read completes`() {
        val tasks = ArrayDeque<() -> Unit>()
        var reads = 0
        var time = 0L
        val bridge = SettingsBridge(SettingsSession(), tasks::addLast, { time }, {
            reads++
            if (reads == 1) {
                time = 4_000L
                null
            } else snapshot()
        }, {})

        bridge.requestReload()
        tasks.removeFirst().invoke()
        assertEquals(1, reads)

        time = 8_999L
        bridge.requestReload()
        tasks.removeFirst().invoke()
        assertEquals(1, reads)

        time = 9_000L
        bridge.requestReload()
        tasks.removeFirst().invoke()
        assertEquals(2, reads)
    }

    @Test fun `forced reload bypasses throttle and failure backoff`() {
        val tasks = ArrayDeque<() -> Unit>()
        var reads = 0
        var time = 0L
        val bridge = SettingsBridge<RuntimeSettings>(SettingsSession(), tasks::addLast, { time }, { reads++; null }, {})

        bridge.requestReload()
        tasks.removeFirst().invoke()
        assertEquals(1, reads)

        time = 1L
        bridge.reload(force = true)
        assertEquals(2, reads)

        time = 2L
        bridge.requestReload(force = true)
        tasks.removeFirst().invoke()
        assertEquals(3, reads)
    }

    @Test fun `successful reload resets failure backoff`() {
        val tasks = ArrayDeque<() -> Unit>()
        var reads = 0
        var time = 0L
        val bridge = SettingsBridge(SettingsSession(), tasks::addLast, { time }, {
            reads++
            if (reads == 1 || reads == 3) null else snapshot()
        }, {})

        fun requestAndDrain(expectedReads: Int) {
            bridge.requestReload()
            tasks.removeFirst().invoke()
            assertEquals(expectedReads, reads)
        }

        requestAndDrain(1)
        time = 1L
        bridge.reload(force = true)
        assertEquals(2, reads)

        time = 2L
        requestAndDrain(2)
        time = 30_001L
        requestAndDrain(3)
        time = 35_000L
        requestAndDrain(3)
        time = 35_001L
        requestAndDrain(4)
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
