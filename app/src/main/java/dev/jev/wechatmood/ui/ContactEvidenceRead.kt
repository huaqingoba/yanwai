package dev.jev.wechatmood.ui

import dev.jev.wechatmood.memory.MemoryMessage
import dev.jev.wechatmood.memory.ProfileFactEvidence
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal fun ProfileFactEvidence.description(): String = buildString {
    append(topic)
    if (reason.isNotBlank()) append("\n待确认原因：").append(reason)
    if (sources.isEmpty()) append("\n原文未保存")
    val format = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault())
    for (source in sources) {
        append("\n\n消息 ").append(source.id)
        append("\n说话人：").append(source.speaker.ifBlank { "未知" })
        append("\n时间：").append(if (source.time > 0) format.format(Instant.ofEpochMilli(source.time)) else "未知")
        if (source.text == null) append("\n原文未保存")
        else {
            append(if (source.voice) "\n语音转写：\n" else "\n消息原文：\n").append(source.text)
            if (!source.complete) append("\n（原文未完整保存）")
        }
        if (source.quote.isNotBlank()) append("\n已保存的引用：\n").append(source.quote)
    }
}

internal suspend fun ProfileFactEvidence.loadOriginals(read: suspend (Long) -> MemoryMessage?,
    update: (ProfileFactEvidence) -> Unit = {}): ProfileFactEvidence {
    var result = this
    update(result)
    for ((index, source) in sources.withIndex()) {
        if (source.text != null && source.complete) continue
        val message = try { withTimeoutOrNull(4_000) { read(source.id) } }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
        if (message != null) {
            result = result.copy(sources = result.sources.toMutableList().apply { set(index, source.withOriginal(message)) })
            update(result)
        }
    }
    return result
}

/** Updates only the evidence popup; the editor's inputs and save callbacks are never involved. */
internal fun CoroutineScope.readContactEvidence(load: suspend () -> ProfileFactEvidence,
    read: suspend (Long) -> MemoryMessage?, current: () -> Boolean,
    show: (String) -> Unit, failed: (String) -> Unit) = launch {
    try {
        val evidence = load()
        ensureActive()
        if (!current()) return@launch
        evidence.loadOriginals(read) {
            ensureActive()
            if (current()) show(it.description())
        }
    } catch (e: CancellationException) { throw e }
    catch (e: Exception) { if (current()) failed("依据读取失败：${e.message ?: "设置服务暂时不可用"}") }
}
