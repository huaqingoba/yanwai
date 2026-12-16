package dev.jev.wechatmood.core

import dev.jev.wechatmood.reply.*
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ThinkingEffortSyncTest {
    private data class Wire(val generation: String, val revision: Long, val values: Map<String, String>)
    private val replyKey = ReplySettings.KEY_THINKING_EFFORT
    private val analysisKey = IntentSettings.KEY_THINKING_EFFORT
    private val memoryKey = dev.jev.wechatmood.memory.MemorySettings.KEY_THINKING_EFFORT

    private fun fixture(reply: ThinkingEffort = ThinkingEffort.MINIMAL,
        analysis: ThinkingEffort = ThinkingEffort.MINIMAL, memory: ThinkingEffort = ThinkingEffort.MINIMAL): MutableMap<String, String> =
        mutableMapOf(replyKey to reply.name, analysisKey to analysis.name, memoryKey to memory.name,
            ReplySettings.KEY_ENDPOINT to "https://reply.test/v1", ReplySettings.KEY_API_KEY to "reply-key",
            ReplySettings.KEY_MODEL to "reply-model", IntentSettings.KEY_ENDPOINT to "https://analysis.test/v1",
            IntentSettings.KEY_API_KEY to "analysis-key", IntentSettings.KEY_MODEL to "analysis-model")

    private fun runtime(revision: Long, values: Map<String, String>, generation: String = "install"): RuntimeSettings {
        val read: (String) -> String? = values::get
        return RuntimeSettings(revision, false, generation,
            reply = ReplySettings.fromInput(read(ReplySettings.KEY_ENDPOINT).orEmpty(), read(ReplySettings.KEY_API_KEY).orEmpty(),
                read(ReplySettings.KEY_MODEL).orEmpty(), ReplySettings.readEffort(read)),
            intent = IntentSettings.load(read), memoryEffort = dev.jev.wechatmood.memory.MemorySettings.effort(true, read))
    }

    @Test fun savingEachScopeChangesOnlyItsOwnValueAndKeepsSnapshotsAligned() = runBlocking {
        for (scope in ModulePrefs.EffortScope.entries) {
            val values = fixture()
            var revision = 1L
            val session = SettingsSession()
            session.accept(runtime(revision, values))
            val before = requireNotNull(session.current)
            val result = updateThinkingEffort(before.generation, ThinkingEffort.HIGH,
                { Wire("install", revision, values.toMap()) }, { it.generation },
                { effort ->
                    values[scope.key] = effort.name
                    revision++
                    true
                }, { error("unexpected rollback") })
            assertTrue(result.saved)
            val after = runtime(revision, values)
            session.accept(after)
            assertEquals(ThinkingEffort.HIGH, when (scope) {
                ModulePrefs.EffortScope.REPLY -> after.reply.effort
                ModulePrefs.EffortScope.ANALYSIS -> after.intent.llm.effort
                ModulePrefs.EffortScope.MEMORY -> after.memoryEffort
            })
            val otherEfforts = listOf(after.reply.effort, after.intent.llm.effort, after.memoryEffort)
                .filterIndexed { index, _ -> index != scope.ordinal }
            assertEquals(listOf(ThinkingEffort.MINIMAL, ThinkingEffort.MINIMAL), otherEfforts)
        }
    }

    @Test fun analysisEffortFallbackPinsTheLegacyValueBeforeChangingAnotherScope() {
        val values = fixture(analysis = ThinkingEffort.MINIMAL)
        values.remove(analysisKey)
        assertEquals(ThinkingEffort.HIGH, IntentSettings.load { key ->
            when (key) { replyKey -> "HIGH"; else -> values[key] }
        }.llm.effort)
        val inherited = IntentSettings.load { key -> if (key == replyKey) "HIGH" else values[key] }.llm.effort
        values[analysisKey] = inherited.name
        values[replyKey] = ThinkingEffort.LOW.name
        assertEquals(ThinkingEffort.HIGH, IntentSettings.load(values::get).llm.effort)
        assertEquals(ThinkingEffort.LOW, ReplySettings.readEffort(values::get))
    }

    @Test fun replyAndAnalysisPayloadsUseTheirIndependentEfforts() {
        val values = fixture(reply = ThinkingEffort.LOW, analysis = ThinkingEffort.HIGH)
        val state = runtime(1, values)
        assertEquals("low", ReplyProtocol.payload(state.reply, ReplyContext("x", listOf(ReplyMessage(1, "我", 0, "你好"))), "", "", "")
            .getString("reasoning_effort"))
        assertEquals("high", dev.jev.wechatmood.analysis.LlmEmotionProtocol.payload(
            AnalysisInput("文本", "x"), state.intent.llm).getString("reasoning_effort"))
    }

    @Test fun memoryReuseReplyReusesConnectionOnlyAndUsesMemoryEffort() {
        val values = fixture(reply = ThinkingEffort.HIGH, memory = ThinkingEffort.LOW)
        val reused = dev.jev.wechatmood.memory.MemorySettings.settings(true) { values[it] }
        assertEquals("reply-model", reused.model)
        assertEquals(ThinkingEffort.LOW, reused.effort)
        values[dev.jev.wechatmood.memory.MemorySettings.KEY_REUSE_REPLY] = "false"
        values[dev.jev.wechatmood.memory.MemorySettings.KEY_ENDPOINT] = "https://memory.test/v1"
        values[dev.jev.wechatmood.memory.MemorySettings.KEY_API_KEY] = "memory-key"
        values[dev.jev.wechatmood.memory.MemorySettings.KEY_MODEL] = "memory-model"
        val independent = dev.jev.wechatmood.memory.MemorySettings.settings(false) { values[it] }
        assertEquals("memory-model", independent.model)
        assertEquals(ThinkingEffort.LOW, independent.effort)
    }

    @Test fun legacyIndependentMemoryDefaultPreservesPreviousMinimalBehavior() {
        val values = mapOf(dev.jev.wechatmood.memory.MemorySettings.KEY_REUSE_REPLY to "false",
            dev.jev.wechatmood.memory.MemorySettings.KEY_ENDPOINT to "https://memory.test/v1",
            dev.jev.wechatmood.memory.MemorySettings.KEY_API_KEY to "memory-key",
            dev.jev.wechatmood.memory.MemorySettings.KEY_MODEL to "memory-model")
        assertEquals(ThinkingEffort.MINIMAL, dev.jev.wechatmood.memory.MemorySettings.effort(false, values::get))
    }

    @Test fun drawerHasThreeSeparateSelectorsAndProviderSnapshotCarriesAllEfforts() {
        val root = java.io.File("src/main/java/dev/jev/wechatmood")
        val drawer = java.io.File(root, "hook/ReplyDrawerController.kt").readText()
        val view = java.io.File(root, "hook/ReplyDrawerView.kt").readText()
        val provider = java.io.File(root, "core/SettingsProvider.kt").readText()
        val sync = java.io.File(root, "core/SettingsSync.kt").readText()
        assertTrue(drawer.contains("ModulePrefs::saveThinkingEffort"))
        assertTrue(drawer.contains("EffortScope.ANALYSIS"))
        assertTrue(drawer.contains("EffortScope.MEMORY"))
        assertTrue(view.contains("reply_effort"))
        assertTrue(view.contains("reply_analysis_effort"))
        assertTrue(view.contains("reply_memory_effort"))
        assertTrue(provider.contains("putString(IntentSettings.KEY_THINKING_EFFORT"))
        assertTrue(provider.contains("MemorySettings.KEY_THINKING_EFFORT"))
        assertTrue(sync.contains("IntentSettings.KEY_THINKING_EFFORT"))
    }

    @Test fun settingsSessionInvalidatesAnalysisCacheOnlyWhenAnalysisEffortChanges() {
        val base = runtime(1, fixture(reply = ThinkingEffort.LOW, analysis = ThinkingEffort.MINIMAL,
            memory = ThinkingEffort.MEDIUM))
        val replyChanged = runtime(2, fixture(reply = ThinkingEffort.HIGH, analysis = ThinkingEffort.MINIMAL,
            memory = ThinkingEffort.MEDIUM))
        val memoryChanged = runtime(3, fixture(reply = ThinkingEffort.HIGH, analysis = ThinkingEffort.MINIMAL,
            memory = ThinkingEffort.HIGH))
        val analysisChanged = runtime(4, fixture(reply = ThinkingEffort.HIGH, analysis = ThinkingEffort.HIGH,
            memory = ThinkingEffort.HIGH))
        assertTrue(base.sameAnalysis(replyChanged))
        assertTrue(base.sameAnalysis(memoryChanged))
        assertFalse(base.sameAnalysis(analysisChanged))
        assertEquals("high", dev.jev.wechatmood.analysis.AnalysisThinking.apply(analysisChanged.intent.llm, JSONObject())
            .getString("reasoning_effort"))
    }
}
