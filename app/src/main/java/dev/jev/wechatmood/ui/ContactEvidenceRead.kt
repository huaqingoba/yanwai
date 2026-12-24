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
    val manualEntry = evidenceType == "用户手动录入"
    if (evidenceType.isNotBlank()) append("\n证据类型：").append(evidenceType)
    if (sourceLabels.isNotEmpty()) append("\n档案来源：").append(sourceLabels.distinct().joinToString("；"))
    if (supportCount > 0) append("\n出现情况：").append(if (supportCount == 1) "单次表达" else "多次提及")
        .append("（整理记录的支持数：").append(supportCount).append("；不代表概率或置信度）")
    if (reason.isNotBlank()) append("\n待确认原因：").append(reason)
    val sourceEvidence = sources.filter { it.id in evidenceIds }
    val datedTimes = sourceEvidence.map { it.time }.filter { it > 0 }.sorted()
    val dateCoverageIncomplete = datedTimes.size < evidenceIds.size ||
        (supportCount > 0 && supportCount > evidenceIds.size)
    if (datedTimes.isEmpty()) append("\n来源日期范围：缺失")
    else if (dateCoverageIncomplete) {
        append("\n已记录来源日期范围：").append(formatDate(datedTimes.first())).append(" → ")
            .append(formatDate(datedTimes.last())).append("（支持来源日期不完整）")
    } else append("\n首见 → 末见：").append(formatDate(datedTimes.first())).append(" → ").append(formatDate(datedTimes.last()))
    if (sources.isEmpty()) append(if (manualEntry) "\n聊天来源缺失（用户手动录入）" else "\n聊天原文及来源缺失")
    val format = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault())
    for (source in sources) {
        append("\n\n消息 ").append(source.id)
        append("\n说话人：").append(source.speaker.ifBlank { "未知" })
        append("\n时间：").append(if (source.time > 0) format.format(Instant.ofEpochMilli(source.time)) else "未知")
        if (source.text == null) append("\n原聊天记录不可读取")
        else {
            append(if (source.voice) "\n语音转写：\n" else "\n消息原文：\n").append(source.text)
            if (!source.complete) append("\n（原文未完整保存）")
        }
        if (source.quote.isNotBlank()) append("\n已保存的引用：\n").append(source.quote)
    }
}

private fun formatDate(time: Long): String = if (time <= 0) "未知日期" else
    DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(time))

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
