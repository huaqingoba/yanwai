package dev.jev.wechatmood.memory

import android.os.Bundle
import android.os.SharedMemory
import android.system.OsConstants
import org.json.JSONArray

/** A 500-message selection can exceed Binder's transaction limit. Only the read-only FD crosses Binder. */
internal object TidyHistoryTransfer {
    // Per row: two 2,000-character strings (including JSON escapes) and bounded metadata.
    private const val MAX_BYTES = ManualTidy.MAX_MESSAGES * 26_000

    fun <T> send(rows: List<ContactSample>, args: Bundle, call: (Bundle) -> T): T {
        if (rows.isEmpty()) return call(args)
        require(rows.size <= ManualTidy.MAX_MESSAGES)
        val bytes = JSONArray(rows.map { it.json() }).toString().toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_BYTES)
        return SharedMemory.create("yanwai-tidy", bytes.size).use { region ->
            val buffer = region.mapReadWrite()
            try { buffer.put(bytes) } finally { SharedMemory.unmap(buffer) }
            check(region.setProtect(OsConstants.PROT_READ))
            args.putParcelable("tidyHistory", region)
            try { call(args) } finally { args.remove("tidyHistory") }
        }
    }

    @Suppress("DEPRECATION")
    fun open(args: Bundle): SharedMemory? = args.getParcelable("tidyHistory")

    fun read(region: SharedMemory?): List<ContactSample> {
        if (region == null) return emptyList()
        require(region.size in 1..MAX_BYTES)
        val buffer = region.mapReadOnly()
        val bytes = ByteArray(region.size)
        try { buffer.get(bytes) } finally { SharedMemory.unmap(buffer) }
        val rows = JSONArray(bytes.toString(Charsets.UTF_8))
        require(rows.length() <= ManualTidy.MAX_MESSAGES)
        return (0 until rows.length()).map { index ->
            val row = rows.getJSONObject(index)
            require(row.getString("kind") in setOf("text", "voice"))
            requireNotNull(ContactSample.read(row, 1))
        }
    }
}
