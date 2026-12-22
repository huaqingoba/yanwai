package dev.jev.wechatmood.hook

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

internal data class MomentsLikeUser(val userName: String, val nickname: String = "")
internal data class MomentsVisibility(val label: String)

internal data class MomentsInteractions(
    val likes: List<MomentsLikeUser> = emptyList(),
    val visibility: MomentsVisibility? = null,
    val likeCount: Int? = null,
) {
    val likeLabels: List<String> get() = likes.map { it.nickname.ifBlank { it.userName } }

    fun withContactNames(names: Map<String, String>): MomentsInteractions = copy(likes = likes.map { like ->
        val name = names[like.userName]?.trim()?.takeIf(String::isNotBlank)
        if (name == null || name == like.userName) like else like.copy(nickname = name)
    })
}

/**
 * WeChat 8.0.78: SnsInfo.attrBuf is SnsObject; content is TimeLineObject, not SnsObject.
 * Only SnsObject.LikeUserList (9/2) is a like list. Comments, mentions and media are never traversed.
 */
internal object MomentsInteractionDecoder {
    internal const val MAX_LIKES = 200
    private const val MAX_NAME_BYTES = 4096

    fun decodeLikes(value: Any?): List<MomentsLikeUser> {
        val bytes = value as? ByteArray ?: return emptyList()
        val reader = reader(bytes)
        val users = LinkedHashMap<String, MomentsLikeUser>()
        while (users.size < MAX_LIKES) {
            val field = reader.next() ?: break
            if (field.number != 9 || field.wire != 2) continue
            val user = readLike(bytes, field) ?: continue
            val previous = users[user.userName]
            if (previous == null || previous.nickname.isBlank() && user.nickname.isNotBlank()) {
                users[user.userName] = user
            }
        }
        return users.values.toList()
    }

    /** LikeCount may exceed the locally supplied list; do not present a capped list size as the total. */
    fun decodeLikeCount(value: Any?): Int? {
        val bytes = value as? ByteArray ?: return null
        val reader = reader(bytes)
        var count: Int? = null
        while (true) {
            val field = reader.next() ?: break
            if (field.number == 7 && field.wire == 0) {
                count = field.value.takeIf { it in 0L..Int.MAX_VALUE.toLong() }?.toInt()
            }
        }
        return count
    }

    /**
     * value is attrBuf. The optional, separately typed sources are content and SnsInfo.pravited.
     * A zero/missing Privated flag cannot establish public visibility. localPrivate also represents
     * moderation states in WeChat and is deliberately not used as an audience setting.
     */
    fun decodeVisibility(value: Any?, content: Any? = null, privated: Int? = null): MomentsVisibility? {
        var type: Long? = null
        var flags = 0L
        var blackUsers = false
        var groupUsers = false
        var blackTags = false
        var groupTags = false
        var recentUsers = false
        if (value is ByteArray) {
            val reader = reader(value)
            while (true) {
                val field = reader.next() ?: break
                when {
                    field.number == 56 && field.wire == 0 -> type = field.value
                    field.number == 16 && field.wire == 0 -> flags = field.value
                    field.number == 24 && field.wire == 2 -> blackUsers = blackUsers || hasUser(value, field)
                    field.number == 27 && field.wire == 2 -> groupUsers = groupUsers || hasUser(value, field)
                    field.number == 43 && field.wire == 2 -> blackTags = blackTags || hasTag(value, field)
                    field.number == 45 && field.wire == 2 -> groupTags = groupTags || hasTag(value, field)
                    field.number == 55 && field.wire == 2 -> recentUsers = recentUsers || hasUser(value, field)
                }
            }
        }
        // v46.fq0 and mh4.e1: a nonzero VisibilityType takes precedence over the legacy flags.
        val explicit = when (type) {
            1L -> "公开"
            2L -> "仅自己可见"
            3L -> "部分可见"
            4L -> "不给谁看"
            null, 0L -> null
            else -> return null
        }
        if (explicit != null) return MomentsVisibility(explicit)
        val black = flags and 2L != 0L && blackUsers || flags and 1024L != 0L && blackTags
        val group = flags and 4L != 0L && groupUsers || flags and 512L != 0L && groupTags ||
            flags and 4096L != 0L && recentUsers
        val label = when {
            group && black -> "部分可见（同时不给部分人看）"
            group -> "部分可见"
            black -> "不给谁看"
            privated == 1 || timelinePrivated(content) == 1L -> "仅自己可见"
            else -> return null
        }
        return MomentsVisibility(label)
    }

    private fun timelinePrivated(value: Any?): Long? {
        val bytes = value as? ByteArray ?: return null
        val reader = reader(bytes)
        var privateValue: Long? = null
        while (true) {
            val field = reader.next() ?: break
            if (field.number == 3 && field.wire == 0) privateValue = field.value
        }
        return privateValue
    }

    private fun readLike(bytes: ByteArray, field: Field): MomentsLikeUser? {
        val reader = Reader(bytes, field.start, field.end)
        var username = ""
        var nickname = ""
        while (true) {
            val nested = reader.next() ?: break
            when {
                nested.number == 1 && nested.wire == 2 -> username = text(bytes, nested).orEmpty()
                nested.number == 2 && nested.wire == 2 -> nickname = text(bytes, nested).orEmpty()
            }
        }
        if (reader.malformed || username.isBlank() || username.any { it.isWhitespace() || it.isISOControl() }) return null
        return MomentsLikeUser(username, nickname)
    }

    /** BlackList/GroupUser contain pc5.q16: string field 1. No audience names are exposed in evidence. */
    private fun hasUser(bytes: ByteArray, field: Field): Boolean {
        val reader = Reader(bytes, field.start, field.end)
        var username: String? = null
        while (true) {
            val nested = reader.next() ?: break
            if (nested.number == 1 && nested.wire == 2) username = text(bytes, nested)
        }
        return !reader.malformed && !username.isNullOrBlank()
    }

    /** Tag lists (43/2 and 45/2) are packed int32, not nested protobuf messages. */
    private fun hasTag(bytes: ByteArray, field: Field): Boolean {
        val reader = Reader(bytes, field.start, field.end)
        var found = false
        while (!reader.atEnd) {
            val id = reader.varint() ?: return false
            if (id in 1L..Int.MAX_VALUE.toLong()) found = true
        }
        return found
    }

    private fun reader(bytes: ByteArray): Reader {
        val start = if (bytes.size >= 4 && (0 until 4).all { bytes[it] == 0.toByte() }) 4 else 0
        return Reader(bytes, start, bytes.size)
    }

    private fun text(bytes: ByteArray, field: Field): String? {
        if (field.end - field.start > MAX_NAME_BYTES) return null
        return runCatching {
            StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes, field.start, field.end - field.start)).toString().trim()
                .takeIf { text -> text.none { it.isISOControl() && it !in "\r\n\t" } }
        }.getOrNull()
    }

    private data class Field(val number: Int, val wire: Int, val start: Int, val end: Int, val value: Long = 0L)

    /** Every scalar and length is bounded by its own message, including truncated nested entries. */
    private class Reader(private val bytes: ByteArray, start: Int, private val end: Int) {
        private var offset = start
        var malformed = false
            private set
        val atEnd: Boolean get() = offset >= end

        fun next(): Field? {
            if (malformed || atEnd) return null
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
                    val size = if (wire == 1) 8 else 4
                    if (end - offset < size) return stop()
                    val start = offset
                    offset += size
                    Field(number.toInt(), wire, start, offset)
                }
                2 -> {
                    val size = varint() ?: return stop()
                    if (size < 0L || size > (end - offset).toLong()) return stop()
                    val start = offset
                    offset += size.toInt()
                    Field(number.toInt(), wire, start, offset)
                }
                else -> stop()
            }
        }

        private fun stop(): Field? {
            malformed = true
            return null
        }

        fun varint(): Long? {
            var value = 0L
            for (index in 0 until 10) {
                if (atEnd) return null
                val byte = bytes[offset++].toInt() and 0xff
                if (index == 9 && byte > 1) return null
                value = value or ((byte and 0x7f).toLong() shl (index * 7))
                if (byte and 0x80 == 0) return value
            }
            return null
        }
    }
}
