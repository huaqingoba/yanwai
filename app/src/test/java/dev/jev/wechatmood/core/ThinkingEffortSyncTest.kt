package dev.jev.wechatmood.core

import dev.jev.wechatmood.reply.*
import dev.jev.wechatmood.support.replyDrawerSources
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class ThinkingEffortSyncTest {
    private data class Wire(val generation: String, val revision: Long, val values: Map<String, String>)

    /** Module preferences and host session communicate only through full, versioned snapshots. */
    private class Fixture {
        val values = mutableMapOf(ReplySettings.KEY_ENDPOINT to "https://api.openai.com/v1",
            ReplySettings.KEY_API_KEY to "test-key", ReplySettings.KEY_MODEL to "gpt-5",
            ReplySettings.KEY_THINKING_EFFORT to ThinkingEffort.MINIMAL.name)
        private val moduleLock = Any()
        private var revision = 1L
        var generation = "a"
        var allowCommit = true
        var throwOnSave = false
        var broadcastToHost = true
        var rollbacks = 0
        var beforeResponse: (() -> Unit)? = null
        val host = SettingsSession()
        val module = SettingsSession()
        val bridge = SettingsBridge<Wire>(host, {}, { 0L }, { candidate(wire()) }, {})
        val drawer = ThinkingEffortControl({ host.current }, ::saveFromDrawer)
        private fun wire() = Wire(generation, revision, values.toMap())
        private fun runtime(wire: Wire): RuntimeSettings {
            val read: (String) -> String? = wire.values::get
            val reply = ReplySettings.fromInput(read(ReplySettings.KEY_ENDPOINT).orEmpty(),
                read(ReplySettings.KEY_API_KEY).orEmpty(), read(ReplySettings.KEY_MODEL).orEmpty(), ReplySettings.readEffort(read))
            return RuntimeSettings(wire.revision, false, ApiSettings.fromInput(ApiSettings.DEFAULT_ENDPOINT, ""),
                wire.generation, reply, intent = IntentSettings.load(read))
        }
        private fun candidate(wire: Wire) = SettingsCandidate(runtime(wire), wire)
        private fun publish() {
            val snapshot = wire()
            module.accept(runtime(snapshot))
            if (broadcastToHost) bridge.receive(candidate(snapshot))
        }
        init { publish() }

        private fun commit(picked: ThinkingEffort): Boolean {
            ReplySettings.saveEffort(picked) { key, value -> values[key] = value }
            revision++
            if (allowCommit) publish()
            return allowCommit
        }

        fun saveFromPage(picked: ThinkingEffort?, unrelatedValue: String = "page-value") = synchronized(moduleLock) {
            values[IntentSettings.KEY_ROUTE] = unrelatedValue
            if (picked != null) ReplySettings.saveEffort(picked) { key, value -> values[key] = value }
            revision++
            publish()
        }

        private suspend fun saveFromDrawer(picked: ThinkingEffort): Boolean {
            if (throwOnSave) error("Injected transport failure")
            var saved = false
            bridge.update {
                val result = synchronized(moduleLock) {
                    updateThinkingEffort(requireNotNull(host.current).generation, picked, ::wire, { it.generation }, ::commit,
                        { before -> values.clear(); values.putAll(before.values); revision = before.revision; rollbacks++ })
                }
                saved = result.saved
                beforeResponse?.invoke()
                candidate(result.snapshot)
            }
            return saved
        }

        fun assertAligned(expected: ThinkingEffort) {
            assertEquals(expected, drawer.effort)
            assertEquals("思考 ${expected.label}", drawer.label)
            assertEquals(expected, ReplySettings.readEffort(values::get))
            assertEquals(expected, module.current!!.reply.effort)
            assertEquals(expected, module.current!!.intent.llm.effort)
            val context = ReplyContext("test", listOf(ReplyMessage(1, "我", 0, "你好")))
            assertEquals(expected.name.lowercase(), ReplyProtocol.payload(host.current!!.reply, context, "", "", "")
                .getString("reasoning_effort"))
        }
    }

    @Test fun oneDrawerSaveAlignsDrawerModulePageAndNextRequest() = runBlocking {
        val fixture = Fixture()
        assertTrue(fixture.drawer.select(ThinkingEffort.HIGH))
        fixture.assertAligned(ThinkingEffort.HIGH)
    }

    @Test fun acknowledgedSnapshotWorksWhenBroadcastIsUnavailable() = runBlocking {
        val fixture = Fixture()
        fixture.broadcastToHost = false
        assertTrue(fixture.drawer.select(ThinkingEffort.HIGH))
        fixture.assertAligned(ThinkingEffort.HIGH)
    }

    @Test fun failedCommitRollsBackAndRetryUsesLastEffectiveValue() = runBlocking {
        val fixture = Fixture()
        fixture.saveFromPage(ThinkingEffort.LOW)
        fixture.allowCommit = false
        val displayed = mutableListOf<String>()
        assertFalse(fixture.drawer.select(ThinkingEffort.HIGH) { displayed += fixture.drawer.label })
        assertEquals(listOf("思考 · 正在保存…", "思考 ${ThinkingEffort.LOW.label}"), displayed)
        assertEquals(1, fixture.rollbacks)
        assertFalse(fixture.drawer.saving)
        fixture.assertAligned(ThinkingEffort.LOW)
        fixture.allowCommit = true
        assertTrue(fixture.drawer.select(ThinkingEffort.MEDIUM))
        fixture.assertAligned(ThinkingEffort.MEDIUM)
    }

    @Test fun failedTransportReturnsToEffectiveValueAndAllowsRetry() = runBlocking {
        val fixture = Fixture()
        fixture.throwOnSave = true
        assertFalse(fixture.drawer.select(ThinkingEffort.HIGH))
        fixture.assertAligned(ThinkingEffort.MINIMAL)
        fixture.throwOnSave = false
        assertTrue(fixture.drawer.select(ThinkingEffort.LOW))
        fixture.assertAligned(ThinkingEffort.LOW)
    }

    @Test fun moduleThenDrawerAndDrawerThenModuleKeepLastExplicitSelection() = runBlocking {
        val fixture = Fixture()
        fixture.saveFromPage(ThinkingEffort.LOW, "module-first")
        fixture.assertAligned(ThinkingEffort.LOW)
        assertTrue(fixture.drawer.select(ThinkingEffort.HIGH))
        fixture.assertAligned(ThinkingEffort.HIGH)
        assertEquals("module-first", fixture.values[IntentSettings.KEY_ROUTE])
        fixture.saveFromPage(null, "unrelated-page-save")
        fixture.assertAligned(ThinkingEffort.HIGH)
        fixture.saveFromPage(ThinkingEffort.MEDIUM, "module-last")
        fixture.assertAligned(ThinkingEffort.MEDIUM)
        assertTrue(fixture.drawer.select(ThinkingEffort.MINIMAL))
        fixture.saveFromPage(ThinkingEffort.HIGH)
        fixture.assertAligned(ThinkingEffort.HIGH)
    }

    @Test fun newerModuleSaveBeforeOldDrawerResponseCannotBeOverwritten() = runBlocking {
        val fixture = Fixture()
        fixture.beforeResponse = { fixture.saveFromPage(ThinkingEffort.LOW) }
        assertTrue(fixture.drawer.select(ThinkingEffort.HIGH))
        fixture.assertAligned(ThinkingEffort.LOW)
    }

    @Test fun selectionDoesZeroIpcOnClickThreadAndShowsSavingUntilAdoption() = runBlocking {
        val callerThread = Thread.currentThread()
        val ipcOnClick = AtomicInteger()
        val totalIpc = AtomicInteger()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val session = SettingsSession()
        fun settings(effort: ThinkingEffort) = RuntimeSettings(1, false,
            ApiSettings.fromInput(ApiSettings.DEFAULT_ENDPOINT, ""), "a", ReplySettings.empty(effort))
        session.accept(settings(ThinkingEffort.MINIMAL))
        val control = ThinkingEffortControl({ session.current }, {
            totalIpc.incrementAndGet()
            if (Thread.currentThread() === callerThread) ipcOnClick.incrementAndGet()
            entered.complete(Unit)
            release.await()
            session.accept(settings(it))
            true
        })
        val pending = async { control.select(ThinkingEffort.HIGH) }
        try {
            withTimeout(3000) { entered.await() }
            assertEquals(0, ipcOnClick.get())
            assertEquals(1, totalIpc.get())
            assertTrue(control.saving)
            assertEquals("思考 · 正在保存…", control.label)
            assertEquals(ThinkingEffort.MINIMAL, control.effort)
            assertFalse(control.select(ThinkingEffort.LOW))
        } finally { release.complete(Unit) }
        assertTrue(pending.await())
        assertEquals("思考 ${ThinkingEffort.HIGH.label}", control.label)
    }

    @Test fun oldInstallationCannotMutateNewInstallationAtSameRevision() {
        val before = Wire("new-install", 1, mapOf(ReplySettings.KEY_THINKING_EFFORT to "LOW"))
        var commits = 0
        val result = updateThinkingEffort("old-install", ThinkingEffort.HIGH, { before }, { it.generation },
            { commits++; true }, { error("unexpected rollback") })
        assertFalse(result.saved)
        assertEquals(0, commits)
        assertSame(before, result.snapshot)
    }

    @Test fun drawerAndModulePageAreWiredToSnapshotsAndLegacyEffortIsRemovedOnlyInHost() {
        fun source(name: String) = File("src/main/java/dev/jev/wechatmood/$name.kt").readText()
        val host = replyDrawerSources()
        val selection = host.substringAfter("effortButton.setOnClickListener").substringBefore("variantButton.setOnClickListener")
        assertTrue(selection.contains("drawerScope.launch"))
        assertTrue(selection.contains("effortControl.select(picked)"))
        assertFalse(selection.contains("prefs.") || selection.contains("reload(") || selection.contains("SettingsTransport.call"))
        assertTrue(host.contains("ModulePrefs.settingsSnapshots.collect"))
        assertTrue(host.contains("ThinkingEffortControl(ModulePrefs::analysisSettings, ModulePrefs::saveThinkingEffort)"))
        val module = source("core/ModulePrefs")
        val cleanup = module.substringAfter("if (app.packageName == \"com.tencent.mm\") {")
            .substringBefore("cachedSnapshot()?.let")
        assertTrue(cleanup.contains("bridgeWorker.execute"))
        assertTrue(cleanup.contains("remove(dev.jev.wechatmood.reply.ReplySettings.KEY_THINKING_EFFORT)"))
        assertFalse(module.contains("prefs.getString(dev.jev.wechatmood.reply.ReplySettings.KEY_THINKING_EFFORT"))
        val page = source("ui/IntentSettingsUi")
        assertTrue(page.contains("if (effortDirty) ReplySettings.saveEffort(effort)"))
        assertTrue(page.contains("key != ReplySettings.KEY_THINKING_EFFORT || effortDirty"))
        assertTrue(page.contains("ModulePrefs.settingsSnapshots.collect"))
    }
}
