package dev.jev.wechatmood.analysis

import dev.jev.wechatmood.core.*
import kotlinx.coroutines.*
import dev.jev.wechatmood.report.AnalysisOriginStash
import dev.jev.wechatmood.hook.NativeVoiceBridge
import dev.jev.wechatmood.voice.VoicePreparation
import dev.jev.wechatmood.reply.ReplyAmbient
import dev.jev.wechatmood.reply.ReplyHttpClient
import dev.jev.wechatmood.usage.UsageScope
import java.util.concurrent.ConcurrentHashMap

object SignalAnalyzer {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessions = AnalysisSessionStore()
    private val ambientLock = Any()
    @Volatile private var ambientReady = false
    @Volatile private var ambientReadAt = 0L
    private var ambientRead: Deferred<ReplyAmbient>? = null
    private class Stage(@Volatile var text: String) {
        @Volatile var emotion: Mood? = null
    }
    private val stages = ConcurrentHashMap<String, Stage>()
    private val forced = ConcurrentHashMap.newKeySet<String>()
    private var prefetchJob: Job? = null
    private var prefetchedKey: AnalysisCacheKey? = null
    private var prefetchedMemoryRevision = -1L
    private val queue = AnalysisQueue(scope, ModulePrefs::canAnalyze, { input ->
        ModulePrefs.requestReload()
        analyze(input) {
            ModulePrefs.requestReload()
            ModulePrefs.canAnalyze(input)
        }
    }, onComplete = { mood ->
        MoodLog.i("聊天解读完成：${mood.label}；intentFailed=${mood.intentFailed}")
        ModulePrefs.report(if (mood.intentFailed) CachedAnalysisResult.RETRY_TEXT else "分析完成，已缓存 ${MoodStore.size()} 条")
        scope.launch(Dispatchers.Main) { dev.jev.wechatmood.hook.MessageSniffer.refresh() }
    }, onFailure = { error ->
        MoodLog.e("分析失败：${error.message}")
        ModulePrefs.report("分析失败：${error.message}")
    })
    fun failure(key: String): String? = queue.failure(key)
    fun retryFailure(key: String) { MoodStore.retryIntent(key); queue.retryFailure(key); NativeVoiceBridge.retryFailures() }
    fun cachedMood(input: AnalysisInput): Mood? {
        AnalysisResultCache.refreshEpoch()
        if (!ambientReady) return null
        MoodStore.get(input.key)?.let { return it }
        if (input.key in forced || stages.containsKey(input.key)) return null
        if (input.hasFreshAmbient()) return null
        val settings = ModulePrefs.analysisSettings() ?: return null
        val result = AnalysisResultCache.peek(input, settings) ?: return null
        return if (MoodStore.restore(input.key, result)) result.mood else MoodStore.get(input.key)
    }
    /** Explicit retries revoke the old owner and skip both disk and memory caches once. */
    fun reanalyze(input: AnalysisInput) {
        if (!ambientCanRun()) {
            scope.launch { reanalyze(input.copy(ambient = awaitAmbient())) }
            return
        }
        if (AnalysisMedia.blocked(input, ModulePrefs.analysisImageEnabled, ModulePrefs.analysisEmojiEnabled)) return
        prefetchJob?.cancel(); prefetchedKey = null
        queue.cancelMessage(input.key)
        sessions.invalidateConversation(input.talker)
        stages.remove(input.key)
        MoodStore.invalidate(input.key)
        if (!input.hasFreshAmbient()) ModulePrefs.analysisSettings()?.let { AnalysisResultCache.invalidate(input, it) }
        retryFailure(input.key)
        forced.add(input.key)
        submit(input)
    }
    /** Cache-only IO: entering a chat with auto analysis disabled never starts a model request. */
    fun prefetch(input: AnalysisInput) {
        AnalysisResultCache.refreshEpoch()
        if (!ambientCanRun()) return
        if (input.hasFreshAmbient()) return
        val settings = ModulePrefs.analysisSettings() ?: return
        val key = AnalysisCacheKey.of(input, settings) ?: return
        val memoryRevision = AnalysisResultCache.memoryRevision
        if ((key == prefetchedKey && prefetchedMemoryRevision == memoryRevision) || input.key in forced) return
        prefetchJob?.cancel()
        prefetchedKey = key
        prefetchedMemoryRevision = memoryRevision
        prefetchJob = scope.launch {
            if (!dev.jev.wechatmood.hook.ReplyDatabaseHistory.matchesAnalysisAccount(input)) return@launch
            val result = AnalysisResultCache.find(input, settings)
            ensureActive()
            if (result != null && ModulePrefs.analysisSettings()?.sameAnalysis(settings) == true)
                MoodStore.restore(input.key, result)
            withContext(Dispatchers.Main) { dev.jev.wechatmood.hook.MessageSniffer.refresh() }
        }
    }
    fun progress(key: String): String? = stages[key]?.text
    fun partialMood(key: String): Mood? = stages[key]?.emotion
    fun reconcile(visibleKeys: Set<String>, talker: String?) {
        MoodStore.pinVisible(if (talker == null) emptySet() else visibleKeys)
        if (talker == null) queue.cancelAll() else queue.reconcile(visibleKeys, talker)
        pruneForced()
    }
    fun cancelConversation(talker: String) {
        queue.cancelConversation(talker)
        pruneForced()
        sessions.invalidateConversation(talker)
    }
    fun cancelMessage(key: String) { queue.cancelMessage(key); pruneForced() }
    fun cancelAll() { queue.cancelAll(); MoodStore.pinVisible(emptySet()); prefetchJob?.cancel(); prefetchedKey = null; forced.clear() }
    fun resetSettings() {
        cancelAll(); queue.resetSettings(); stages.clear(); forced.clear(); AnalysisResultCache.clearMemory()
        sessions.clear()
        AnalysisOriginStash.clear()
    }

    fun submit(input: AnalysisInput, stillVisible: () -> Boolean = { true }): String? {
        if (!ambientCanRun()) return null
        if (!ModulePrefs.canAnalyze(input) || MessagePolicy.textOrNull(input.text) == null) {
            forced.remove(input.key)
            return null
        }
        val key = input.key
        if (cachedMood(input) != null) return key
        if (AnalysisMedia.blocked(input, ModulePrefs.analysisImageEnabled, ModulePrefs.analysisEmojiEnabled)) {
            forced.remove(key)
            return null
        }
        queue.submit(input, stillVisible)
        if (!MoodStore.isPending(key)) forced.remove(key)
        return key
    }

    private fun pruneForced() { forced.removeAll { !MoodStore.isPending(it) } }

    /** Read the same permission-filtered host snapshot used by replies before any analysis cache lookup. */
    fun refreshAmbient() { requestAmbientRead(force = true) }

    private fun ambientCanRun(): Boolean {
        val expired = ambientReady && System.currentTimeMillis() - ambientReadAt >= AMBIENT_REFRESH_INTERVAL_MS
        if (!ambientReady || expired) {
            requestAmbientRead(force = expired)
            return false
        }
        return true
    }

    private fun requestAmbientRead(force: Boolean): Deferred<ReplyAmbient>? = synchronized(ambientLock) {
        ambientRead?.takeIf { it.isActive }?.let { return@synchronized it }
        if (!force && ambientReady && System.currentTimeMillis() - ambientReadAt < AMBIENT_REFRESH_INTERVAL_MS)
            return@synchronized null
        ambientReady = false
        scope.async(start = CoroutineStart.LAZY) {
            try {
                ModulePrefs.replyAmbient().also(ModulePrefs::cacheAnalysisAmbient)
            } finally {
                synchronized(ambientLock) {
                    ambientReadAt = System.currentTimeMillis()
                    ambientReady = true
                    ambientRead = null
                }
                dev.jev.wechatmood.hook.MessageSniffer.refresh()
            }
        }.also { read ->
            ambientRead = read
            read.start()
        }
    }

    private suspend fun awaitAmbient(): ReplyAmbient {
        val refresh = requestAmbientRead(force = false)
        return refresh?.await() ?: ModulePrefs.analysisAmbient()
    }

    suspend fun requestMood(text: String, context: List<ContextMessage> = emptyList(),
        speaker: String = "对方"): Mood {
        val snapshot = requireNotNull(ModulePrefs.analysisSettings()) { "设置尚未连接" }
        val input = AnalysisInput(text, "sample", context, speaker = speaker, ambient = ModulePrefs.replyAmbient())
        val client = ReplyHttpClient(recordUsage = UsageScope.host(null, input.talker, "聊天分析").recorder())
        return AnalysisRouter.analyze(input, snapshot,
            { settings, payload -> client.request(settings, payload) { it } })
    }

    private suspend fun analyze(input: AnalysisInput, shouldContinue: () -> Boolean = { true }): Mood = withContext(Dispatchers.IO) {
        val job = currentCoroutineContext()
        // Keep both rounds on the same endpoint and credential, even if settings change mid-request.
        val snapshot = requireNotNull(ModulePrefs.analysisSettings()) { "设置尚未连接" }
        val settings = snapshot.intent.llm
        fun active(): Boolean {
            job.ensureActive()
            return shouldContinue() && ModulePrefs.analysisSettings()?.sameAnalysis(snapshot) == true &&
                !AnalysisMedia.blocked(input, ModulePrefs.analysisImageEnabled, ModulePrefs.analysisEmojiEnabled)
        }
        check(snapshot.canAnalyze) { "请先配置所选分析模型" }
        if (!active()) throw CancellationException("分析已关闭或配置已改变")
        MoodLog.i("ANALYSIS_CONTEXT profileScopes=${snapshot.profileUsage.wire} styleScopes=${snapshot.styleUsage.wire} " +
            "usedProfile=${input.contactProfile.isNotBlank()} usedVoiceStyle=${input.contactVoiceStyle.isNotBlank()}")
        val verifiedAccount = dev.jev.wechatmood.hook.ReplyDatabaseHistory.matchesAnalysisAccount(input)
        val bypassCache = forced.remove(input.key)
        if (verifiedAccount && !bypassCache && !input.hasFreshAmbient()) {
            val cached = AnalysisResultCache.find(input, snapshot)
            if (!active()) throw CancellationException("分析已关闭或配置已改变")
            if (cached != null) {
                MoodStore.failureDeadline(input.key, cached)
                return@withContext cached.mood
            }
        } else if (!verifiedAccount) MoodLog.i("ANALYSIS_CACHE_ACCOUNT_UNVERIFIED 当前消息账号未核对，暂用内存缓存")
        val stage = Stage("正在分析…")
        stages[input.key] = stage
        try {
            val total = input.context.count { it.voice != null } + if (input.voice != null) 1 else 0
            var completed = 0
            val prepared = VoicePreparation.analysis(input) { source ->
                job.ensureActive()
                if (!active()) throw CancellationException("分析已关闭或配置已改变")
                stage.text = "正在转写语音 ${++completed}/$total…"
                NativeVoiceBridge.transcribe(source, shouldContinue)
            }
            if (input.voice != null && verifiedAccount && !bypassCache && !prepared.hasFreshAmbient()) {
                val cached = AnalysisResultCache.find(prepared, snapshot)
                if (!active()) throw CancellationException("分析已关闭或配置已改变")
                if (cached != null) {
                    MoodStore.failureDeadline(input.key, cached)
                    return@withContext cached.mood
                }
            }
            stage.text = "正在分析…"
            val analysisAccount = input.accountScope.takeIf { verifiedAccount }
            val analysisClient = ReplyHttpClient(recordUsage = UsageScope.host(analysisAccount,
                input.talker, "聊天分析").recorder())
            val visual = prepared.imageKey != null && AnalysisMedia.visualEnabled(prepared,
                ModulePrefs.analysisImageEnabled && snapshot.analysisImageEnabled,
                ModulePrefs.analysisEmojiEnabled && snapshot.analysisEmojiEnabled) && snapshot.intent.llm.isConfigured
            val image = if (visual) dev.jev.wechatmood.hook.MessageSniffer.analysisImage(input) else null
            val target = AnalysisMedia.requestInput(prepared.copy(imageDataUri = image),
                ModulePrefs.analysisImageEnabled && snapshot.analysisImageEnabled,
                ModulePrefs.analysisEmojiEnabled && snapshot.analysisEmojiEnabled)
            AnalysisOriginStash.put(target.key, target.selectedImageDataUris)
            if (target.key != input.key) AnalysisOriginStash.put(input.key, target.selectedImageDataUris)
            val mood = AnalysisRouter.analyze(target, snapshot,
                { config, payload ->
                    sessions.exchange(prepared, config, payload, snapshot.emotion.reuseContext && verifiedAccount && !bypassCache,
                        ::active) { request ->
                        analysisClient.request(config, request) { it }
                    }
                }, ::active,
                { emotion ->
                    stage.text = emotion.detail.substringAfter('\n') + "\n智能分析中…"
                    stage.emotion = emotion.copy(detail = emotion.detail + "\n智能分析中…")
                }, mediaEnabled = { ModulePrefs.analysisMediaEnabled },
                imageEnabled = { ModulePrefs.analysisImageEnabled }, emojiEnabled = { ModulePrefs.analysisEmojiEnabled })
            val note = buildString {
                if (input.voice != null) append("\n\n语音转写：${prepared.text}\n（仅根据转写文字分析）")
                if (prepared.coverage.unavailableVoice > 0) append("\n前文有 ${prepared.coverage.unavailableVoice} 条语音未能转写，分析依据不完整。")
            }
            val result = mood.copy(detail = mood.detail + note)
            if (!active()) throw CancellationException("分析已关闭或配置已改变")
            if (verifiedAccount && !prepared.hasFreshAmbient()) {
                AnalysisResultCache.save(prepared, snapshot, result, AnalysisState.build(target).toString())
            }
            result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!active()) throw CancellationException("分析已关闭或配置已改变")
            MoodLog.e("分析失败：${e.message}")
            val result = stage.emotion?.let { it.copy(intentFailed = true,
                detail = it.detail.replace("智能分析中…", CachedAnalysisResult.RETRY_TEXT)) }
                ?: CachedAnalysisResult.failure()
            if (verifiedAccount && !input.hasFreshAmbient())
                AnalysisResultCache.save(input, snapshot, result, AnalysisState.build(input).toString())
            result
        } finally {
            stages.remove(input.key, stage)
        }
    }

    private const val AMBIENT_REFRESH_INTERVAL_MS = 15 * 60_000L

}
