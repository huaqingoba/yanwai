package dev.jev.wechatmood.hook

import android.app.DatePickerDialog
import android.app.Dialog
import android.content.Context
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.jev.wechatmood.glass.GlassMaterial
import dev.jev.wechatmood.glass.LiquidGlass
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal class MomentsFilterPanel private constructor(
    context: Context,
    private val titleText: String,
    private val subtitleText: String,
    initialAuthors: Collection<MomentsAuthor>,
    initialCriteria: MomentsFilterCriteria,
    initialMoments: Collection<SavedMoment>,
    initialContactLabels: MomentsContactLabelSnapshot,
    private val archive: MomentsDatabaseHistory.Page?,
    initialDbIndex: MomentsDbIndex?,
    initialIndexLoading: Boolean,
    initialUnresolvedCount: Int,
    private val onApply: (MomentsFilterCriteria) -> Unit,
) : Dialog(context) {
    private val theme = ReplyTheme(context)
    private val authors = LinkedHashMap<String, MomentsAuthor>()
    private val moments = LinkedHashMap<String, SavedMoment>()
    private val selected = initialCriteria.authors.toMutableSet()
    private var unresolvedCount = initialUnresolvedCount
    private var interceptedOnly = initialCriteria.interceptedOnly
    private var dateFrom = initialCriteria.dateFrom
    private var dateTo = initialCriteria.dateTo
    private val selectedTypes = initialCriteria.types.toMutableSet()
    private val selectedTags = initialCriteria.tags.toMutableSet()
    private val selectedLabels = initialCriteria.labels.toMutableSet()
    private var contactLabels = initialContactLabels
    private var databaseIndex = initialDbIndex
    private var databaseIndexLoading = initialIndexLoading
    private var databaseIndexFailed = false
    private var databaseMatchCount: Int? = null
    private var databaseCountCriteria: MomentsFilterCriteria? = null
    private var databaseCountGeneration = 0
    private val mainHandler = Handler(Looper.getMainLooper())
    private var query = initialCriteria.query
    private var list: LinearLayout? = null
    private var countLabel: TextView? = null
    private var infoLabel: TextView? = null
    private var summaryLabel: TextView? = null
    private lateinit var rootView: View

    init {
        initialAuthors.forEach { if (it.id.isNotBlank()) authors[it.id] = it }
        val legacyLabels = initialContactLabels.labels.filter { it.name in selectedLabels }
        selectedLabels.removeAll(legacyLabels.map { it.name }.toSet())
        selectedLabels += legacyLabels.map { it.id }
        initialMoments.forEach { moments[momentKey(it)] = it }
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        setCanceledOnTouchOutside(true)
        rootView = buildContent()
        setContentView(rootView)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
            setDimAmount(.34f)
            attributes = attributes.apply { dimAmount = .34f }
        }
    }

    override fun show() {
        super.show()
        styleGlassDialog(this, rootView, .92f, .76f)
        render()
    }

    fun updateData(
        next: Collection<MomentsAuthor>,
        unresolved: Int,
        nextMoments: Collection<SavedMoment>,
        nextContactLabels: MomentsContactLabelSnapshot,
    ) {
        if (databaseIndex == null) {
            authors.clear()
            next.forEach { if (it.id.isNotBlank()) authors[it.id] = it }
            moments.clear()
            nextMoments.forEach { moments[momentKey(it)] = it }
            unresolvedCount = unresolved
        }
        contactLabels = nextContactLabels
        if (isShowing) render()
    }

    fun updateDbIndex(next: MomentsDbIndex) {
        if (databaseIndex === next) return
        databaseIndex = next
        databaseIndexLoading = false
        databaseIndexFailed = false
        databaseCountCriteria = null
        databaseMatchCount = null
        authors.clear()
        next.authors.forEach { if (it.id.isNotBlank()) authors[it.id] = it }
        moments.clear()
        unresolvedCount = next.unresolvedCount
        if (isShowing) render()
    }

    fun markDbIndexFailed() {
        databaseIndexLoading = false
        databaseIndexFailed = true
        if (isShowing) render()
    }

    fun updateContactLabels(next: MomentsContactLabelSnapshot) {
        contactLabels = next
        databaseCountCriteria = null
        databaseMatchCount = null
        if (isShowing) render()
    }

    fun refresh() {
        if (isShowing) render()
    }

    private fun buildContent(): View {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(theme.dp(18), theme.dp(16), theme.dp(18), theme.dp(14))
        }
        val header = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(theme.label(titleText, 19f, theme.ink, true), LinearLayout.LayoutParams(0, theme.dp(34), 1f))
        val close = theme.action("关闭", quiet = true) { dismiss() }
        close.minHeight = theme.dp(38)
        header.addView(close, LinearLayout.LayoutParams(theme.dp(62), theme.dp(42)))
        root.addView(header)
        root.addView(theme.label(subtitleText, 12f, theme.muted).apply {
            setPadding(0, 0, 0, theme.dp(10))
        }, LinearLayout.LayoutParams(-1, -2))
        countLabel = theme.label("", 12f, theme.accent, true).also {
            it.setPadding(theme.dp(2), 0, theme.dp(2), theme.dp(4))
            root.addView(it, LinearLayout.LayoutParams(-1, -2))
        }
        summaryLabel = theme.label("", 12f, theme.muted).also { summary ->
            summary.setPadding(theme.dp(2), 0, theme.dp(2), theme.dp(10))
            summary.maxLines = 4
            root.addView(summary, LinearLayout.LayoutParams(-1, -2))
        }

        infoLabel = theme.label("", 11f, theme.muted)
        root.addView(infoLabel, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = theme.dp(8) })

        val scroll = ScrollView(context).apply { isFillViewport = true }
        list = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, theme.dp(2), 0, theme.dp(8))
        }
        scroll.addView(list, ViewGroup.LayoutParams(-1, -2))
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        val footer = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        footer.addView(theme.action("重置", quiet = true) {
            selected.clear()
            interceptedOnly = false
            dateFrom = null
            dateTo = null
            selectedTypes.clear()
            selectedTags.clear()
            selectedLabels.clear()
            query = ""
            render()
        }, LinearLayout.LayoutParams(theme.dp(68), theme.dp(48)))
        footer.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
        footer.addView(theme.action("取消", quiet = true) { dismiss() }, LinearLayout.LayoutParams(theme.dp(72), theme.dp(48)))
        footer.addView(theme.action("确定", primary = true) {
            onApply(currentCriteria())
            dismiss()
        }, LinearLayout.LayoutParams(theme.dp(82), theme.dp(48)))
        root.addView(footer)
        return root
    }

    private fun render() {
        val target = list ?: return
        target.removeAllViews()
        val criteria = currentCriteria()
        val index = databaseIndex
        if (index != null) {
            val count = databaseMatchCount
            countLabel?.text = if (databaseCountCriteria == criteria && count != null) {
                "当前条件匹配 $count 条 · 全库 ${index.totalRowCount} 条"
            } else {
                "正在统计全库匹配数 · 全库 ${index.totalRowCount} 条"
            }
            requestDatabaseMatchCount(criteria)
        } else {
            val matchedCount = MomentsFilterLogic.filterMoments(moments.values, criteria, contactLabels).size
            countLabel?.text = "当前条件匹配 $matchedCount 条 · 当前列表 ${moments.size} 条"
        }
        val summary = mutableListOf<String>()
        if (criteria.authors.isNotEmpty()) summary += "作者 ${criteria.authors.size} 位"
        if (criteria.interceptedOnly) summary += "仅拦截删除"
        if (criteria.dateFrom != null || criteria.dateTo != null) {
            summary += "日期 ${criteria.dateFrom?.let(::formatDate) ?: "不限"}–${criteria.dateTo?.let(::formatDate) ?: "不限"}"
        }
        if (criteria.types.isNotEmpty()) summary += "类型 ${criteria.types.map { it.label }.sorted().joinToString("、")}"
        if (criteria.tags.isNotEmpty()) summary += "话题 ${criteria.tags.sorted().joinToString("、") { "#$it" }}"
        if (criteria.labels.isNotEmpty()) summary += "联系人标签 ${criteria.labels.sorted().joinToString("、")}"
        if (criteria.query.isNotBlank()) summary += "搜索 ${criteria.query}"
        summaryLabel?.text = "已生效条件摘要：${summary.takeIf { it.isNotEmpty() }?.joinToString(" · ") ?: "无（全部内容）"}"
        val authorSummary = if (selected.isEmpty()) "全部作者" else "已选 ${selected.size} 位"
        addConditionEntry(target, "作者", "$authorSummary · ${authors.size} 位可选") { showAuthorsDialog() }
        if (archive == null) {
            val labelsSummary = if (selectedLabels.isEmpty()) "不限" else "已选 ${selectedLabels.size} 个"
            addConditionEntry(target, "联系人标签", "$labelsSummary · ${contactLabels.labels.size} 个可选") {
                showContactLabelsDialog()
            }
        }
        addConditionEntry(target, "日期范围", dateRangeSummary()) { showDateDialog() }
        val typeSummary = selectedTypes.map { it.label }.sorted().joinToString("、").ifBlank { "不限类型" }
        addConditionEntry(target, "类型", typeSummary) { showTypesDialog() }
        val tagSummary = selectedTags.sorted().joinToString("、") { "#$it" }.ifBlank { "不限话题" }
        addConditionEntry(target, "#话题#", tagSummary) { showTagsDialog() }
        addConditionEntry(target, "搜索关键词", query.ifBlank { "昵称、正文或话题" }) { showSearchDialog() }
        addCheckRow(target, "只看拦截删除", interceptedOnly) {
            interceptedOnly = !interceptedOnly
            render()
        }
        if (archive == null) {
            infoLabel?.text = when {
                databaseIndexLoading -> "正在读取朋友圈数据库…"
                databaseIndex != null -> {
                    val index = databaseIndex!!
                    val dateRange = if (index.minCreateTimeSeconds == null || index.maxCreateTimeSeconds == null) {
                        "日期未知"
                    } else {
                        "${formatDate(index.minCreateTimeSeconds * 1_000L)} 至 ${formatDate(index.maxCreateTimeSeconds * 1_000L)}"
                    }
                    val coverage = if (index.truncated) {
                        "已索引 ${index.posts.size} / 全库 ${index.totalRowCount} 条 · 关键词直查全库（结果精确）"
                    } else {
                        "全库 ${index.totalRowCount} 条"
                    }
                    "$coverage · ${authors.size} 位作者 · $dateRange" +
                        if (index.truncated && selectedTypes.isNotEmpty()) " · 类型由已加载帖子复核" else ""
                }
                databaseIndexFailed -> "数据库索引暂不可用，当前先显示已加载朋友圈"
                else -> {
                    val unresolvedHint = if (MomentsFilterLogic.shouldShowUnresolvedAuthorHint(unresolvedCount, selected)) {
                        " · $unresolvedCount 条当前无法识别作者"
                    } else ""
                    "当前列表识别 ${authors.size} 位作者、${moments.size} 条朋友圈$unresolvedHint"
                }
            }
        } else {
            infoLabel?.text = if (archive.handles == 0) {
                "尚未观察到微信 SnsMicroMsg.db 句柄；请先进入朋友圈并稍等片刻后重试"
            } else {
                "共 ${archive.total} 条，当前载入最近 ${archive.records.size} 条"
            }
            val filteredCount = MomentsFilterLogic.filterMoments(archive.records, currentCriteria()).size
            addConditionEntry(target, "WeKit 保存的朋友圈", "$filteredCount 条匹配 · ${archive.records.size} 条已载入") {
                showArchiveRecordsDialog()
            }
        }
    }

    private fun requestDatabaseMatchCount(criteria: MomentsFilterCriteria) {
        val index = databaseIndex ?: return
        if (databaseCountCriteria == criteria) return
        val generation = ++databaseCountGeneration
        databaseCountCriteria = criteria
        databaseMatchCount = null
        val labels = contactLabels
        MomentsDbIndexCache.execute {
            val count = index.countMatches(criteria, labels)
            mainHandler.post {
                if (databaseIndex !== index || databaseCountGeneration != generation || !isShowing) return@post
                databaseMatchCount = count
                countLabel?.text = "当前条件匹配 $count 条 · 全库 ${index.totalRowCount} 条"
            }
        }
    }

    private fun addConditionEntry(parent: LinearLayout, title: String, detail: String, onClick: () -> Unit) {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(theme.dp(13), theme.dp(9), theme.dp(13), theme.dp(9))
            background = theme.shape(GlassMaterial.alpha(MomentsGlassPalette.fill(theme.dark), .48f), 14,
                MomentsGlassPalette.border(theme.dark))
            isClickable = true
            isFocusable = true
            contentDescription = "$title，$detail，打开设置"
        }
        row.addView(theme.label(title, 14f, theme.ink, true))
        val detailRow = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        detailRow.addView(theme.label(detail, 12f, theme.muted), LinearLayout.LayoutParams(0, -2, 1f))
        detailRow.addView(theme.label("›", 21f, theme.accent, true).apply { gravity = Gravity.CENTER },
            LinearLayout.LayoutParams(theme.dp(24), -2))
        row.addView(detailRow)
        row.setOnClickListener { onClick() }
        parent.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = theme.dp(7) })
    }

    private fun dateRangeSummary(): String {
        if (dateFrom == null && dateTo == null) return "不限日期"
        val now = System.currentTimeMillis()
        val presets = listOf("今天" to 1, "近 7 天" to 7, "近 30 天" to 30)
        presets.firstOrNull { (_, days) -> MomentsFilterDates.recentDays(now, days) == (dateFrom to dateTo) }
            ?.let { return it.first }
        return "${dateFrom?.let(::formatDate) ?: "不限"} 至 ${dateTo?.let(::formatDate) ?: "不限"}"
    }

    private fun showAuthorsDialog() {
        val counts = moments.values.groupingBy { it.author.id }.eachCount()
        val available = MomentsFilterLogic.filterAuthors(authors.values, "")
        val knownIds = available.mapTo(HashSet(), MomentsAuthor::id)
        val entries = (available + selected.filterNot(knownIds::contains).map { MomentsAuthor(it) }).map { author ->
            "${author.label} [${author.postCount.takeIf { it > 0 } ?: counts[author.id] ?: 0}]" to author.id
        }
        showSelectionDialog("作者", "选择一个或多个作者；不选表示全部", entries, selected, "全部作者（不筛选）") {
            selected.clear()
            selected += it
            render()
        }
    }

    private fun showContactLabelsDialog() {
        val byId = contactLabels.labels.associateBy { it.id }
        val labels = (contactLabels.labels + selectedLabels.filterNot(byId::containsKey)
            .map { MomentsContactLabel(it, 0, it) }).distinctBy { it.id }
            .sortedWith(compareBy<MomentsContactLabel, String>(String.CASE_INSENSITIVE_ORDER) { it.name }.thenBy { it.id })
        val entries = labels.map { "${it.name} [${it.contactCount}]" to it.id }
        val hint = when {
            !contactLabels.loaded -> "联系人标签尚未加载；已选项会保留"
            contactLabels.usedIdFallback -> "部分标签名不可用，已用标签 ID 显示"
            else -> "命中任一标签的联系人；不选表示不限"
        }
        showSelectionDialog("联系人标签", hint, entries, selectedLabels,
            "全部联系人（不筛选）") { next ->
            selectedLabels.clear()
            selectedLabels += next
            render()
        }
    }

    private fun showTypesDialog() {
        val available = databaseIndex?.typeCounts?.keys ?: MomentsPostType.values().toSet()
        val entries = (available + selectedTypes).sortedBy { it.ordinal }.map { type ->
            val count = databaseIndex?.typeCounts?.get(type)
            "${type.label}${count?.let { " [$it]" }.orEmpty()}" to type.name
        }
        showSelectionDialog("朋友圈类型", "可多选；不选表示全部类型", entries,
            selectedTypes.mapTo(LinkedHashSet()) { it.name }, "全部类型（不筛选）") { next ->
            selectedTypes.clear()
            selectedTypes += next.mapNotNull { value -> MomentsPostType.values().firstOrNull { it.name == value } }
            render()
        }
    }

    private fun showTagsDialog() {
        val counts = databaseIndex?.tagCounts
            ?: moments.values.flatMap { MomentsFilterTags.extract(it.body) }.groupingBy { it }.eachCount()
        val entries = (counts.keys + selectedTags).distinct()
            .sortedBy { it.lowercase(java.util.Locale.ROOT) }
            .map { "#$it [${counts[it] ?: 0}]" to it }
        showSelectionDialog("#话题#", "命中任一话题的朋友圈；不选表示不限", entries, selectedTags,
            "全部话题（不筛选）") { next ->
            selectedTags.clear()
            selectedTags += next
            render()
        }
    }

    private fun showSelectionDialog(
        title: String,
        subtitle: String,
        entries: List<Pair<String, String>>,
        initial: Collection<String>,
        clearLabel: String,
        onConfirm: (Set<String>) -> Unit,
    ) {
        val staged = initial.toMutableSet()
        showGlassSubdialog(title, subtitle) { body, dialog ->
            val input = EditText(context).apply {
                hint = "搜索$title"
                setSingleLine(true)
                imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
                AppDialog(context).input(this)
            }
            body.addView(input, LinearLayout.LayoutParams(-1, theme.dp(48)).apply {
                bottomMargin = theme.dp(6)
            })
            val actions = LinearLayout(context).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL }
            val allButton = theme.action("全选", quiet = true) { }
            val clearButton = theme.action("清空", quiet = true) { }
            actions.addView(allButton, LinearLayout.LayoutParams(theme.dp(66), theme.dp(40)))
            actions.addView(clearButton, LinearLayout.LayoutParams(theme.dp(66), theme.dp(40)))
            body.addView(actions)
            val scroll = ScrollView(context).apply { isFillViewport = true }
            val rows = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, theme.dp(3), 0, theme.dp(6))
            }
            scroll.addView(rows, ViewGroup.LayoutParams(-1, -2))
            body.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
            fun renderRows(filter: String) {
                rows.removeAllViews()
                addCheckRow(rows, clearLabel, staged.isEmpty()) {
                    staged.clear()
                    renderRows(input.text.toString())
                }
                val visible = entries.filter { (label, value) ->
                    label.contains(filter, ignoreCase = true) || value.contains(filter, ignoreCase = true)
                }
                visible.forEach { (label, value) ->
                    addCheckRow(rows, label, value in staged) {
                        if (value in staged) staged -= value else staged += value
                        renderRows(input.text.toString())
                    }
                }
                if (visible.isEmpty()) addEmpty(rows, "没有匹配的选项")
            }
            input.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) = renderRows(text?.toString().orEmpty())
                override fun afterTextChanged(text: Editable?) = Unit
            })
            allButton.setOnClickListener {
                val filter = input.text.toString()
                staged += entries.filter { (label, value) -> label.contains(filter, true) || value.contains(filter, true) }
                    .map { it.second }
                renderRows(filter)
            }
            clearButton.setOnClickListener {
                staged.clear()
                renderRows(input.text.toString())
            }
            renderRows("")
            addSubdialogFooter(body, dialog, onConfirm = {
                onConfirm(staged.toSet())
                dialog.dismiss()
            })
        }
    }

    private fun showDateDialog() {
        var stagedFrom = dateFrom
        var stagedTo = dateTo
        showGlassSubdialog("日期范围", "选择快捷范围，或自定义起止日期") { body, dialog ->
            val now = System.currentTimeMillis()
            val ranges = listOf(
                "今天" to MomentsFilterDates.recentDays(now, 1),
                "近 7 天" to MomentsFilterDates.recentDays(now, 7),
                "近 30 天" to MomentsFilterDates.recentDays(now, 30),
                "全部日期" to (null to null),
            )
            val quickRows = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            val dateButtons = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            lateinit var renderQuickRows: () -> Unit
            lateinit var renderDateButtons: () -> Unit
            renderQuickRows = {
                quickRows.removeAllViews()
                ranges.forEach { (label, range) ->
                    val active = stagedFrom == range.first && stagedTo == range.second
                    quickRows.addView(theme.action("$label${if (active) "  ✓" else ""}",
                        primary = active, quiet = !active) {
                        stagedFrom = range.first
                        stagedTo = range.second
                        renderQuickRows()
                        renderDateButtons()
                    }, LinearLayout.LayoutParams(-1, theme.dp(40)).apply { bottomMargin = theme.dp(3) })
                }
            }
            renderDateButtons = {
                dateButtons.removeAllViews()
                dateButtons.addView(theme.action("开始日期：${stagedFrom?.let(::formatDate) ?: "不限"}", quiet = true) {
                    showDatePicker(stagedFrom ?: System.currentTimeMillis(), true) { picked ->
                        stagedFrom = picked
                        renderQuickRows()
                        renderDateButtons()
                    }
                }, LinearLayout.LayoutParams(-1, theme.dp(42)))
                dateButtons.addView(theme.action("结束日期：${stagedTo?.let(::formatDate) ?: "不限"}", quiet = true) {
                    showDatePicker(stagedTo ?: System.currentTimeMillis(), false) { picked ->
                        stagedTo = picked
                        renderQuickRows()
                        renderDateButtons()
                    }
                }, LinearLayout.LayoutParams(-1, theme.dp(42)))
                dateButtons.addView(theme.action("清除日期", quiet = true) {
                    stagedFrom = null
                    stagedTo = null
                    renderQuickRows()
                    renderDateButtons()
                }, LinearLayout.LayoutParams(-1, theme.dp(40)))
            }
            renderQuickRows()
            renderDateButtons()
            body.addView(quickRows)
            body.addView(dateButtons, LinearLayout.LayoutParams(-1, 0, 1f))
            addSubdialogFooter(body, dialog, onConfirm = {
                dateFrom = stagedFrom
                dateTo = stagedTo
                render()
                dialog.dismiss()
            })
        }
    }

    private fun showDatePicker(initial: Long, isFrom: Boolean, onPicked: (Long) -> Unit) {
        val (year, month, day) = MomentsFilterDates.parts(initial)
        val picker = DatePickerDialog(context, { _, pickedYear, pickedMonth, pickedDay ->
            onPicked(MomentsFilterDates.dateBoundary(pickedYear, pickedMonth, pickedDay, endOfDay = !isFrom))
        }, year, month, day)
        picker.setOnShowListener {
            picker.window?.let { window ->
                val decor = window.decorView
                window.setBackgroundDrawable(ColorDrawable(android.graphics.Color.TRANSPARENT))
                val surface = LiquidGlass.surface(decor, radiusDp = 22f, fill = MomentsGlassPalette.fill(theme.dark),
                    tintAlpha = GlassMaterial.DIALOG_TINT_ALPHA, border = MomentsGlassPalette.border(theme.dark))
                decor.background = surface
                LiquidGlass.frozenBackdrop(decor, hostDecor(context) ?: decor, surface)
            }
        }
        picker.show()
    }

    private fun showSearchDialog() {
        showGlassSubdialog("搜索关键词", "同时搜索昵称、正文和话题") { body, dialog ->
            val input = EditText(context).apply {
                hint = "输入昵称、正文或话题"
                setSingleLine(true)
                setText(query)
                setSelection(text.length)
                imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
                AppDialog(context).input(this)
            }
            body.addView(input, LinearLayout.LayoutParams(-1, theme.dp(54)))
            body.addView(View(context), LinearLayout.LayoutParams(1, 0, 1f))
            addSubdialogFooter(body, dialog, onConfirm = {
                query = input.text?.toString().orEmpty().trim()
                render()
                dialog.dismiss()
            })
        }
    }

    private fun showArchiveRecordsDialog() {
        val records = archive?.records.orEmpty().let { MomentsFilterLogic.filterMoments(it, currentCriteria()) }
        showGlassSubdialog("WeKit 保存的朋友圈", "${records.size} 条匹配记录") { body, dialog ->
            val scroll = ScrollView(context).apply { isFillViewport = true }
            val rows = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            scroll.addView(rows, ViewGroup.LayoutParams(-1, -2))
            records.forEach { addMomentRow(rows, it) }
            if (records.isEmpty()) addEmpty(rows, "没有匹配的保存记录")
            body.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
            addSubdialogFooter(body, dialog, "返回") { dialog.dismiss() }
        }
    }

    private fun showGlassSubdialog(title: String, subtitle: String, build: (LinearLayout, Dialog) -> Unit) {
        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setCanceledOnTouchOutside(true)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(theme.dp(17), theme.dp(14), theme.dp(17), theme.dp(12))
        }
        val header = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(theme.label(title, 18f, theme.ink, true), LinearLayout.LayoutParams(0, theme.dp(34), 1f))
        header.addView(theme.action("返回", quiet = true) { dialog.dismiss() },
            LinearLayout.LayoutParams(theme.dp(62), theme.dp(42)))
        root.addView(header)
        root.addView(theme.label(subtitle, 12f, theme.muted).apply {
            setPadding(0, 0, 0, theme.dp(8))
        })
        val body = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        root.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        build(body, dialog)
        dialog.setContentView(root)
        dialog.show()
        styleGlassDialog(dialog, root, .9f, .72f)
    }

    private fun addSubdialogFooter(
        parent: LinearLayout,
        dialog: Dialog,
        cancelText: String = "取消",
        onConfirm: () -> Unit,
    ) {
        val footer = LinearLayout(context).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL }
        footer.addView(theme.action(cancelText, quiet = true) { dialog.dismiss() },
            LinearLayout.LayoutParams(theme.dp(72), theme.dp(46)))
        footer.addView(theme.action("确定", primary = true, onClick = onConfirm),
            LinearLayout.LayoutParams(theme.dp(76), theme.dp(46)))
        parent.addView(footer, LinearLayout.LayoutParams(-1, theme.dp(48)))
    }

    private fun styleGlassDialog(dialog: Dialog, root: View, widthFraction: Float, heightFraction: Float) {
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
            setDimAmount(.34f)
            val surface = LiquidGlass.surface(root, radiusDp = 24f, fill = MomentsGlassPalette.fill(theme.dark),
                tintAlpha = GlassMaterial.DIALOG_TINT_ALPHA, border = MomentsGlassPalette.border(theme.dark))
            root.background = surface
            LiquidGlass.frozenBackdrop(root, hostDecor(context) ?: root, surface)
            setLayout((context.resources.displayMetrics.widthPixels * widthFraction).toInt(),
                (context.resources.displayMetrics.heightPixels * heightFraction).toInt())
            setGravity(Gravity.CENTER)
        }
    }

    private fun currentCriteria(): MomentsFilterCriteria = MomentsFilterCriteria(
        authors = selected,
        interceptedOnly = interceptedOnly,
        dateFrom = dateFrom,
        dateTo = dateTo,
        types = selectedTypes,
        tags = selectedTags,
        query = query,
        labels = selectedLabels,
    ).normalized()

    private fun momentKey(moment: SavedMoment): String = moment.snsId.ifBlank {
        "${moment.author.id}:${moment.createdAt}:${moment.body.hashCode()}"
    }

    private fun addCheckRow(parent: LinearLayout, label: String, checked: Boolean, onToggle: () -> Unit) {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = theme.dp(46)
            setPadding(theme.dp(4), 0, theme.dp(4), 0)
            background = theme.shape(
                GlassMaterial.alpha(if (checked) MomentsGlassPalette.accent(theme.dark) else MomentsGlassPalette.fill(theme.dark),
                    if (checked) .22f else .34f), 10, MomentsGlassPalette.border(theme.dark),
            )
            isClickable = true
            isFocusable = true
            isSelected = checked
            contentDescription = "$label，${if (checked) "已选择" else "未选择"}"
        }
        val icon = FrameLayout(context).apply { isSelected = checked }
        val box = View(context).apply {
            isSelected = checked
            background = GradientDrawable().apply {
                cornerRadius = theme.dp(4).toFloat()
                setColor(if (checked) theme.accent else android.graphics.Color.TRANSPARENT)
                setStroke(theme.dp(1).coerceAtLeast(1), if (checked) theme.accent else theme.border)
            }
        }
        icon.addView(box, FrameLayout.LayoutParams(theme.dp(24), theme.dp(24), Gravity.CENTER))
        val mark = theme.label("✓", 15f, theme.onAccent, true).apply {
            gravity = Gravity.CENTER
            isSelected = checked
            visibility = if (checked) View.VISIBLE else View.GONE
        }
        icon.addView(mark, FrameLayout.LayoutParams(theme.dp(24), theme.dp(24), Gravity.CENTER))
        row.addView(icon, LinearLayout.LayoutParams(theme.dp(34), theme.dp(40)))
        row.addView(theme.label(label, 14f, theme.ink), LinearLayout.LayoutParams(0, -2, 1f))
        row.setOnClickListener { onToggle() }
        parent.addView(row, LinearLayout.LayoutParams(-1, theme.dp(46)))
    }

    private fun addMomentRow(parent: LinearLayout, moment: SavedMoment) {
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(theme.dp(12), theme.dp(9), theme.dp(12), theme.dp(9))
            background = theme.shape(theme.card, 14, theme.border)
            isClickable = true
        }
        val heading = TextView(context).apply {
            text = buildString {
                append(moment.author.name.ifBlank { moment.author.id.ifBlank { "未知作者" } })
                if (moment.author.id.isNotBlank() && moment.author.name != moment.author.id) append(" · ${moment.author.id}")
                append("  ·  ").append(formatTime(moment.createdAt))
                if (moment.intercepted && !moment.body.contains(MomentsContentDecoder.INTERCEPTED_MARKER)) append("  [拦截删除]")
            }
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(if (moment.intercepted) theme.accent else theme.ink)
        }
        val body = TextView(context).apply {
            text = moment.body
            textSize = 13f
            setTextColor(theme.ink)
            setPadding(0, theme.dp(5), 0, theme.dp(3))
            maxLines = 3
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val meta = TextView(context).apply {
            text = buildString {
                append("snsId: ").append(moment.snsId.ifBlank { "未知" })
                moment.sourceType?.let { append("  sourceType=$it") }
                moment.type?.let { append("  type=$it") }
            }
            textSize = 10f
            setTextColor(theme.muted)
        }
        card.addView(heading)
        card.addView(body)
        card.addView(meta)
        card.setOnClickListener {
            body.maxLines = if (body.maxLines == 3) Int.MAX_VALUE else 3
            body.ellipsize = if (body.maxLines == 3) android.text.TextUtils.TruncateAt.END else null
        }
        parent.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = theme.dp(8) })
    }

    private fun addEmpty(parent: LinearLayout, text: String) {
        parent.addView(theme.label(text, 13f, theme.muted).apply {
            gravity = Gravity.CENTER
            setPadding(0, theme.dp(18), 0, theme.dp(18))
        })
    }

    companion object {
        fun showAuthorFilter(
            activity: android.app.Activity,
            authors: Collection<MomentsAuthor>,
            unresolvedCount: Int,
            moments: Collection<SavedMoment>,
            criteria: MomentsFilterCriteria,
            contactLabels: MomentsContactLabelSnapshot,
            databaseIndex: MomentsDbIndex?,
            indexLoading: Boolean,
            onApply: (MomentsFilterCriteria) -> Unit,
        ): MomentsFilterPanel = MomentsFilterPanel(activity, "朋友圈筛选", "作者、日期、类型、标签和搜索条件同时生效", authors,
            criteria, moments, contactLabels, null, databaseIndex, indexLoading, unresolvedCount, onApply).also { it.show() }

        fun showArchive(
            activity: android.app.Activity,
            page: MomentsDatabaseHistory.Page,
            criteria: MomentsFilterCriteria,
            onApply: (MomentsFilterCriteria) -> Unit,
        ): MomentsFilterPanel = MomentsFilterPanel(activity, "WeKit 保存的朋友圈", "作者、日期、类型、标签和搜索条件同时生效；点击记录可展开全文", page.records.map { it.author },
            criteria, page.records, MomentsContactLabelSnapshot.EMPTY, page, null, false, 0, onApply).also { it.show() }

        private fun hostDecor(context: Context): View? = when (context) {
            is android.app.Activity -> context.window.decorView
            else -> null
        }

        private val timeFormat = ThreadLocal.withInitial { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()) }
        private fun formatTime(value: Long): String = if (value <= 0L) "时间未知" else timeFormat.get()!!.format(Date(value))
        private val dateFormat = ThreadLocal.withInitial {
            SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).apply { timeZone = java.util.TimeZone.getTimeZone("Asia/Shanghai") }
        }
        private fun formatDate(value: Long): String = dateFormat.get()!!.format(Date(value))
    }
}
