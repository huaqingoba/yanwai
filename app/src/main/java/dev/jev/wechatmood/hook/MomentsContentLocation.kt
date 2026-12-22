package dev.jev.wechatmood.hook

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.Locale

internal object MomentsContentLocation {
    private data class Field(val number: Int, val wire: Int, val start: Int, val end: Int)

    fun decode(bytes: ByteArray): String? {
        val start = if (bytes.size >= 4 && bytes[0].toInt() == 0) 4 else 0
        val reader = Reader(bytes, start, bytes.size)
        while (true) {
            val field = reader.next() ?: return null
            if (field.number == 6 && field.wire == 2) return decodeLocation(bytes, field)
        }
    }

    private fun decodeLocation(bytes: ByteArray, field: Field): String? {
        var longitude: Float? = null
        var latitude: Float? = null
        val text = mutableMapOf<Int, String>()
        val reader = Reader(bytes, field.start, field.end)
        while (true) {
            val nested = reader.next() ?: break
            when {
                nested.number == 1 && nested.wire == 5 -> longitude = float(bytes, nested)
                nested.number == 2 && nested.wire == 5 -> latitude = float(bytes, nested)
                nested.wire == 2 && nested.number in setOf(3, 4, 5, 15, 16) -> text(bytes, nested)?.let { text[nested.number] = it }
            }
        }
        val labels = listOf(4, 15, 5, 3, 16).mapNotNull(text::get).distinct()
        val coordinate = if (longitude != null && latitude != null)
            "${format(longitude.toDouble())},${format(latitude.toDouble())}" else null
        if (labels.isEmpty() && coordinate == null) return null
        return buildString {
            append('[').append(0x4F4D.toChar()).append(0x7F6E.toChar()).append(']')
            if (labels.isNotEmpty()) append(' ').append(labels.joinToString(" · "))
            if (coordinate != null) append(' ').append(coordinate)
        }
    }

    private fun float(bytes: ByteArray, field: Field): Float? = runCatching {
        if (field.end - field.start != 4) return null
        ByteBuffer.wrap(bytes, field.start, 4).order(ByteOrder.LITTLE_ENDIAN).float.takeIf { it.isFinite() }
    }.getOrNull()

    private fun text(bytes: ByteArray, field: Field): String? = runCatching {
        StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes, field.start, field.end - field.start)).toString().trim()
            .takeIf(String::isNotBlank)
    }.getOrNull()

    private fun format(value: Double): String = String.format(Locale.US, "%.3f", value)

    private class Reader(private val bytes: ByteArray, start: Int, private val end: Int) {
        private var offset = start
        private var stopped = false

        fun next(): Field? {
            if (stopped || offset >= end) return null
            val tag = varint() ?: return stop()
            val number = tag ushr 3
            if (number !in 1L..536_870_911L) return stop()
            val wire = (tag and 7L).toInt()
            return when (wire) {
                0 -> { if (varint() == null) return stop(); Field(number.toInt(), wire, offset, offset) }
                1, 5 -> {
                    val size = if (wire == 1) 8 else 4
                    if (end - offset < size) return stop()
                    val fieldStart = offset
                    offset += size
                    Field(number.toInt(), wire, fieldStart, offset)
                }
                2 -> {
                    val size = varint() ?: return stop()
                    if (size < 0 || size > (end - offset).toLong()) return stop()
                    val fieldStart = offset
                    offset += size.toInt()
                    Field(number.toInt(), wire, fieldStart, offset)
                }
                else -> stop()
            }
        }

        private fun stop(): Field? {
            stopped = true
            return null
        }

        private fun varint(): Long? {
            var value = 0L
            for (index in 0 until 10) {
                if (offset >= end) return null
                val byte = bytes[offset++].toInt() and 0xff
                if (index == 9 && byte > 1) return null
                value = value or ((byte and 0x7f).toLong() shl (index * 7))
                if (byte and 0x80 == 0) return value
            }
            return null
        }
    }
}
