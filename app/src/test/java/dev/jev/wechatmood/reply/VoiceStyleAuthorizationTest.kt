package dev.jev.wechatmood.reply

import dev.jev.wechatmood.memory.LearningTrack
import dev.jev.wechatmood.memory.MemoryTaskGate
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class VoiceStyleAuthorizationTest {
    private val config = ReplySettings.fromInput("https://api.deepseek.com/v1", "test-key", "deepseek-chat")

    private class Store : VoiceStyleStudy.Store {
        val gate = MemoryTaskGate()
        var now = 100L
        var since = now
        var reads = 0
        var checks = 0
        var writes = 0
        var material = VoiceStyleStudy.Material(listOf("好呀，明天见", "行，那就这么定啦"), "短句")
        var beforeRead: () -> Unit = {}
        var afterRead: () -> Unit = {}
        override fun begin(job: Job) = gate.begin("book.a", LearningTrack.STYLE, since, job)
        override fun read(ticket: MemoryTaskGate.Ticket): VoiceStyleStudy.Material {
            beforeRead()
            gate.requireCurrent(ticket, since)
            reads++
            return material.also { afterRead() }
        }
        override fun beforeRequest(ticket: MemoryTaskGate.Ticket) { gate.requireCurrent(ticket, since); checks++ }
        override fun save(ticket: MemoryTaskGate.Ticket, style: String) { gate.requireCurrent(ticket, since); writes++ }
        override fun finish(job: Job) = gate.finish("book.a", LearningTrack.STYLE, job)
        fun disable() { since = 0; gate.revokeAll() }
        fun enable() { since = ++now }
        fun clear() { gate.revoke("book.a", LearningTrack.STYLE); material = VoiceStyleStudy.Material(emptyList(), "") }
    }

    @Test fun disabledStudyNeverReadsSamplesOrStartsTransport() = runBlocking {
        val store = Store().apply { disable() }
        var requests = 0
        val error = runCatching { VoiceStyleStudy.learn(store, { config }) { _, _ -> requests++; "迟到结果" } }.exceptionOrNull()
        assertTrue(error is IllegalStateException)
        assertEquals(0, store.reads)
        assertEquals(0, requests)
        assertEquals(0, store.writes)
    }

    @Test fun revocationBetweenAdmissionAndReadingDoesNotReadAnySamples() = runBlocking {
        val store = Store().apply { beforeRead = { disable() } }
        var requests = 0
        assertTrue(runCatching { VoiceStyleStudy.learn(store, { config }) { _, _ -> requests++; "结果" } }
            .exceptionOrNull() is CancellationException)
        assertEquals(0, store.reads)
        assertEquals(0, requests)
        assertEquals(0, store.writes)
    }

    @Test fun consentChangedAfterReadIsCheckedAgainBeforeTransport() = runBlocking {
        val store = Store().apply { afterRead = { since = 0; enable() } }
        var requests = 0
        assertTrue(runCatching { VoiceStyleStudy.learn(store, { config }) { _, _ -> requests++; "结果" } }
            .exceptionOrNull() is CancellationException)
        assertEquals(1, store.reads)
        assertEquals(0, requests)
        assertEquals(0, store.writes)
    }

    @Test fun clearCancelsInFlightStudyAndLateNonCooperativeTransportCannotWrite() = runBlocking {
        val store = Store()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<String>()
        var requests = 0
        val study = async(start = CoroutineStart.UNDISPATCHED) {
            VoiceStyleStudy.learn(store, { config }) { _, _ ->
                requests++
                entered.complete(Unit)
                withContext(NonCancellable) { release.await() }
            }
        }
        entered.await()
        store.clear()
        release.complete("应被拒绝的迟到结果")
        assertTrue(runCatching { study.await() }.exceptionOrNull() is CancellationException)
        assertEquals(1, requests)
        assertEquals(0, store.writes)
        assertTrue(store.material.samples.isEmpty())
    }

    @Test fun disableCancelsRunningRequestAndReenableDoesNotAdoptItsLateResult() = runBlocking {
        val store = Store()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<String>()
        var cancelled = false
        val study = async(start = CoroutineStart.UNDISPATCHED) {
            VoiceStyleStudy.learn(store, { config }) { _, _ ->
                entered.complete(Unit)
                try { awaitCancellation() } finally {
                    cancelled = true
                    withContext(NonCancellable) { release.await() }
                }
            }
        }
        entered.await()
        store.disable()
        store.enable()
        release.complete("旧结果")
        assertTrue(runCatching { study.await() }.exceptionOrNull() is CancellationException)
        assertTrue(cancelled)
        assertEquals(0, store.writes)
        assertEquals("新授权结果", VoiceStyleStudy.learn(store, { config }) { _, _ -> "新授权结果" })
        assertEquals(1, store.writes)
    }

    @Test fun lateWriteChecksGenerationEvenWhenTransportIgnoresCancellation() = runBlocking {
        val store = Store()
        assertTrue(runCatching {
            VoiceStyleStudy.learn(store, { config }) { _, _ ->
                // Simulate a persisted consent epoch changing without cooperative task cancellation.
                store.since = 0
                store.enable()
                "旧授权的结果"
            }
        }.exceptionOrNull() is CancellationException)
        assertEquals(1, store.checks)
        assertEquals(0, store.writes)
    }

    @Test fun authorizedStudyKeepsMaterialAndWritesExactlyOneResult() = runBlocking {
        val store = Store()
        var sent: JSONObject? = null
        assertEquals("新口吻", VoiceStyleStudy.learn(store, { config }) { actual, payload ->
            assertSame(config, actual)
            sent = payload
            "新口吻"
        })
        assertTrue(sent.toString().contains("好呀，明天见"))
        assertTrue(sent.toString().contains("短句"))
        assertEquals(1, store.reads)
        assertEquals(1, store.checks)
        assertEquals(1, store.writes)
    }

    @Test fun disclosureNamesActualReplyServiceForOfficialAndCustomEndpointsAndRemainsVisibleWhenDisabled() {
        assertTrue(VoiceStyleStudy.disclosure(config).contains("整理与报告模型：DeepSeek（api.deepseek.com）"))
        val custom = ReplySettings.fromInput("https://relay.example.org/v1", "test-key", "some-model")
        val text = VoiceStyleStudy.disclosure(custom)
        assertTrue(text.contains("自定义服务（relay.example.org）"))
        assertTrue(text.contains("some-model"))
        assertFalse(text.contains("test-key"))
        val layout = File("src/main/res/layout/voice_profile.xml").readText()
        val ui = File("src/main/java/dev/jev/wechatmood/ui/VoiceProfileUi.kt").readText()
        assertTrue(layout.contains(VoiceStyleStudy.RETAINED))
        assertTrue(layout.contains("voiceModelDisclosure"))
        assertTrue(ui.contains("VoiceStyleStudy.disclosure(MemorySettings.settings(activity))"))
        assertTrue(ui.contains("tidy.isEnabled = false"))
        assertTrue(ui.contains("VoiceStyleStudy.DISABLED"))
        assertFalse(layout.contains("不会上传"))
        assertFalse(ui.contains("不会读取、保存或上传任何聊天内容"))
        val study = File("src/main/java/dev/jev/wechatmood/reply/VoiceStyleStudy.kt").readText()
        assertTrue(study.contains("override fun read(ticket: MemoryTaskGate.Ticket) = MemoryStorage.withAuthorization(ctx, ticket)"))
        assertTrue(study.contains("override fun beforeRequest(ticket: MemoryTaskGate.Ticket) = MemoryStorage.withAuthorization(ctx, ticket)"))
        assertTrue(study.contains("override fun save(ticket: MemoryTaskGate.Ticket, style: String) = MemoryStorage.withAuthorization(ctx, ticket)"))
    }
}
