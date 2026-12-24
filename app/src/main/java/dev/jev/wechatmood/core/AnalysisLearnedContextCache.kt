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

    /** Keep a prior value usable during refresh; notify only when a completed value actually changes. */
    fun getOrLoad(key: String, load: () -> Value): Value? {
        val previous: Entry?
        synchronized(this) {
            previous = values[key]
            if (previous != null && now() < previous.expiresAt) return previous.value
            // A refresh must not temporarily erase the profile/style and change a card's key.
            if (!loading.add(key)) return previous?.value
        }
        execute {
            val result = runCatching(load).getOrDefault(previous?.value ?: Value())
            synchronized(this) {
                loading.remove(key)
                values[key] = Entry(result, now() + ttlNanos)
                while (values.size > capacity) values.remove(values.keys.first())
            }
            if (previous?.value != result) onReady()
        }
        return previous?.value
    }

    @Synchronized fun clear() {
        values.clear()
    }
}
