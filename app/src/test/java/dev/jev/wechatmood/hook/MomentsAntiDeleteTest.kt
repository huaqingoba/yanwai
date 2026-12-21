package dev.jev.wechatmood.hook

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

class MomentsAntiDeleteTest {
    private val marker = MomentsContentDecoder.INTERCEPTED_MARKER
    private val markerPrefix = "$marker ".toByteArray(StandardCharsets.UTF_8)

    @Test fun `injects marker into field five while preserving other fields`() {
        val originalText = "今天的朋友圈正文"
        val original = snsObject(originalText)

        val rewritten = requireNotNull(MomentsAntiDelete.injectMarker(original))
        val beforeFields = fields(original)
        val afterFields = fields(rewritten)

        assertEquals(beforeFields.map { it.number }, afterFields.map { it.number })
        beforeFields.filterNot { it.number == 5 }.zip(afterFields.filterNot { it.number == 5 })
            .forEach { (before, after) -> assertArrayEquals(before.encoded, after.encoded) }
        assertEquals("$marker $originalText", afterFields.single { it.number == 5 }.payload!!.toString(StandardCharsets.UTF_8))
        assertNull(MomentsAntiDelete.injectMarker(rewritten))
    }

    @Test fun `rewrites multi byte field length varints`() {
        val originalText = "朋友圈长正文🙂".repeat(80)
        val original = snsObject(originalText)
        assertTrue(originalText.toByteArray(StandardCharsets.UTF_8).size > 128)

        val rewritten = requireNotNull(MomentsAntiDelete.injectMarker(original))
        val rewrittenText = fields(rewritten).single { it.number == 5 }.payload!!
            .toString(StandardCharsets.UTF_8)
        assertEquals("$marker $originalText", rewrittenText)
        assertTrue(rewrittenText.toByteArray(StandardCharsets.UTF_8).size > 128)
    }

    @Test fun `supports the four byte zero prefix`() {
        val prefix = byteArrayOf(0, 0, 0, 0)
        val original = prefix + snsObject("带前缀的正文")

        val rewritten = requireNotNull(MomentsAntiDelete.injectMarker(original))
        assertArrayEquals(prefix, rewritten.copyOfRange(0, prefix.size))
        assertEquals("$marker 带前缀的正文", fields(rewritten, prefix.size).single { it.number == 5 }
            .payload!!.toString(StandardCharsets.UTF_8))
    }

    @Test fun `returns null when field five is absent or protobuf is malformed`() {
        assertNull(MomentsAntiDelete.injectMarker(fieldVarint(1, 9)))
        assertNull(MomentsAntiDelete.injectMarker(byteArrayOf(0x00)))
        assertNull(MomentsAntiDelete.injectMarker(byteArrayOf(0x0e))) // Unknown wire type.
        assertNull(MomentsAntiDelete.injectMarker(byteArrayOf(0x2a, 0x7f, 0x01))) // Truncated payload.
        assertNull(MomentsAntiDelete.injectMarker(byteArrayOf(0x2a, 0x80.toByte()))) // Truncated length varint.
    }

    @Test fun `intercept only accepts supported SnsInfo delete updates`() {
        val content = snsObject("原始正文")
        assertNull(MomentsAntiDelete.intercept("OtherTable", 1, 0, content))
        assertNull(MomentsAntiDelete.intercept(MomentsAntiDelete.SNS_INFO_TABLE, 7, 0, content))
        assertNull(MomentsAntiDelete.intercept(MomentsAntiDelete.SNS_INFO_TABLE, 1, 1, content))

        val markedContent = snsObject("$marker 已有标记")
        val alreadyMarked = requireNotNull(MomentsAntiDelete.intercept("SnsInfo", 1, 0, markedContent))
        assertEquals(1, alreadyMarked.type)
        assertNull(alreadyMarked.content)

        val withoutContent = requireNotNull(MomentsAntiDelete.intercept("SnsInfo", 1, 0, null))
        assertNull(withoutContent.content)

        val intercepted = requireNotNull(MomentsAntiDelete.intercept("SnsInfo", 54, 0, content))
        assertEquals(54, intercepted.type)
        assertEquals("$marker 原始正文", fields(requireNotNull(intercepted.content)).single { it.number == 5 }
            .payload!!.toString(StandardCharsets.UTF_8))
    }

    private data class ParsedField(val number: Int, val encoded: ByteArray, val payload: ByteArray?)

    private fun snsObject(text: String): ByteArray = buildList {
        add(fieldVarint(1, 3180))
        add(fieldBytes(2, "wxid_friend".toByteArray(StandardCharsets.UTF_8)))
        add(fieldFixed64(3, byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)))
        add(fieldFixed32(4, byteArrayOf(9, 10, 11, 12)))
        add(fieldBytes(5, text.toByteArray(StandardCharsets.UTF_8)))
        add(fieldVarint(6, 77))
    }.fold(ByteArray(0)) { all, field -> all + field }

    private fun fieldVarint(number: Int, value: Long): ByteArray =
        encodeVarint((number.toLong() shl 3) or 0L) + encodeVarint(value)

    private fun fieldBytes(number: Int, value: ByteArray): ByteArray =
        encodeVarint((number.toLong() shl 3) or 2L) + encodeVarint(value.size.toLong()) + value

    private fun fieldFixed64(number: Int, value: ByteArray): ByteArray {
        require(value.size == 8)
        return encodeVarint((number.toLong() shl 3) or 1L) + value
    }

    private fun fieldFixed32(number: Int, value: ByteArray): ByteArray {
        require(value.size == 4)
        return encodeVarint((number.toLong() shl 3) or 5L) + value
    }

    private fun fields(bytes: ByteArray, start: Int = 0): List<ParsedField> {
        val result = mutableListOf<ParsedField>()
        var offset = start
        while (offset < bytes.size) {
            val fieldStart = offset
            val (tag, afterTag) = readVarint(bytes, offset)
            offset = afterTag
            val number = (tag ushr 3).toInt()
            val wireType = (tag and 7L).toInt()
            var payload: ByteArray? = null
            when (wireType) {
                0 -> offset = readVarint(bytes, offset).second
                1 -> offset += 8
                2 -> {
                    val (length, afterLength) = readVarint(bytes, offset)
                    offset = afterLength
                    payload = bytes.copyOfRange(offset, offset + length.toInt())
                    offset += length.toInt()
                }
                5 -> offset += 4
                else -> error("unexpected wire type $wireType")
            }
            result += ParsedField(number, bytes.copyOfRange(fieldStart, offset), payload)
        }
        return result
    }

    private fun readVarint(bytes: ByteArray, start: Int): Pair<Long, Int> {
        var value = 0L
        var offset = start
        var shift = 0
        while (true) {
            val next = bytes[offset++].toInt() and 0xff
            value = value or ((next and 0x7f).toLong() shl shift)
            if (next and 0x80 == 0) return value to offset
            shift += 7
        }
    }

    private fun encodeVarint(value: Long): ByteArray {
        val output = ByteArrayOutputStream()
        var remaining = value
        do {
            val next = (remaining and 0x7fL).toInt()
            remaining = remaining ushr 7
            output.write(if (remaining == 0L) next else next or 0x80)
        } while (remaining != 0L)
        return output.toByteArray()
    }
}
