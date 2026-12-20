package dev.jev.wechatmood.hook

import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.CheckBox
import android.widget.EditText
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
    initialSelection: Set<String>,
    private val archive: MomentsDatabaseHistory.Page?,
    initialUnresolvedCount: Int,
    initialInterceptedOnly: Boolean,
    private val onApply: (Set<String>, Boolean) -> Unit,
) : Dialog(context) {
    private val theme = ReplyTheme(context)
    private val authors = LinkedHashMap<String, MomentsAuthor>()
    private val selected = initialSelection.toMutableSet()
    private var unresolvedCount = initialUnresolvedCount
    private var interceptedOnly = initialInterceptedOnly
    private var query = ""
    private var list: LinearLayout? = null
    private var countLabel: TextView? = null
    private var infoLabel: TextView? = null
    private var search: EditText? = null
    private lateinit var rootView: View

    init {
        initialAuthors.forEach { if (it.id.isNotBlank()) authors[it.id] = it }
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

    fun updateAuthors(next: Collection<MomentsAuthor>, unresolved: Int) {
        next.forEach { if (it.id.isNotBlank()) authors[it.id] = it }
        unresolvedCount = unresolved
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

        search = EditText(context).also { input ->
            input.hint = if (archive == null) "搜索作者昵称或 wxid" else "搜索作者、正文或 snsId"
            input.setSingleLine(true)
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

        root.addView(CheckBox(context).apply {
            text = "只看拦截删除"
            textSize = 13f
            setTextColor(theme.ink)
            minHeight = theme.dp(42)
            buttonTintList = checkboxTint()
            isChecked = interceptedOnly
            contentDescription = "只看拦截删除"
            setOnClickListener {
                interceptedOnly = isChecked
                render()
            }
        }, LinearLayout.LayoutParams(-1, theme.dp(42)))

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
        footer.addView(theme.action("确认", primary = true) {
            onApply(MomentsFilterLogic.normalizedSelection(selected), interceptedOnly)
            dismiss()
        }, LinearLayout.LayoutParams(theme.dp(82), theme.dp(48)))
        root.addView(footer)
        return root
    }

    private fun render() {
        val target = list ?: return
        target.removeAllViews()
        val visibleAuthors = MomentsFilterLogic.filterAuthors(authors.values, query)
        countLabel?.text = if (selected.isEmpty()) "当前：全部作者" else "已选 ${selected.size} 位作者"
        if (archive == null) {
            updateLiveInfo()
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
            val moments = MomentsFilterLogic.filterMoments(archive.records, selected, query, interceptedOnly)
            moments.forEach { addMomentRow(target, it) }
            if (moments.isEmpty()) addEmpty(target, "没有匹配的保存记录")
        }
    }

    private fun addAllRow(parent: LinearLayout) {
        val row = CheckBox(context).apply {
            text = "全部作者（不筛选）"
            textSize = 14f
            setTextColor(theme.ink)
            minHeight = theme.dp(48)
            buttonTintList = checkboxTint()
            isChecked = selected.isEmpty()
            setOnClickListener {
                selected.clear()
                render()
            }
            setPadding(theme.dp(4), 0, theme.dp(4), 0)
        }
        parent.addView(row)
    }

    private fun addAuthorRow(parent: LinearLayout, author: MomentsAuthor) {
        val row = CheckBox(context).apply {
            text = author.label
            textSize = 14f
            setTextColor(theme.ink)
            minHeight = theme.dp(48)
            buttonTintList = checkboxTint()
            isChecked = author.id in selected
            setOnCheckedChangeListener { _, checked ->
                if (checked) selected += author.id else selected -= author.id
                countLabel?.text = if (selected.isEmpty()) "当前：全部作者" else "已选 ${selected.size} 位作者"
                updateLiveInfo()
            }
            setPadding(theme.dp(4), 0, theme.dp(4), 0)
        }
        parent.addView(row)
    }

    private fun updateLiveInfo() {
        if (archive != null) return
        val unresolvedHint = if (MomentsFilterLogic.shouldShowUnresolvedAuthorHint(unresolvedCount, selected)) {
            "$unresolvedCount 条无法识别作者，筛选时不会被选中"
        } else null
        infoLabel?.text = listOfNotNull("已从当前已加载内容识别 ${authors.size} 位作者", unresolvedHint).joinToString(" · ")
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

    private fun checkboxTint() = ColorStateList(
        arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
        intArrayOf(theme.accent, theme.muted),
    )

    companion object {
        fun showAuthorFilter(
            activity: android.app.Activity,
            authors: Collection<MomentsAuthor>,
            selected: Set<String>,
            unresolvedCount: Int,
            interceptedOnly: Boolean,
            onApply: (Set<String>, Boolean) -> Unit,
        ): MomentsFilterPanel = MomentsFilterPanel(activity, "朋友圈筛选", "按作者多选；确认后只显示选中作者的朋友圈", authors,
            selected, null, unresolvedCount, interceptedOnly, onApply).also { it.show() }

        fun showArchive(
            activity: android.app.Activity,
            page: MomentsDatabaseHistory.Page,
            selected: Set<String>,
            interceptedOnly: Boolean,
            onApply: (Set<String>, Boolean) -> Unit,
        ): MomentsFilterPanel = MomentsFilterPanel(activity, "WeKit 保存的朋友圈", "仅展示微信 SnsInfo 中被 WeKit 反撤回保留的记录；点击记录可展开全文", page.records.map { it.author },
            selected, page, 0, interceptedOnly, onApply).also { it.show() }

        private fun hostDecor(context: Context): View? = when (context) {
            is android.app.Activity -> context.window.decorView
            else -> null
        }

        private val timeFormat = ThreadLocal.withInitial { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()) }
        private fun formatTime(value: Long): String = if (value <= 0L) "时间未知" else timeFormat.get()!!.format(Date(value))
    }
}
