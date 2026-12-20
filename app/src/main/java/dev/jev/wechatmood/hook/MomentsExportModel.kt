package dev.jev.wechatmood.hook

import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

internal data class MomentsMediaRef(val url: String, val kind: MediaKind)
internal enum class MediaKind { IMAGE, VIDEO, UNKNOWN }

internal object MomentsLinkExtractor {
    private val urlPattern = Regex("""https?://[^\s<>"'\p{Cntrl}]+""", RegexOption.IGNORE_CASE)
    private val trailingPunctuation = ".,;:!?)]}，。；：！？）】》"

    fun urls(string: String): List<String> = urlPattern.findAll(string)
        .map { it.value.trimEnd(*trailingPunctuation.toCharArray()) }
        .filter { it.length > "https://".length }
        .distinct()
        .toList()

    fun mediaUrls(blob: ByteArray?): List<MomentsMediaRef> {
        if (blob == null || blob.isEmpty()) return emptyList()
        val found = LinkedHashSet<String>()
        var offset = 0
        while (offset < blob.size) {
            val start = when {
                matchesAscii(blob, offset, "https://") -> offset
                matchesAscii(blob, offset, "http://") -> offset
                else -> {
                    offset++
                    continue
                }
            }
            var end = start
            while (end < blob.size) {
                val value = blob[end].toInt() and 0xff
                if (value !in 0x21..0x7e || value == '"'.code || value == '\''.code || value == '<'.code || value == '>'.code) break
                end++
            }
            if (end > start) {
                val url = String(blob, start, end - start, Charsets.US_ASCII)
                    .trimEnd(*trailingPunctuation.toCharArray())
                if (url.length > "https://".length) found += url
            }
            offset = end.coerceAtLeast(start + 1)
        }
        return found.map { MomentsMediaRef(it, classify(it)) }
    }

    fun fromText(s: String): List<MomentsMediaRef> = urls(s).map { MomentsMediaRef(it, classify(it)) }

    private fun classify(url: String): MediaKind {
        val value = url.lowercase(Locale.ROOT)
        return when {
            "mpvideo" in value || "/video/" in value ||
                listOf(".mp4", ".mov", ".m4v", ".3gp", ".webm").any(value::contains) -> MediaKind.VIDEO
            "mmsns.qpic.cn" in value || "sns" in value ||
                listOf(".jpg", ".jpeg", ".png", ".webp", ".gif", ".avif", ".heic").any(value::contains) -> MediaKind.IMAGE
            else -> MediaKind.UNKNOWN
        }
    }

    private fun matchesAscii(bytes: ByteArray, offset: Int, expected: String): Boolean {
        if (offset < 0 || bytes.size - offset < expected.length) return false
        return expected.indices.all { index ->
            (bytes[offset + index].toInt() and 0xff).toChar().lowercaseChar() == expected[index]
        }
    }
}

internal object MomentsExportNaming {
    private const val MAX_AUTHOR_DIRECTORY_LENGTH = 80
    private val dateTimePattern = "yyyy-MM-dd_HH-mm"
    private val readableTimePattern = "yyyy-MM-dd HH:mm:ss"
    private val exportTimeZone = TimeZone.getTimeZone("Asia/Shanghai")
    private val unsafeCharacters = setOf('/', '\\', ':', '*', '?', '"', '<', '>', '|')

    fun sanitizeFileName(raw: String, maxLength: Int = MAX_AUTHOR_DIRECTORY_LENGTH): String {
        val cleaned = buildString {
            var offset = 0
            while (offset < raw.length) {
                val codePoint = raw.codePointAt(offset)
                val unsafe = codePoint <= Char.MAX_VALUE.code && codePoint.toChar() in unsafeCharacters
                if (!Character.isISOControl(codePoint) && !unsafe) {
                    appendCodePoint(codePoint)
                }
                offset += Character.charCount(codePoint)
            }
        }.trim { it == '.' || it.isWhitespace() }

        val limit = maxLength.coerceAtLeast(0)
        if (cleaned.isEmpty() || limit == 0) return "未命名"
        val result = StringBuilder()
        var offset = 0
        var count = 0
        while (offset < cleaned.length && count < limit) {
            val codePoint = cleaned.codePointAt(offset)
            result.appendCodePoint(codePoint)
            offset += Character.charCount(codePoint)
            count++
        }
        return result.toString().trim { it == '.' || it.isWhitespace() }.ifBlank { "未命名" }
    }

    fun authorDir(author: MomentsAuthor): String {
        val rawId = author.id.trim()
        val id = sanitizeFileName(rawId.ifBlank { author.name })
        if (rawId.isBlank()) return id
        val nickname = author.name.trim().takeIf { it.isNotBlank() && it != rawId } ?: return id
        val nameLimit = (MAX_AUTHOR_DIRECTORY_LENGTH - id.codePointCount(0, id.length) - 1).coerceAtLeast(0)
        if (nameLimit == 0) return id
        val safeNickname = sanitizeFileName(nickname, nameLimit)
        return if (safeNickname == "未命名" && nickname != "未命名") id else "${safeNickname}_$id"
    }

    fun momentDir(
        dateMillis: Long,
        author: MomentsAuthor,
        snsId: String,
        zone: TimeZone = TimeZone.getDefault(),
    ): String {
        val date = format(dateTimePattern, dateMillis, zone)
        val authorName = authorDir(author)
        val stableId = sanitizeFileName(snsId, 80).takeLastCodePoints(12)
            .takeIf { snsId.isNotBlank() && it != "未命名" }
        return listOfNotNull(date, authorName, stableId).joinToString("_")
    }

    fun uniqueName(base: String, taken: Set<String>): String {
        val normalizedTaken = taken.map { it.lowercase(Locale.ROOT) }.toSet()
        if (base.lowercase(Locale.ROOT) !in normalizedTaken) return base
        var suffix = 2
        while ("${base}_$suffix".lowercase(Locale.ROOT) in normalizedTaken) suffix++
        return "${base}_$suffix"
    }

    fun formatTime(dateMillis: Long, zone: TimeZone): String = format(readableTimePattern, dateMillis, zone)

    fun safeSegment(value: String, maxLength: Int = 80, fallback: String = "未命名"): String {
        val safe = sanitizeFileName(value, maxLength)
        return if (safe == "未命名" && value != "未命名") sanitizeFileName(fallback, maxLength) else safe
    }

    fun authorDirectoryName(name: String, authorId: String): String = authorDir(MomentsAuthor(authorId, name))

    fun momentDirectoryName(moment: SavedMoment): String = sanitizeFileName(
        momentDir(moment.createdAt, moment.author, moment.snsId, exportTimeZone),
        80,
    )

    fun uniqueDirectoryName(baseName: String, existingNames: Collection<String>): String =
        uniqueName(baseName, existingNames.toSet())

    fun dateTimeText(timestamp: Long): String = if (timestamp <= 0L) "时间未知"
    else formatTime(timestamp, exportTimeZone)

    fun extractUrls(text: String): List<String> = MomentsLinkExtractor.urls(text)

    fun mediaKind(url: String): MediaKind? = MomentsLinkExtractor.fromText(url)
        .firstOrNull()?.kind?.takeUnless { it == MediaKind.UNKNOWN }

    fun mediaExtension(header: ByteArray): String? = MomentsMediaKindDetector.extensionFor(header)

    fun stableMomentId(moment: SavedMoment): String {
        val value = moment.snsId.ifBlank { "${moment.author.id}:${moment.createdAt}:${moment.body}" }
        return sanitizeFileName(value, 80).takeLastCodePoints(12).ifBlank { "post" }
    }

    fun exportIdentity(moment: SavedMoment): String {
        if (moment.snsId.isNotBlank()) return moment.snsId
        val source = "${moment.author.id}\u0000${moment.createdAt}\u0000${moment.body}"
        val hash = MessageDigest.getInstance("SHA-256").digest(source.toByteArray(Charsets.UTF_8))
            .take(16).joinToString("") { byte -> "%02x".format(Locale.ROOT, byte) }
        return "fallback-$hash"
    }

    private fun format(pattern: String, timestamp: Long, zone: TimeZone): String =
        SimpleDateFormat(pattern, Locale.ROOT).apply { timeZone = zone }.format(Date(timestamp))

    private fun String.takeLastCodePoints(count: Int): String {
        if (count <= 0) return ""
        val start = offsetByCodePoints(0, (codePointCount(0, length) - count).coerceAtLeast(0))
        return substring(start)
    }
}

internal object MomentsMediaKindDetector {
    fun kindOf(bytes: ByteArray?): String? {
        if (bytes == null || bytes.isEmpty()) return null
        if (bytes.startsWith(byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte()))) return "jpg"
        if (bytes.startsWith(byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a))) return "png"
        if (bytes.startsWithAscii("GIF8")) return "gif"
        if (bytes.size >= 12 && bytes.ascii(0, 4) == "RIFF" && bytes.ascii(8, 4) == "WEBP") return "webp"
        if (bytes.size >= 12 && bytes.ascii(4, 4) == "ftyp") {
            return when (bytes.ascii(8, 4).lowercase(Locale.ROOT)) {
                "avif", "avis", "mif1", "msf1" -> "avif"
                "heic" -> "heic"
                else -> "mp4"
            }
        }
        return null
    }

    fun extensionFor(bytes: ByteArray?): String? = kindOf(bytes)

    fun isProbablyText(bytes: ByteArray?): Boolean {
        if (bytes == null || bytes.isEmpty() || bytes.any { it == 0.toByte() }) return false
        val decoded = runCatching { Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString() }
            .getOrNull() ?: return false
        return decoded.none { Character.isISOControl(it.code) && it !in "\n\r\t" }
    }

    private fun ByteArray.startsWith(prefix: ByteArray): Boolean =
        size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }

    private fun ByteArray.startsWithAscii(prefix: String): Boolean = size >= prefix.length && ascii(0, prefix.length) == prefix

    private fun ByteArray.ascii(offset: Int, length: Int): String =
        String(this, offset, length, Charsets.US_ASCII)
}

internal object MomentsExportText {
    fun buildTxt(
        author: MomentsAuthor,
        createdAt: Long,
        snsId: String,
        body: String,
        comments: List<String>,
        media: List<MomentsMediaRef>,
        mediaFiles: List<String>,
        supplement: String? = null,
        zone: TimeZone = TimeZone.getDefault(),
    ): String = buildString {
        val authorLabel = when {
            author.name.isBlank() || author.name == author.id -> author.id
            author.id.isBlank() -> author.name
            else -> "${author.name}（${author.id}）"
        }
        if (authorLabel.isNotBlank()) appendLine("作者：$authorLabel")
        appendLine("时间：${MomentsExportNaming.formatTime(createdAt, zone)}")
        if (snsId.isNotBlank()) appendLine("snsId：$snsId")

        val kinds = media.map(MomentsMediaRef::kind).toSet()
        val typeLabels = buildList {
            if (MediaKind.IMAGE in kinds) add("图片")
            if (MediaKind.VIDEO in kinds) add("视频")
            if (MediaKind.UNKNOWN in kinds) add("其他")
        }
        if (typeLabels.isNotEmpty()) appendLine("类型：${typeLabels.joinToString("、")}")

        val links = (MomentsLinkExtractor.urls(body) + media.map(MomentsMediaRef::url)).distinct()
        if (links.isNotEmpty()) {
            appendLine("链接：")
            links.forEach { appendLine(it) }
        }
        if (body.isNotBlank()) appendLine("正文：$body")

        val visibleComments = comments.filter(String::isNotBlank)
        if (visibleComments.isEmpty()) {
            appendLine("评论：无")
        } else {
            appendLine("评论：")
            visibleComments.forEach { appendLine("- $it") }
        }
        val visibleFiles = mediaFiles.filter(String::isNotBlank)
        if (visibleFiles.isNotEmpty()) {
            appendLine("已导出媒体文件：")
            visibleFiles.forEach { appendLine(it) }
        }
        supplement?.takeIf(String::isNotBlank)?.let { appendLine("备注：$it") }
    }
}
