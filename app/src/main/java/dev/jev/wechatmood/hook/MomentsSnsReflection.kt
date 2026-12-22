package dev.jev.wechatmood.hook

import android.view.View
import android.widget.TextView
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.IdentityHashMap

internal data class MomentsFeedItem(
    val snsId: String,
    val author: MomentsAuthor,
    val body: String,
    val createdAt: Long,
    val type: Int? = null,
    val intercepted: Boolean = false,
    val sourceType: Int? = null,
    val mediaUrls: List<String> = emptyList(),
    val comments: List<String> = emptyList(),
)

/** Best-effort SnsInfo access shared by adapter rows and the existing Moments menu resolver. */
internal object MomentsSnsReflection {
    private const val SNS_INFO = "com.tencent.mm.plugin.sns.storage.SnsInfo"
    private const val MAX_DEPTH = 8
    private const val MAX_COLLECTION_ITEMS = 32

    fun extract(value: Any?): MomentsFeedItem? {
        val snsInfo = findSnsInfo(value) ?: return null
        val timeline = invokeNoArg(snsInfo, "getTimeLine")
        val snsId = (invokeNoArg(snsInfo, "getSnsId") ?: readString(timeline, "Id"))
            ?.toString()?.trim().orEmpty()
        val userName = (invokeNoArg(snsInfo, "getUserName") ?: readString(timeline, "UserName"))
            ?.toString()?.trim().orEmpty()
        val nickName = listOf(
            readString(timeline, "publicPhotoAccountNickName"),
            readString(timeline, "PublicPhotoAccountNickName"),
            readString(timeline, "NickName"),
        ).firstOrNull { !it.isNullOrBlank() }.orEmpty()
        val content = invokeNoArg(snsInfo, "getContent") ?: readValue(snsInfo, "content")
        val decodedContent = MomentsContentDecoder.decode(content)
        val describedBody = listOf(
            invokeNoArg(snsInfo, "getContentDesc")?.toString(),
            readString(timeline, "ContentDesc"),
            readString(timeline, "contentDesc"),
        ).firstOrNull { !it.isNullOrBlank() }?.trim()
        val location = decodedContent.lineSequence().filter { it.trimStart().startsWith("[位置]") }.joinToString("\n")
        val body = describedBody?.let { listOf(it, location).filter(String::isNotBlank).joinToString("\n") }
            ?: decodedContent.takeUnless { it == MomentsContentDecoder.FALLBACK }.orEmpty()
        val createdAt = (invokeNoArg(snsInfo, "getCreateTime") as? Number)?.toLong()
            ?.let { if (it < 10_000_000_000L) it * 1_000L else it } ?: 0L
        val type = (invokeNoArg(snsInfo, "getTypeFlag") as? Number)?.toInt()
            ?: (invokeNoArg(snsInfo, "getType") as? Number)?.toInt()
        val sourceType = (invokeNoArg(snsInfo, "getSourceType") as? Number)?.toInt()
            ?: (readValue(snsInfo, "sourceType") as? Number)?.toInt()
        val attrBuf = invokeNoArg(snsInfo, "getAttrBuf") ?: readValue(snsInfo, "attrBuf")
        val postBuf = invokeNoArg(snsInfo, "getPostBuf") ?: readValue(snsInfo, "postBuf")
        val timelineContent = invokeNoArg(timeline, "getContentObj")
        val intercepted = MomentsFilterLogic.isIntercepted(
            sourceType,
            listOf(
                body,
                readString(timeline, "ContentDesc"),
                readString(timeline, "contentDesc"),
                content,
                attrBuf,
                postBuf,
                timelineContent,
            ),
        )
        val mediaSources = listOfNotNull(
            timeline,
            content, attrBuf, postBuf,
            timelineContent, invokeNoArg(timeline, "getMediaList"),
            readValue(snsInfo, "content"), readValue(snsInfo, "attrBuf"), readValue(snsInfo, "postBuf"),
        )
        val mediaUrls = mediaSources.flatMap(::collectMediaUrls).distinct()
        val comments = extractComments(snsInfo, timeline)
        if (snsId.isBlank() && userName.isBlank()) return null
        return MomentsFeedItem(
            snsId = snsId,
            author = MomentsAuthor(userName, nickName.ifBlank { userName }),
            body = body,
            createdAt = createdAt,
            type = type,
            intercepted = intercepted,
            sourceType = sourceType,
            mediaUrls = mediaUrls,
            comments = comments,
        )
    }

    fun findSnsInfo(value: Any?): Any? {
        val visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        return findSnsInfo(value, 0, visited)
    }

    fun rowAuthorName(row: View, packageName: String): String? {
        val authorId = runCatching { row.resources.getIdentifier("kbq", "id", packageName) }.getOrDefault(0)
        if (authorId == 0) return null
        return runCatching { row.findViewById<TextView>(authorId)?.text?.toString()?.trim() }
            .getOrNull()?.takeIf(String::isNotBlank)
    }

    fun invokeNoArg(receiver: Any?, name: String): Any? = receiver?.let {
        runCatching {
            val method = it.javaClass.methods.firstOrNull { candidate ->
                candidate.name == name && candidate.parameterCount == 0
            } ?: return@runCatching null
            runCatching { method.isAccessible = true }
            method.invoke(it)
        }.getOrNull()
    }

    fun readString(receiver: Any?, name: String): String? = receiver?.let {
        runCatching {
            fields(it.javaClass).firstOrNull { field -> field.name == name }?.get(it) as? String
        }.getOrNull()
    }

    fun fields(type: Class<*>): List<Field> = generateSequence(type) { it.superclass }
        .takeWhile { it != Any::class.java }
        .flatMap { it.declaredFields.asSequence() }
        .filterNot { Modifier.isStatic(it.modifiers) }
        .onEach { field -> runCatching { field.isAccessible = true } }
        .toList()

    private fun collectMediaUrls(root: Any?): List<String> {
        val urls = LinkedHashSet<String>()
        val visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        fun visit(value: Any?, depth: Int) {
            if (value == null || depth > 5 || visited.size >= 256 || !visited.add(value)) return
            when (value) {
                is String -> { if (value.isNotBlank() && value.length <= 1_000_000) urls += MomentsExportNaming.extractUrls(value); return }
                is ByteArray -> { if (value.size <= 2_000_000) urls += MomentsLinkExtractor.mediaUrls(value).map { it.url }; return }
                is Array<*> -> { value.take(32).forEach { visit(it, depth + 1) }; return }
                is Iterable<*> -> { value.take(32).forEach { visit(it, depth + 1) }; return }
                is Map<*, *> -> { value.values.take(32).forEach { visit(it, depth + 1) }; return }
            }
            val name = value.javaClass.name
            if (name.startsWith("android.") || name.startsWith("java.") || name.startsWith("kotlin.")) return
            fields(value.javaClass).take(32).forEach { field -> runCatching { visit(field.get(value), depth + 1) } }
        }
        visit(root, 0)
        return urls.toList()
    }

    private fun extractComments(snsInfo: Any, timeline: Any?): List<String> {
        val containers = listOfNotNull(
            invokeNoArg(timeline, "getCommentList"), invokeNoArg(timeline, "getComments"),
            readValue(timeline, "CommentList"), readValue(timeline, "commentList"),
            invokeNoArg(snsInfo, "getCommentList"), invokeNoArg(snsInfo, "getComments"),
        )
        val entries = containers.flatMap { value -> when (value) {
            is Iterable<*> -> value.toList()
            is Array<*> -> value.toList()
            else -> listOf(value)
        } }
        return entries.mapNotNull { entry ->
            val author = listOf("getNickName", "getUserName", "getAuthorName").firstNotNullOfOrNull {
                invokeNoArg(entry, it)?.toString()?.takeIf(String::isNotBlank)
            } ?: listOf("NickName", "UserName", "authorName").firstNotNullOfOrNull {
                readString(entry, it)?.takeIf(String::isNotBlank)
            }
            val body = listOf("getContent", "getContentDesc", "getComment").firstNotNullOfOrNull {
                invokeNoArg(entry, it)?.toString()?.takeIf(String::isNotBlank)
            } ?: listOf("Content", "ContentDesc", "comment").firstNotNullOfOrNull {
                readString(entry, it)?.takeIf(String::isNotBlank)
            }
            body?.let { if (author == null) it else "$author: $it" }
        }.distinct()
    }

    private fun readValue(receiver: Any?, name: String): Any? = receiver?.let {
        runCatching { fields(it.javaClass).firstOrNull { field -> field.name == name }?.get(it) }.getOrNull()
    }

    private fun findSnsInfo(value: Any?, depth: Int, visited: MutableSet<Any>): Any? {
        if (value == null || depth > MAX_DEPTH || !visited.add(value)) return null
        if (value.javaClass.name == SNS_INFO) return value
        if (value is Lazy<*>) {
            findSnsInfo(runCatching { value.value }.getOrNull(), depth + 1, visited)?.let { return it }
        }
        if (value is View) {
            findSnsInfo(runCatching { value.tag }.getOrNull(), depth + 1, visited)?.let { return it }
            findSnsInfo(runCatching { value.getTag(0x7f0a6c41) }.getOrNull(), depth + 1, visited)?.let { return it }
            return null
        }
        when (value) {
            is Array<*> -> value.asSequence().take(MAX_COLLECTION_ITEMS).forEach { item ->
                findSnsInfo(item, depth + 1, visited)?.let { return it }
            }
            is Iterable<*> -> value.asSequence().take(MAX_COLLECTION_ITEMS).forEach { item ->
                findSnsInfo(item, depth + 1, visited)?.let { return it }
            }
            is Map<*, *> -> value.values.asSequence().take(MAX_COLLECTION_ITEMS).forEach { item ->
                findSnsInfo(item, depth + 1, visited)?.let { return it }
            }
        }
        val className = value.javaClass.name
        if (className.startsWith("android.") || className.startsWith("java.") ||
            className.startsWith("javax.") || className.startsWith("kotlin.") ||
            className.startsWith("dalvik.") || className.startsWith("sun.")) return null
        val accessors = when (className) {
            "lk4.b" -> listOf("n")
            "jk4.p" -> listOf("Z0")
            else -> listOf("getSnsInfo")
        }
        for (accessor in accessors) {
            findSnsInfo(invokeNoArg(value, accessor), depth + 1, visited)?.let { return it }
        }
        for (field in fields(value.javaClass)) {
            val fieldValue = runCatching { field.get(value) }.getOrNull() ?: continue
            findSnsInfo(fieldValue, depth + 1, visited)?.let { return it }
        }
        return null
    }
}
