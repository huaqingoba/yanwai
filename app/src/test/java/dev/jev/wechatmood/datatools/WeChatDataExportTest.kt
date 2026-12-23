package dev.jev.wechatmood.datatools

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.charset.StandardCharsets
import java.time.ZoneId

class WeChatDataExportTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun row(text: String = "comma, quote \" and newline\nnext") = MessageHit(
        42, "room@chatroom", 0, 1, MessageKind.TEXT, 1_700_000_000, text,
        sender = "Alice", quotedText = "quoted | text\nsecond", quotedSender = "Bob",
        voiceTranscript = "already cached", mediaPath = "/local/path", serverId = 123,
    )

    @Test fun csvUsesUtf8BomAndRfc4180EscapingForCommaQuoteAndNewline() {
        val bytes = WeChatDataExport.render(listOf(row()), ExportFormat.CSV, "Team")
        assertArrayEquals(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()), bytes.copyOfRange(0, 3))
        val csv = String(bytes, 3, bytes.size - 3, StandardCharsets.UTF_8)
        assertTrue(csv.startsWith("消息ID,会话,发送人"))
        assertTrue(csv.contains("\"comma, quote \"\" and newline\nnext\""))
        assertTrue(csv.contains("\"quoted | text\nsecond\""))
        assertTrue(csv.endsWith("\r\n") || csv.endsWith("\n"))
    }

    @Test fun markdownAndTextKeepReadableRowsAndQuoteDetails() {
        val markdown = String(WeChatDataExport.render(listOf(row()), ExportFormat.MARKDOWN,
            "Team", 10, 20), StandardCharsets.UTF_8)
        assertTrue(markdown.startsWith("# Team聊天记录"))
        assertTrue(markdown.contains("## 1700000000 · Alice · 文本 · #42"))
        assertTrue(markdown.contains("> Bob: quoted \\| text"))
        assertTrue(markdown.contains("语音转写：already cached"))
        val text = String(WeChatDataExport.render(listOf(row()), ExportFormat.TXT, "Team"), StandardCharsets.UTF_8)
        assertTrue(text.contains("[1700000000] Alice · 文本 · #42"))
        assertTrue(text.contains("引用 Bob：quoted | text"))
        assertFalse(text.startsWith("\uFEFF"))
    }

    @Test fun filenameUsesRequestedPrefixSubjectTimestampAndSafeCharacters() {
        val filename = WeChatDataExport.filename("群聊 / Team", ExportFormat.MARKDOWN,
            1_798_104_600_000, ZoneId.of("UTC"))
        assertTrue(filename.startsWith("yanwai-export-群聊 _ Team-"))
        assertTrue(filename.endsWith(".md"))
        assertTrue(filename.contains("-"))
        assertFalse(filename.contains('/'))
        assertEquals("___", WeChatDataExport.safeObject("///"))
    }

    @Test fun storageFallsBackFromAnUnwritableDirectoryAndReportsTotalFailure() {
        val blocker = temporary.newFile("blocked")
        val first = File(blocker, "cannot-create")
        val fallback = temporary.newFolder("private", "yanwai-export")
        val (saved, usedFallback) = WeChatDataExport.writeFallback(listOf(first, fallback), "export.txt", byteArrayOf(1, 2, 3))
        assertTrue(usedFallback)
        assertEquals(fallback, saved.parentFile)
        assertArrayEquals(byteArrayOf(1, 2, 3), saved.readBytes())
        val failed = runCatching { WeChatDataExport.writeFallback(listOf(first), "export.txt", byteArrayOf(1)) }.exceptionOrNull()
        assertNotNull(failed)
        assertTrue(failed!!.message.orEmpty().contains("不可写"))
        val sameName = WeChatDataExport.writeFile(fallback, "export.txt", byteArrayOf(4))
        assertTrue(sameName.name.startsWith("export (1)."))
    }
}
