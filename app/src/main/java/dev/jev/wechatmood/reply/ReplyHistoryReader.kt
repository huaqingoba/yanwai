package dev.jev.wechatmood.reply

import dev.jev.wechatmood.hook.MessageMetadata
import java.util.concurrent.CancellationException

internal class ChatHistoryUnavailable(message: String, cause: Throwable? = null) : IllegalStateException(message, cause) {
    companion object {
        const val PERMISSION = "需要 root 才能读取完整历史"

        fun denied(error: Throwable) = generateSequence(error) { it.cause }.any {
            it is SecurityException || it is java.nio.file.AccessDeniedException ||
                it.javaClass.simpleName == "SQLiteAccessPermException" ||
                it.message.orEmpty().contains("permission denied", ignoreCase = true) ||
                it.message.orEmpty().contains("SQLITE_PERM")
        }

        fun readFailure(error: Throwable) = ChatHistoryUnavailable(
            if (denied(error)) PERMISSION else "微信聊天数据库暂不可读，请重新选择范围", error)
    }
}

fun interface ReplyHistoryQuery {
    fun query(sql: String, args: Array<String>): List<MessageMetadata>
}

/** Read only the selected conversation; an exact live-page anchor rejects stale account handles. */
object ReplyHistoryReader {
    private const val FIELDS = "msgId, type, isSend, content, talker, createTime, imgPath, msgSvrId"
    private const val ANCHOR_SQL = "SELECT $FIELDS FROM message WHERE talker = ? AND msgId = ? LIMIT 1"
    private fun eligible(includeLocation: Boolean) = "(type = 1 OR type = 34 OR type = 42 OR type = 43 OR type = 47 " +
        "OR type = 49 OR type = 50 OR type = 62 OR type = 822083633 OR type = 10000 OR type = 10002 " +
        "OR type = 268445456 OR type = 268445458 OR type = 285222674 OR type = 889192497 OR type = 922746929${if (includeLocation) " OR type = 48" else ""}) " +
        "AND isSend IN (0, 1) AND (type IN (34, 42, 43, 47, 50, 62, 10000, 10002, 268445456, 268445458, 285222674, 889192497, 922746929) OR " +
        "${if (includeLocation) "type = 48 OR " else ""}(content IS NOT NULL AND length(trim(content)) > 0))"
    private fun historySql(limit: Int, includeLocation: Boolean) = "SELECT $FIELDS FROM message WHERE talker = ? AND ${eligible(includeLocation)} " +
        "ORDER BY createTime DESC, msgId DESC LIMIT ${limit + 1}"
    private fun beforeSql(limit: Int, includeLocation: Boolean) = "SELECT $FIELDS FROM message WHERE talker = ? AND ${eligible(includeLocation)} " +
        "AND (createTime < ? OR (createTime = ? AND msgId < ?)) " +
        "ORDER BY createTime DESC, msgId DESC LIMIT $limit"
    private fun afterSql(limit: Int, includeLocation: Boolean) = "SELECT $FIELDS FROM message WHERE talker = ? AND ${eligible(includeLocation)} " +
        "AND (createTime > ? OR (createTime = ? AND msgId > ?)) " +
        "ORDER BY createTime ASC, msgId ASC LIMIT $limit"

    fun read(loaded: ReplyContext, sources: List<ReplyHistoryQuery>, limit: Int = ReplyContext.MAX_MESSAGES,
        focusWindow: ReplyFocusWindow? = null, includeLocation: Boolean = true,
        checkActive: () -> Unit = {}): ReplyContext {
        require(limit in 1..ReplyContext.MAX_MESSAGES)
        val visibleLoaded = if (includeLocation) loaded else loaded.withoutLocationEvidence()
        fun fallback(reason: String) = visibleLoaded.copy(messages = visibleLoaded.messages.takeLast(limit),
            trimmed = visibleLoaded.trimmed || visibleLoaded.messages.size > limit, requestedMessages = limit,
            source = ReplyContextSource.LOADED_PAGE, historyFailure = reason)
        if (focusWindow != null) return readFocused(visibleLoaded, sources, focusWindow, includeLocation, checkActive)
        val anchor = visibleLoaded.historyAnchor
        val textAnchor = visibleLoaded.messages.lastOrNull { it.id > 0 && it.time > 0 }
        val anchorId = anchor?.id ?: textAnchor?.id ?: return fallback("无法核对历史记录，仅参考页面消息")
        if (sources.isEmpty()) return fallback("历史读取尚未就绪，仅参考页面消息；重进聊天或重启微信后重试")
        var failure: String? = null
        for (source in sources) {
            checkActive()
            try {
                val found = source.query(ANCHOR_SQL, arrayOf(loaded.talker, anchorId.toString()))
                if (found.size != 1 || found.single().talker != visibleLoaded.talker) continue
                val matches = anchor?.matches(found.single())
                    ?: (ReplyContext.collect(visibleLoaded.talker, found).messages.singleOrNull() == textAnchor)
                if (!matches) continue
                checkActive()
                val records = source.query(historySql(limit, includeLocation), arrayOf(visibleLoaded.talker))
                checkActive()
                if (records.isEmpty() || records.any { it.talker != visibleLoaded.talker ||
                        !ReplyHistory.isReadable(it, includeLocation) }) continue
                val result = ReplyContext.collect(visibleLoaded.talker,
                    records.sortedWith(compareBy({ it.createdAt }, { it.messageId })), limit, includeLocation = includeLocation)
                // A stale/mismatched table must not replace newer evidence already visible on screen.
                if (result.messages.isEmpty() || (textAnchor != null && result.messages.last().time < textAnchor.time)) continue
                return result.copy(source = ReplyContextSource.LOCAL_HISTORY, latestLoadedId = visibleLoaded.latestLoadedId,
                    targetImage = visibleLoaded.targetImage)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (ChatHistoryUnavailable.denied(e)) failure = ChatHistoryUnavailable.PERMISSION
            }
        }
        return fallback(failure ?: "历史读取失败或未匹配当前聊天，仅参考页面消息")
    }

    private fun readFocused(loaded: ReplyContext, sources: List<ReplyHistoryQuery>, window: ReplyFocusWindow,
        includeLocation: Boolean, checkActive: () -> Unit): ReplyContext {
        fun failure(reason: String) = loaded.copy(messages = emptyList(), trimmed = false,
            requestedMessages = window.requestedMessages, source = ReplyContextSource.LOADED_PAGE,
            historyFailure = reason, focusWindow = window)
        if (!window.valid()) return failure("上下文范围无效，请重新选择")
        val focusAnchor = loaded.focusAnchor?.takeIf { it.id == window.focusMessageId }
            ?: return failure("无法核对长按选中的消息，请重新长按后重试")
        val anchor = loaded.historyAnchor
        val textAnchor = loaded.messages.lastOrNull { it.id > 0 && it.time > 0 }
        val anchorId = anchor?.id ?: textAnchor?.id ?: return failure("无法核对当前聊天，仅参考页面消息")
        if (sources.isEmpty()) return failure("历史读取尚未就绪，无法加载选中消息周围的上下文")
        var denied = false
        for (source in sources) {
            checkActive()
            try {
                val liveRows = source.query(ANCHOR_SQL, arrayOf(loaded.talker, anchorId.toString()))
                if (liveRows.size != 1 || liveRows.single().talker != loaded.talker) continue
                val liveMatches = anchor?.matches(liveRows.single())
                    ?: (ReplyContext.collect(loaded.talker, liveRows).messages.singleOrNull() == textAnchor)
                if (!liveMatches) continue

                checkActive()
                val focusRows = source.query(ANCHOR_SQL, arrayOf(loaded.talker, window.focusMessageId.toString()))
                if (focusRows.size != 1 || focusRows.single().talker != loaded.talker || !focusAnchor.matches(focusRows.single())) continue
                val focus = focusRows.single()
                if (!ReplyHistory.isReadable(focus, includeLocation) && loaded.targetImage?.messageId != window.focusMessageId)
                    return failure("长按选中的消息没有可读取的文字或图片证据")

                checkActive()
                val before = if (window.beforeCount == 0) emptyList() else source.query(beforeSql(window.beforeCount, includeLocation),
                    arrayOf(loaded.talker, focus.createdAt.toString(), focus.createdAt.toString(), focus.messageId.toString()))
                checkActive()
                val after = if (window.afterCount == 0) emptyList() else source.query(afterSql(window.afterCount, includeLocation),
                    arrayOf(loaded.talker, focus.createdAt.toString(), focus.createdAt.toString(), focus.messageId.toString()))
                checkActive()
                val sides = before + after
                if (sides.any { it.talker != loaded.talker || !ReplyHistory.isReadable(it, includeLocation) }) continue
                val orderedBefore = before.sortedWith(compareBy({ it.createdAt }, { it.messageId }))
                val orderedAfter = after.sortedWith(compareBy({ it.createdAt }, { it.messageId }))
                if (orderedBefore.any { comparePosition(it, focus) >= 0 } || orderedAfter.any { comparePosition(it, focus) <= 0 }) continue
                val result = ReplyContext.collectFocused(loaded.talker, orderedBefore, focus, orderedAfter, window, loaded,
                    includeLocation)
                if (result.historyFailure != null) return result
                return result.copy(source = ReplyContextSource.LOCAL_HISTORY, latestLoadedId = loaded.latestLoadedId,
                    historyAnchor = loaded.historyAnchor, focusAnchor = focusAnchor, focusWindow = window,
                    targetImage = loaded.targetImage, historyFailure = null)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (ChatHistoryUnavailable.denied(e)) denied = true }
        }
        return failure(if (denied) ChatHistoryUnavailable.PERMISSION else "历史读取失败或未匹配当前聊天，不能确认选中消息")
    }

    private fun comparePosition(left: MessageMetadata, right: MessageMetadata): Int =
        compareValuesBy(left, right, { it.createdAt }, { it.messageId })
}
