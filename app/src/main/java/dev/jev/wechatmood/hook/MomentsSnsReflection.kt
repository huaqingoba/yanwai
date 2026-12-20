package dev.jev.wechatmood.hook

import android.view.View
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
)

/** Best-effort SnsInfo access shared by adapter rows and the existing Moments menu resolver. */
internal object MomentsSnsReflection {
    private const val SNS_INFO = "com.tencent.mm.plugin.sns.storage.SnsInfo"
    private const val MAX_DEPTH = 6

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
        val body = listOf(
            invokeNoArg(snsInfo, "getContentDesc")?.toString(),
            readString(timeline, "ContentDesc"),
            readString(timeline, "contentDesc"),
        ).firstOrNull { !it.isNullOrBlank() }?.trim().orEmpty()
        val createdAt = (invokeNoArg(snsInfo, "getCreateTime") as? Number)?.toLong()
            ?.let { if (it < 10_000_000_000L) it * 1_000L else it } ?: 0L
        val type = (invokeNoArg(snsInfo, "getTypeFlag") as? Number)?.toInt()
            ?: (invokeNoArg(snsInfo, "getType") as? Number)?.toInt()
        if (snsId.isBlank() && userName.isBlank()) return null
        return MomentsFeedItem(
            snsId = snsId,
            author = MomentsAuthor(userName, nickName.ifBlank { userName }),
            body = body,
            createdAt = createdAt,
            type = type,
        )
    }

    fun findSnsInfo(value: Any?): Any? {
        val visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        return findSnsInfo(value, 0, visited)
    }

    fun isLikelyPostItem(value: Any?): Boolean {
        val name = value?.javaClass?.name.orEmpty()
        return name == SNS_INFO || name.startsWith("com.tencent.mm.plugin.sns.ui.item") ||
            name.contains("SnsInfo") || name.endsWith("BaseViewHolder")
    }

    fun invokeNoArg(receiver: Any?, name: String): Any? = receiver?.let {
        runCatching {
            it.javaClass.methods.firstOrNull { method -> method.name == name && method.parameterCount == 0 }
                ?.invoke(it)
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

    private fun findSnsInfo(value: Any?, depth: Int, visited: MutableSet<Any>): Any? {
        if (value == null || depth > MAX_DEPTH || !visited.add(value)) return null
        if (value.javaClass.name == SNS_INFO) return value
        if (value is View) {
            findSnsInfo(runCatching { value.tag }.getOrNull(), depth + 1, visited)?.let { return it }
            findSnsInfo(runCatching { value.getTag(0x7f0a6c41) }.getOrNull(), depth + 1, visited)?.let { return it }
        }
        val className = value.javaClass.name
        val likelyContainer = className.startsWith("com.tencent.mm.plugin.sns") ||
            className.endsWith("BaseViewHolder") || className.contains("Sns")
        if (!likelyContainer && depth > 0) return null
        for (field in fields(value.javaClass)) {
            val fieldValue = runCatching { field.get(value) }.getOrNull() ?: continue
            val fieldType = field.type.name
            if (fieldType == SNS_INFO || fieldType.endsWith("BaseViewHolder") || fieldType.startsWith("com.tencent.mm.plugin.sns")) {
                findSnsInfo(fieldValue, depth + 1, visited)?.let { return it }
            } else if (fieldValue is View) {
                findSnsInfo(fieldValue, depth + 1, visited)?.let { return it }
            }
        }
        return null
    }
}
