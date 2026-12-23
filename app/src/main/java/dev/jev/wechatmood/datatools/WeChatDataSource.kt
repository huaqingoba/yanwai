package dev.jev.wechatmood.datatools

import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.voice.VoiceSource
import java.util.concurrent.CancellationException

/** A row is valid only during its callback. Implementations own and always close each cursor. */
internal fun interface DataRow { fun text(column: String): String? }
internal fun DataRow.number(column: String): Long? = text(column)?.toLongOrNull()

/** Only SELECT and table_info are exposed by the reader; no database lifecycle or write API. */
internal interface WeChatReadSource {
    val accountScope: String
    fun ensureCurrent()
    fun query(sql: String, selectionArgs: Array<String>, visit: (DataRow) -> Unit)
    fun transcript(voice: VoiceSource): String? = null
}

internal class DataSourceUnavailable(message: String) : Exception(message)

internal object WeChatDataLog {
    private val last = HashMap<String, Long>()
    internal const val SOURCE = "WECHAT_DATA_SOURCE"
    internal const val QUERY = "WECHAT_DATA_QUERY"
    internal const val EXPORT = "WECHAT_DATA_EXPORT"
    internal const val UI = "WECHAT_DATA_UI"

    /** No names, search terms, message bodies, SQL arguments or database paths enter logs. */
    @Synchronized fun failure(tag: String, error: Throwable) {
        runCatching {
            val now = System.currentTimeMillis()
            if (last[tag]?.let { now - it in 0 until 60_000 } == true) return
            last[tag] = now
            MoodLog.w("$tag failed=${error.javaClass.simpleName}")
        }
    }
}

internal fun dataFailure(error: Throwable): String {
    if (error is CancellationException) throw error
    if (error is DataSourceUnavailable || error is IllegalArgumentException)
        return error.message ?: "查询条件无效，请重新选择"
    val causes = generateSequence(error) { it.cause }.take(8).toList()
    return when {
        causes.any { it is SecurityException || it.message.orEmpty().contains("denied", true) } ->
            "微信数据库读取权限不可用，请确认微信已解锁后再试"
        causes.any { it.message.orEmpty().contains("no such table", true) } ->
            "当前微信数据库缺少所需数据表，请打开聊天或联系人页后再试"
        else -> "微信数据暂时读取失败，请打开聊天或联系人页后重试（${error.javaClass.simpleName}）"
    }
}
