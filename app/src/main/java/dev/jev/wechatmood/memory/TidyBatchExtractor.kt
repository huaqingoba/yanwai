package dev.jev.wechatmood.memory

import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.reply.ReplyFailureKind
import dev.jev.wechatmood.reply.ReplyHttpClient
import dev.jev.wechatmood.reply.ReplyRequestFailure
import dev.jev.wechatmood.reply.ReplySettings
import kotlinx.coroutines.CancellationException

internal object TidyBatchExtractor {
    suspend fun extract(client: ReplyHttpClient, config: ReplySettings, request: ContactModelRequest,
        known: List<MemoryFact>, track: LearningTrack,
        onRetry: (Int) -> Unit, wait: suspend (Long) -> Unit): BatchInsights {
        if (request.messages.isEmpty()) return BatchInsights(emptyList(), "")
        suspend fun once(part: ContactModelRequest): BatchInsights {
            val diagnostic = "TIDY_MODEL_REQUEST track=${track.name} messages=${part.messages.size} text_chars=${part.textChars} max_tokens=${part.payload.optInt("max_tokens")}"
            val body = TidyModelRetry.run(onRetry, wait) {
                MoodLog.i(diagnostic)
                // The learning worker owns retries, including automatic work; disable hidden POST replays.
                client.request(config, part.payload, singleAttempt = true, allowTruncated = track == LearningTrack.PROFILE) { it }
            }
            return try {
                ConversationBatchProtocol.parse(body, part.messages, part.batch.authoredOwn, known, track,
                    wholeWindow = part.batch.compact, expiredFacts = part.expiredFacts)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (track != LearningTrack.PROFILE) throw ReplyRequestFailure(ReplyFailureKind.MODEL_OUTPUT)
                BatchInsights(emptyList(), "", unfinished = UnfinishedProfile(part.messages.minOf { it.id }, "模型 JSON 或字段解析失败"))
            }
        }
        fun failed(part: ContactModelRequest, failure: ReplyRequestFailure) = BatchInsights(emptyList(), "",
            unfinished = UnfinishedProfile(part.messages.minOf { it.id }, requireNotNull(failure.message)), requestFailure = failure)
        suspend fun split(previous: List<Pair<ContactModelRequest, BatchInsights>>): BatchInsights? {
            val halves = request.halves(config)
            if (halves.isEmpty()) return null
            val recovered = mutableListOf<Pair<ContactModelRequest, BatchInsights>>()
            for (half in halves) {
                val result = try { once(half) }
                catch (e: ReplyRequestFailure) {
                    // Preserve valid objects from the first response and the other half even after exhaustion.
                    recovered += half to failed(half, e)
                    if (!e.retryable) break
                    continue
                }
                recovered += half to result
            }
            return merge(request, previous + recovered, recovered)
        }
        val first = once(request)
        if (track != LearningTrack.PROFILE || first.unfinished == null) return first
        if (first.outputTruncated) return split(listOf(request to first)) ?: first
        // Invalid output is retried once. Incomplete local source text needs a refreshed original instead.
        if (request.messages.any { !it.complete && it.image == null }) return first
        val second = try { once(request) }
        catch (e: ReplyRequestFailure) {
            return first.copy(unfinished = UnfinishedProfile(requireNotNull(first.unfinished).firstId, requireNotNull(e.message)),
                requestFailure = e)
        }
        // A truncation on the one output retry still gets exactly one attempt per half.
        if (second.outputTruncated) {
            split(listOf(request to first, request to second))?.let { return it }
        }
        return merge(request, listOf(request to first, request to second), listOf(request to second))
    }

    private fun merge(request: ContactModelRequest, all: List<Pair<ContactModelRequest, BatchInsights>>,
        final: List<Pair<ContactModelRequest, BatchInsights>>): BatchInsights {
        val completed = final.flatMap { (part, insight) ->
            insight.completed(part.messages).intersect(part.batch.messages().mapTo(hashSetOf()) { it.id })
        }.toSet()
        val outstanding = request.batch.messages().map { it.id }.filterNot { it in completed }
        val reason = final.mapNotNull { it.second.unfinished?.reason }.distinct().joinToString("；")
            .ifBlank { "档案拆分后仍有消息未完成" }
        // Keep the later validation result for an identical source/topic; never drop a valid earlier object.
        val changes = linkedMapOf<Pair<Long, String>, MemoryChange>()
        for ((_, result) in all) for (change in result.changes)
            changes[change.fact.messageId to change.fact.key] = change
        return BatchInsights(changes.values.toList(), "", unfinished = outstanding.minOrNull()?.let {
            UnfinishedProfile(it, reason)
        }, completedIds = completed, outputTruncated = final.any { it.second.outputTruncated },
            requestFailure = final.mapNotNull { it.second.requestFailure }.let { errors ->
                errors.firstOrNull { !it.retryable } ?: errors.firstOrNull()
            }, skipped = final.flatMap { (part, result) ->
                // A previous question may be context for this half, but only its owned rows are acknowledged.
                val owned = part.batch.messages().mapTo(hashSetOf()) { it.id }
                result.skipped.map { candidate -> candidate.copy(sourceIds = candidate.sourceIds.intersect(owned).ifEmpty { owned }) }
            }.distinctBy { it.key }, factReviews = all.flatMap { it.second.factReviews }.distinctBy { it.expected.key })
    }
}
