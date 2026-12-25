package dev.jev.wechatmood.report

/** Request pixels survive only until a bounded number of subsequent analyses. Never retains host Views. */
object AnalysisOriginStash {
    private const val MAX_KEYS = 64
    private const val MAX_CHARACTERS = 24 * 1024 * 1024
    private val images = LinkedHashMap<String, List<String>>()
    private var characters = 0L

    @Synchronized fun put(key: String, selectedImageDataUris: List<String>) {
        if (key.isBlank()) return
        val selected = selectedImageDataUris.filter(String::isNotBlank).take(AnalysisExportContent.MAX_MEDIA)
        if (selected.isEmpty()) return
        val size = selected.sumOf { it.length.toLong() }
        if (size > MAX_CHARACTERS) return
        images.remove(key)?.let { characters -= it.sumOf { value -> value.length.toLong() } }
        images[key] = selected.toList()
        characters += size
        while (images.size > MAX_KEYS || characters > MAX_CHARACTERS) {
            images.remove(images.keys.first())?.let { characters -= it.sumOf { value -> value.length.toLong() } }
        }
    }
    @Synchronized fun get(key: String): List<String>? = images[key]?.toList()
    @Synchronized fun clear() { images.clear(); characters = 0 }
}
