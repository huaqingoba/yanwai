package dev.jev.wechatmood.hook

import java.util.WeakHashMap

internal class MomentsFeedItemCache(
    private val extractor: (Any) -> MomentsFeedItem? = { MomentsSnsReflection.extract(it) },
) {
    private data class Entry(val value: MomentsFeedItem?)

    private val entries = WeakHashMap<Any, Entry>()

    fun get(item: Any?): MomentsFeedItem? {
        item ?: return null
        return synchronized(entries) {
            if (entries.containsKey(item)) return@synchronized entries[item]?.value
            val value = runCatching { extractor(item) }.getOrNull()
            entries[item] = Entry(value)
            value
        }
    }

    fun clear() {
        synchronized(entries) { entries.clear() }
    }
}
