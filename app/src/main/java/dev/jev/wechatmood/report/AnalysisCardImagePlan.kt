package dev.jev.wechatmood.report

import dev.jev.wechatmood.core.CardDisplaySettings
import dev.jev.wechatmood.core.Mood
import dev.jev.wechatmood.hook.AnalysisCardContent
import kotlin.math.ceil
import kotlin.math.roundToInt

/** All content bounds and allocation decisions are independent of Android graphics. */
internal object AnalysisCardImagePlan {
    const val WIDTH = 1080
    const val MARGIN = 80
    const val MEDIA_WIDTH = WIDTH - MARGIN * 2
    const val MAX_HEIGHT = 18_000
    const val MAX_BITMAP_BYTES = 64L * 1024 * 1024
    const val MAX_MEDIA = 6
    const val MAX_CONTEXT = 12
    data class Section(val title: String, val text: String)
    data class Size(val width: Int, val height: Int)
    data class Attempt(val width: Int, val height: Int, val scale: Double) {
        val bytes: Long get() = width.toLong() * height * 4
    }
    data class Content(val title: String, val sections: List<Section>, val original: String?, val quote: String,
        val extraLines: List<String>, val extraNote: String, val context: List<ExportEntry>, val contextNote: String,
        val media: List<ExportMedia>, val scope: String, val supplement: String, val identity: List<String>)

    fun content(mood: Mood, origin: AnalysisExportContent?): Content {
        val bounded = origin?.let {
            if (it.kind == "chat" && it.talker.endsWith("@chatroom")) AnalysisExportOrigin.enrichIdentity(it) else it
        }?.bounded()
        val lines = AnalysisCardContent.lines(mood, CardDisplaySettings())
        val labels = listOf("意图解析：", "可能在意：", "情绪倾向：")
        val sections = labels.map { label ->
            val fallback = lines.firstOrNull { it.label == label }?.text?.removePrefix(label).orEmpty().ifBlank { "信息不足" }
            // Preserve multi-line answers as well as the fixed card model's legacy fallbacks.
            val aliases = if (label == "意图解析：") listOf(label, "意图：") else listOf(label)
            val raw = mood.detail.lines()
            val start = raw.indexOfFirst { row -> aliases.any(row.trimStart()::startsWith) }
            val text = if (start < 0) fallback else buildList {
                val first = raw[start].trimStart()
                add(first.removePrefix(aliases.first(first::startsWith)).trimStart())
                for (row in raw.drop(start + 1)) {
                    if ((labels + "意图：" + "语音转写：" + "仅供参考" + "分析失败：").any(row.trimStart()::startsWith)) break
                    add(row)
                }
            }.joinToString("\n").trim().ifBlank { fallback }
            Section(label.removeSuffix("："), ExportText.limit(text, 2000))
        }
        return Content(bounded?.title?.ifBlank { if (bounded.kind == "moments") "朋友圈分析" else "聊天分析" } ?: "分析卡",
            sections, bounded?.text?.let { ExportText.limit(it, 3000).ifBlank { "（无文字内容）" } },
            bounded?.let { buildList {
                it.quotedName.takeIf(String::isNotBlank)?.let { name -> add("引用对象：$name") }
                it.quotedText.takeIf(String::isNotBlank)?.let(::add)
                it.quotedType.takeIf(String::isNotBlank)?.let { type -> add("内容类型：$type") }
                it.quotedUnavailable.takeIf(String::isNotBlank)?.let { reason -> add("无法读取：$reason") }
            }.joinToString("\n").let { text -> ExportText.limit(text, 1200) } }.orEmpty(),
            bounded?.extraLines.orEmpty().take(20).map { ExportText.limit(it, 240) },
            bounded?.extraLines?.size?.takeIf { it > 20 }?.let { "另有 ${it - 20} 条附注未展示" }.orEmpty(),
            bounded?.context.orEmpty().take(MAX_CONTEXT),
            bounded?.context?.size?.takeIf { it > MAX_CONTEXT }?.let { "另有 ${it - MAX_CONTEXT} 条未展示" }.orEmpty(),
            bounded?.media.orEmpty(), bounded?.scope.orEmpty(), bounded?.supplement?.let { ExportText.limit(it, 600) }.orEmpty(),
            buildList {
                val group = bounded?.kind == "chat" &&
                    (bounded.talker.endsWith("@chatroom") || bounded.participants.isNotEmpty())
                if (group) {
                    val room = requireNotNull(bounded)
                    if (room.groupName.isNotBlank()) {
                        add("群聊：${room.groupName}")
                        if (room.talker.isNotBlank()) add("群聊 ID：${room.talker}")
                    } else if (room.talker.isNotBlank()) add("群聊：${room.talker}")
                }
                bounded?.speaker?.takeIf(String::isNotBlank)?.let { add("发言方：$it") }
                if (group) {
                    val members = requireNotNull(bounded).participants
                    if (members.isNotEmpty()) add("对象：成员（共 ${members.size} 人）")
                    members.take(5).forEach { member ->
                        val names = listOf(member.groupName, member.name).filter { it.isNotBlank() && it != member.id }
                        add("成员：" + names.joinToString(" · ").ifBlank { "群成员" })
                        // Keep IDs on their own line so long display names cannot crowd them out of the preview.
                        add("微信 ID：${member.id}")
                        member.alias.trim().takeIf(String::isNotBlank)?.let { add("微信号：$it") }
                    }
                    if (members.size > 5) add("等 ${members.size} 人")
                } else bounded?.talker?.takeIf(String::isNotBlank)?.let {
                    add("对象：$it")
                    bounded.alias.trim().takeIf(String::isNotBlank)?.let { alias -> add("微信号：$alias") }
                }
            })
    }

    fun fitMedia(srcW: Int, srcH: Int, maxW: Int = MEDIA_WIDTH, maxH: Int = 1200): Size {
        if (srcW <= 0 || srcH <= 0 || maxW <= 0 || maxH <= 0) return Size(0, 0)
        val scale = minOf(1.0, maxW.toDouble() / srcW, maxH.toDouble() / srcH)
        return Size((srcW * scale).roundToInt().coerceIn(1, maxW), (srcH * scale).roundToInt().coerceIn(1, maxH))
    }

    fun memoryBudget(maxHeap: Long, usedHeap: Long): Long = minOf(MAX_BITMAP_BYTES,
        maxHeap.coerceAtLeast(0) / 4, (maxHeap.coerceAtLeast(0) - usedHeap.coerceAtLeast(0)).coerceAtLeast(0) / 2)

    /** The complete measured page is scaled, never clipped to make an allocation fit. */
    fun attempts(estimatedHeight: Long, budgetBytes: Long): List<Attempt> {
        if (estimatedHeight <= 0) return emptyList()
        val budget = minOf(MAX_BITMAP_BYTES, budgetBytes.coerceAtLeast(0))
        return listOf(1.0, 0.75, 0.5).mapNotNull { scale ->
            val width = ceil(WIDTH * scale).toInt()
            val height = ceil(estimatedHeight * scale)
            if (!height.isFinite() || height < 1 || height > MAX_HEIGHT || width.toLong() * height > budget / 4) null
            else Attempt(width, height.toInt(), scale)
        }
    }
}
