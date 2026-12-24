package dev.jev.wechatmood.datatools

import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.hook.ReplyDatabaseHistory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.atomic.AtomicBoolean

internal data class WriteResult(val ok: Boolean, val message: String)

internal interface WeChatWriteGateway {
    fun sendText(talker: String, text: String): WriteResult
    fun updateRemark(username: String, newRemark: String): WriteResult
}

internal fun sendConfirmationText(talker: String, text: String): String =
    "接收人：${talker.trim()}\n\n内容：\n${text.trim()}"

internal fun remarkConfirmationText(username: String, newRemark: String): String =
    "把 ${username.trim()} 的备注改为 ${newRemark.trim()}"

internal fun canSendReply(generating: Boolean, reading: Boolean, canUse: Boolean,
    text: String?, sending: Boolean): Boolean =
    !generating && !reading && canUse && !sending && !text.isNullOrBlank()

internal class WriteActionCoordinator(private val gateway: WeChatWriteGateway) {
    private val sending = AtomicBoolean(false)

    fun sendAfterConfirmation(talker: String, text: String, confirmed: Boolean): WriteResult? {
        if (!confirmed) return null
        if (!sending.compareAndSet(false, true)) return null
        return try {
            gateway.sendText(talker, text)
        } catch (error: Throwable) {
            WriteResult(false, writeFailure(error))
        } finally {
            sending.set(false)
        }
    }
}

internal class WeChatWriteActions private constructor(private val gateway: WeChatWriteGateway) {
    companion object {
        fun inWeChat(account: String? = null): WeChatWriteActions =
            WeChatWriteActions(ReflectionWriteGateway(account))
    }

    suspend fun sendText(talker: String, text: String): WriteResult = withContext(Dispatchers.IO) {
        safeWrite { gateway.sendText(talker, text) }
    }

    suspend fun updateRemark(username: String, newRemark: String): WriteResult = withContext(Dispatchers.IO) {
        safeWrite { gateway.updateRemark(username, newRemark) }
    }

    private fun safeWrite(action: () -> WriteResult): WriteResult = try {
        action()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Throwable) {
        WeChatWriteLog.failure(error)
        WriteResult(false, writeFailure(error))
    }
}

private class ReflectionWriteGateway(private val expectedAccount: String?) : WeChatWriteGateway {
    override fun sendText(talker: String, text: String): WriteResult {
        val target = validateTextTarget(talker)
        val content = validateText(text)
        ensureAccount()
        val messageType = messageType(target)
        return runCatching {
            invokeStatic(
                "oh0.c", "a", arrayOf(
                    String::class.java, String::class.java, Int::class.javaPrimitiveType!!,
                    Int::class.javaPrimitiveType!!, Map::class.java, String::class.java, String::class.java
                ), arrayOf(target, content, messageType, 0, null, null, null)
            )
            WriteResult(true, "消息已提交到微信发送队列")
        }.recoverCatching { error ->
            if (!isMissingApi(error)) throw error
            sendWithLegacyCgi(target, content, messageType)
        }.getOrElse { error ->
            WeChatWriteLog.failure(error)
            WriteResult(false, writeFailure(error))
        }
    }

    override fun updateRemark(username: String, newRemark: String): WriteResult {
        val target = validateUsername(username)
        val remark = validateRemark(newRemark)
        ensureAccount()
        return runCatching {
            val host = requireNotNull(invokeStatic("b41.h9", "b", emptyArray(), emptyArray()))
            val contacts = requireNotNull(invokeNoArg(host, "r"))
            val contact = invoke(contacts, "n", arrayOf(String::class.java, Boolean::class.javaPrimitiveType!!),
                arrayOf(target, true)) ?: return@runCatching WriteResult(false, "未找到联系人：$target")
            val setter = contact.javaClass.methods.firstOrNull { method ->
                method.name == "n1" && method.parameterTypes.contentEquals(arrayOf(String::class.java))
            } ?: return@runCatching WriteResult(false, "微信联系人备注保存方法不可用")
            setter.invoke(contact, remark)
            val stranger = requireNotNull(invokeNoArg(host, "C"))
            val strangerContact = Class.forName("com.tencent.mm.storage.xa")
                .getConstructor(String::class.java, String::class.java).newInstance(target, remark)
            invokeCompatible(stranger, "replace", arrayOf(strangerContact))
            val saved = invokeCompatible(contacts, "l0", arrayOf(contact)) as? Boolean ?: false
            if (!saved) return@runCatching WriteResult(false, "\u5fae\u4fe1\u8054\u7cfb\u4eba\u5907\u6ce8\u4fdd\u5b58\u5931\u8d25")
            WriteResult(true, "联系人备注已提交到微信保存流程")
        }.getOrElse { error ->
            WeChatWriteLog.failure(error)
            WriteResult(false, writeFailure(error))
        }
    }

    private fun sendWithLegacyCgi(talker: String, text: String, messageType: Int): WriteResult {
        val builder = requireNotNull(invokeStatic("v51.s1", "a", arrayOf(String::class.java), arrayOf(talker)))
        invoke(builder, "i", arrayOf(Int::class.javaPrimitiveType!!), arrayOf(messageType))
        invoke(builder, "e", arrayOf(String::class.java), arrayOf(text))
        invoke(builder, "h", arrayOf(String::class.java), arrayOf(talker))
        builder.javaClass.getField("f486388i").setInt(builder, 5)
        val request = requireNotNull(invokeNoArg(builder, "a"))
        val accepted = invokeNoArg(request, "a") as? Boolean ?: false
        if (!accepted) return WriteResult(false, "微信未接受发送请求")
        return WriteResult(true, "消息已提交到微信发送队列")
    }

    private fun messageType(talker: String): Int = runCatching {
        invokeStatic("b41.d2", "C", arrayOf(String::class.java), arrayOf(talker)) as Int
    }.getOrDefault(1)

    private fun ensureAccount() {
        val expected = expectedAccount ?: return
        val current = ReplyDatabaseHistory.latestKnownAccount()
        check(current == expected) { "当前微信账号已变化，请关闭页面后从当前聊天重新进入" }
    }

    private fun validateTextTarget(value: String): String {
        val result = value.trim()
        require(result.isNotBlank() && result.length <= 256 && result.none(Char::isISOControl)) { "会话 ID 无效" }
        return result
    }

    private fun validateUsername(value: String): String {
        val result = value.trim()
        require(result.isNotBlank() && result.length <= 256 && result.none(Char::isISOControl)) { "联系人 ID 无效" }
        return result
    }

    private fun validateText(value: String): String {
        require(value.isNotBlank() && value.length <= 8192 && '\u0000' !in value) { "消息内容不能为空且最多 8192 字" }
        return value
    }

    private fun validateRemark(value: String): String {
        require(value.length <= 128 && value.none(Char::isISOControl)) { "备注名最多 128 字且不能包含控制字符" }
        return value
    }
}

private object WeChatWriteLog {
    private var lastFailure = 0L
    private const val TAG = "WECHAT_WRITE_ACTION"

    @Synchronized
    fun failure(error: Throwable) {
        val now = System.currentTimeMillis()
        if (now - lastFailure < 60_000L) return
        lastFailure = now
        MoodLog.w("$TAG failed=${error.javaClass.simpleName}")
    }
}

private fun invokeStatic(className: String, methodName: String, parameterTypes: Array<Class<*>>,
    arguments: Array<Any?>): Any? = Class.forName(className).getMethod(methodName, *parameterTypes).invoke(null, *arguments)

private fun invoke(receiver: Any, methodName: String, parameterTypes: Array<Class<*>>,
    arguments: Array<Any?>): Any? = receiver.javaClass.getMethod(methodName, *parameterTypes).invoke(receiver, *arguments)

private fun invokeNoArg(receiver: Any, methodName: String): Any? = receiver.javaClass.getMethod(methodName).invoke(receiver)

private fun invokeCompatible(receiver: Any, methodName: String, arguments: Array<Any?>): Any? {
    val method = receiver.javaClass.methods.firstOrNull { candidate ->
        candidate.name == methodName && candidate.parameterCount == arguments.size &&
            candidate.parameterTypes.withIndex().all { (index, parameter) ->
                val argument = arguments[index]
                argument == null || parameter.isAssignableFrom(argument.javaClass)
            }
    } ?: throw NoSuchMethodException("$methodName(${arguments.size})")
    return method.invoke(receiver, *arguments)
}

private fun isMissingApi(error: Throwable): Boolean {
    val cause = generateSequence(error) { it.cause }.toList()
    return cause.any { it is ClassNotFoundException || it is NoSuchMethodException || it is NoClassDefFoundError }
}

private fun writeFailure(error: Throwable): String {
    val cause = generateSequence(error) { it.cause }.firstOrNull { it !is InvocationTargetException } ?: error
    return when (cause) {
        is IllegalArgumentException -> cause.message ?: "写入参数无效"
        is IllegalStateException -> cause.message ?: "微信当前状态不允许写操作"
        is SecurityException -> "微信写入权限不可用，请确认微信已解锁后重试"
        else -> "微信写操作失败，请打开当前聊天或联系人页后重试（${cause.javaClass.simpleName}）"
    }
}
