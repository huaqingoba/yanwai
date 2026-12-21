package dev.jev.wechatmood.hook

import android.app.DatePickerDialog
import android.app.Dialog
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.graphics.Typeface
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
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
    private var query = initialCriteria.query
    private var list: LinearLayout? = null
    private var countLabel: TextView? = null
    private var infoLabel: TextView? = null
    private var summaryLabel: TextView? = null
    private var search: EditText? = null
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
        val width = (context.resources.displayMetrics.widthPixels * .94f).toInt()
        val height = (context.resources.displayMetrics.heightPixels * .84f).toInt()
        window?.setLayout(width, height)
        window?.setGravity(Gravity.CENTER)
        val root = rootView
        val surface = LiquidGlass.surface(root, radiusDp = 24f, fill = theme.dialogSurface,
            tintAlpha = GlassMaterial.DIALOG_TINT_ALPHA, border = theme.border)
        root.background = surface
        LiquidGlass.frozenBackdrop(root, hostDecor(context) ?: root, surface)
        render()
    }

    fun updateData(
        next: Collection<MomentsAuthor>,
        unresolved: Int,
        nextMoments: Collection<SavedMoment>,
        nextContactLabels: MomentsContactLabelSnapshot,
    ) {
        authors.clear()
        next.forEach { if (it.id.isNotBlank()) authors[it.id] = it }
        moments.clear()
        nextMoments.forEach { moments[momentKey(it)] = it }
        unresolvedCount = unresolved
        contactLabels = nextContactLabels
        if (isShowing) render()
    }

    fun updateContactLabels(next: MomentsContactLabelSnapshot) {
        contactLabels = next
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
        summaryLabel = theme.label("", 12f, theme.muted).also { summary ->
            summary.setPadding(theme.dp(2), 0, theme.dp(2), theme.dp(8))
            summary.maxLines = 3
            root.addView(summary, LinearLayout.LayoutParams(-1, -2))
        }

        search = EditText(context).also { input ->
            input.hint = "搜索作者、正文或标签"
            input.setSingleLine(true)
            input.setText(query)
            input.contentDescription = input.hint
            input.imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
            AppDialog(context).input(input)
            input.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) {
                    query = text?.toString().orEmpty()
                    render()
                }
                override fun afterTextChanged(text: Editable?) = Unit
            })
        }
        root.addView(search, LinearLayout.LayoutParams(-1, theme.dp(50)).apply {
            bottomMargin = theme.dp(10)
        })

        val controls = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        countLabel = theme.label("", 12f, theme.muted)
        controls.addView(countLabel, LinearLayout.LayoutParams(0, theme.dp(42), 1f))
        controls.addView(theme.action("全选", quiet = true) {
            selected += MomentsFilterLogic.visibleAuthorIds(authors.values, query)
            render()
        }, LinearLayout.LayoutParams(theme.dp(58), theme.dp(42)))
        controls.addView(theme.action("不筛选", quiet = true) {
            selected.clear()
            render()
        }, LinearLayout.LayoutParams(theme.dp(68), theme.dp(42)))
        root.addView(controls)

        infoLabel = theme.label("", 11f, theme.muted)
        root.addView(infoLabel, LinearLayout.LayoutParams(-1, -2))

        val scroll = ScrollView(context).apply { isFillViewport = true }
        list = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, theme.dp(6), 0, theme.dp(8))
        }
        scroll.addView(list, ViewGroup.LayoutParams(-1, -2))
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        val footer = LinearLayout(context).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL }
        footer.addView(theme.action("取消", quiet = true) { dismiss() }, LinearLayout.LayoutParams(theme.dp(72), theme.dp(48)))
        footer.addView(theme.action(if (archive == null) "应用" else "确认", primary = true) {
            onApply(currentCriteria())
            dismiss()
        }, LinearLayout.LayoutParams(theme.dp(82), theme.dp(48)))
        root.addView(footer)
        return root
    }

    private fun render() {
        val target = list ?: return
        target.removeAllViews()
        val visibleAuthors = MomentsFilterLogic.filterAuthors(authors.values, query)
        val criteria = currentCriteria()
        val matchedCount = MomentsFilterLogic.filterMoments(moments.values, criteria, contactLabels).size
        countLabel?.text = "筛选后 $matchedCount 条 / 共 ${moments.size} 条"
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
        addCheckRow(target, "只看拦截删除", interceptedOnly) {
            interceptedOnly = !interceptedOnly
            render()
        }
        addDateControls(target)
        addTypeControls(target)
        addTagControls(target)
        if (archive == null) addContactLabelControls(target)
        if (archive == null) {
            updateLiveInfo()
            addSection(target, "按作者筛选")
            addAllRow(target)
            visibleAuthors.forEach { addAuthorRow(target, it) }
            if (visibleAuthors.isEmpty()) addEmpty(target, "没有匹配的作者")
        } else {
            infoLabel?.text = if (archive.handles == 0) {
                "尚未观察到微信 SnsMicroMsg.db 句柄；请先进入朋友圈并稍等片刻后重试"
            } else {
                "共 ${archive.total} 条，按时间显示最近 ${archive.records.size} 条，搜索可在其中过滤"
            }
            addSection(target, "按作者筛选")
            addAllRow(target)
            visibleAuthors.forEach { addAuthorRow(target, it) }
            if (visibleAuthors.isEmpty()) addEmpty(target, "没有匹配的作者")
            addSection(target, "WeKit 保存的朋友圈")
            val filtered = MomentsFilterLogic.filterMoments(archive.records, currentCriteria())
            filtered.forEach { addMomentRow(target, it) }
            if (filtered.isEmpty()) addEmpty(target, "没有匹配的保存记录")
        }
    }

    private fun addDateControls(parent: LinearLayout) {
        addSection(parent, "日期范围")
        val now = System.currentTimeMillis()
        val today = MomentsFilterDates.recentDays(now, 1)
        val week = MomentsFilterDates.recentDays(now, 7)
        val month = MomentsFilterDates.recentDays(now, 30)
        val ranges = listOf(
            Triple("今天", today.first, today.second),
            Triple("近7天", week.first, week.second),
            Triple("近30天", month.first, month.second),
            Triple("全部", null, null),
        )
        val row = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        ranges.forEach { (label, from, to) ->
            val active = dateFrom == from && dateTo == to
            row.addView(filterChip(label, active) {
                dateFrom = from
                dateTo = to
                render()
            }, LinearLayout.LayoutParams(0, theme.dp(36), 1f).apply {
                marginEnd = theme.dp(5)
            })
        }
        parent.addView(row, LinearLayout.LayoutParams(-1, theme.dp(40)))
        val custom = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        custom.addView(dateButton("自定义起", true), LinearLayout.LayoutParams(0, theme.dp(40), 1f).apply {
            marginEnd = theme.dp(4)
        })
        custom.addView(dateButton("自定义止", false), LinearLayout.LayoutParams(0, theme.dp(40), 1f))
        parent.addView(custom, LinearLayout.LayoutParams(-1, theme.dp(40)))
    }

    private fun dateButton(label: String, isFrom: Boolean): TextView {
        val timestamp = if (isFrom) dateFrom else dateTo
        return theme.action("$label：${timestamp?.let(::formatDate) ?: "不限"}", quiet = true) {
            val initial = timestamp ?: System.currentTimeMillis()
            val (year, month, day) = MomentsFilterDates.parts(initial)
            DatePickerDialog(context, { _, pickedYear, pickedMonth, pickedDay ->
                val boundary = MomentsFilterDates.dateBoundary(pickedYear, pickedMonth, pickedDay, endOfDay = !isFrom)
                if (isFrom) dateFrom = boundary else dateTo = boundary
                render()
            }, year, month, day).show()
        }.apply {
            textSize = 11f
            maxLines = 1
            contentDescription = "${label}日期，长按清空"
            setOnLongClickListener {
                if (isFrom) dateFrom = null else dateTo = null
                render()
                true
            }
        }
    }

    private fun addTypeControls(parent: LinearLayout) {
        addSection(parent, "内容类型（可多选）")
        val options = MomentsPostType.values().map { it.label to (it in selectedTypes) }
        addChipRow(parent, options) { label ->
            val type = MomentsPostType.values().firstOrNull { it.label == label } ?: return@addChipRow
            if (type in selectedTypes) selectedTypes -= type else selectedTypes += type
            render()
        }
    }

    private fun addTagControls(parent: LinearLayout) {
        addSection(parent, "话题标签（含任意一个）")
        val available = (moments.values.flatMap { MomentsFilterTags.extract(it.body) } + selectedTags)
            .distinct().sortedBy { it.lowercase(java.util.Locale.ROOT) }
        if (available.isEmpty()) {
            addEmpty(parent, "已加载内容没有话题标签")
            return
        }
        addChipRow(parent, available.map { "#$it" to (it in selectedTags) }) { label ->
            val tag = label.removePrefix("#")
            if (tag in selectedTags) selectedTags -= tag else selectedTags += tag
            render()
        }
    }

    private fun addContactLabelControls(parent: LinearLayout) {
        addSection(parent, "联系人标签（任一标签命中）")
        val labelsById = contactLabels.labels.associateBy { it.id }
        val available = (contactLabels.labels + selectedLabels.filterNot(labelsById::containsKey)
            .map { MomentsContactLabel(it, 0, it) }).distinctBy { it.id }
            .sortedWith(compareBy<MomentsContactLabel, String>(String.CASE_INSENSITIVE_ORDER) { it.name }.thenBy { it.id })
        val actions = LinearLayout(context).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL }
        actions.addView(theme.action("全选标签", quiet = true) {
            selectedLabels += MomentsContactLabelResolver.allLabelIds(contactLabels)
            render()
        }, LinearLayout.LayoutParams(theme.dp(82), theme.dp(38)))
        actions.addView(theme.action("不筛选", quiet = true) {
            selectedLabels.clear()
            render()
        }, LinearLayout.LayoutParams(theme.dp(72), theme.dp(38)))
        parent.addView(actions, LinearLayout.LayoutParams(-1, theme.dp(40)))
        addCheckRow(parent, "全部联系人（不筛选）", selectedLabels.isEmpty()) {
            selectedLabels.clear()
            render()
        }
        when {
            !contactLabels.loaded -> addEmpty(parent, "联系人标签暂不可用；已选项会保留，稍后可重试")
            contactLabels.usedIdFallback -> addEmpty(parent, "标签名未能完整读取，未识别项以标签 ID 显示")
            available.isEmpty() -> addEmpty(parent, "当前账号没有可用的联系人标签")
        }
        available.forEach { label ->
            val isSelected = label.id in selectedLabels || label.name in selectedLabels
            addCheckRow(parent, "${label.name} [${label.contactCount}]", isSelected) {
                if (label.id in selectedLabels) {
                    selectedLabels -= label.id
                } else {
                    selectedLabels -= label.name
                    selectedLabels += label.id
                }
                render()
            }
        }
    }

    private fun addChipRow(parent: LinearLayout, options: List<Pair<String, Boolean>>, onClick: (String) -> Unit) {
        val scroll = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false }
        val chips = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        options.forEach { (value, selectedValue) ->
            chips.addView(filterChip(value, selectedValue) { onClick(value) },
                LinearLayout.LayoutParams(-2, theme.dp(36)).apply { marginEnd = theme.dp(6) })
        }
        scroll.addView(chips, ViewGroup.LayoutParams(-2, theme.dp(38)))
        parent.addView(scroll, LinearLayout.LayoutParams(-1, theme.dp(40)))
    }

    private fun filterChip(label: String, selectedValue: Boolean, onClick: () -> Unit): TextView = TextView(context).apply {
        text = label
        textSize = 12f
        gravity = Gravity.CENTER
        includeFontPadding = false
        setPadding(theme.dp(10), theme.dp(4), theme.dp(10), theme.dp(4))
        setTextColor(if (selectedValue) theme.onAccent else theme.ink)
        background = theme.shape(if (selectedValue) theme.accent else theme.soft, 18, if (selectedValue) theme.accent else theme.border)
        isSelected = selectedValue
        isClickable = true
        isFocusable = true
        contentDescription = "$label，${if (selectedValue) "已选择" else "未选择"}"
        setOnClickListener { onClick() }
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

    private fun addAllRow(parent: LinearLayout) {
        addCheckRow(parent, "全部作者（不筛选）", selected.isEmpty()) {
            selected.clear()
            render()
        }
    }

    private fun addAuthorRow(parent: LinearLayout, author: MomentsAuthor) {
        addCheckRow(parent, author.label, author.id in selected) {
            if (author.id in selected) selected -= author.id else selected += author.id
            render()
        }
    }

    private fun addCheckRow(parent: LinearLayout, label: String, checked: Boolean, onToggle: () -> Unit) {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = theme.dp(46)
            setPadding(theme.dp(4), 0, theme.dp(4), 0)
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

    private fun updateLiveInfo() {
        if (archive != null) return
        val unresolvedHint = if (MomentsFilterLogic.shouldShowUnresolvedAuthorHint(unresolvedCount, selected)) {
            "$unresolvedCount 条无法识别作者，筛选时不会被选中"
        } else null
        infoLabel?.text = listOfNotNull("已从当前已加载内容识别 ${authors.size} 位作者、${moments.size} 条朋友圈", unresolvedHint).joinToString(" · ")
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

    private fun addSection(parent: LinearLayout, text: String) {
        parent.addView(theme.label(text, 13f, theme.accent, true).apply {
            setPadding(theme.dp(4), theme.dp(8), theme.dp(4), theme.dp(4))
        })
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
            onApply: (MomentsFilterCriteria) -> Unit,
        ): MomentsFilterPanel = MomentsFilterPanel(activity, "朋友圈筛选", "作者、日期、类型、标签和搜索条件同时生效", authors,
            criteria, moments, contactLabels, null, unresolvedCount, onApply).also { it.show() }

        fun showArchive(
            activity: android.app.Activity,
            page: MomentsDatabaseHistory.Page,
            criteria: MomentsFilterCriteria,
            onApply: (MomentsFilterCriteria) -> Unit,
        ): MomentsFilterPanel = MomentsFilterPanel(activity, "WeKit 保存的朋友圈", "作者、日期、类型、标签和搜索条件同时生效；点击记录可展开全文", page.records.map { it.author },
            criteria, page.records, MomentsContactLabelSnapshot.EMPTY, page, 0, onApply).also { it.show() }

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
