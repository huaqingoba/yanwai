package dev.jev.wechatmood.hook

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

internal data class MomentsSnsMedia(val id: String, val type: Int, val urls: List<String>) {
    val kind: MediaKind
        get() = when (type) {
            2 -> MediaKind.IMAGE
            6 -> MediaKind.VIDEO
            else -> MediaKind.UNKNOWN
        }
}

/** Only the real SnsPostContent.media list is traversed; nested link/cover URLs are not media items. */
internal object MomentsSnsMediaDecoder {
    fun decode(value: Any?): List<MomentsSnsMedia> {
        val bytes = value as? ByteArray ?: return emptyList()
        val start = if (bytes.size >= 4 && bytes[0].toInt() == 0) 4 else 0
        val top = Reader(bytes, start, bytes.size)
        while (true) {
            val field = top.next() ?: return emptyList()
            if (field.number == 8 && field.wire == 2) return readPost(bytes, field.start, field.end)
        }
    }

    private fun readPost(bytes: ByteArray, start: Int, end: Int): List<MomentsSnsMedia> {
        val result = ArrayList<MomentsSnsMedia>()
        val reader = Reader(bytes, start, end)
        while (true) {
            val field = reader.next() ?: break
            if (field.number == 5 && field.wire == 2) readMedia(bytes, field.start, field.end)?.let(result::add)
        }
        return result
    }

    private fun readMedia(bytes: ByteArray, start: Int, end: Int): MomentsSnsMedia? {
        var id = ""
        var type = 0
        var url = ""
        var largeUrl = ""
        val reader = Reader(bytes, start, end)
        while (true) {
            val field = reader.next() ?: break
            when {
                field.number == 1 && field.wire == 2 -> id = text(bytes, field).orEmpty()
                field.number == 2 && field.wire == 0 -> type = field.value.takeIf { it in 0..Int.MAX_VALUE.toLong() }?.toInt() ?: 0
                field.number == 4 && field.wire == 2 -> url = text(bytes, field).orEmpty()
                field.number == 6 && field.wire == 2 -> largeUrl = text(bytes, field).orEmpty()
            }
        }
        if (id.isBlank() && type == 0 && url.isBlank() && largeUrl.isBlank()) return null
        return MomentsSnsMedia(id, type, listOf(url, largeUrl).filter(String::isNotBlank).distinct())
    }

    private fun text(bytes: ByteArray, field: Field): String? = runCatching {
        StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes, field.start, field.end - field.start)).toString().trim()
    }.getOrNull()

    private data class Field(val number: Int, val wire: Int, val start: Int, val end: Int, val value: Long = 0L)

    /** A reader is confined to its message boundary, including varints in truncated nested messages. */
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
                0 -> {
                    val value = varint() ?: return stop()
                    Field(number.toInt(), wire, offset, offset, value)
                }
                1, 5 -> {
                    val length = if (wire == 1) 8 else 4
                    if (end - offset < length) return stop()
                    val start = offset
                    offset += length
                    Field(number.toInt(), wire, start, offset)
                }
                2 -> {
                    val length = varint() ?: return stop()
                    if (length < 0L || length > (end - offset).toLong()) return stop()
                    val start = offset
                    offset += length.toInt()
                    Field(number.toInt(), wire, start, offset)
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
