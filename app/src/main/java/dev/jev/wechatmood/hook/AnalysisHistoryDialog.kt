package dev.jev.wechatmood.hook

import android.app.Activity
import android.app.AlertDialog
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import dev.jev.wechatmood.report.AnalysisCardExport
import dev.jev.wechatmood.report.AnalysisExportContent
import dev.jev.wechatmood.core.CardDisplaySettings
import dev.jev.wechatmood.core.CardPalette
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.core.MoodLog
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal enum class AnalysisHistoryKind(val title: String, val target: String) {
    CHAT("聊天分析历史", "这条消息"), MOMENTS("朋友圈分析历史", "这条朋友圈"),
}

/** Shared list, full card and destructive confirmations. Every window uses AppDialog's host backdrop. */
internal class AnalysisHistoryDialog(
    private val activity: Activity,
    private val history: AnalysisHistoryStore,
    private val key: String,
    private val kind: AnalysisHistoryKind,
    private val isCurrent: () -> Boolean = { true },
) {
    private fun safely(action: () -> Unit) {
        runCatching {
            if (!activity.isFinishing && !activity.isDestroyed && isCurrent()) action()
        }.onFailure { MoodLog.e("ANALYSIS_HISTORY_DIALOG_FAILED 无法操作分析历史", it) }
    }

    fun show(): Unit = safely {
        val records = history.load(key)
        if (records.isEmpty()) {
            toast("${kind.target}还没有分析历史")
            return@safely
        }
        val style = AppDialog(activity)
        val theme = style.theme
        val content = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        lateinit var dialog: AlertDialog
        records.forEachIndexed { index, record ->
            val time = time(record)
            val item = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(theme.dp(10), theme.dp(8), theme.dp(10), theme.dp(6))
                background = theme.shape(theme.withAlpha(theme.card, 0.5f), 12,
                    theme.withAlpha(theme.border, 0.5f))
            }
            item.addView(theme.label("${index + 1}. $time · ${record.scope}", 12f, theme.accent, bold = true))
            item.addView(theme.label(record.result.lineSequence().drop(1).take(4)
                .joinToString("\n").take(320), 12f, theme.ink).apply {
                maxLines = 4
                ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = theme.dp(5) })
            val actions = LinearLayout(activity).apply { gravity = Gravity.END }
            actions.addView(theme.action("查看", quiet = true) { showHistoryRecord(record) }.apply {
                textSize = 12f
                contentDescription = "查看 $time 的${kind.title}记录"
            }, LinearLayout.LayoutParams(-2, theme.dp(44)))
            actions.addView(theme.action("删除", quiet = true) {
                safely {
                    if (history.deleteEntry(key, record.id)) {
                        dialog.dismiss()
                        show()
                    } else toast("删除失败，请重试")
                }
            }.apply {
                textSize = 12f
                setTextColor(theme.error)
                contentDescription = "删除 $time 的${kind.title}记录"
            }, LinearLayout.LayoutParams(-2, theme.dp(44)).apply { marginStart = theme.dp(6) })
            item.addView(actions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = theme.dp(2) })
            content.addView(item, LinearLayout.LayoutParams(-1, -2).apply {
                if (index > 0) topMargin = theme.dp(8)
            })
        }
        dialog = AppDialog.builder(activity, destructive = true)
            .setTitle("${kind.title} · 最近 ${records.size} 次")
            .setView(scroll(content)).setNegativeButton("关闭", null)
            .setPositiveButton("清空全部历史", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                dialog.dismiss()
                confirmClearAllHistory()
            }
        }
        dialog.show()
    }

    private fun showHistoryRecord(record: MomentsAnalysisHistoryStore.Record) = safely {
        val theme = ReplyTheme(activity)
        val mood = record.asMood()
        val display = ModulePrefs.analysisSettings()?.cardDisplay ?: CardDisplaySettings()
        val imageStatus = record.result.lineSequence().drop(1).firstOrNull {
            it.startsWith("已读") || it.startsWith("图片未能读取") || it.startsWith("部分配图未能读取") ||
                it.startsWith("模型不支持图片") || it.startsWith("图片分析已关闭")
        }.orEmpty()
        val card = FrostedAnalysisView(activity, momentsSurface = kind == AnalysisHistoryKind.MOMENTS).apply {
            textSize = 13f
            setPadding(theme.dp(12), theme.dp(7), theme.dp(12), theme.dp(7))
            gravity = Gravity.TOP or Gravity.START
            setLineSpacing(theme.dp(1).toFloat(), 1f)
            setTextIsSelectable(true)
            updatePalette(ModulePrefs.analysisSettings()?.cardPalette ?: CardPalette.DEFAULT)
            render(if (kind == AnalysisHistoryKind.CHAT) AnalysisCardText.content(mood, display)
                else MomentsAnalysisPresentation.content(mood, display, expanded = true, imageStatus),
                AnalysisCardMotion.Change.DIRECT)
        }
        val dialog = AppDialog.builder(activity).setTitle("${time(record)} · ${record.scope}")
            .setView(scroll(card)).setNegativeButton("关闭", null)
            .setNeutralButton("生成 HTML", null).setPositiveButton("导出图片", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { safely {
                val content = AnalysisExportContent.fromJson(record.origin)
                AnalysisCardExport.generateHtml(activity, mood, content)
            } }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { safely {
                val content = AnalysisExportContent.fromJson(record.origin)
                AnalysisCardExport.exportImage(activity, mood, content)
            } }
        }
        // Export resolves private media on its IO worker, keeping this dialog open for repeated saves.
        dialog.show()
    }

    fun confirmClearPostHistory() = safely {
        AppDialog.builder(activity, destructive = true).setTitle("清空${kind.target}的历史？")
            .setMessage("仅删除${kind.target}保存在本机的分析结果。")
            .setNegativeButton("取消", null).setPositiveButton("清空") { _, _ -> safely {
                if (history.deletePost(key) || history.load(key).isEmpty()) toast("已清空本条历史")
                else toast("清空失败，请重试")
            } }.show()
    }

    fun confirmClearAllHistory() = safely {
        AppDialog.builder(activity, destructive = true).setTitle("清空全部${kind.title}？")
            .setMessage("将删除本机保存的所有${kind.title}记录。")
            .setNegativeButton("取消", null).setPositiveButton("全部清空") { _, _ -> safely {
                if (history.clearAll()) toast("已清空全部${kind.title}") else toast("清空失败，请重试")
            } }.show()
    }

    private fun scroll(child: View): ScrollView = object : ScrollView(activity) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val maximum = (resources.displayMetrics.heightPixels * 0.55f).toInt()
            val parentMaximum = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) maximum
                else minOf(maximum, MeasureSpec.getSize(heightMeasureSpec))
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(parentMaximum, MeasureSpec.AT_MOST))
        }
    }.apply { isFillViewport = false; addView(child) }

    private fun time(record: MomentsAnalysisHistoryStore.Record) =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(record.createdAt))
    private fun toast(value: String) = Toast.makeText(activity, value, Toast.LENGTH_SHORT).show()
}
