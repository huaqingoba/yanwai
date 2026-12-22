package dev.jev.wechatmood.hook

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File

/** A bounded, shared path index. Callers perform scans and bitmap decoding on background workers. */
internal object MomentsSnsMediaCache {
    private const val RESCAN_NS = 10_000_000_000L
    private const val MAX_ACCOUNTS = 64
    private const val MAX_ENTRIES = 60_000
    private var indexedRoot: File? = null
    private var scannedAt = 0L
    private var lastMissScanAt = 0L
    private var filesById: Map<String, File> = emptyMap()

    fun rankFor(name: String): Int = when {
        name.startsWith("snstblur_src_") || name.startsWith("sight_") -> 0
        name.startsWith("snsb_") && name.length > 5 -> 3
        name.startsWith("snst_") && name.length > 5 -> 2
        name.startsWith("snsu_") && name.length > 5 -> 1
        else -> 0
    }

    fun ensureIndex(context: Context) = ensureIndex(context.cacheDir)

    @Synchronized
    internal fun ensureIndex(cache: File) {
        val now = System.nanoTime()
        if (indexedRoot == cache && now - scannedAt < RESCAN_NS) return
        filesById = runCatching { scan(cache) }.getOrDefault(emptyMap())
        indexedRoot = cache
        // Misses share this cooldown too: an unavailable video must not rescan 60k entries per URL.
        scannedAt = System.nanoTime()
        lastMissScanAt = 0L
    }

    fun find(context: Context, id: String): File? = find(context.cacheDir, id)

    @Synchronized
    internal fun find(cache: File, id: String): File? {
        if (id.isBlank()) return null
        ensureIndex(cache)
        filesById[id]?.takeIf { it.isFile && it.length() > 0L }?.let { return it }
        // WeChat can create a cache file after the first panel lookup. Retry one scan per cooldown,
        // while avoiding a full recursive walk for every missing media item in the same export.
        val now = System.nanoTime()
        if (now - lastMissScanAt >= RESCAN_NS) {
            filesById = runCatching { scan(cache) }.getOrDefault(filesById)
            scannedAt = now
            lastMissScanAt = now
            return filesById[id]?.takeIf { it.isFile && it.length() > 0L }
        }
        return null
    }

    internal fun scan(cache: File): Map<String, File> {
        val roots = if (cache.name == "sns") listOf(cache) else cache.listFiles().orEmpty().asSequence()
            .filter(File::isDirectory).take(MAX_ACCOUNTS)
            .map { File(it, "sns") }.filter(File::isDirectory).toList()
        val files = HashMap<String, File>()
        var inspected = 0
        for (root in roots) {
            for (file in root.walkTopDown().maxDepth(4)) {
                if (++inspected > MAX_ENTRIES) return files
                val rank = rankFor(file.name)
                if (rank == 0 || !file.isFile || file.length() == 0L) continue
                val id = file.name.substring(5)
                val previous = files[id]
                if (previous == null || rank > rankFor(previous.name)) files[id] = file
            }
        }
        return files
    }

    fun decodeThumbnail(context: Context, id: String, maxEdgePx: Int): Bitmap? = runCatching {
        val file = find(context, id) ?: return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val largest = maxOf(bounds.outWidth, bounds.outHeight)
        if (largest <= 0) return null
        val edge = maxEdgePx.coerceAtLeast(1)
        var sample = 1
        while ((largest.toLong() + sample - 1L) / sample > edge && sample < (1 shl 30)) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        val bitmap = BitmapFactory.decodeFile(file.absolutePath, options) ?: return null
        val decodedEdge = maxOf(bitmap.width, bitmap.height)
        if (decodedEdge <= edge) bitmap else {
            val scale = edge.toFloat() / decodedEdge
            Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).toInt().coerceAtLeast(1),
                (bitmap.height * scale).toInt().coerceAtLeast(1), true).also { if (it !== bitmap) bitmap.recycle() }
        }
    }.getOrNull()
}
