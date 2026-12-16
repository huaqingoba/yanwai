package dev.jev.wechatmood.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import dev.jev.wechatmood.hook.AppDialog
import dev.jev.wechatmood.memory.FactReviewState
import dev.jev.wechatmood.memory.TidyDiffEntry
import dev.jev.wechatmood.memory.TidyResultPreview
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

internal data class TidyPreviewDecision(val write: Boolean, val acceptedPending: Set<String> = emptySet())

internal fun TidyDiffEntry.description(): String {
    fun summary(fact: dev.jev.wechatmood.memory.MemoryFact?, empty: String): String = fact?.let {
        it.text + if (pending || (before != null && after != null && before.support != after.support)) "（${it.support} 条消息支持）" else ""
    } ?: empty
    val change = "${summary(before, "（无）")} → ${summary(after, "（删除）")}".let { text ->
        val relation = after?.relation?.label
        val validity = after?.validity?.let { when (it) {
            dev.jev.wechatmood.memory.FactValidity.PREFERENCE -> "偏好 · 180天"
            dev.jev.wechatmood.memory.FactValidity.CURRENT -> "当前状态 · 60天"
            dev.jev.wechatmood.memory.FactValidity.PLAN -> "计划 · 30天"
            dev.jev.wechatmood.memory.FactValidity.AGREEMENT -> "约定 · 30天"
            dev.jev.wechatmood.memory.FactValidity.PERMANENT -> "长期"
            dev.jev.wechatmood.memory.FactValidity.DEFAULT -> "其他 · 90天"
        } }
        listOf(text, relation?.let { "关系：$it" }.orEmpty(), validity?.let { "有效期：$it" }.orEmpty(),
            splitTargets.takeIf { it.isNotEmpty() }?.let { "拆分为：${it.joinToString("；")}" }.orEmpty())
            .filter(String::isNotBlank).joinToString("\n")
    }
    val review = after?.lastReview?.takeIf { it != before?.lastReview } ?: return change
    val state = when (review.state) {
        FactReviewState.CONFIRMED -> "仍有效"
        FactReviewState.STALE -> "已变化"
        FactReviewState.ARCHIVED -> "已结束"
    }
    val sources = review.sources.joinToString("、") { it.id.toString() }.ifBlank { "无" }
    return "$change\n自动复核：$state · ${review.reason}\n依据消息：$sources · 批次 ${review.batchId}"
}

/** The same rounded native dialog is used in the settings app and in the existing tidy menu. */
internal suspend fun tidyPreviewDialog(activity: Activity, preview: TidyResultPreview,
    opened: (AlertDialog) -> Unit): TidyPreviewDecision? = suspendCancellableCoroutine { answer ->
    val style = AppDialog(activity)
    val theme = style.theme
    val content = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; style.spaceItems(this) }
    content.addView(theme.label(preview.summary, bold = true))
    if (preview.notice.isNotBlank()) content.addView(theme.label(preview.notice, 12f, theme.muted))
    if (preview.entries.any { it.pending }) content.addView(theme.label(
        "黄色条目是明确矛盾：勾选才采用新版本，否则保留旧版本。补充与状态更新会自动合并并保留历史。", 12f, theme.muted))
    if (preview.entries.isEmpty()) content.addView(theme.label("本次没有档案变化；确认后记录已完成整理的消息。", 12f, theme.muted))
    val selected = linkedSetOf<String>()
    for (entry in preview.entries) {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(theme.dp(12), theme.dp(10), theme.dp(12), theme.dp(10))
            background = theme.shape(if (entry.pending) Color.parseColor(if (theme.dark) "#493D18" else "#FFF4CE") else theme.card, 12)
        }
        val speaker = (entry.after ?: entry.before)?.speaker.orEmpty().takeIf { it.startsWith("群成员 · ") }
        val title = listOfNotNull(entry.topic, speaker).joinToString(" · ")
        if (entry.pending) {
            card.addView(CheckBox(activity).apply {
                text = "待确认 · 明确矛盾 · $title"; textSize = 14f
                val yellow = Color.parseColor(if (theme.dark) "#FFD76B" else "#886000")
                setTextColor(yellow); buttonTintList = ColorStateList.valueOf(yellow)
                minHeight = theme.dp(44)
                setOnCheckedChangeListener { _, checked -> if (checked) selected.add(entry.key) else selected.remove(entry.key) }
            })
        } else card.addView(theme.label(title, bold = true))
        card.addView(theme.label(entry.description()))
        content.addView(card)
    }
    val scroll = ScrollView(activity).apply {
        isFillViewport = true
        addView(content)
        layoutParams = LinearLayout.LayoutParams(-1, -2)
    }
    val dialog = style.builder().setTitle("整理结果预览").setView(scroll)
        .setPositiveButton("确认写入") { _, _ -> if (answer.isActive) answer.resume(TidyPreviewDecision(true, selected.toSet())) }
        .setNegativeButton("放弃") { _, _ -> if (answer.isActive) answer.resume(TidyPreviewDecision(false)) }
        .create()
    dialog.setOnDismissListener { if (answer.isActive) answer.resume(null) }
    answer.invokeOnCancellation { activity.runOnUiThread { dialog.dismiss() } }
    opened(dialog)
    dialog.show()
}
