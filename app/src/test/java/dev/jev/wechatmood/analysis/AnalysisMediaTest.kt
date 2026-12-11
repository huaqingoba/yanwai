package dev.jev.wechatmood.analysis

import dev.jev.wechatmood.core.*
import dev.jev.wechatmood.hook.MessageContext
import dev.jev.wechatmood.hook.MessageMetadata
import dev.jev.wechatmood.reply.*
import dev.jev.wechatmood.support.DisplaySettingsHarness
import dev.jev.wechatmood.support.SettingsResources
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class AnalysisMediaTest {
    private val uri = "data:image/jpeg;base64,/9j/2Q=="
    private val llm = ReplySettings.fromInput("https://example.test/v1", "fake", "vision")
    private val reading = JSONObject().put("choices", JSONArray().put(JSONObject().put("finish_reason", "stop")
        .put("message", JSONObject().put("content",
            """{"emotion":"平静","intent":"可能在打招呼","concern":"期待回应","tone":"平和"}""")))).toString()
    private fun settings(enabled: Boolean = true, source: EmotionSource = EmotionSource.LLM) = RuntimeSettings(1, false,
        ApiSettings.fromInput(ApiSettings.DEFAULT_ENDPOINT, "fake"), "install",
        intent = IntentSettings(IntentRoute.LLM, llm), emotion = EmotionSettings(source), analysisMediaEnabled = enabled)
    private fun input(type: Int, text: String = "<media>private-token</media>") =
        requireNotNull(MessageContext.collect(MessageMetadata(type, 0, text, "friend", 21, 2000), 0) { null })
            .copy(accountScope = AnalysisCacheKey.digest("account"))
    private fun source(path: String) = File("src/main/$path").readText()

    @Test fun oldSettingsDefaultToEnabledAndReplyVariantOverlayPreservesDisabledChoice() {
        assertEquals("analysis_media_enabled", AnalysisMedia.KEY)
        assertTrue(AnalysisMedia.enabled(emptyMap<String, Any?>()::get))
        assertTrue(AnalysisMedia.enabled { "false" })
        assertTrue(RuntimeSettings(1, false, ApiSettings.fromInput(ApiSettings.DEFAULT_ENDPOINT, ""), "install").analysisMediaEnabled)
        assertFalse(AnalysisMedia.enabled(mapOf(AnalysisMedia.KEY to false)::get))
        assertFalse(settings(false).withReplyVariants(3).analysisMediaEnabled)
        val provider = source("java/dev/jev/wechatmood/core/SettingsProvider.kt")
        val decoder = source("java/dev/jev/wechatmood/core/SettingsSync.kt")
        assertTrue(provider.contains("putBoolean(AnalysisMedia.KEY, AnalysisMedia.enabled { prefs.all[it] })"))
        assertTrue(decoder.contains("bundle.getBoolean(it, AnalysisMedia.DEFAULT_ENABLED)"))
    }

    @Test fun disabledCaptureDoesNotReadPixelsFilesOrEncodeDataUri() = runBlocking {
        var reads = 0
        assertNull(AnalysisMedia.capture({ false }) { reads++; error("must not read media") })
        assertEquals(0, reads)
        assertEquals(uri, AnalysisMedia.capture({ true }) { reads++; uri })
        assertEquals(1, reads)
        var enabled = true
        assertNull(AnalysisMedia.capture({ enabled }) { reads++; enabled = false; uri })
        assertEquals(2, reads)
        val sniffer = source("java/dev/jev/wechatmood/hook/MessageSniffer.kt")
        val capture = sniffer.substringAfter("private suspend fun captureAnalysisImage").substringBefore("fun currentReplyTalker")
        assertTrue(capture.indexOf("if (!ModulePrefs.analysisMediaEnabled) return null") < capture.indexOf("active.get()"))
        assertTrue(sniffer.contains("String? = AnalysisMedia.capture({ ModulePrefs.analysisMediaEnabled })"))
    }

    @Test fun enabledRoutesAttachPixelsAndDisabledRoutesPreserveTextWithoutImages() = runBlocking {
        for (source in EmotionSource.entries) for (enabled in listOf(true, false)) {
            val target = input(1, "[微笑]😂")
            var reads = 0
            val prepared = target.copy(imageDataUri = AnalysisMedia.capture({ enabled }) { reads++; uri })
            var llmCalls = 0
            val result = AnalysisRouter.analyze(prepared, settings(enabled, source), { payload ->
                assertFalse(payload.toString().contains("image_url"))
                assertEquals(if (enabled) "[图片]" else target.text, payload.getJSONObject("state").getString("message"))
                JevFixtures.reply(payload)
            }, { _, payload ->
                llmCalls++
                val content = payload.getJSONArray("messages").getJSONObject(1).get("content")
                if (enabled) {
                    val parts = content as JSONArray
                    assertEquals("image_url", parts.getJSONObject(1).getString("type"))
                    assertEquals(uri, parts.getJSONObject(1).getJSONObject("image_url").getString("url"))
                } else {
                    assertTrue(content is String)
                    assertEquals(target.text, JSONObject(content as String).getString("message"))
                    assertFalse(payload.toString().contains("image_url"))
                }
                reading
            })
            assertFalse(result.intentFailed)
            assertEquals(if (enabled) 1 else 0, reads)
            assertEquals(1, llmCalls)
        }
    }

    @Test fun disabledRouterDiscardsAlreadyPreparedImageDataForTextEmoji(): Unit = runBlocking {
        val target = input(1, "😂").copy(imageDataUri = uri)
        AnalysisRouter.analyze(target, settings(false), { error("unexpected JEV") }, { _, payload ->
            assertFalse(payload.toString().contains("image_url"))
            assertFalse(payload.toString().contains("base64"))
            assertEquals("😂", JSONObject(payload.getJSONArray("messages").getJSONObject(1).getString("content")).getString("message"))
            reading
        })
    }

    @Test fun disabledSinglePicturesAndStickersExplainWhyAndNeverRequestAModel() = runBlocking {
        for (type in listOf(3, 47)) for (source in EmotionSource.entries) {
            var calls = 0
            val error = runCatching {
                AnalysisRouter.analyze(input(type).copy(imageDataUri = uri), settings(false, source),
                    { calls++; error("JEV must not be called") }, { _, _ -> calls++; reading })
            }.exceptionOrNull()
            assertEquals(AnalysisMedia.DISABLED_MESSAGE, error?.message)
            assertEquals(0, calls)
        }
        val sniffer = source("java/dev/jev/wechatmood/hook/MessageSniffer.kt")
        val action = sniffer.substringAfter("fun analyzeMessage(").substringBefore("fun closeCard(")
        val guard = action.indexOf("AnalysisMedia.blocked(input, ModulePrefs.analysisMediaEnabled)")
        assertTrue(guard >= 0 && guard < action.indexOf("ModulePrefs.selectMessage(input)"))
        assertTrue(action.contains("Toast.makeText(view.context, AnalysisMedia.DISABLED_MESSAGE, Toast.LENGTH_SHORT).show()"))
        val analyzer = source("java/dev/jev/wechatmood/analysis/SignalAnalyzer.kt")
        val submit = analyzer.substringAfter("fun submit(").substringBefore("private fun pruneForced")
        assertTrue(submit.indexOf("cachedMood(input)") < submit.indexOf("AnalysisMedia.blocked"))
        assertTrue(submit.indexOf("AnalysisMedia.blocked") < submit.indexOf("queue.submit"))
    }

    @Test fun textEmojiRemainTextWhileIndependentStickersAreBlocked() {
        for (text in listOf("[微笑]", "[捂脸][旺柴]", "😂", "👩🏽‍💻", "🇨🇳", "1️⃣", "❤️")) {
            val target = input(1, text)
            assertNotNull(target.imageKey)
            assertTrue(target.imageHasText)
            val disabled = AnalysisMedia.requestInput(target.copy(imageDataUri = uri), false)
            assertEquals(text, disabled.text)
            assertNull(disabled.imageKey)
            assertNull(disabled.imageDataUri)
            assertEquals(text, AnalysisState.build(disabled).getString("message"))
        }
        val literal = input(1, "[图片]")
        assertFalse(AnalysisMedia.blocked(literal, false))
        assertEquals("[图片]", AnalysisMedia.requestInput(literal, false).text)
        assertFalse(input(47).imageHasText)
        assertTrue(AnalysisMedia.blocked(input(47), false))
    }

    @Test fun disablingBetweenAnalysisStagesStripsEmojiPixelsBeforeTheNextSend() = runBlocking {
        var enabled = true
        val target = input(1, "[微笑]").copy(imageDataUri = uri)
        val mood = AnalysisRouter.analyze(target, settings(source = EmotionSource.JEV), { payload ->
            enabled = false
            JevFixtures.reply(payload)
        }, { _, payload ->
            assertFalse(payload.toString().contains("image_url"))
            assertEquals("[微笑]", JSONObject(payload.getJSONArray("messages").getJSONObject(1).getString("content")).getString("message"))
            reading
        }, mediaEnabled = { enabled })
        assertFalse(mood.intentFailed)
        assertFalse(mood.detail.contains("意图分析使用所附图片"))
    }

    @Test fun settingsPushChangesPermissionWithoutResettingCachedResultsOrRequestOwnership() {
        MoodStore.clear()
        try {
            var resets = 0
            val session = SettingsSession { resets++ }
            val before = settings()
            session.accept(before)
            val target = input(47)
            val key = AnalysisCacheKey.of(target, before)
            val mood = Mood("已有结果", 0.0, 0, "", "原有图片解读")
            assertTrue(MoodStore.complete(requireNotNull(MoodStore.acquire(target.key)), mood))
            val pending = requireNotNull(MoodStore.acquire("pending-text"))
            for (enabled in listOf(false, true, false)) {
                val updated = settings(enabled)
                assertEquals(SettingsAcceptance.ADOPTED, session.accept(updated, fromProvider = false))
                assertEquals(enabled, session.current!!.analysisMediaEnabled)
                assertEquals(key, AnalysisCacheKey.of(target, updated))
                assertTrue(before.sameAnalysis(updated))
                assertSame(mood, MoodStore.get(target.key))
                assertNull(MoodStore.acquire(target.key))
            }
            assertEquals(1, resets)
            assertTrue(MoodStore.complete(pending, mood))
        } finally { MoodStore.clear() }
    }

    @Test fun analysisPageSwitchSavesImmediatelyAndRestoresTheSavedStateOnFailure() {
        val page = SettingsResources("activity_main", "emotionPanel")
        val control = page.node("analysisMediaEnabled")
        assertEquals("分析图片与表情", control.label)
        assertTrue(control.type.endsWith("MaterialSwitch"))
        assertFalse(control.savesState)
        assertTrue(control.minimumHeight >= 48)
        assertEquals("关闭后只分析文字与语音转写；已生成的结果不受影响", page.explanationAfter(control.id))
        val live = DisplaySettingsHarness("bindAnalysisMediaSettings")
        assertTrue(live.binding.analysisMediaEnabled.isChecked)
        assertTrue(live.writes.isEmpty())
        live.binding.analysisMediaEnabled.isChecked = false
        assertEquals(listOf(mapOf(AnalysisMedia.KEY to false)), live.writes)
        live.activity.writable = false
        live.binding.analysisMediaEnabled.isChecked = true
        assertFalse(live.binding.analysisMediaEnabled.isChecked)
        assertEquals(false, live.values[AnalysisMedia.KEY])
        assertEquals(1, live.writes.size)
        val restored = DisplaySettingsHarness("bindAnalysisMediaSettings", mapOf(AnalysisMedia.KEY to false))
        assertFalse(restored.binding.analysisMediaEnabled.isChecked)
        assertTrue(restored.writes.isEmpty())
    }

    @Test fun disablingAnalysisMediaLeavesFocusedReplyImagesIntact() {
        assertFalse(settings(false).analysisMediaEnabled)
        val sticker = MessageMetadata(47, 0, "private-token", "friend", 21, 2000)
        val image = ReplyImage(sticker.messageId, sticker.speaker(), sticker.createdAt, uri)
        val context = ReplyContext.collect("friend", listOf(sticker), targetImage = image)
        val content = ReplyProtocol.payload(llm, context, "", "", "").getJSONArray("messages").getJSONObject(1).getJSONArray("content")
        assertEquals("image_url", content.getJSONObject(1).getString("type"))
        assertEquals(uri, content.getJSONObject(1).getJSONObject("image_url").getString("url"))
        val reply = source("java/dev/jev/wechatmood/hook/MessageSniffer.kt")
            .substringAfter("fun suggestReply(").substringBefore("internal suspend fun analysisImage(")
        assertTrue(reply.contains("MediaImage.capture(bubble)"))
        assertFalse(reply.contains("AnalysisMedia") || reply.contains("analysisMediaEnabled"))
    }

    @Test fun loadedToastAndGuideStateTheCurrentBehavior() {
        val hook = source("java/dev/jev/wechatmood/xposed/HookEntry.kt")
        assertTrue(hook.contains("private var announced = false"))
        assertTrue(hook.contains("if (!announced) {\n                        announced = true"))
        assertTrue(hook.contains("Toast.makeText(activity, \"言外已加载\", Toast.LENGTH_LONG).show()"))
        assertFalse(hook.contains("仅分析纯文本"))
        assertTrue(hook.contains("Toast.makeText(activity, \"情绪助手初始化失败，请查看模块日志\", Toast.LENGTH_LONG).show()"))
        val guide = source("res/layout/activity_main.xml")
        assertFalse(guide.contains("图片等其他媒体不参与理解"))
        assertTrue(guide.contains("是否分析图片与表情"))
        assertTrue(guide.contains("语音仍使用微信原生转写，可能联网"))
    }
}
