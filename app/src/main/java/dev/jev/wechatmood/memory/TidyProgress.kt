package dev.jev.wechatmood.memory

import dev.jev.wechatmood.reply.ReplyFailureKind
import dev.jev.wechatmood.reply.ReplyRequestFailure
import kotlinx.coroutines.TimeoutCancellationException
import org.json.JSONObject
import java.io.IOException
import java.util.UUID

internal enum class TidyPhase { RUNNING, SUCCEEDED, FAILED, CANCELLED }

/** Counts committed changes, including updates to the same entry in successive batches. */
internal data class TidyChanges(val added: Int = 0, val updated: Int = 0, val deleted: Int = 0) {
    companion object {
        fun <T> between(before: Map<String, T>, after: Map<String, T>) = TidyChanges(
            after.keys.count { it !in before }, after.keys.count { it in before && before[it] != after[it] },
            before.keys.count { it !in after })

        // The style document has one summary and up to 15 saved examples.
        fun style(before: String, after: String, oldSamples: List<String>, newSamples: List<String>): TidyChanges {
            val summary = between(before.takeIf(String::isNotBlank)?.let { mapOf("summary" to it) }.orEmpty(),
                after.takeIf(String::isNotBlank)?.let { mapOf("summary" to it) }.orEmpty())
            return summary.copy(added = summary.added + newSamples.distinct().count { it !in oldSamples })
        }
    }
}

/** Saved with the contact's facts, queue and checkpoint, never owned by a drawer or an Activity. */
internal data class TidyProgress(
    val runId: String,
    val phase: TidyPhase = TidyPhase.RUNNING,
    val totalBatches: Int,
    val totalMessages: Int,
    val completedBatches: Int = 0,
    val processedMessages: Int = 0,
    val added: Int = 0,
    val updated: Int = 0,
    val deleted: Int = 0,
    val reason: String = "",
    val attempt: Int = 1,
) {
    val busy get() = phase == TidyPhase.RUNNING
    val currentBatch get() = if (busy || phase == TidyPhase.FAILED)
        minOf(completedBatches + 1, totalBatches) else completedBatches
    val buttonText get() = if (busy) "整理中 $currentBatch/$totalBatches" else "整理 ▾"
    val feedbackId get() = "$runId/$attempt/${phase.name}"

    fun message(track: LearningTrack): String {
        val label = if (track == LearningTrack.STYLE) "口吻" else "档案"
        return when (phase) {
            TidyPhase.RUNNING -> "正在整理${label} · 第 $currentBatch/$totalBatches 批 · 已处理 $processedMessages/$totalMessages 条"
            TidyPhase.SUCCEEDED -> "${label}已整理：新增 $added 条 / 更新 $updated 条" +
                (if (track == LearningTrack.PROFILE) " / 删除 $deleted 条" else "") + " / 共处理 $processedMessages 条"
            TidyPhase.FAILED -> "${label}整理失败：$reason" + retained()
            TidyPhase.CANCELLED -> "${label}整理已取消：已完成 $completedBatches/$totalBatches 批 / 共处理 $processedMessages 条，已完成批次已保留"
        }
    }

    private fun retained() = if (completedBatches == 0 && processedMessages == 0) "" else
        "（已完成 $completedBatches/$totalBatches 批 / 已处理 $processedMessages 条，已完成批次已保留）"

    fun json() = JSONObject().put("runId", runId).put("phase", phase.name)
        .put("totalBatches", totalBatches).put("totalMessages", totalMessages)
        .put("completedBatches", completedBatches).put("processedMessages", processedMessages)
        .put("added", added).put("updated", updated).put("deleted", deleted).put("reason", reason).put("attempt", attempt)

    fun save(row: JSONObject, track: LearningTrack) { row.put(track.progressField, json()) }

    fun batchFinished(messages: Int, remainingBatches: Int): TidyProgress {
        check(busy && messages >= 0 && remainingBatches >= 0)
        val completed = completedBatches + if (messages > 0) 1 else 0
        val processed = processedMessages + messages
        return copy(phase = if (remainingBatches == 0) TidyPhase.SUCCEEDED else TidyPhase.RUNNING,
            completedBatches = completed, totalBatches = completed + remainingBatches,
            processedMessages = processed, totalMessages = maxOf(totalMessages, processed), reason = "")
    }

    companion object {
        fun read(row: JSONObject, track: LearningTrack) = row.optJSONObject(track.progressField)?.let(::read)
        fun snapshot(row: JSONObject, track: LearningTrack, workerActive: Boolean): TidyProgress? = read(row, track)?.let {
            if (it.busy && !workerActive) it.copy(phase = TidyPhase.FAILED, reason = "整理已中断，请重试未完成部分") else it
        }
        fun read(data: JSONObject) = TidyProgress(data.getString("runId"), TidyPhase.valueOf(data.getString("phase")),
            data.getInt("totalBatches"), data.getInt("totalMessages"), data.optInt("completedBatches"),
            data.optInt("processedMessages"), data.optInt("added"), data.optInt("updated"), data.optInt("deleted"),
            data.optString("reason"), data.optInt("attempt", 1))

        fun start(row: JSONObject, track: LearningTrack, batches: Int, messages: Int, runId: String = UUID.randomUUID().toString()) =
            TidyProgress(runId, if (messages == 0) TidyPhase.SUCCEEDED else TidyPhase.RUNNING, batches, messages)
                .also { it.save(row, track) }

        fun addChanges(row: JSONObject, track: LearningTrack, changes: TidyChanges) {
            val progress = read(row, track)?.takeIf { it.busy } ?: return
            progress.copy(added = progress.added + changes.added, updated = progress.updated + changes.updated,
                deleted = progress.deleted + changes.deleted).save(row, track)
        }

        fun batchFinished(row: JSONObject, track: LearningTrack, messages: Int, remainingBatches: Int) {
            read(row, track)?.takeIf { it.busy }?.batchFinished(messages, remainingBatches)?.save(row, track)
        }

        fun fail(row: JSONObject, track: LearningTrack, reason: String) {
            read(row, track)?.takeIf { it.busy }?.copy(phase = TidyPhase.FAILED, reason = reason)?.save(row, track)
        }

        fun retry(row: JSONObject, track: LearningTrack, batches: Int, messages: Int, runId: String? = null): TidyProgress {
            val previous = read(row, track)
            return if (previous == null || previous.phase == TidyPhase.CANCELLED || previous.phase == TidyPhase.SUCCEEDED)
                start(row, track, batches, messages, runId ?: UUID.randomUUID().toString())
            else previous.copy(phase = TidyPhase.RUNNING, reason = "", attempt = previous.attempt + 1,
                totalBatches = previous.completedBatches + batches,
                totalMessages = previous.processedMessages + messages).also { it.save(row, track) }
        }

        /** The run ID prevents a stale cancel dialog from cancelling a later task. */
        fun cancel(row: JSONObject, track: LearningTrack, runId: String): Boolean {
            val progress = read(row, track)?.takeIf { it.busy && it.runId == runId } ?: return false
            progress.copy(phase = TidyPhase.CANCELLED, reason = "").save(row, track)
            return true
        }

        /** Only local guidance is shown; raw model/network errors can contain credentials. */
        fun failureReason(error: Exception): String = when (error) {
            is TimeoutCancellationException, is java.net.SocketTimeoutException -> "整理超时，请重试未完成部分"
            is ReplyRequestFailure -> error.message ?: error.kind.guidance
            is MemoryRequestFailure -> error.message ?: "模型整理失败，请重试"
            is SecurityException -> "权限不足，请检查聊天读取权限和模型权限后重试"
            is IOException -> ReplyFailureKind.NETWORK.guidance
            else -> "整理遇到未知错误，请重试"
        }
    }
}
