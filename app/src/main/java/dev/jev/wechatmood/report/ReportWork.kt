package dev.jev.wechatmood.report

import dev.jev.wechatmood.reply.ReplyHttpClient
import dev.jev.wechatmood.reply.ReplyMessage
import dev.jev.wechatmood.reply.ReplySettings
import dev.jev.wechatmood.memory.MemoryFact
import dev.jev.wechatmood.memory.objects
import dev.jev.wechatmood.usage.ChatKind
import dev.jev.wechatmood.usage.UsageScope
import dev.jev.wechatmood.voice.VoiceSource
import dev.jev.wechatmood.voice.VoiceState
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.Writer
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** Portable input. A voice carries only its existing transcript or an explicit unknown marker. */
internal data class ReportInput(val sample: ReportSample, val usage: UsageScope,
    val profileContext: List<MemoryFact> = emptyList()) {
    val contact get() = if (usage.key.isEmpty()) sample.talker else usage.label

    /** JSON Lines keeps the full-chat handoff and checkpoint from allocating a second copy of the whole conversation as JSON. */
    fun writeTo(writer: Writer) {
        val header = JSONObject().put("talker", sample.talker).put("range", sample.range.key)
            .put("requested", sample.range.requested).put("available", sample.available)
            .put("skipped", sample.range.actual(sample.available) - sample.messages.size)
            .put("local_statistics", sample.statistics?.toJson() ?: JSONObject.NULL)
            .put("historical_profile_context", org.json.JSONArray(profileContext.map { fact ->
                JSONObject().put("topic", fact.topic).put("text", fact.text).put("speaker", fact.speaker).put("time", fact.time)
            }))
            .put("key", usage.key).put("label", usage.label)
        writer.appendLine(FORMAT).appendLine(header.toString())
        sample.messages.forEach { writer.appendLine(ReportAnalyzer.evidence(it).toString()) }
    }

    companion object {
        private const val FORMAT = "{\"report_input\":3}"
        private const val LEGACY_FORMAT = "{\"report_input\":2}"

        fun readFrom(reader: BufferedReader): ReportInput {
            val first = requireNotNull(reader.readLine())
            if (first == FORMAT || first == LEGACY_FORMAT) {
                val header = JSONObject(requireNotNull(reader.readLine()))
                return decode(header, reader.lineSequence().map(::JSONObject),
                    includeProfileContext = first == FORMAT)
            }
            // Existing jobs and older hosts send a single JSON object with an embedded messages array.
            val json = JSONObject(first + reader.readText())
            val rows = json.getJSONArray("messages")
            return decode(json, (0 until rows.length()).asSequence().map(rows::getJSONObject))
        }

        private fun decode(json: JSONObject, rows: Sequence<JSONObject>, includeProfileContext: Boolean = true): ReportInput {
            val talker = json.getString("talker")
            val key = json.getString("range")
            val range = if (key == "page" || (key == "all" && !json.has("skipped"))) ReportRange.legacyPage
                else ReportRange.restore(key, json.optInt("requested"))
            val available = json.getInt("available")
            val skipped = json.optInt("skipped", 0)
            val selected = range.actual(available)
            require(talker.isNotBlank() && skipped in 0..selected)
            val messages = rows.map { row ->
                val id = row.getString("id").toLong()
                val time = if (row.isNull("time")) 0L else row.getLong("time")
                val speaker = row.getString("speaker")
                val kind = row.getString("kind")
                val voice = if (kind == "text") null else VoiceSource(talker, id, time, if (speaker == "我") 1 else 0)
                val text = if (row.isNull("text")) "" else row.getString("text")
                val state = when (kind) {
                    "text" -> VoiceState.NONE
                    "voice_transcript" -> VoiceState.READY
                    "voice_untranscribed" -> VoiceState.WAITING
                    else -> error("未知消息类型")
                }
                ReplyMessage(id, speaker, time, text, voice, state)
            }.toList()
            require(messages.size == selected - skipped)
            val statistics = json.optJSONObject("local_statistics")?.let(ReportStatistics::fromJson)
            require(statistics == null || statistics.total == selected && statistics.groupChat == talker.endsWith("@chatroom"))
            val sample = ReportSample(talker, range, available, messages, statistics)
            val profileContext = if (includeProfileContext) json.optJSONArray("historical_profile_context")
                ?.objects()?.map { fact -> MemoryFact(fact.getString("topic"), fact.getString("text"), "",
                    fact.optString("speaker", "对方"), 0L, fact.getLong("time")) }.orEmpty() else emptyList()
            val kind = if (talker.endsWith("@chatroom")) ChatKind.GROUP else ChatKind.PRIVATE
            return ReportInput(sample, UsageScope(kind, json.getString("key"), json.getString("label"), "关系分析报告"), profileContext)
        }
    }
}

internal class ReportWork(val dir: File) {
    val input = File(dir, "input.json").takeIf { it.isFile } ?: File(dir, "input.jsonl")
    val result = File(dir, "result.json")
    private fun part(index: Int) = File(dir, "batch-$index.json")

    fun completed(count: Int): Int {
        val total = batchCount(count)
        if (result.exists()) return total
        return (0 until total).firstOrNull { !part(it).exists() } ?: total
    }

    /** Each checkpoint is a validated model response. A saved final response only needs publication. */
    suspend fun generate(request: ReportInput, settings: ReplySettings, http: ReplyHttpClient,
        checkpoint: suspend (File, String) -> Unit) {
        if (result.isFile) return
        val sample = request.sample
        val size = sample.messages.size
        val total = batchCount(size)
        val report = if (total == 1) ReportAnalyzer.analyze(sample, request.contact, settings, http, request.profileContext) else {
            val findings = (0 until total).map { index ->
                currentCoroutineContext().ensureActive()
                val file = part(index)
                if (file.isFile) JSONObject(file.readText()) else {
                    // Distribute a short tail across batches so even 301 messages get two usable samples.
                    val start = (index.toLong() * size / total).toInt()
                    val end = ((index + 1L) * size / total).toInt()
                    val batch = sample.copy(messages = sample.messages.subList(start, end))
                    ReportAnalyzer.analyze(batch, request.contact, settings, http, request.profileContext).findings.also {
                        currentCoroutineContext().ensureActive()
                        checkpoint(file, it.toString())
                    }
                }
            }
            ReportAnalyzer.summarize(sample, request.contact, settings, http, findings, request.profileContext)
        }
        currentCoroutineContext().ensureActive()
        checkpoint(result, report.toJson().toString())
    }

    companion object {
        fun batchCount(size: Int) = if (size == 0) 1 else (size - 1) / 300 + 1

        fun write(file: File, text: String) = write(file) { it.write(text) }

        fun write(file: File, contents: (Writer) -> Unit) {
            val draft = File.createTempFile("write-", ".tmp", file.parentFile)
            try {
                draft.outputStream().use { out ->
                    val writer = out.bufferedWriter(Charsets.UTF_8)
                    contents(writer)
                    writer.flush()
                    out.fd.sync()
                }
                Files.move(draft.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            } finally { draft.delete() }
        }
    }
}
