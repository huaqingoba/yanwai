package dev.jev.wechatmood.core

/** Async cache for learned context; visible chat scans must never make cross-process calls inline. */
internal class AnalysisLearnedContextCache(
    private val execute: (() -> Unit) -> Unit,
    private val onReady: () -> Unit,
    private val now: () -> Long = System::nanoTime,
    private val ttlNanos: Long = 5_000_000_000L,
    private val capacity: Int = 128,
) {
    data class Value(val profile: String = "", val voiceStyle: String = "")
    private data class Entry(val value: Value, val expiresAt: Long)
    private val values = LinkedHashMap<String, Entry>(16, 0.75f, true)
    private val loading = mutableSetOf<String>()

    /** Returns null while a value is being loaded; the callback requests a fresh visible scan. */
    fun getOrLoad(key: String, load: () -> Value): Value? {
        synchronized(this) {
            values[key]?.let { entry ->
                if (now() < entry.expiresAt) return entry.value
                values.remove(key)
            }
            if (!loading.add(key)) return null
        }
        execute {
            val result = runCatching(load).getOrDefault(Value())
            synchronized(this) {
                loading.remove(key)
                values[key] = Entry(result, now() + ttlNanos)
                while (values.size > capacity) values.remove(values.keys.first())
            }
            onReady()
        }
        return null
    }

    @Synchronized fun clear() {
        values.clear()
    }
}
