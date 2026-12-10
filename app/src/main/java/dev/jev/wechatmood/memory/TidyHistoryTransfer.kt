package dev.jev.wechatmood.memory

import android.os.Bundle
import android.os.SharedMemory
import android.system.OsConstants
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer

/** Only the read-only FD crosses Binder, including for a full chat selection. */
internal object TidyHistoryTransfer {
    // Per row: two 2,000-character strings (including JSON escapes) and bounded metadata.
    private const val MAX_ROW_BYTES = 26_000
    private const val LENGTHS = "tidyHistoryRowBytes"

    fun <T> send(rows: List<ContactSample>, args: Bundle, call: (Bundle) -> T): T {
        if (rows.isEmpty()) return call(args)
        require(rows.size <= ManualTidy.ALL_HISTORY_LIMIT)
        val parts = rows.map { it.json().toString().toByteArray(Charsets.UTF_8) }
        val sizes = IntArray(parts.size) { parts[it].size }
        require(sizes.all { it in 1..MAX_ROW_BYTES })
        // Keep the existing JSON array wire format. The byte index lets the reader decode one row at a time.
        return SharedMemory.create("yanwai-tidy", sizes.sum() + sizes.size + 1).use { region ->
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
            return requireNotNull(ContactSample.read(row, 1))
        }
        if (sizes == null) {
            require(buffer.remaining() in 1..ManualTidy.MAX_MESSAGES * MAX_ROW_BYTES)
            val rows = JSONArray(Charsets.UTF_8.decode(buffer).toString())
            require(rows.length() <= ManualTidy.MAX_MESSAGES)
            return (0 until rows.length()).map { sample(rows.getJSONObject(it)) }
        }
        require(sizes.size in 1..ManualTidy.ALL_HISTORY_LIMIT && sizes.all { it in 1..MAX_ROW_BYTES })
        require(buffer.remaining() == sizes.sum() + sizes.size + 1)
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
