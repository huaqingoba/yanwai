package dev.jev.wechatmood.memory

import dev.jev.wechatmood.reply.ReplyFailureKind
import dev.jev.wechatmood.reply.ReplyRequestFailure
import kotlinx.coroutines.TimeoutCancellationException
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.UUID

internal enum class TidyPhase { RUNNING, SUCCEEDED, FAILED, CANCELLED }

internal data class TidyBatchFailure(val number: Int, val messages: Int, val reason: String) {
    fun message() = "第 $number 批（$messages 条）失败（$reason）"
    fun json() = JSONObject().put("number", number).put("messages", messages).put("reason", reason)
    companion object {
        fun read(data: JSONObject) = TidyBatchFailure(data.getInt("number"), data.getInt("messages"), data.getString("reason"))
    }
}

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
    val failedBatches: List<TidyBatchFailure> = emptyList(),
    val retryNumber: Int = 0,
    val skippedFacts: Int = 0,
    val skipReasons: List<String> = emptyList(),
) {
    val busy get() = phase == TidyPhase.RUNNING
    val currentBatch get() = when {
        busy -> minOf(completedBatches + failedBatches.size + 1, totalBatches)
        phase == TidyPhase.FAILED -> failedBatches.firstOrNull()?.number ?: minOf(completedBatches + 1, totalBatches)
        else -> completedBatches
    }
    val buttonText get() = if (busy) "整理中 $currentBatch/$totalBatches" else "整理 ▾"
    val feedbackId get() = "$runId/$attempt/${phase.name}"

    fun message(track: LearningTrack): String {
        val label = if (track == LearningTrack.STYLE) "口吻" else "档案"
        return when (phase) {
            TidyPhase.RUNNING -> if (retryNumber > 0) "第 $currentBatch 批失败，正在重试（第 $retryNumber/3 次）" else
                "正在整理${label} · 第 $currentBatch/$totalBatches 批 · 已处理 $processedMessages/$totalMessages 条" +
                    (if (failedBatches.isNotEmpty()) " · ${failedBatches.size} 批未完成" else "") + skipSummary(" · ")
            TidyPhase.SUCCEEDED -> (if (skippedFacts > 0) "${completionSummary()} · " else "") +
                "${label}已整理：新增 $added 条 / 更新 $updated 条" +
                (if (track == LearningTrack.PROFILE) " / 删除 $deleted 条" else "") + " / 共处理 $processedMessages 条"
            TidyPhase.FAILED -> if (failedBatches.isEmpty()) "${label}整理失败：$reason" + retained() else
                "${label}整理未完成 · 已完成 $completedBatches/$totalBatches 批，" +
                    failedBatches.joinToString("；") { it.message() } + "；已处理 $processedMessages/$totalMessages 条，已完成批次已保留"
            TidyPhase.CANCELLED -> if (reason.isNotBlank()) "${label}整理已取消：$reason" + retained() else
                "${label}整理已取消：已完成 $completedBatches/$totalBatches 批 / 共处理 $processedMessages 条，已完成批次已保留"
        }
    }

    fun skipSummary(prefix: String = "") = if (skippedFacts == 0) "" else
        "${prefix}跳过 $skippedFacts 条（${skipReasons.ifEmpty { listOf(ProfileEvidence.INVALID_EVIDENCE) }.joinToString("、")}）"

    fun completionSummary() = "已完成 $completedBatches/$totalBatches 批" + skipSummary("，")

    private fun retained() = if (completedBatches == 0 && processedMessages == 0) "" else
        "（已完成 $completedBatches/$totalBatches 批 / 已处理 $processedMessages 条，已完成批次已保留）"

    fun json() = JSONObject().put("runId", runId).put("phase", phase.name)
        .put("totalBatches", totalBatches).put("totalMessages", totalMessages)
        .put("completedBatches", completedBatches).put("processedMessages", processedMessages)
        .put("added", added).put("updated", updated).put("deleted", deleted).put("reason", reason).put("attempt", attempt)
        .put("failedBatches", JSONArray(failedBatches.map { it.json() })).put("retryNumber", retryNumber)
        .put("skippedFacts", skippedFacts).put("skipReasons", JSONArray(skipReasons))

    fun save(row: JSONObject, track: LearningTrack) { row.put(track.progressField, json()) }

    fun batchFinished(messages: Int, remainingBatches: Int): TidyProgress {
        check(busy && messages >= 0 && remainingBatches >= 0)
        val completed = completedBatches + if (messages > 0) 1 else 0
        val processed = processedMessages + messages
        return copy(phase = if (remainingBatches > 0) TidyPhase.RUNNING else
            if (failedBatches.isEmpty()) TidyPhase.SUCCEEDED else TidyPhase.FAILED,
            completedBatches = completed, totalBatches = completed + failedBatches.size + remainingBatches,
            processedMessages = processed, totalMessages = maxOf(totalMessages, processed), retryNumber = 0,
            reason = if (remainingBatches == 0) failedBatches.joinToString("；") { it.message() } else "")
    }

    fun batchDeferred(messages: Int, processed: Int, remainingBatches: Int, reason: String): TidyProgress {
        check(busy && processed in 0..messages && remainingBatches >= 0)
        val failures = failedBatches + TidyBatchFailure(currentBatch, messages, reason)
        return copy(phase = if (remainingBatches > 0) TidyPhase.RUNNING else TidyPhase.FAILED,
            failedBatches = failures, processedMessages = processedMessages + processed, retryNumber = 0,
            reason = if (remainingBatches == 0) failures.joinToString("；") { it.message() } else "")
    }

    companion object {
        fun read(row: JSONObject, track: LearningTrack) = row.optJSONObject(track.progressField)?.let(::read)
        fun snapshot(row: JSONObject, track: LearningTrack, workerActive: Boolean): TidyProgress? = read(row, track)?.let {
            if (it.busy && !workerActive) it.copy(phase = TidyPhase.FAILED, reason = "整理已中断，请重试未完成部分") else it
        }
        fun read(data: JSONObject) = TidyProgress(data.getString("runId"), TidyPhase.valueOf(data.getString("phase")),
            data.getInt("totalBatches"), data.getInt("totalMessages"), data.optInt("completedBatches"),
            data.optInt("processedMessages"), data.optInt("added"), data.optInt("updated"), data.optInt("deleted"),
            data.optString("reason"), data.optInt("attempt", 1),
            data.optJSONArray("failedBatches")?.objects()?.map(TidyBatchFailure::read).orEmpty(), data.optInt("retryNumber"),
            data.optInt("skippedFacts"), data.optJSONArray("skipReasons")?.let { reasons ->
                (0 until reasons.length()).map { reasons.getString(it) }
            }.orEmpty())

        fun start(row: JSONObject, track: LearningTrack, batches: Int, messages: Int, runId: String = UUID.randomUUID().toString()) =
            TidyProgress(runId, if (messages == 0) TidyPhase.SUCCEEDED else TidyPhase.RUNNING, batches, messages)
                .also { it.save(row, track) }

        fun addChanges(row: JSONObject, track: LearningTrack, changes: TidyChanges) {
            val progress = read(row, track)?.takeIf { it.busy } ?: return
            progress.copy(added = progress.added + changes.added, updated = progress.updated + changes.updated,
                deleted = progress.deleted + changes.deleted).save(row, track)
        }

        fun addSkipped(row: JSONObject, track: LearningTrack, candidates: List<UnconfirmedProfileFact>) {
            if (candidates.isEmpty()) return
            val progress = read(row, track)?.takeIf { it.busy } ?: return
            progress.copy(skippedFacts = progress.skippedFacts + candidates.size,
                skipReasons = (progress.skipReasons + candidates.map { it.reason }).distinct()).save(row, track)
        }

        fun batchFinished(row: JSONObject, track: LearningTrack, messages: Int, remainingBatches: Int) {
            read(row, track)?.takeIf { it.busy }?.batchFinished(messages, remainingBatches)?.save(row, track)
        }

        fun fail(row: JSONObject, track: LearningTrack, reason: String) {
            read(row, track)?.takeIf { it.busy }?.copy(phase = TidyPhase.FAILED, reason = reason)?.save(row, track)
        }

        fun retrying(row: JSONObject, track: LearningTrack, number: Int) {
            read(row, track)?.takeIf { it.busy }?.copy(retryNumber = number)?.save(row, track)
        }

        fun retry(row: JSONObject, track: LearningTrack, batches: Int, messages: Int, runId: String? = null): TidyProgress {
            val previous = read(row, track)
            return if (previous == null || previous.phase == TidyPhase.CANCELLED || previous.phase == TidyPhase.SUCCEEDED)
                start(row, track, batches, messages, runId ?: UUID.randomUUID().toString())
            else previous.copy(phase = TidyPhase.RUNNING, reason = "", attempt = previous.attempt + 1,
                failedBatches = emptyList(), retryNumber = 0,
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
