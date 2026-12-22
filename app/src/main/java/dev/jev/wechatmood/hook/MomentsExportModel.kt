package dev.jev.wechatmood.hook

import java.net.URI
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

internal data class MomentsMediaRef(val url: String, val kind: MediaKind)
internal enum class MediaKind { IMAGE, VIDEO, UNKNOWN }

internal object MomentsLinkExtractor {
    private val urlPattern = Regex("""https?://[A-Za-z0-9._~:/?#@\[\]!&*;=%+\x24-]+""", RegexOption.IGNORE_CASE)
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
                if (!isUrlByte(value)) break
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

    fun classify(url: String): MediaKind {
        val value = url.lowercase(Locale.ROOT)
        val host = runCatching { URI(value).host }.getOrNull().orEmpty()
        val cover = host == "vweixinthumb.tc.qq.com" || host.endsWith(".vweixinthumb.tc.qq.com")
        val qpic = host == "qpic.cn" || host.endsWith(".qpic.cn")
        return when {
            !cover && (host == "video.qq.com" || host.endsWith(".video.qq.com") ||
                (!qpic && "snsvideodownload" in value) || "mpvideo" in value || "/video/" in value ||
                listOf(".mp4", ".mov", ".m4v", ".3gp", ".webm").any(value::contains)) -> MediaKind.VIDEO
            cover || qpic || "sns" in value ||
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

    private fun isUrlByte(value: Int): Boolean = value in 'a'.code..'z'.code ||
        value in 'A'.code..'Z'.code || value in '0'.code..'9'.code ||
        value.toChar() in "-._~:/?#@[]!&*;=%+" || value == '$'.code
}

internal object MomentsMediaUrlCandidates {
    private val scheme = Regex("^https?://", RegexOption.IGNORE_CASE)
    private val wechatImageHosts = setOf("mmsns.qpic.cn", "shmmsns.qpic.cn")

    fun forUrl(url: String): List<String> {
        val match = scheme.find(url) ?: return listOf(url)
        val address = url.substring(match.range.last + 1)
        return listOf("http://$address", "https://$address").distinct()
    }

    fun groupVariants(urls: List<String>): List<List<String>> {
        val groups = LinkedHashMap<String, MutableList<String>>()
        urls.distinct().forEach { url ->
            val key = variantKey(url) ?: scheme.replaceFirst(url, "//")
            groups.getOrPut(key) { ArrayList() }.add(url)
        }
        return groups.values.map { it.toList() }
    }

    private fun variantKey(url: String): String? = runCatching {
        val uri = URI(url)
        val host = uri.host?.lowercase(Locale.ROOT) ?: return@runCatching null
        if (host !in wechatImageHosts) return@runCatching null
        val path = uri.path ?: return@runCatching null
        val suffix = path.substringAfterLast('/')
        if (suffix.length !in 1..5 || suffix.any { !it.isDigit() }) return@runCatching null
        "$host:${path.substringBeforeLast('/')}?${uri.rawQuery.orEmpty()}"
    }.getOrNull()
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
        val canonicalId = MomentsSnsId.canonical(snsId)
        val stableId = sanitizeFileName(canonicalId, 80).takeLastCodePoints(12)
            .takeIf { canonicalId.isNotBlank() && it != "未命名" }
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
        val value = MomentsSnsId.canonical(moment.snsId).ifBlank { "${moment.author.id}:${moment.createdAt}:${moment.body}" }
        return sanitizeFileName(value, 80).takeLastCodePoints(12).ifBlank { "post" }
    }

    fun exportIdentity(moment: SavedMoment): String {
        val snsId = MomentsSnsId.canonical(moment.snsId)
        if (snsId.isNotBlank()) return snsId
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

internal object MomentsMediaValidation {
    const val PLACEHOLDER_120 = "placeholder_120"
    const val SMALL_ICON = "icon_small"
    private const val PLACEHOLDER_MAX_BYTES = 10L * 1024L

    fun failureReason(bytes: ByteArray?, size: Long): String? {
        if (bytes == null) return null
        val extension = MomentsMediaKindDetector.kindOf(bytes) ?: return null
        if (extension == "mp4") return null
        val dimensions = dimensions(bytes, extension) ?: return null
        if (extension == "png" && dimensions.first == 120 && dimensions.second == 120 && size < PLACEHOLDER_MAX_BYTES) {
            return PLACEHOLDER_120
        }
        return SMALL_ICON.takeIf { dimensions.first <= 64 && dimensions.second <= 64 }
    }

    private fun dimensions(bytes: ByteArray, extension: String): Pair<Int, Int>? = when (extension) {
        "png" -> if (bytes.size >= 24) u32(bytes, 16) to u32(bytes, 20) else null
        "gif" -> if (bytes.size >= 10) u16(bytes, 6) to u16(bytes, 8) else null
        "jpg" -> jpegDimensions(bytes)
        "webp" -> webpDimensions(bytes)
        "avif", "heic" -> itemPropertyDimensions(bytes)
        else -> null
    }?.takeIf { it.first > 0 && it.second > 0 }

    private fun jpegDimensions(bytes: ByteArray): Pair<Int, Int>? {
        if (bytes.size < 4 || u16(bytes, 0) != 0xffd8) return null
        var offset = 2
        while (offset + 3 < bytes.size) {
            while (offset < bytes.size && (bytes[offset].toInt() and 0xff) != 0xff) offset++
            while (offset < bytes.size && (bytes[offset].toInt() and 0xff) == 0xff) offset++
            if (offset >= bytes.size) return null
            val marker = bytes[offset].toInt() and 0xff
            offset++
            if (marker == 0xd8 || marker == 0xd9 || marker == 0x01 || marker in 0xd0..0xd7) continue
            if (offset + 1 >= bytes.size) return null
            val segmentLength = u16(bytes, offset)
            if (segmentLength < 2 || offset + segmentLength > bytes.size) return null
            if (marker in setOf(0xc0, 0xc1, 0xc2, 0xc3, 0xc5, 0xc6, 0xc7, 0xc9, 0xca, 0xcb, 0xcd, 0xce, 0xcf)) {
                if (offset + 6 >= bytes.size) return null
                return u16(bytes, offset + 5) to u16(bytes, offset + 3)
            }
            offset += segmentLength
        }
        return null
    }

    private fun webpDimensions(bytes: ByteArray): Pair<Int, Int>? {
        if (bytes.size < 25) return null
        return when (String(bytes, 12, 4, Charsets.US_ASCII)) {
            "VP8X" -> if (bytes.size >= 30) u24Little(bytes, 24) + 1 to u24Little(bytes, 27) + 1 else null
            "VP8L" -> if ((bytes[20].toInt() and 0xff) == 0x2f) {
                val second = bytes[22].toInt() and 0xff
                val third = bytes[23].toInt() and 0xff
                val fourth = bytes[24].toInt() and 0xff
                (1 + (bytes[21].toInt() and 0xff) + ((second and 0x3f) shl 8)) to
                    (1 + ((second and 0xc0) shr 6) + (third shl 2) + ((fourth and 0x0f) shl 10))
            } else null
            "VP8 " -> if (bytes.size >= 30 && bytes.copyOfRange(23, 26).contentEquals(byteArrayOf(0x9d.toByte(), 0x01, 0x2a))) {
                (u16(bytes, 26) and 0x3fff) to (u16(bytes, 28) and 0x3fff)
            } else null
            else -> null
        }
    }

    private fun itemPropertyDimensions(bytes: ByteArray): Pair<Int, Int>? {
        for (offset in 4 until bytes.size - 15) {
            if (bytes[offset] == 'i'.code.toByte() && bytes[offset + 1] == 's'.code.toByte() &&
                bytes[offset + 2] == 'p'.code.toByte() && bytes[offset + 3] == 'e'.code.toByte()) {
                return u32(bytes, offset + 8) to u32(bytes, offset + 12)
            }
        }
        return null
    }

    private fun u16(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xff) shl 8) or (bytes[offset + 1].toInt() and 0xff)

    private fun u24Little(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xff) or ((bytes[offset + 1].toInt() and 0xff) shl 8) or
            ((bytes[offset + 2].toInt() and 0xff) shl 16)

    private fun u32(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xff) shl 24) or ((bytes[offset + 1].toInt() and 0xff) shl 16) or
            ((bytes[offset + 2].toInt() and 0xff) shl 8) or (bytes[offset + 3].toInt() and 0xff)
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
