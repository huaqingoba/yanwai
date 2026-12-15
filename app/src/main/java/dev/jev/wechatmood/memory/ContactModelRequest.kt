package dev.jev.wechatmood.memory

import dev.jev.wechatmood.reply.ReplySettings
import org.json.JSONObject

/** Text and encoded thumbnails have separate budgets; a queued sample always stays together. */
internal data class ContactModelRequest(val batch: ContactBatch, val messages: List<MemoryMessage>,
    val known: List<MemoryFact>, val payload: JSONObject, val expiredFacts: List<MemoryFact> = emptyList()) {
    val textChars: Int get() = payload.getJSONArray("messages").let { parts ->
        (0 until parts.length()).sumOf { index ->
            val content = parts.getJSONObject(index).get("content")
            if (content is String) content.length else (content as org.json.JSONArray).objects()
                .filter { it.optString("type") == "text" }.sumOf { it.getString("text").length }
        }
    }

    /** Reuse already loaded image parts. At most one adjacent message is added as context at the cut. */
    fun halves(config: ReplySettings): List<ContactModelRequest> {
        val samples = (batch.samples + batch.supplements).sortedBy { it.sent.id }
        if (samples.size < 2) return emptyList()
        val imageParts = payload.getJSONArray("messages").getJSONObject(1).optJSONArray("content")?.objects()
            .orEmpty().filter { it.optString("type") == "image_url" }
        val images = messages.mapNotNull { it.image }.zip(imageParts.map { it.getJSONObject("image_url").getString("url") }).toMap()
        val cut = (samples.size + 1) / 2
        return listOf(samples.take(cut), samples.drop(cut)).map { selected ->
            val ids = selected.mapTo(hashSetOf()) { it.sent.id }
            val part = batch.copy(samples = batch.samples.filter { it.sent.id in ids },
                supplements = batch.supplements.filter { it.sent.id in ids })
            val submittedIds = part.messages().mapTo(hashSetOf()) { it.id }
            val contextIds = messages.filter { it.id in submittedIds }.map { it.previousId }.filter { it > 0 }.toSet()
            val text = messages.filter { it.id in submittedIds || it.id in contextIds }
            val request = ConversationBatchProtocol.request(config, text, part.authoredOwn, known, "",
                LearningTrack.PROFILE, compact = batch.compact, expiredFacts = expiredFacts) { requireNotNull(images[it]) }
            ContactModelRequest(part, text, known, request, expiredFacts)
        }
    }

    companion object {
        const val MAX_CHARS = 16_000
        const val MAX_IMAGES = 4
        private const val MAX_IMAGE_CHARS = 200_000
        private const val MAX_BATCH_IMAGE_CHARS = 600_000
        const val MANUAL_IMAGES = MAX_BATCH_IMAGE_CHARS / MAX_IMAGE_CHARS
        private val imageHeaders = setOf("data:image/jpeg;base64", "data:image/png;base64", "data:image/webp;base64")
        fun prepare(config: ReplySettings, candidates: ContactBatch, facts: List<MemoryFact>,
            own: String, includeImages: Boolean = true,
            track: LearningTrack? = null,
            expiredFacts: List<MemoryFact> = emptyList(),
            imageLoader: (String) -> String? = { null }): ContactModelRequest {
            val manual = candidates.compact && track != null
            val known = if (track == LearningTrack.STYLE) emptyList() else {
                val chosen = if (facts.size <= MemoryTurn.STABLE_FACT_LIMIT) {
                    facts
                } else {
                    val relevant = MemoryTurn.relevant(facts, candidates.messages())
                    (relevant + facts.sortedByDescending { it.time }).distinctBy { it.key }.take(MemoryTurn.STABLE_FACT_LIMIT)
                }
                val stable = chosen.sortedWith(compareBy({ it.speaker }, { it.topic.trim().lowercase() }, { it.messageId }))
                var left = 2400
                stable.filter { fact ->
                    // Compact wire format drops raw quote, so estimate by topic + text + metadata.
                    val size = if (manual) MemoryTurn(listOf(fact), emptyList()).contextPrefixJson().toString().length
                        else fact.topic.length + fact.text.length + 48
                    if (size > left) false else { left -= size; true }
                }
            }
            val images = mutableMapOf<String, String?>()
            fun load(token: String): String? {
                if (token !in images) images[token] = imageLoader(token)?.takeIf { uri ->
                    val comma = uri.indexOf(',')
                    uri.length <= MAX_IMAGE_CHARS && comma in 1 until uri.lastIndex && uri.substring(0, comma) in imageHeaders
                }
                return images[token]
            }
            fun payload(batch: ContactBatch, messages: List<MemoryMessage>, imageData: (String) -> String) =
                ConversationBatchProtocol.request(config, messages, batch.authoredOwn, known, own, track,
                    compact = manual, expiredFacts = if (manual && track == LearningTrack.PROFILE) expiredFacts.take(5) else emptyList(),
                    imageData = imageData)
            fun submitted(batch: ContactBatch): List<MemoryMessage> {
                val messages = batch.messages()
                if (includeImages) return messages
                val texts = messages.filter { it.image == null }
                val ids = texts.map { it.id }.toSet()
                return texts.map { if (it.previousId in ids) it else it.copy(previousId = 0) }
            }
            if (manual) {
                // Keep the frozen input intact. Output truncation can explicitly split it during recovery.
                val messages = submitted(candidates)
                require(messages.size <= TidyEstimate.BATCH_MESSAGES && messages.count { it.image != null } <= MANUAL_IMAGES)
                val request = payload(candidates, messages) { load(it) ?: throw MemoryRequestFailure("图片不可用") }
                val parts = request.getJSONArray("messages")
                val user = parts.getJSONObject(1)
                val text = user.optJSONArray("content")?.getJSONObject(0)?.getString("text") ?: user.getString("content")
                if (text.length + parts.getJSONObject(0).getString("content").length > TidyEstimate.BATCH_CHARS)
                    throw MemoryRequestFailure("本批文本超过 ${TidyEstimate.BATCH_CHARS} 字符，无法完整提交")
                return ContactModelRequest(candidates, messages, known, request,
                    if (manual && track == LearningTrack.PROFILE) expiredFacts.take(5) else emptyList())
            }
            // Empty image_url values measure the actual escaped JSON overhead without charging pixels as text.
            val batch = candidates.fitting { candidate ->
                val messages = submitted(candidate)
                val tokens = messages.mapNotNull { it.image }
                tokens.size <= MAX_IMAGES && payload(candidate, messages) { "" }.toString().length <= MAX_CHARS &&
                    tokens.sumOf { load(it)?.length ?: return@fitting false } <= MAX_BATCH_IMAGE_CHARS
            }
            var messages = submitted(batch)
            // One row with many escaped characters can itself be oversized.
            while (payload(batch, messages) { "" }.toString().length > MAX_CHARS) {
                val longest = messages.maxOf { it.text.length }
                check(longest > 1) { "模型配置过长" }
                val limit = longest / 2
                messages = messages.map { if (it.text.length > limit) it.copy(text = it.text.take(limit), complete = false) else it }
            }
            val request = payload(batch, messages) { load(it) ?: throw MemoryRequestFailure("图片不可用") }
            return ContactModelRequest(batch, messages, known, request)
        }
    }
}
