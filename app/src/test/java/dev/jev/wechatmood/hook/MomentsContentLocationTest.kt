package dev.jev.wechatmood.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class MomentsContentLocationTest {
    @Test fun decodesTimelineLocationBesideBodyAndKeepsMediaParsingUnchanged() {
        val media = mediaContent()
        val body = textField(5, "今天散步")
        val withoutLocation = body + bytesField(8, media)
        val content = body + bytesField(6, location()) + bytesField(8, media)

        assertEquals("今天散步", MomentsContentDecoder.decode(withoutLocation))
        val decoded = MomentsContentDecoder.decode(content)
        assertTrue(decoded.startsWith("今天散步\n[位置]"))
        assertTrue(decoded.contains("公园 · 北海公园 · 朝阳区 · 北京市 · 中国"))
        assertTrue(decoded.endsWith("116.397,39.917"))
        assertEquals(MomentsContentDecoder.decodeMedia(withoutLocation), MomentsContentDecoder.decodeMedia(content))
        assertEquals(1, MomentsContentDecoder.decodeMedia(content).size)
    }

    @Test fun acceptsFourByteZeroPrefixAndPreservesInterceptedMarker() {
        val content = textField(5, "[拦截删除] 原正文") + bytesField(6, location())
        val decoded = MomentsContentDecoder.decode(byteArrayOf(0, 0, 0, 0) + content)

        assertTrue(decoded.startsWith("[拦截删除] 原正文\n[位置]"))
        assertTrue(decoded.contains("116.397,39.917"))
    }

    @Test fun malformedAndLocationFreeContentRemainTolerantAndUnchanged() {
        assertEquals("原正文", MomentsContentDecoder.decode(textField(5, "原正文")))
        assertEquals(MomentsContentDecoder.FALLBACK,
            MomentsContentDecoder.decode(byteArrayOf(0x32, 0x05, 0x01, 0x02)))
    }

    @Test fun disabledEvidenceDropsLocationButKeepsBodyCommentsAndImageCount() {
        val evidence = momentsEvidenceText("Alice", "正文\n[位置] 北京市 · 公园", listOf("评论内容"),
            includePostText = true, commentImageCount = 2, includeLocation = false)

        assertTrue(evidence.contains("正文：正文"))
        assertTrue(evidence.contains("评论内容"))
        assertTrue(evidence.contains("评论图片 2 张"))
        assertFalse(evidence.contains("北京市"))

        val combined = momentsEvidenceText("Alice", "正文\n[位置] 北京市 · 公园", listOf("评论内容"),
            includePostText = true, includeLocation = true, likes = listOf("甲"), visibility = "不给谁看")
        assertTrue(combined.contains("正文：正文 [位置] 北京市 · 公园"))
        assertTrue(combined.contains("可见范围：不给谁看"))
        assertTrue(combined.contains("点赞：甲"))
    }

    @Test fun reflectionAppendsDecodedLocationAfterExistingDescription() {
        val content = textField(5, "正文") + bytesField(6, location())
        val info = MomentsSnsReflectionFixtures.snsInfoWithDescription("已有正文", content)

        assertEquals("已有正文\n[位置] 公园 · 北海公园 · 朝阳区 · 北京市 · 中国 116.397,39.917",
            MomentsSnsReflection.extract(info)?.body)
    }

    private fun location(): ByteArray = fixed32Field(1, 116.3974f) + fixed32Field(2, 39.9172f) +
        textField(3, "北京市") + textField(4, "公园") + textField(5, "朝阳区") +
        textField(15, "北海公园") + textField(16, "中国")

    private fun mediaContent(): ByteArray {
        val media = textField(1, "15062056453832061489") + numberField(2, 2) +
            textField(4, "http://shmmsns.qpic.cn/mmsns/first/0") +
            textField(6, "http://shmmsns.qpic.cn/mmsns/first/1508")
        return bytesField(5, media)
    }

    private fun textField(number: Int, value: String): ByteArray = bytesField(number, value.toByteArray(Charsets.UTF_8))
    private fun bytesField(number: Int, value: ByteArray): ByteArray =
        varint((number shl 3) or 2) + varint(value.size) + value
    private fun numberField(number: Int, value: Int): ByteArray = varint(number shl 3) + varint(value)
    private fun fixed32Field(number: Int, value: Float): ByteArray = varint((number shl 3) or 5) +
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putFloat(value).array()

    private fun varint(value: Int): ByteArray {
        var remaining = value
        val output = ByteArrayOutputStream()
        while (remaining and 0x7f.inv() != 0) {
            output.write((remaining and 0x7f) or 0x80)
            remaining = remaining ushr 7
        }
        output.write(remaining)
        return output.toByteArray()
    }
}
