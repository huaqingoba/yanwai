package dev.jev.wechatmood.memory

import android.os.Bundle
import android.os.SharedMemory
import android.system.OsConstants
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer

/** Only the read-only FD crosses Binder, including for a full chat selection. */
internal object TidyHistoryTransfer {
    // One history text, a bounded before-edit sample and JSON escaping of up to six bytes per character.
    private const val MAX_ROW_BYTES = (TidyEstimate.BATCH_CHARS + 2_000) * 6 + 2_048
    private const val MAX_LEGACY_BYTES = 500 * 26_000
    private const val LENGTHS = "tidyHistoryRowBytes"
    const val WINDOWS = "tidyWindows"
    private const val WINDOW_BYTES = 20 // Long upper ID, Int count, Long membership signature

    fun <T> sendWindows(windows: List<TidyWindow>, args: Bundle, call: (Bundle) -> T): T {
        return SharedMemory.create("yanwai-tidy-plan", Math.addExact(4, Math.multiplyExact(windows.size, WINDOW_BYTES))).use { region ->
            val buffer = region.mapReadWrite()
            try {
                buffer.putInt(windows.size)
                for (window in windows) buffer.putLong(window.upTo).putInt(window.count).putLong(window.signature)
            } finally { SharedMemory.unmap(buffer) }
            check(region.setProtect(OsConstants.PROT_READ))
            args.putParcelable(WINDOWS, region)
            try { call(args) } finally { args.remove(WINDOWS) }
        }
    }

    @Suppress("DEPRECATION")
    fun openWindows(args: Bundle): SharedMemory? = args.getParcelable(WINDOWS)

    fun windows(region: SharedMemory): List<TidyWindow> {
        val buffer = region.mapReadOnly()
        return try {
            val count = buffer.int
            require(count >= 0 && count.toLong() * WINDOW_BYTES == buffer.remaining().toLong())
            List(count) { TidyWindow(buffer.long, buffer.int, buffer.long) }
        } finally { SharedMemory.unmap(buffer) }
    }

    fun <T> send(rows: List<ContactSample>, args: Bundle, call: (Bundle) -> T): T {
        if (rows.isEmpty()) return call(args)
        require(rows.size <= ManualTidy.MAX_MESSAGES)
        val parts = rows.map { it.json().toString().toByteArray(Charsets.UTF_8) }
        val sizes = IntArray(parts.size) { parts[it].size }
        require(sizes.all { it in 1..MAX_ROW_BYTES })
        // Keep the existing JSON array wire format. The byte index lets the reader decode one row at a time.
        return SharedMemory.create("yanwai-tidy", Math.toIntExact(sizes.sumOf { it.toLong() } + sizes.size + 1)).use { region ->
            val buffer = region.mapReadWrite()
            try {
                buffer.put('['.code.toByte())
                parts.forEachIndexed { index, bytes ->
                    if (index > 0) buffer.put(','.code.toByte())
                    buffer.put(bytes)
                }
                buffer.put(']'.code.toByte())
            } finally { SharedMemory.unmap(buffer) }
            check(region.setProtect(OsConstants.PROT_READ))
            args.putParcelable("tidyHistory", region)
            args.putIntArray(LENGTHS, sizes)
            try { call(args) } finally { args.remove("tidyHistory"); args.remove(LENGTHS) }
        }
    }

    @Suppress("DEPRECATION")
    fun open(args: Bundle): SharedMemory? = args.getParcelable("tidyHistory")

    fun read(region: SharedMemory?, args: Bundle): List<ContactSample> {
        if (region == null) return emptyList()
        val buffer = region.mapReadOnly()
        return try { decode(buffer, args.getIntArray(LENGTHS)) } finally { SharedMemory.unmap(buffer) }
    }

    internal fun decode(buffer: ByteBuffer, sizes: IntArray?): List<ContactSample> {
        fun sample(row: JSONObject): ContactSample {
            require(row.getString("kind") in setOf("text", "voice"))
            return requireNotNull(ContactSample.read(row, 1, TidyEstimate.BATCH_CHARS))
        }
        if (sizes == null) {
            require(buffer.remaining() in 1..MAX_LEGACY_BYTES)
            val rows = JSONArray(Charsets.UTF_8.decode(buffer).toString())
            require(rows.length() <= ManualTidy.MAX_MESSAGES)
            return (0 until rows.length()).map { sample(rows.getJSONObject(it)) }
        }
        require(sizes.size in 1..ManualTidy.MAX_MESSAGES && sizes.all { it in 1..MAX_ROW_BYTES })
        require(buffer.remaining().toLong() == sizes.sumOf { it.toLong() } + sizes.size + 1)
        val rows = sizes.mapIndexed { index, size ->
            require(buffer.get().toInt() == (if (index == 0) '[' else ',').code)
            val bytes = ByteArray(size)
            buffer.get(bytes)
            sample(JSONObject(bytes.toString(Charsets.UTF_8)))
        }
        require(buffer.get().toInt() == ']'.code)
        return rows
    }
}
