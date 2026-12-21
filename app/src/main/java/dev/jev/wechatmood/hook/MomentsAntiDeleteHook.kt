package dev.jev.wechatmood.hook

import android.content.ContentValues
import android.content.Context
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.core.MoodLog
import java.nio.charset.StandardCharsets

/** Pure eligibility and SnsObject protobuf rewrite logic for the moments anti-delete hook. */
internal object MomentsAntiDelete {
    const val SNS_INFO_TABLE = "SnsInfo"
    val CONTENT_TYPE_IDS: Set<Int> = setOf(1, 2, 3, 4, 5, 9, 10, 12, 13, 14, 15, 18, 19, 26, 28, 30, 34, 36, 41, 42, 47, 54)

    data class Intercept(val type: Int, val content: ByteArray?)

    private const val MAX_FIELD_NUMBER = 536_870_911L
    private val markerBytes = MomentsContentDecoder.INTERCEPTED_MARKER.toByteArray(StandardCharsets.UTF_8)
    private val markerPrefix = "${MomentsContentDecoder.INTERCEPTED_MARKER} ".toByteArray(StandardCharsets.UTF_8)

    private data class Varint(val value: Long, val nextOffset: Int)
    private data class ContentField(val lengthStart: Int, val lengthEnd: Int, val valueStart: Int, val valueEnd: Int)

    fun intercept(table: String?, type: Int?, sourceType: Int?, content: ByteArray?): Intercept? {
        if (table != SNS_INFO_TABLE || type == null || type !in CONTENT_TYPE_IDS || sourceType != 0) return null
        return Intercept(type, content?.let(::injectMarker))
    }

    /** Returns a rewritten protobuf, or null when it is already marked or cannot be parsed safely. */
    fun injectMarker(bytes: ByteArray): ByteArray? {
        if (containsMarker(bytes)) return null
        val start = if (bytes.size >= 4 && bytes[0].toInt() == 0) 4 else 0
        var offset = start
        var textField: ContentField? = null

        while (offset < bytes.size) {
            val tag = readVarint(bytes, offset) ?: return null
            offset = tag.nextOffset
            if (tag.value <= 0L) return null
            val fieldNumber = tag.value ushr 3
            if (fieldNumber !in 1L..MAX_FIELD_NUMBER) return null

            when ((tag.value and 7L).toInt()) {
                0 -> {
                    val value = readVarint(bytes, offset) ?: return null
                    offset = value.nextOffset
                }
                1 -> {
                    if (bytes.size - offset < 8) return null
                    offset += 8
                }
                2 -> {
                    val lengthStart = offset
                    val length = readVarint(bytes, lengthStart) ?: return null
                    val valueStart = length.nextOffset
                    if (length.value < 0L || length.value > Int.MAX_VALUE.toLong() ||
                        length.value > (bytes.size - valueStart).toLong()) return null
                    val valueEnd = valueStart + length.value.toInt()
                    if (fieldNumber == 5L && textField == null) {
                        textField = ContentField(lengthStart, length.nextOffset, valueStart, valueEnd)
                    }
                    offset = valueEnd
                }
                5 -> {
                    if (bytes.size - offset < 4) return null
                    offset += 4
                }
                else -> return null
            }
        }

        val field = textField ?: return null
        val originalLength = field.valueEnd - field.valueStart
        val newLength = originalLength.toLong() + markerPrefix.size
        if (newLength > Int.MAX_VALUE.toLong()) return null
        val encodedLength = encodeVarint(newLength)
        val oldLengthSize = field.lengthEnd - field.lengthStart
        val resultSize = bytes.size.toLong() + markerPrefix.size + encodedLength.size - oldLengthSize
        if (resultSize > Int.MAX_VALUE.toLong()) return null

        return ByteArray(resultSize.toInt()).also { result ->
            var outputOffset = 0
            System.arraycopy(bytes, 0, result, outputOffset, field.lengthStart)
            outputOffset += field.lengthStart
            System.arraycopy(encodedLength, 0, result, outputOffset, encodedLength.size)
            outputOffset += encodedLength.size
            System.arraycopy(markerPrefix, 0, result, outputOffset, markerPrefix.size)
            outputOffset += markerPrefix.size
            val suffixSize = bytes.size - field.valueStart
            System.arraycopy(bytes, field.valueStart, result, outputOffset, suffixSize)
        }
    }

    private fun containsMarker(bytes: ByteArray): Boolean {
        if (bytes.size < markerBytes.size) return false
        for (start in 0..bytes.size - markerBytes.size) {
            var matches = true
            for (index in markerBytes.indices) {
                if (bytes[start + index] != markerBytes[index]) {
                    matches = false
                    break
                }
            }
            if (matches) return true
        }
        return false
    }

    private fun readVarint(bytes: ByteArray, start: Int): Varint? {
        var value = 0L
        var offset = start
        for (index in 0 until 10) {
            if (offset >= bytes.size) return null
            val next = bytes[offset++].toInt() and 0xff
            if (index == 9 && next > 1) return null
            value = value or ((next and 0x7f).toLong() shl (index * 7))
            if (next and 0x80 == 0) return Varint(value, offset)
        }
        return null
    }

    private fun encodeVarint(value: Long): ByteArray {
        var remaining = value
        val output = ByteArray(10)
        var size = 0
        while ((remaining ushr 7) != 0L) {
            output[size++] = ((remaining and 0x7fL) or 0x80L).toByte()
            remaining = remaining ushr 7
        }
        output[size++] = remaining.toByte()
        return output.copyOf(size)
    }
}

internal object MomentsAntiDeleteHook {
    private val databaseClassNames = listOf(
        "com.tencent.wcdb.compat.SQLiteDatabase",
        "com.tencent.wcdb.database.SQLiteDatabase",
    )
    @Volatile private var installed = false

    @Synchronized fun install(context: Context) {
        if (installed) return
        var hooks = 0
        databaseClassNames.forEach { className ->
            val databaseClass = runCatching { Class.forName(className, false, context.classLoader) }
                .onFailure { MoodLog.w("MOMENTS_ANTI_DELETE_HOOK_CLASS_FAILED class=$className") }
                .getOrNull() ?: return@forEach
            listOf("updateWithOnConflict", "update").forEach { methodName ->
                hooks += runCatching {
                    XposedBridge.hookAllMethods(databaseClass, methodName, updateHook).size
                }.onFailure {
                    MoodLog.w("MOMENTS_ANTI_DELETE_HOOK_METHOD_FAILED class=$className method=$methodName")
                }.getOrDefault(0)
            }
        }
        installed = hooks > 0
        MoodLog.i("MOMENTS_ANTI_DELETE_HOOK hooks=$hooks installed=${hooks > 0}")
    }

    private val updateHook = object : XC_MethodHook() {
        override fun beforeHookedMethod(param: MethodHookParam) {
            try {
                if (!ModulePrefs.momentsAntiDelete) return
                val table = param.args.getOrNull(0) as? String ?: return
                if (table != MomentsAntiDelete.SNS_INFO_TABLE) return
                val values = param.args.firstOrNull { it is ContentValues } as? ContentValues ?: return
                val type = (values.get("type") as? Number)?.toInt()
                val sourceType = (values.get("sourceType") as? Number)?.toInt()
                val content = runCatching { values.getAsByteArray("content") }.getOrNull()
                val decision = MomentsAntiDelete.intercept(table, type, sourceType, content) ?: return
                values.remove("sourceType")
                decision.content?.let { rewritten -> runCatching { values.put("content", rewritten) } }
                MoodLog.i("MOMENTS_ANTI_DELETE table=SnsInfo type=${decision.type} markerInjected=${decision.content != null}")
            } catch (error: Throwable) {
                runCatching { MoodLog.e("MOMENTS_ANTI_DELETE_HOOK_FAILED before", error) }
            }
        }
    }
}
