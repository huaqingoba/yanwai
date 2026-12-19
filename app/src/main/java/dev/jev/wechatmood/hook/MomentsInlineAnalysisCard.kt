package dev.jev.wechatmood.hook

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.view.Gravity
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.view.animation.ScaleAnimation
import android.graphics.Rect
import android.widget.*
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import dev.jev.wechatmood.analysis.AnalysisRouter
import dev.jev.wechatmood.usage.UsageScope
import dev.jev.wechatmood.core.*
import dev.jev.wechatmood.reply.*
import dev.jev.wechatmood.memory.HostMemory
import dev.jev.wechatmood.memory.HostVoiceStyle
import dev.jev.wechatmood.glass.LiquidGlass
import dev.jev.wechatmood.glass.LiquidGlassDrawable
import kotlinx.coroutines.*
import org.luckypray.dexkit.DexKitBridge
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.WeakHashMap

internal class MomentsInlineAnalysisCard(
    activity: Activity,
    private val target: MomentsMenu.BoundTarget,
    private val sourceText: TextView?,
) {
    val postId: String get() = target.post.snsId
    private val theme = ReplyTheme(activity)
    private val hostActivity = activity
    private val preferences = activity.getSharedPreferences(ModulePrefs.FILE_NAME, Context.MODE_PRIVATE)
    private val historyPreferences = activity.getSharedPreferences("yanwai_moments_analysis_history", Context.MODE_PRIVATE)
    private val history = MomentsAnalysisHistoryStore(
        read = { historyPreferences.getString("records_v1", null) },
        write = { historyPreferences.edit().putString("records_v1", it).commit() })
    private var expanded = false
    private var imageReadStatus = ""
    val root = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, theme.dp(4), 0, theme.dp(2))
        tag = this@MomentsInlineAnalysisCard
    }
    private val result = FrostedAnalysisView(activity, momentsSurface = true).apply {
        textSize = 13f
        setPadding(theme.dp(12), theme.dp(7), theme.dp(12), theme.dp(7))
        gravity = Gravity.TOP or Gravity.START
        setLineSpacing(theme.dp(1).toFloat(), 1f)
        setTextIsSelectable(true)
        setOnClickListener {
            if (failureVisible) requestAnalysis?.invoke() else toggleExpanded()
        }
        setOnLongClickListener {
            MessageMenu.showCardMenu(this,
                reanalyze = { requestAnalysis?.invoke() },
                close = { remove("closeMenu") },
                copyResult = lastMood?.takeUnless { it.intentFailed }?.let { mood ->
                    val text = MomentsAnalysisPresentation.shareText(mood, scope.label(target.images.size), imageReadStatus)
                    val action: () -> Unit = { this@MomentsInlineAnalysisCard.copyResult(text) }
                    action
                },
                shareResult = lastMood?.takeUnless { it.intentFailed }?.let { mood ->
                    val text = MomentsAnalysisPresentation.shareText(mood, scope.label(target.images.size), imageReadStatus)
                    val action: () -> Unit = { this@MomentsInlineAnalysisCard.shareResult(text) }
                    action
                },
                history = history.load(postId).takeIf { it.isNotEmpty() }?.let { { showHistory() } },
                clearPostHistory = history.load(postId).takeIf { it.isNotEmpty() }?.let { { confirmClearPostHistory() } },
                clearAllHistory = history.postCount().takeIf { it > 0 }?.let { { confirmClearAllHistory() } })
        }
    }
    private val expandButton = theme.action("展开全文", quiet = true) { toggleExpanded() }.apply {
        textSize = 11.5f; minHeight = theme.dp(32); gravity = Gravity.END or Gravity.CENTER_VERTICAL
        contentDescription = "展开朋友圈分析全文"
    }
    private val imageRetryButton = theme.action("图片读取失败 · 重试", quiet = true) {
        requestAnalysis?.invoke()
    }.apply {
        textSize = 11.5f; minHeight = theme.dp(32); gravity = Gravity.START or Gravity.CENTER_VERTICAL
        visibility = View.GONE
        contentDescription = "图片读取失败，点击重新读取并分析"
    }
    private val scopePicker = theme.action("仅文字", quiet = true, onClick = {}).apply {
        textSize = 12f; minHeight = theme.dp(34); gravity = Gravity.START or Gravity.CENTER_VERTICAL
        maxWidth = theme.dp(220); ellipsize = android.text.TextUtils.TruncateAt.END
        setAutoSizeTextTypeUniformWithConfiguration(10, 12, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
    }
    private val sourceParent = sourceText?.parent
    private var alignmentParent: ViewGroup? = null
    private var alignmentColumn: View? = null
    private var alignmentPosted = false
    private var lastAlignmentLog: String? = null
    private val alignmentListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        scheduleInlineAlignment()
    }
    private val analysisScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var generation = 0L
    private var analysisJob: Job? = null
    private var removed = false
    private var lastMood: Mood? = null
    private var diagnosticMood: Mood? = null
    private var failureVisible = false
    private var profileBound = false
    var scope: MomentsAnalysisScope = MomentsAnalysisScope.DEFAULT
        private set
    var requestAnalysis: (() -> Unit)? = null
    private val sourceWatcher = object : android.text.TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(s: android.text.Editable?) {
            if (s?.toString()?.trim()?.contains(target.post.text) != true) root.post { if (!isCurrent()) remove("recycled") }
        }
    }

    init {
        result.onContentApplied = { content, spanCount, width ->
            diagnosticMood?.let { mood ->
                val summary = mood.distribution.joinToString(",") { "${it.label}:${it.percent}%" }
                val state = if (content.loading) "loading" else if (expanded) "expanded" else "summary"
                MoodLog.i("MOMENTS_INLINE_RENDER snsId=$postId state=$state emotionsCount=${content.emotions.size} " +
                    "distribution=$summary emotionSpanCount=$spanCount availableWidth=$width")
                if (!content.loading && !mood.intentFailed)
                    MoodLog.i("MOMENTS_INLINE_RESULT_READY snsId=$postId emotionsCount=${content.emotions.size} " +
                        "distribution=$summary emotionSpanCount=$spanCount availableWidth=$width")
            }
        }
        sourceText?.addTextChangedListener(sourceWatcher)
        val heading = LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(theme.label("朋友圈 · ${target.post.author}", 13f, theme.ink, bold = true), LinearLayout.LayoutParams(0, -2, 1f))
            addView(scopePicker, LinearLayout.LayoutParams(-2, theme.dp(34)))
        }
        root.addView(heading, LinearLayout.LayoutParams(-1, -2))
        root.addView(result, LinearLayout.LayoutParams(-1, -2))
        val cardActions = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(imageRetryButton, LinearLayout.LayoutParams(0, theme.dp(32), 1f))
            addView(expandButton, LinearLayout.LayoutParams(-2, theme.dp(32)))
        }
        root.addView(cardActions, LinearLayout.LayoutParams(-1, -2))
        scopePicker.setOnClickListener { chooseScope(activity) }
        scopePicker.text = scopeLabel()
        scopePicker.contentDescription = "分析范围：${scopeLabel()}，点击更改"
    }

    fun begin(): Long {
        analysisJob?.cancel(); analysisJob = null; generation++
        lastMood = null; failureVisible = false
        diagnosticMood = Mood("不明确", 0.0, 0, "", "")
        expanded = false
        imageReadStatus = ""
        imageRetryButton.visibility = View.GONE
        updateExpandButton()
        result.updateOpacity(ModulePrefs.analysisSettings()?.cardOpacity ?: CardOpacity.DEFAULT,
            ModulePrefs.analysisSettings()?.cardPalette ?: CardPalette.DEFAULT)
        result.render(AnalysisCardText.content(Mood("不明确", 0.0, 0, "", ""),
            ModulePrefs.analysisSettings()?.cardDisplay ?: CardDisplaySettings(), loading = true), AnalysisCardMotion.Change.ENTER)
        scopePicker.text = scopeLabel()
        return generation
    }
    fun track(token: Long, job: Job) { if (token != generation || !isCurrent()) job.cancel() else analysisJob = job }
    fun update(token: Long, value: String): Boolean {
        if (token != generation) { MoodLog.i("MOMENTS_INLINE_RESULT_IGNORED snsId=$postId reason=superseded"); return false }
        if (!isCurrent()) { MoodLog.i("MOMENTS_INLINE_RESULT_IGNORED snsId=$postId reason=removedOrRecycled"); remove("recycled"); return false }
        analysisJob = null; failureVisible = true
        val current = lastMood ?: Mood("不明确", 0.0, 0, "", "")
        val failed = current.copy(detail = "分析失败：${value.substringAfter('：', value)}\n点击此卡重试", intentFailed = true)
        lastMood = failed
        renderMood(failed, AnalysisCardMotion.Change.CONTENT)
        return true
    }
    fun updateMood(token: Long, mood: Mood): Boolean {
        if (token != generation || !isCurrent()) return false
        lastMood = mood
        failureVisible = mood.intentFailed || mood.detail.contains("分析失败")
        renderMood(mood, AnalysisCardMotion.Change.CONTENT)
        scopePicker.text = scopeLabel()
        scopePicker.contentDescription = "分析范围：${scopeLabel()}，点击更改"
        if (!failureVisible) {
            val text = MomentsAnalysisPresentation.shareText(mood, scope.label(target.images.size), imageReadStatus)
            history.save(postId, text, scope.label(target.images.size), System.currentTimeMillis(), mood)
            maybeShowFirstCardTip()
        }
        return true
    }
    private fun renderMood(mood: Mood, change: AnalysisCardMotion.Change) {
        diagnosticMood = mood
        result.updateOpacity(ModulePrefs.analysisSettings()?.cardOpacity ?: CardOpacity.DEFAULT,
            ModulePrefs.analysisSettings()?.cardPalette ?: CardPalette.DEFAULT)
        result.render(MomentsAnalysisPresentation.content(mood,
            ModulePrefs.analysisSettings()?.cardDisplay ?: CardDisplaySettings(), expanded, imageReadStatus), change)
        val emotionDescription = mood.distribution.joinToString("，") { "${it.label} ${it.percent}%" }
        result.contentDescription = "朋友圈分析卡，情绪：$emotionDescription。范围：${scope.label(target.images.size)}。$imageReadStatus。" +
            if (expanded) "已展开全文，点按收起；长按打开操作菜单。" else "摘要，点按展开全文；长按打开操作菜单。"
        imageRetryButton.visibility = if (imageReadStatus.contains("读取失败")) View.VISIBLE else View.GONE
        updateExpandButton()
    }

    private fun toggleExpanded() {
        if (lastMood == null || failureVisible) {
            if (failureVisible) requestAnalysis?.invoke()
            return
        }
        expanded = !expanded
        lastMood?.let { renderMood(it, AnalysisCardMotion.Change.CONTENT) }
    }
    private fun updateExpandButton() {
        expandButton.text = if (expanded) "收起全文" else "展开全文"
        expandButton.contentDescription = if (expanded) "收起朋友圈分析全文" else "展开朋友圈分析全文"
    }
    private fun maybeShowFirstCardTip() {
        val shown = runCatching { preferences.getBoolean(FIRST_CARD_TIP_KEY, false) }.getOrDefault(true)
        if (MomentsFirstCardTip.claim(shown) { preferences.edit().putBoolean(FIRST_CARD_TIP_KEY, true).commit() }) {
            Toast.makeText(hostActivity, "点按展开全文 · 长按可复制、分享或关闭", Toast.LENGTH_SHORT).show()
        }
    }
    fun setProfileBound(value: Boolean) { profileBound = value; scopePicker.text = scopeLabel() }
    private fun scopeLabel() = buildString {
        append(scope.label(target.images.size))
        if (target.images.isNotEmpty()) append(" · 已选${scope.selectedIndices(target.images.size).size}图")
        if (profileBound) append(" · 已结合联系人档案")
    }

    private fun chooseScope(activity: Activity) {
        val images = target.images.take(MAX_MOMENTS_IMAGES)
        var draft = scope
        val dialogStyle = AppDialog(activity)
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dialogStyle.theme.dp(4))
        }
        val description = dialogStyle.theme.label("选择正文和配图范围；可先点快捷范围，再逐张微调。", 12f, dialogStyle.theme.muted)
        content.addView(description, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dialogStyle.theme.dp(8) })
        val textToggle = android.widget.Switch(activity).apply {
            text = "包含正文和可见评论"
            textSize = 13f
            setTextColor(dialogStyle.theme.ink)
            isChecked = draft.text
        }
        content.addView(textToggle, LinearLayout.LayoutParams(-1, dialogStyle.theme.dp(48)))

        val selected = { draft.selectedIndices(images.size).toMutableSet() }
        val tiles = mutableListOf<Triple<android.widget.ImageView, TextView, Bitmap?>>()
        val tileViews = mutableListOf<FrameLayout>()
        val quickChips = mutableListOf<TextView>()
        val updateSelection = {
            tiles.forEachIndexed { index, (image, check, _) ->
                val checked = index in draft.selectedIndices(images.size)
                check.visibility = if (checked) View.VISIBLE else View.GONE
                image.contentDescription = "图片 ${index + 1}${if (checked) "，已选择" else "，未选择"}"
                tileViews[index].contentDescription = image.contentDescription
            }
            textToggle.setOnCheckedChangeListener(null)
            textToggle.isChecked = draft.text
            textToggle.setOnCheckedChangeListener { _, checked -> draft = draft.copy(text = checked) }
            if (quickChips.size == 3) {
                val picked = draft.selectedIndices(images.size)
                val states = listOf(draft.text && picked.size == images.size,
                    draft.text && picked.isEmpty(), !draft.text)
                quickChips.forEachIndexed { index, button ->
                    button.isSelected = states[index]
                    button.setTextColor(if (states[index]) dialogStyle.theme.accent else dialogStyle.theme.muted)
                    button.background = dialogStyle.theme.shape(
                        if (states[index]) dialogStyle.theme.soft else dialogStyle.theme.card, 18,
                        if (states[index]) dialogStyle.theme.accent else dialogStyle.theme.border)
                }
            }
        }
        fun chip(label: String, onClick: () -> Unit) = TextView(activity).apply {
            text = label; textSize = 12f; gravity = Gravity.CENTER; includeFontPadding = false
            setTextColor(dialogStyle.theme.accent); minHeight = dialogStyle.theme.dp(38)
            setPadding(dialogStyle.theme.dp(6), dialogStyle.theme.dp(4), dialogStyle.theme.dp(6), dialogStyle.theme.dp(4))
            background = dialogStyle.theme.shape(dialogStyle.theme.soft, 18, dialogStyle.theme.border)
            isClickable = true; isFocusable = true; setOnClickListener { onClick(); updateSelection() }
        }
        if (images.isNotEmpty()) {
            content.addView(dialogStyle.theme.label("快捷范围", 12f, dialogStyle.theme.muted, bold = true),
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = dialogStyle.theme.dp(4); bottomMargin = dialogStyle.theme.dp(4) })
            val quick = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            val allChip = chip("全部", { draft = MomentsAnalysisScope(text = true) }).apply {
                contentDescription = "全部（正文和所有 ${images.size} 张配图）"
            }
            val textChip = chip("仅文字", { draft = MomentsAnalysisScope(text = true, imageIndices = emptySet()) }).apply {
                contentDescription = "仅文字（正文和可见评论）"
            }
            val imagesChip = chip("仅图片", {
                    val current = selected().ifEmpty { images.indices.toSet() }
                    draft = MomentsAnalysisScope(text = false, imageIndices = current)
                }).apply { contentDescription = "仅图片（当前已选配图）" }
            quickChips += listOf(allChip, textChip, imagesChip)
            quickChips.forEachIndexed { index, button ->
                quick.addView(button, LinearLayout.LayoutParams(0, -2, 1f).apply {
                    if (index > 0) marginStart = dialogStyle.theme.dp(5)
                })
            }
            content.addView(quick, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dialogStyle.theme.dp(8) })
            content.addView(dialogStyle.theme.label("配图 · ${images.size} 张（最多 9 张）", 12f, dialogStyle.theme.muted, bold = true),
                LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dialogStyle.theme.dp(5) })

            class SquareTile(context: android.content.Context) : FrameLayout(context) {
                override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                    val measuredWidth = View.MeasureSpec.getSize(widthMeasureSpec)
                    val measuredHeight = View.MeasureSpec.getSize(heightMeasureSpec)
                    val side = (measuredWidth.takeIf { it > 0 } ?: measuredHeight)
                        .coerceAtLeast(dialogStyle.theme.dp(60))
                    val exact = View.MeasureSpec.makeMeasureSpec(side, View.MeasureSpec.EXACTLY)
                    super.onMeasure(exact, exact)
                    setMeasuredDimension(side, side)
                }
            }
            val grid = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            images.indices.chunked(3).forEachIndexed { rowIndex, rowImages ->
                val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; isBaselineAligned = false }
                rowImages.forEachIndexed { columnIndex, imageIndex ->
                    val source = images[imageIndex]
                    val bitmap = MediaImage.thumbnail(source, dialogStyle.theme.dp(108))
                    val tile = SquareTile(activity).apply {
                        clipToOutline = true
                        background = dialogStyle.theme.shape(dialogStyle.theme.card, 10, dialogStyle.theme.border)
                        isClickable = true; isFocusable = true
                    }
                    val preview = android.widget.ImageView(activity).apply {
                        scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                        if (bitmap != null) setImageBitmap(bitmap)
                        else setImageBitmap(MediaImage.drawableOf(source))
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }
                    tile.addView(preview, FrameLayout.LayoutParams(-1, -1))
                    val check = TextView(activity).apply {
                        text = "✓"; textSize = 14f; gravity = Gravity.CENTER; setTextColor(dialogStyle.theme.onAccent)
                        background = dialogStyle.theme.shape(dialogStyle.theme.accent, 20)
                        visibility = View.GONE
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }
                    tile.addView(check, FrameLayout.LayoutParams(dialogStyle.theme.dp(24), dialogStyle.theme.dp(24), Gravity.TOP or Gravity.END)
                        .apply { topMargin = dialogStyle.theme.dp(5); marginEnd = dialogStyle.theme.dp(5) })
                    tile.contentDescription = "图片 ${imageIndex + 1}"
                    tileViews += tile
                    tile.setOnClickListener {
                        val next = selected()
                        if (imageIndex in next) next.remove(imageIndex) else next.add(imageIndex)
                        draft = draft.copy(imageIndices = next)
                        updateSelection()
                    }
                    tiles += Triple(preview, check, bitmap)
                    row.addView(tile, LinearLayout.LayoutParams(0, -2, 1f).apply {
                        val side = dialogStyle.theme.dp(3)
                        setMargins(if (columnIndex == 0) 0 else side, 0,
                            if (columnIndex == rowImages.lastIndex) 0 else side, side)
                    })
                }
                repeat(3 - rowImages.size) { row.addView(Space(activity), LinearLayout.LayoutParams(0, 1, 1f)) }
                grid.addView(row, LinearLayout.LayoutParams(-1, -2).apply {
                    if (rowIndex > 0) topMargin = dialogStyle.theme.dp(3)
                })
            }
            content.addView(grid, LinearLayout.LayoutParams(-1, -2))
        } else {
            content.addView(chip("仅文字", { draft = MomentsAnalysisScope(text = true, imageIndices = emptySet()) }),
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = dialogStyle.theme.dp(8) })
        }

        val maxDialogHeight = (activity.resources.displayMetrics.heightPixels * 0.58f).toInt()
            .coerceAtLeast(dialogStyle.theme.dp(220))
        val scroll = object : ScrollView(activity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val limit = minOf(View.MeasureSpec.getSize(heightMeasureSpec).takeIf { it > 0 } ?: maxDialogHeight,
                    maxDialogHeight)
                super.onMeasure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec(limit, View.MeasureSpec.AT_MOST))
            }
        }.apply { isFillViewport = false; addView(content) }
        val dialog = AppDialog.builder(activity).setTitle("分析范围")
            .setView(scroll)
            .setNegativeButton("取消", null)
            .setPositiveButton("开始分析", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val chosen = draft.selectedIndices(images.size)
                if (!draft.text && chosen.isEmpty()) {
                    Toast.makeText(activity, "请至少选择正文或一张图片", Toast.LENGTH_SHORT).show()
                } else {
                    scope = draft
                    scopePicker.text = scopeLabel()
                    dialog.dismiss()
                    requestAnalysis?.invoke()
                }
            }
        }
        dialog.setOnDismissListener {
            tiles.forEach { (_, _, bitmap) -> if (bitmap?.isRecycled == false) bitmap.recycle() }
        }
        dialog.show()
        updateSelection()
    }
    fun isCurrent(): Boolean = !removed && root.tag === this && root.parent != null &&
        (sourceText == null || (sourceText.parent === sourceParent && sourceText.text?.toString()?.trim()?.contains(target.post.text) == true))
    fun remove(reason: String) {
        if (removed) return
        removed = true; generation++; analysisJob?.cancel(); analysisJob = null; analysisScope.cancel()
        sourceText?.removeTextChangedListener(sourceWatcher); root.tag = null
        removeInlineAlignmentListeners()
        (root.parent as? ViewGroup)?.removeView(root)
        MoodLog.i("MOMENTS_INLINE_REMOVED snsId=$postId reason=$reason")
    }

    private fun copyResult(text: String) {
        runCatching {
            (hostActivity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                .setPrimaryClip(ClipData.newPlainText("朋友圈分析结果", text))
            Toast.makeText(hostActivity, "已复制朋友圈分析结果", Toast.LENGTH_SHORT).show()
        }.onFailure { MoodLog.w("MOMENTS_ANALYSIS_COPY_FAILED ${it.javaClass.simpleName}") }
    }

    private fun shareResult(text: String) {
        runCatching {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
            }
            hostActivity.startActivity(Intent.createChooser(send, "分享朋友圈分析结果"))
        }.onFailure {
            MoodLog.w("MOMENTS_ANALYSIS_SHARE_FAILED ${it.javaClass.simpleName}")
            Toast.makeText(hostActivity, "暂时无法打开系统分享面板", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showHistory() {
        val records = history.load(postId)
        if (records.isEmpty()) {
            Toast.makeText(hostActivity, "这条朋友圈还没有分析历史", Toast.LENGTH_SHORT).show()
            return
        }
        val content = LinearLayout(hostActivity).apply { orientation = LinearLayout.VERTICAL }
        val dialogStyle = AppDialog(hostActivity)
        lateinit var historyDialog: android.app.AlertDialog
        records.forEachIndexed { index, record ->
            val item = LinearLayout(hostActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dialogStyle.theme.dp(9), dialogStyle.theme.dp(7),
                    dialogStyle.theme.dp(9), dialogStyle.theme.dp(7))
                background = dialogStyle.theme.shape(dialogStyle.theme.card, 12, dialogStyle.theme.border)
            }
            val time = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault())
                .format(java.util.Date(record.createdAt))
            item.addView(dialogStyle.theme.label("${index + 1}. $time · ${record.scope}", 12f,
                dialogStyle.theme.accent, bold = true))
            item.addView(dialogStyle.theme.label(record.result.lineSequence().drop(1).take(3)
                .joinToString("\n").take(240), 12f, dialogStyle.theme.muted).apply {
                maxLines = 4; ellipsize = android.text.TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dialogStyle.theme.dp(4) })
            val actions = LinearLayout(hostActivity).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END
            }
            val viewButton = dialogStyle.theme.action("查看", quiet = true) { }
            viewButton.textSize = 12f; viewButton.minHeight = dialogStyle.theme.dp(34)
            viewButton.setOnClickListener { showHistoryRecord(record) }
            val deleteButton = dialogStyle.theme.action("删除", quiet = true) { }
            deleteButton.textSize = 12f; deleteButton.minHeight = dialogStyle.theme.dp(34)
            deleteButton.setTextColor(dialogStyle.theme.error)
            deleteButton.contentDescription = "删除 $time 的这条朋友圈分析记录"
            deleteButton.setOnClickListener {
                history.deleteEntry(postId, record.id)
                historyDialog.dismiss()
                showHistory()
            }
            actions.addView(viewButton, LinearLayout.LayoutParams(-2, -2))
            actions.addView(deleteButton, LinearLayout.LayoutParams(-2, -2).apply {
                marginStart = dialogStyle.theme.dp(6)
            })
            item.addView(actions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dialogStyle.theme.dp(2) })
            content.addView(item, LinearLayout.LayoutParams(-1, -2).apply {
                if (index > 0) topMargin = dialogStyle.theme.dp(7)
            })
        }
        val scroll = ScrollView(hostActivity).apply { isFillViewport = false; addView(content) }
        scroll.layoutParams = ViewGroup.LayoutParams(-1,
            (hostActivity.resources.displayMetrics.heightPixels * 0.55f).toInt())
        historyDialog = AppDialog.builder(hostActivity).setTitle("朋友圈分析历史 · 最近 ${records.size} 次")
            .setView(scroll).setNegativeButton("关闭", null).setPositiveButton("清空全部历史", null).create()
        historyDialog.setOnShowListener {
            historyDialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                historyDialog.dismiss(); confirmClearAllHistory()
            }
        }
        historyDialog.show()
    }

    private fun showHistoryRecord(record: MomentsAnalysisHistoryStore.Record) {
        val time = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault())
            .format(java.util.Date(record.createdAt))
        val mood = record.asMood()
        val imageStatus = record.result.lineSequence().drop(1)
            .firstOrNull { it.startsWith("已读") || it.contains("图片") }.orEmpty()
        val display = ModulePrefs.analysisSettings()?.cardDisplay ?: CardDisplaySettings()
        val card = FrostedAnalysisView(hostActivity, momentsSurface = true).apply {
            textSize = 13f
            setPadding(theme.dp(12), theme.dp(7), theme.dp(12), theme.dp(7))
            gravity = Gravity.TOP or Gravity.START
            setLineSpacing(theme.dp(1).toFloat(), 1f)
            setTextIsSelectable(true)
            updateOpacity(ModulePrefs.analysisSettings()?.cardOpacity ?: CardOpacity.DEFAULT,
                ModulePrefs.analysisSettings()?.cardPalette ?: CardPalette.DEFAULT)
            render(MomentsAnalysisPresentation.content(mood, display, expanded = true, imageStatus),
                AnalysisCardMotion.Change.DIRECT)
        }
        val content = LinearLayout(hostActivity).apply {
            orientation = LinearLayout.VERTICAL
            addView(card, LinearLayout.LayoutParams(-1, -2))
        }
        AppDialog.builder(hostActivity).setTitle("$time · ${record.scope}")
            .setView(content).setPositiveButton("关闭", null).show()
    }

    private fun confirmClearPostHistory() {
        AppDialog.builder(hostActivity, destructive = true).setTitle("清空本条朋友圈的历史？")
            .setMessage("仅删除这条朋友圈保存在本机的分析结果。")
            .setNegativeButton("取消", null).setPositiveButton("清空") { _, _ ->
                if (history.deletePost(postId)) Toast.makeText(hostActivity, "已清空本条历史", Toast.LENGTH_SHORT).show()
            }.show()
    }

    private fun confirmClearAllHistory() {
        AppDialog.builder(hostActivity, destructive = true).setTitle("清空全部朋友圈分析历史？")
            .setMessage("将删除本机保存的所有朋友圈分析记录。")
            .setNegativeButton("取消", null).setPositiveButton("全部清空") { _, _ ->
                if (history.clearAll()) Toast.makeText(hostActivity, "已清空全部朋友圈分析历史", Toast.LENGTH_SHORT).show()
            }.show()
    }

    fun alignToContent(parent: ViewGroup, column: View) {
        if (alignmentParent !== parent || alignmentColumn !== column) {
            removeInlineAlignmentListeners()
            alignmentParent = parent
            alignmentColumn = column
            listOfNotNull(parent, column, root).distinct().forEach {
                it.addOnLayoutChangeListener(alignmentListener)
            }
        }
        scheduleInlineAlignment()
    }

    private fun removeInlineAlignmentListeners() {
        listOfNotNull(alignmentParent, alignmentColumn, root).distinct().forEach {
            it.removeOnLayoutChangeListener(alignmentListener)
        }
    }

    private fun scheduleInlineAlignment() {
        val parent = alignmentParent ?: return
        if (alignmentPosted || removed) return
        alignmentPosted = true
        parent.post {
            alignmentPosted = false
            calibrateInlineAlignment()
        }
    }

    private fun inlineGeometry(): Pair<Rect, MomentsInlineCardLayout.Alignment>? {
        val parent = alignmentParent ?: return null
        val column = alignmentColumn ?: return null
        if (parent.width <= 0 || column.width <= 0 || !MomentsMenu.isDescendant(parent, column)) return null
        val bounds = Rect(0, 0, column.width, column.height)
        if (column !== parent) runCatching { parent.offsetDescendantRectToMyCoords(column, bounds) }
            .onFailure { return null }
        val contentLeft = bounds.left + column.paddingLeft
        val contentRight = bounds.right - column.paddingRight
        val alignment = MomentsInlineCardLayout.align(parent.width, parent.paddingLeft, parent.paddingRight,
            contentLeft, contentRight)
        return bounds to alignment
    }

    private fun calibrateInlineAlignment() {
        val parent = alignmentParent ?: return
        if (removed || root.parent !== parent) return
        val geometry = inlineGeometry() ?: return // A parent or column layout change will retry.
        val alignment = geometry.second
        val params = root.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        if (params.leftMargin != alignment.leftMargin || params.rightMargin != alignment.rightMargin) {
            params.leftMargin = alignment.leftMargin
            params.rightMargin = alignment.rightMargin
            root.layoutParams = params
            root.requestLayout()
            parent.requestLayout()
        }
        val diagnostic = inlineLayoutDiagnostic()
        if (diagnostic != lastAlignmentLog) {
            lastAlignmentLog = diagnostic
            MoodLog.i("MOMENTS_INLINE_ALIGNED snsId=$postId $diagnostic")
        }
    }

    fun inlineLayoutDiagnostic(): String {
        val parent = alignmentParent
        val column = alignmentColumn
        val geometry = inlineGeometry()
        val contentLeft = geometry?.first?.let { it.left + (column?.paddingLeft ?: 0) } ?: -1
        val contentRight = geometry?.first?.let { it.right - (column?.paddingRight ?: 0) } ?: -1
        val expectedWidth = geometry?.second?.width ?: -1
        val params = root.layoutParams as? ViewGroup.MarginLayoutParams
        return "parentWidth=${parent?.width ?: 0} contentLeft=$contentLeft contentRight=$contentRight " +
            "cardLeftMargin=${params?.leftMargin ?: -1} cardRightMargin=${params?.rightMargin ?: -1} " +
            "cardWidth=${root.width.takeIf { it > 0 } ?: expectedWidth} widthReady=${geometry != null}"
    }

    fun analyze(activity: Activity) {
        if (removed || !isCurrent()) return
        val token = begin()
        val job = analysisScope.launch {
            try {
                val settings = withContext(Dispatchers.IO) {
                    if (ModulePrefs.analysisSettings() == null) ModulePrefs.reload(force = true)
                    ModulePrefs.analysisSettings()
                } ?: error("言外设置尚未连接")
                val mediaEnabled = settings.analysisMediaEnabled && ModulePrefs.analysisMediaEnabled
                val selected = scope.selectedIndices(target.images.size)
                val captures = MutableList<String?>(target.images.size) { null }
                imageReadStatus = when {
                    selected.isNotEmpty() -> "正在读取 0/${selected.size} 张图"
                    target.images.isNotEmpty() -> "已读 0/0 张图 · 本次范围仅文字"
                    else -> ""
                }
                if (mediaEnabled) selected.forEach { index ->
                    val image = target.images[index]
                    captures[index] = runCatching { MediaImage.capture(image) }
                        .onSuccess { uri -> MoodLog.i("MOMENTS_IMAGE_CAPTURED snsId=$postId index=$index bytes=${MediaImage.dataUriBytes(uri)}") }
                        .onFailure { error -> MoodLog.w("MOMENTS_IMAGE_CAPTURE_FAILED snsId=$postId index=$index reason=${error.javaClass.simpleName}") }
                        .getOrNull()
                }
                val readCount = selected.count { captures[it] != null }
                if (selected.isNotEmpty()) imageReadStatus = "已读 $readCount/${selected.size} 张图" +
                    if (readCount < selected.size) " · 图片读取失败，点击重试" else ""
                if (!mediaEnabled && selected.isNotEmpty()) imageReadStatus =
                    "已读 0/${selected.size} 张图 · 图片分析已关闭"
                val unavailable = selected.any { captures[it] == null }
                var input = target.post.analysisInput(imageDataUris = captures, imageUnavailable = unavailable, scope = scope)
                if (!mediaEnabled && !scope.text && selected.isNotEmpty()) {
                    update(token, "图片分析已关闭；请先开启图片分析再试")
                    return@launch
                }
                val account = withContext(Dispatchers.IO) { ReplyDatabaseHistory.latestKnownAccount() }
                val key = ReplyContactKey.of(account, target.post.authorUsername)
                if (key != null) {
                    val profile = withContext(Dispatchers.IO) {
                        val background = runCatching { ReplyIdentityBridge.loadBackground(activity, key) }.getOrDefault(ContactBackground())
                        val facts = if (settings.profileUsage.includes(ReplyContextScope.MOMENTS_ANALYSIS)) {
                            val page = target.post.replyContext(1).let { current ->
                                if (scope.text) current else current.copy(messages = emptyList())
                            }
                            HostMemory.reply(activity, account, page, includeStyle = false)?.turn?.forReply()?.analysisContactProfile().orEmpty()
                        } else ""
                        val voiceStyle = if (settings.styleUsage.includes(ReplyContextScope.MOMENTS_ANALYSIS)) {
                            HostVoiceStyle.read(activity, account, target.post.authorUsername)
                                .ifBlank { HostVoiceStyle.readGeneral(activity) }
                        } else ""
                        Triple(background, facts, voiceStyle)
                    }
                    input = input.copy(background = profile.first, contactProfile = profile.second,
                        contactVoiceStyle = profile.third)
                    setProfileBound(profile.second.isNotBlank())
                    MoodLog.i("MOMENTS_PROFILE_BOUND snsId=$postId author=${target.post.authorUsername} " +
                        "talker=${target.post.talker} profileScopes=${settings.profileUsage.wire} styleScopes=${settings.styleUsage.wire} " +
                        "hasProfile=${profile.second.isNotBlank()} hasVoiceStyle=${profile.third.isNotBlank()}")
                } else setProfileBound(false)
                val resultMood = withContext(Dispatchers.IO) {
                    input = input.copy(ambient = ModulePrefs.replyAmbient())
                    val recorder = UsageScope.host(account, input.talker, "朋友圈分析").recorder()
                    val client = ReplyHttpClient(recordUsage = recorder)
                    AnalysisRouter.analyze(input, settings,
                        exchangeLlm = { config, payload -> client.request(config, payload) { it } },
                        mediaEnabled = { ModulePrefs.analysisMediaEnabled })
                }
                updateMood(token, resultMood)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                MoodLog.w("MOMENTS_ANALYSIS_FAILED ${error.javaClass.simpleName}")
                if (update(token, "分析失败：${error.message ?: "请检查分析模型设置后重试"}"))
                    MoodLog.i("MOMENTS_INLINE_RESULT_FAILED snsId=$postId")
            }
        }
        track(token, job)
    }

    private companion object { const val FIRST_CARD_TIP_KEY = "moments_analysis_card_tip_shown" }
}
