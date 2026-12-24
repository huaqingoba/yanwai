package dev.jev.wechatmood.core

import android.content.Context
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Host-side client only. No cache files are created in the host or on shared storage. */
object AnalysisResultCache {
    @Volatile private var context: Context? = null
    private var lastFailure = 0L
    private val memory = AnalysisCacheMemory()
    @Volatile var memoryRevision = 0L
        private set
    @Volatile private var onInvalidated: () -> Unit = {}
    private val epochWorker = Executors.newSingleThreadExecutor { Thread(it, "yanwai-cache-epoch").apply { isDaemon = true } }
    private val epochScheduled = AtomicBoolean(false)
    private val epoch = AnalysisCacheEpoch(SystemClock::uptimeMillis, {
        val response = requireNotNull(SettingsTransport.call(requireNotNull(context), "analysis_cache_epoch", null, null))
        check(response.containsKey("epoch")) { "Missing cache epoch" }
        response.getLong("epoch")
    }, {
        clearMemory()
        MoodStore.clear()
        runCatching { onInvalidated() }.onFailure(::failed)
    })

    /** UI reads never block on Binder or its service fallback; IO lookups check before using memory. */
    fun refreshEpoch() {
        if (context == null || !epoch.needsRefresh()) return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (epochScheduled.compareAndSet(false, true)) epochWorker.execute {
                try { runCatching { epoch.refresh() }.onFailure(::failed) }
                finally { epochScheduled.set(false) }
            }
        } else runCatching { epoch.refresh() }.onFailure(::failed)
    }

    fun peek(input: AnalysisInput, settings: RuntimeSettings): CachedAnalysisResult? {
        refreshEpoch()
        return AnalysisCacheKey.of(input, settings)?.let(memory::find)
    }
    fun invalidate(input: AnalysisInput, settings: RuntimeSettings) {
        AnalysisCacheKey.of(input, settings)?.let(memory::remove)
    }
    @Synchronized fun clearMemory() { memory.clear(); memoryRevision++ }
    fun init(context: Context, onInvalidated: () -> Unit = {}) {
        this.context = context.applicationContext ?: context
        this.onInvalidated = onInvalidated
    }
    @Synchronized private fun failed(error: Throwable) {
        val now = System.nanoTime()
        if (lastFailure == 0L || now - lastFailure > 30_000_000_000L) {
            MoodLog.w("ANALYSIS_CACHE_BRIDGE_FAILED ${error.javaClass.simpleName}；持久缓存暂不可用，本次使用内存")
            lastFailure = now
        }
    }
    fun find(input: AnalysisInput, settings: RuntimeSettings): CachedAnalysisResult? {
        peek(input, settings)?.let { return it }
        return runCatching {
            AnalysisCacheLookup.find(input, settings, read = { key ->
                val response = requireNotNull(SettingsTransport.call(requireNotNull(context), "cache_get", key.value, null))
                response.getString("payload")?.let(CachedAnalysisResult::decode)
            }, promote = { key, result ->
                runCatching { write(key, result, AnalysisCacheKey.conversationKey(input)) }.onFailure(::failed)
            })
        }.onFailure(::failed).getOrNull()?.also {
            AnalysisCacheKey.of(input, settings)?.let { key -> memory.save(key, it) }
            MoodLog.i("ANALYSIS_CACHE_HIT 已读取言外本地分析结果")
        }
    }
    fun save(input: AnalysisInput, settings: RuntimeSettings, mood: Mood, evidence: String) {
        val key = AnalysisCacheKey.of(input, settings) ?: return
        refreshEpoch()
        val result = CachedAnalysisResult(mood, evidence, System.currentTimeMillis())
        memory.save(key, result)
        runCatching {
            write(key, result, AnalysisCacheKey.conversationKey(input))
            MoodLog.i("ANALYSIS_CACHE_SAVED 分析结果已保存到言外私有目录")
        }.onFailure(::failed)
    }
    private fun write(key: AnalysisCacheKey, result: CachedAnalysisResult, conversation: String) {
        val payload = result.encode()
        require(payload.toByteArray(Charsets.UTF_8).size <= 256 * 1024)
        val extras = Bundle().apply { putString("payload", payload); putString("conversation", conversation) }
        val response = requireNotNull(SettingsTransport.call(requireNotNull(context), "cache_put", key.value, extras))
        check(response.getBoolean("saved"))
    }
}
