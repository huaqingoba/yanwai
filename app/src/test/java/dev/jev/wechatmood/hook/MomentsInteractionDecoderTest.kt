package dev.jev.wechatmood.hook

import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MomentsInteractionDecoderTest {
    @Test fun decodesLikeUsersInOrderAndDeduplicatesByWxid() {
        val objectBytes = snsObject(
            likes = listOf(like("wxid-a", "Alice", 11), like("wxid-b", "Bob", 12), like("wxid-a", "Alice", 11)),
            likeCount = 2,
        )

        assertEquals(listOf(MomentsLikeUser("wxid-a", "Alice"), MomentsLikeUser("wxid-b", "Bob")),
            MomentsInteractionDecoder.decodeLikes(objectBytes))
        assertEquals(2, MomentsInteractionDecoder.decodeLikeCount(objectBytes))
    }

    @Test fun visibilityUsesExplicitVisibilityTypeAndLegacyListsWithoutGuessingPublic() {
        assertEquals("公开", MomentsInteractionDecoder.decodeVisibility(snsObject(visibilityType = 1))?.label)
        assertEquals("仅自己可见", MomentsInteractionDecoder.decodeVisibility(snsObject(visibilityType = 2))?.label)
        assertEquals("部分可见", MomentsInteractionDecoder.decodeVisibility(snsObject(visibilityType = 3))?.label)
        assertEquals("不给谁看", MomentsInteractionDecoder.decodeVisibility(snsObject(visibilityType = 4))?.label)
        assertEquals("仅自己可见", MomentsInteractionDecoder.decodeVisibility(null, timeLine(privated = 1))?.label)
        assertEquals("仅自己可见", MomentsInteractionDecoder.decodeVisibility(null, privated = 1)?.label)
        assertNull(MomentsInteractionDecoder.decodeVisibility(snsObject()))
        assertNull(MomentsInteractionDecoder.decodeVisibility(null, timeLine(privated = 0)))

        val groupTag = snsObject(flags = 512, groupTags = listOf(41))
        val blackUser = snsObject(flags = 2, blackUsers = listOf("wxid-hidden"))
        assertEquals("部分可见", MomentsInteractionDecoder.decodeVisibility(groupTag)?.label)
        assertEquals("不给谁看", MomentsInteractionDecoder.decodeVisibility(blackUser)?.label)
        assertEquals("部分可见（同时不给部分人看）", MomentsInteractionDecoder.decodeVisibility(
            snsObject(flags = 518, groupUsers = listOf("wxid-allowed"), blackUsers = listOf("wxid-hidden")))?.label)
    }

    @Test fun acceptsPrefixMediaUnknownWireTypesAndTruncatedTailWithoutCrashing() {
        val content = prefix(snsObject(
            likes = listOf(like("wxid-a", "Alice", 11)),
            visibilityType = 3,
        ) + bytesField(8, bytesField(5, textField(1, "media-id"))) +
            numberField(99, 5) + fixed32Field(100, 0x12345678) + byteArrayOf(0x9a.toByte(), 0x06, 0x7f))

        assertEquals(listOf(MomentsLikeUser("wxid-a", "Alice")), MomentsInteractionDecoder.decodeLikes(content))
        assertEquals("部分可见", MomentsInteractionDecoder.decodeVisibility(content)?.label)
        assertTrue(MomentsInteractionDecoder.decodeLikes(byteArrayOf(0xff.toByte(), 0x80.toByte())).isEmpty())
        assertNull(MomentsInteractionDecoder.decodeVisibility(byteArrayOf(0xff.toByte())))
    }

    @Test fun malformedNestedLikeIsSkippedAndTheParserDoesNotEnterMediaOrOtherLists() {
        val malformed = bytesField(1, "wxid-broken".toByteArray()) + byteArrayOf(0x12, 0x05, 0x41)
        val media = textField(1, "media-user-decoy")
        val objectBytes = snsObjectRaw(
            bytesField(9, like("wxid-valid", "Valid", 13)) + bytesField(9, malformed) +
                bytesField(8, bytesField(5, media)) + bytesField(12, like("wxid-comment", "Comment", 2)),
        )
        assertEquals(listOf(MomentsLikeUser("wxid-valid", "Valid")), MomentsInteractionDecoder.decodeLikes(objectBytes))
        assertFalse(MomentsInteractionDecoder.decodeLikes(null).isNotEmpty())
        assertNull(MomentsInteractionDecoder.decodeVisibility(null))
    }

    @Test fun ignoresLikesBeyondTheSafetyLimitButKeepsTheActualLikeCountForEvidence() {
        val likes = (0..MomentsInteractionDecoder.MAX_LIKES).map { like("wxid-$it", "User $it", it) }
        val objectBytes = snsObject(likes = likes, likeCount = likes.size)
        assertEquals(MomentsInteractionDecoder.MAX_LIKES, MomentsInteractionDecoder.decodeLikes(objectBytes).size)
        assertEquals(likes.size, MomentsInteractionDecoder.decodeLikeCount(objectBytes))
    }

    @Test fun evidenceIncludesVisibilityAndLikesInOrderAndPreservesLocationPreference() {
        val evidence = momentsEvidenceText("Alice", "正文\n[位置] 北京市 · 公园", listOf("评论人：好看"),
            includePostText = true, commentImageCount = 1, includeLocation = false,
            likes = listOf("甲", "乙"), visibility = "部分可见", likeCount = 2)

        assertEquals("朋友圈 · 作者：Alice\n正文：正文\n可见范围：部分可见\n点赞：甲、乙\n评论：\n" +
            "1. 评论人：好看\n（含评论图片 1 张）", evidence)
        assertFalse(evidence.contains("北京市"))
    }

    @Test fun evidenceKeepsAuthorAndOptionalInteractionsWhenPostTextIsBlank() {
        assertEquals("朋友圈 · 作者：Alice\n可见范围：仅自己可见\n点赞：wxid-a…等 2 人",
            momentsEvidenceText("Alice", "", emptyList(), includePostText = true,
                likes = listOf("wxid-a"), visibility = "仅自己可见", likeCount = 2))
        assertEquals("朋友圈 · 作者：Alice", momentsEvidenceText("Alice", "", emptyList(), includePostText = true))
        assertEquals("朋友圈 · 作者：Alice\n点赞：共 3 人",
            momentsEvidenceText("Alice", "", emptyList(), includePostText = true, likeCount = 3))
    }

    @Test fun evidenceCapsLongLikeNamesAndLeavesRoomForCommentsAndAnnotations() {
        val evidence = momentsEvidenceText("Alice", "正文", listOf("评论"), includePostText = true,
            commentImageCount = 1, likes = listOf("昵称".repeat(150), "乙", "丙"), visibility = "部分可见", likeCount = 30)
        assertTrue(evidence.codePointCount(0, evidence.length) <= 1000)
        assertTrue(evidence.contains("可见范围：部分可见"))
        assertTrue(evidence.contains("点赞："))
        assertTrue(evidence.contains("评论：\n1. 评论"))
        assertTrue(evidence.endsWith("（含评论图片 1 张）"))
    }

    @Test fun contactResolutionReplacesWxidAndLeavesUnknownUsersIntact() {
        val interactions = MomentsInteractions(listOf(MomentsLikeUser("wxid-a"), MomentsLikeUser("wxid-b", "Bee")))
            .withContactNames(mapOf("wxid-a" to "Alice", "wxid-b" to "wxid-b"))
        assertEquals(listOf("Alice", "Bee"), interactions.likeLabels)
    }

    private fun like(userName: String, nickname: String, time: Int): ByteArray =
        textField(1, userName) + textField(2, nickname) + numberField(6, time)

    private fun snsObject(likes: List<ByteArray> = emptyList(), likeCount: Int? = null, visibilityType: Int? = null,
        flags: Int = 0, groupUsers: List<String> = emptyList(), blackUsers: List<String> = emptyList(),
        groupTags: List<Int> = emptyList()): ByteArray = snsObjectRaw(buildBytes {
        likeCount?.let { write(numberField(7, it)) }
        likes.forEach { write(bytesField(9, it)) }
        visibilityType?.let { write(numberField(56, it)) }
        if (flags != 0) write(numberField(16, flags))
        blackUsers.forEach { write(bytesField(24, textField(1, it))) }
        groupUsers.forEach { write(bytesField(27, textField(1, it))) }
        if (groupTags.isNotEmpty()) write(bytesField(43, packed(groupTags)))
        if (groupTags.isNotEmpty()) write(bytesField(45, packed(groupTags)))
    })

    private fun snsObjectRaw(body: ByteArray): ByteArray = body
    private fun timeLine(privated: Int): ByteArray = numberField(3, privated)
    private fun prefix(value: ByteArray): ByteArray = byteArrayOf(0, 0, 0, 0) + value
    private fun packed(values: List<Int>): ByteArray = buildBytes { values.forEach { write(varint(it)) } }
    private fun textField(number: Int, value: String): ByteArray = bytesField(number, value.toByteArray(Charsets.UTF_8))
    private fun bytesField(number: Int, value: ByteArray): ByteArray = varint((number shl 3) or 2) + varint(value.size) + value
    private fun numberField(number: Int, value: Int): ByteArray = varint(number shl 3) + varint(value)
    private fun fixed32Field(number: Int, value: Int): ByteArray = varint((number shl 3) or 5) +
        byteArrayOf(value.toByte(), (value ushr 8).toByte(), (value ushr 16).toByte(), (value ushr 24).toByte())

    private fun varint(value: Int): ByteArray {
        var remaining = value
        val out = ByteArrayOutputStream()
        while (remaining and 0x7f.inv() != 0) {
            out.write((remaining and 0x7f) or 0x80)
            remaining = remaining ushr 7
        }
        out.write(remaining)
        return out.toByteArray()
    }

    private fun buildBytes(block: ByteArrayOutputStream.() -> Unit): ByteArray = ByteArrayOutputStream().apply(block).toByteArray()
}
