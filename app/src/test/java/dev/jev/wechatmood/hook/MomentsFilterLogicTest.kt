package dev.jev.wechatmood.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class MomentsFilterLogicTest {
    private val alice = MomentsAuthor("wx_alice", "Alice")
    private val bob = MomentsAuthor("wx_bob", "Bob")

    @Test fun emptySelectionMeansAllAuthors() {
        assertTrue(MomentsFilterLogic.matchesAuthor(alice.id, emptySet()))
        assertTrue(MomentsFilterLogic.matchesAuthor(bob.id, emptySet()))
        assertEquals(setOf("wx_alice", "wx_bob"), MomentsFilterLogic.selectedOrAll(listOf(alice, bob), true))
    }

    @Test fun selectedAuthorsAreAnIntersectionFilter() {
        assertTrue(MomentsFilterLogic.matchesAuthor(alice.id, setOf(alice.id)))
        assertFalse(MomentsFilterLogic.matchesAuthor(bob.id, setOf(alice.id)))
        assertFalse(MomentsFilterLogic.matchesAuthor(null, setOf(alice.id)))
        assertEquals(emptySet<String>(), MomentsFilterLogic.selectedOrAll(listOf(alice, bob), false))
    }

    @Test fun authorSearchMatchesNameAndWxidCaseInsensitively() {
        assertTrue(MomentsFilterLogic.matchesSearch(alice, "ali"))
        assertTrue(MomentsFilterLogic.matchesSearch(alice, "WX_ALI"))
        assertFalse(MomentsFilterLogic.matchesSearch(alice, "bob"))
        assertEquals(listOf(alice), MomentsFilterLogic.filterAuthors(listOf(bob, alice), "alice"))
    }

    @Test fun savedMomentSearchMatchesAuthorBodyAndSnsId() {
        val moment = SavedMoment("sns-42", alice, 100L, "今天下雨了", intercepted = true)
        assertTrue(MomentsFilterLogic.matchesSearch(moment, "下雨"))
        assertTrue(MomentsFilterLogic.matchesSearch(moment, "sns-42"))
        assertTrue(MomentsFilterLogic.matchesSearch(moment, "alice"))
        assertFalse(MomentsFilterLogic.matchesSearch(moment, "午餐"))
    }

    @Test fun savedMomentFilterCombinesAuthorAndSearch() {
        val records = listOf(
            SavedMoment("one", alice, 100L, "早餐", false),
            SavedMoment("two", bob, 200L, "晚餐", false),
            SavedMoment("three", alice, 300L, "晚餐", true),
        )
        assertEquals(listOf("three"), MomentsFilterLogic.filterMoments(records, setOf(alice.id), "晚餐").map { it.snsId })
        assertEquals(listOf("three", "two"), MomentsFilterLogic.filterMoments(records, emptySet(), "晚餐").map { it.snsId })
    }

    @Test fun protobufTextDecoderKeepsInterceptMarkerWithoutThrowing() {
        val encoded = protobufField(5, "[拦截删除] 这是保留下来的文字".toByteArray(Charsets.UTF_8))
        assertEquals("[拦截删除] 这是保留下来的文字", MomentsContentDecoder.decode(encoded))
        assertTrue(MomentsContentDecoder.isIntercepted(encoded))
        val plain = protobufField(5, "普通朋友圈正文".toByteArray(Charsets.UTF_8))
        assertEquals("普通朋友圈正文", MomentsContentDecoder.decode(plain))
        assertFalse(MomentsContentDecoder.isIntercepted(plain))
    }

    @Test fun protobufTextDecoderSkipsFourBytePacketHeaderAndUnknownFields() {
        val content = protobufField(5, "带包头的正文".toByteArray(Charsets.UTF_8))
        val payload = byteArrayOf(0x08, 0x7f) + byteArrayOf(0x11) + ByteArray(8) +
            byteArrayOf(0x1a, 0x03, 0x00, 0x01, 0x02) + byteArrayOf(0x25, 1, 2, 3, 4) + content
        val packet = byteArrayOf(0, 0, 0, payload.size.toByte()) + payload
        assertEquals("带包头的正文", MomentsContentDecoder.decode(packet))
    }

    @Test fun protobufTextDecoderUsesReadableStringFieldOnlyAsFallback() {
        val fallback = protobufField(7, "Readable fallback body".toByteArray(Charsets.UTF_8))
        val malformed = protobufField(5, byteArrayOf(0xff.toByte(), 0xc3.toByte()))
        assertEquals("Readable fallback body", MomentsContentDecoder.decode(fallback))
        assertEquals(MomentsContentDecoder.FALLBACK, MomentsContentDecoder.decode(malformed))
        assertEquals(MomentsContentDecoder.FALLBACK, MomentsContentDecoder.decode(byteArrayOf(0, 1, 2)))
    }

    @Test fun interceptedMarkerIsFoundInRawBytesAfterBinaryPrefix() {
        val bytes = byteArrayOf(0, 0xff.toByte(), 0x01) + "[拦截删除]".toByteArray(Charsets.UTF_8)
        assertTrue(MomentsContentDecoder.isIntercepted(bytes))
    }

    @Test fun selectingVisibleAuthorsIncludesOnlyTheCurrentSearchResults() {
        assertEquals(setOf("wx_alice"), MomentsFilterLogic.visibleAuthorIds(listOf(alice, bob), "alice"))
        assertEquals(setOf("wx_alice", "wx_bob"), MomentsFilterLogic.visibleAuthorIds(listOf(alice, bob), ""))
    }

    private fun protobufField(number: Int, value: ByteArray): ByteArray {
        val output = ByteArrayOutputStream()
        writeVarint(output, (number shl 3) or 2)
        writeVarint(output, value.size)
        output.write(value)
        return output.toByteArray()
    }

    private fun writeVarint(output: ByteArrayOutputStream, value: Int) {
        var remaining = value
        while (remaining and 0x7f.inv() != 0) {
            output.write((remaining and 0x7f) or 0x80)
            remaining = remaining ushr 7
        }
        output.write(remaining)
    }
}
