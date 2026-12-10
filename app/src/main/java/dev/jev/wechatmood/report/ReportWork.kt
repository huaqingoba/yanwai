package dev.jev.wechatmood.report

import dev.jev.wechatmood.reply.ReplyHttpClient
import dev.jev.wechatmood.reply.ReplyMessage
import dev.jev.wechatmood.reply.ReplySettings
import dev.jev.wechatmood.usage.ChatKind
import dev.jev.wechatmood.usage.UsageScope
import dev.jev.wechatmood.voice.VoiceSource
import dev.jev.wechatmood.voice.VoiceState
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** Portable input. A voice carries only its existing transcript or an explicit unknown marker. */
internal data class ReportInput(val sample: ReportSample, val usage: UsageScope) {
    val contact get() = if (usage.key.isEmpty()) sample.talker else usage.label
    fun encode() = JSONObject().put("talker", sample.talker).put("range", sample.range.key)
        .put("requested", sample.range.requested).put("available", sample.available)
        .put("key", usage.key).put("label", usage.label).put("messages", ReportAnalyzer.evidence(sample.messages))

    companion object {
        fun decode(json: JSONObject): ReportInput {
            val talker = json.getString("talker")
            val range = ReportRange.restore(json.getString("range"), json.optInt("requested"))
            val rows = json.getJSONArray("messages")
            val messages = (0 until rows.length()).map { index ->
                val row = rows.getJSONObject(index)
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
            }
            val sample = ReportSample(talker, range, json.getInt("available"), messages)
            require(talker.isNotBlank() && range.actual(sample.available) == messages.size)
            val kind = if (talker.endsWith("@chatroom")) ChatKind.GROUP else ChatKind.PRIVATE
            return ReportInput(sample, UsageScope(kind, json.getString("key"), json.getString("label"), "关系分析报告"))
        }
    }
}

internal class ReportWork(val dir: File) {
    val input = File(dir, "input.json")
    val result = File(dir, "result.json")
    private fun part(index: Int) = File(dir, "batch-$index.json")

    fun completed(count: Int): Int {
        val total = batchCount(count)
        if (result.exists()) return total
        return (0 until total).firstOrNull { !part(it).exists() } ?: total
    }

    /** Each checkpoint is a validated model response. A saved final response only needs publication. */
    suspend fun generate(request: ReportInput, settings: ReplySettings, http: ReplyHttpClient,
        checkpoint: (File, String) -> Unit) {
        if (result.isFile) return
        val sample = request.sample
        val size = sample.messages.size
        val total = batchCount(size)
        val report = if (total == 1) ReportAnalyzer.analyze(sample, request.contact, settings, http) else {
            val findings = (0 until total).map { index ->
                currentCoroutineContext().ensureActive()
                val file = part(index)
                if (file.isFile) JSONObject(file.readText()) else {
                    // Distribute a short tail across batches so even 301 messages get two usable samples.
                    val start = (index.toLong() * size / total).toInt()
                    val end = ((index + 1L) * size / total).toInt()
                    val batch = sample.copy(messages = sample.messages.subList(start, end))
                    ReportAnalyzer.analyze(batch, request.contact, settings, http).findings.also {
                        currentCoroutineContext().ensureActive()
                        checkpoint(file, it.toString())
                    }
                }
            }
            ReportAnalyzer.summarize(sample, request.contact, settings, http, findings)
        }
        currentCoroutineContext().ensureActive()
        checkpoint(result, report.toJson().toString())
    }

    companion object {
        fun batchCount(size: Int) = if (size == 0) 1 else (size - 1) / 300 + 1

        fun write(file: File, text: String) {
            val draft = File.createTempFile("write-", ".tmp", file.parentFile)
            try {
                draft.outputStream().use { out ->
                    out.write(text.toByteArray(Charsets.UTF_8))
                    out.fd.sync()
                }
                Files.move(draft.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            } finally { draft.delete() }
        }
    }
}
