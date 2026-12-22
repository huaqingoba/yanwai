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
    private val allImages: List<MediaImage.MomentsImageRef> get() = target.images + target.commentImages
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
                    val text = MomentsAnalysisPresentation.shareText(mood, scope.label(allImages.size, target.post.commentEntries), imageReadStatus)
                    val action: () -> Unit = { this@MomentsInlineAnalysisCard.copyResult(text) }
                    action
                },
                shareResult = lastMood?.takeUnless { it.intentFailed }?.let { mood ->
                    val text = MomentsAnalysisPresentation.shareText(mood, scope.label(allImages.size, target.post.commentEntries), imageReadStatus)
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
    private val rowIdentitySnapshot = MomentsInlineAnalysisHost.captureRowIdentity(
        target.row, sourceText, target.images.firstOrNull()?.view,
    )
    private val rowIdentityTextViews = MomentsInlineAnalysisHost.rowIdentityTextViews(target.row, sourceText)
    private var alignmentParent: ViewGroup? = null
    private var alignmentColumn: View? = null
    private var alignmentPosted = false
    private var lastAlignmentLog: String? = null
    private val alignmentListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        if (!isCurrent()) remove("recycled") else scheduleInlineAlignment()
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
    private var supplement: String = ""
    var requestAnalysis: (() -> Unit)? = null
    private val sourceWatcher = object : android.text.TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(s: android.text.Editable?) {
            if (!isCurrent()) root.post { if (!isCurrent()) remove("recycled") }
        }
    }

    private fun refreshOpacity(percent: Int, palette: CardPalette, preview: Boolean) {
        if (removed) return
        if (preview) result.updateOpacity(percent, palette, true)
        else result.updateOpacity(percent, palette)
        result.invalidate()
    }

    init {
        synchronized(visibleCards) { visibleCards += this }
        result.onContentApplied = { content, spanCount, width ->
            diagnosticMood?.let { mood ->
                val summary = mood.distribution.joinToString(",") { "${it.label}:${it.percent}%" }
                val state = if (content.loading) "loading" else if (expanded) "expanded" else "summary"
                MoodLog.d("MOMENTS_INLINE_RENDER snsId=$postId state=$state emotionsCount=${content.emotions.size} " +
                    "distribution=$summary emotionSpanCount=$spanCount availableWidth=$width")
                if (!content.loading && !mood.intentFailed)
                    MoodLog.d("MOMENTS_INLINE_RESULT_READY snsId=$postId emotionsCount=${content.emotions.size} " +
                        "distribution=$summary emotionSpanCount=$spanCount availableWidth=$width")
            }
        }
        rowIdentityTextViews.distinct().forEach { it.addTextChangedListener(sourceWatcher) }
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
        if (token != generation) { MoodLog.d("MOMENTS_INLINE_RESULT_IGNORED snsId=$postId reason=superseded"); return false }
        if (!isCurrent()) { MoodLog.d("MOMENTS_INLINE_RESULT_IGNORED snsId=$postId reason=removedOrRecycled"); remove("recycled"); return false }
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
            val text = MomentsAnalysisPresentation.shareText(mood, scope.label(allImages.size, target.post.commentEntries), imageReadStatus)
            history.save(postId, text, scope.label(allImages.size, target.post.commentEntries), System.currentTimeMillis(), mood)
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
        result.contentDescription = "朋友圈分析卡，情绪：$emotionDescription。范围：${scope.label(allImages.size, target.post.commentEntries)}。$imageReadStatus。" +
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
        append(scope.label(allImages.size, target.post.commentEntries))
        if (allImages.isNotEmpty()) append(" · 已选${scope.selectedIndices(allImages.size).size}图")
        if (profileBound) append(" · 已结合联系人档案")
        if (supplement.isNotBlank()) append(" · 有补充")
    }

    private fun chooseScope(activity: Activity) {
        val images = allImages.take(MAX_MOMENTS_TOTAL_IMAGES)
        val thumbnails = images.map { it.thumbnail(theme.dp(108)) }
        MomentsScopeDialog.show(
            activity = activity,
            title = "分析范围",
            positive = "开始分析",
            thumbnails = thumbnails,
            imageCount = images.size,
            postImageCount = target.images.size,
            initialScope = scope,
            comments = target.post.comments,
            commentEntries = target.post.commentEntries,
            showComments = false,
            showSupplement = true,
            initialSupplement = supplement,
        ) { chosen, _, chosenSupplement ->
            scope = chosen
            supplement = chosenSupplement
            scopePicker.text = scopeLabel()
            scopePicker.contentDescription = "分析范围：${scopeLabel()}，点击更改"
            requestAnalysis?.invoke()
        }
    }
    fun isCurrent(): Boolean {
        if (removed || root.tag !== this || root.parent == null ||
            sourceText != null && sourceText.parent !== sourceParent) return false
        return runCatching {
            rowIdentitySnapshot.matches(MomentsInlineAnalysisHost.currentRowIdentity(target.row, sourceText))
        }.getOrDefault(false)
    }
    fun remove(reason: String) {
        if (removed) return
        removed = true; generation++; analysisJob?.cancel(); analysisJob = null; analysisScope.cancel()
        synchronized(visibleCards) { visibleCards.remove(this) }
        rowIdentityTextViews.distinct().forEach { it.removeTextChangedListener(sourceWatcher) }
        root.tag = null
        removeInlineAlignmentListeners()
        (root.parent as? ViewGroup)?.removeView(root)
        MoodLog.d("MOMENTS_INLINE_REMOVED snsId=$postId reason=$reason")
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
            listOfNotNull(parent, column, root, target.row as? ViewGroup).distinct().forEach {
                it.addOnLayoutChangeListener(alignmentListener)
            }
        }
        scheduleInlineAlignment()
    }

    private fun removeInlineAlignmentListeners() {
        listOfNotNull(alignmentParent, alignmentColumn, root, target.row as? ViewGroup).distinct().forEach {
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
            MoodLog.d("MOMENTS_INLINE_ALIGNED snsId=$postId $diagnostic")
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
                val selected = scope.selectedIndices(allImages.size)
                val captures = MutableList<String?>(allImages.size) { null }
                imageReadStatus = when {
                    selected.isNotEmpty() -> "正在读取 0/${selected.size} 张图"
                    allImages.isNotEmpty() -> "已读 0/0 张图 · 本次范围仅文字"
                    else -> ""
                }
                if (mediaEnabled) selected.forEach { index ->
                    val image = allImages[index]
                    captures[index] = runCatching { image.capture() }
                        .onSuccess { uri -> uri?.let {
                            MoodLog.d("MOMENTS_IMAGE_CAPTURED snsId=$postId index=$index bytes=${MediaImage.dataUriBytes(it)}")
                        } }
                        .onFailure { error -> MoodLog.w("MOMENTS_IMAGE_CAPTURE_FAILED snsId=$postId index=$index reason=${error.javaClass.simpleName}") }
                        .getOrNull()
                }
                val readCount = selected.count { captures[it] != null }
                if (selected.isNotEmpty()) imageReadStatus = "已读 $readCount/${selected.size} 张图" +
                    if (readCount < selected.size) " · 图片读取失败，点击重试" else ""
                if (!mediaEnabled && selected.isNotEmpty()) imageReadStatus =
                    "已读 0/${selected.size} 张图 · 图片分析已关闭"
                val unavailable = selected.any { captures[it] == null }
                val includeLocation = ModulePrefs.momentsLocationEnabled
                val post = withContext(Dispatchers.IO) { MomentsInteractionEvidence.resolveContactNames(target.post) }
                var input = post.analysisInput(imageDataUris = captures, imageUnavailable = unavailable,
                    scope = scope, supplement = supplement, includeLocation = includeLocation)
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
                            val page = post.replyContext(1, includeLocation = includeLocation).let { current ->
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
                    MoodLog.d("MOMENTS_PROFILE_BOUND snsId=$postId author=${target.post.authorUsername} " +
                        "talker=${target.post.talker} profileScopes=${settings.profileUsage.wire} styleScopes=${settings.styleUsage.wire} " +
                        "hasProfile=${profile.second.isNotBlank()} hasVoiceStyle=${profile.third.isNotBlank()}")
                } else setProfileBound(false)
                val resultMood = withContext(Dispatchers.IO) {
                    input = input.copy(ambient = ModulePrefs.replyAmbient())
                    MoodLog.d("MOMENTS_ANALYSIS_SUPPLEMENT snsId=$postId length=${supplement.length}")
                    val recorder = UsageScope.host(account, input.talker, "朋友圈分析").recorder()
                    val client = ReplyHttpClient(recordUsage = recorder)
                    AnalysisRouter.analyze(input, settings,
                        exchangeLlm = { config, payload -> client.request(config, payload) { it } },
                        shouldContinue = { ModulePrefs.momentsLocationEnabled == includeLocation },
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

    companion object {
        private const val FIRST_CARD_TIP_KEY = "moments_analysis_card_tip_shown"
        private val visibleCards = Collections.newSetFromMap(WeakHashMap<MomentsInlineAnalysisCard, Boolean>())

        /** Update only the surface tint of currently mounted cards; analysis/content stays untouched. */
        internal fun refreshVisibleOpacity(percent: Int, palette: CardPalette, preview: Boolean = false) {
            val cards = synchronized(visibleCards) { visibleCards.toList() }
            cards.forEach { card ->
                if (card.isCurrent()) card.refreshOpacity(percent, palette, preview)
                else card.remove("opacityStale")
            }
        }
    }
}
