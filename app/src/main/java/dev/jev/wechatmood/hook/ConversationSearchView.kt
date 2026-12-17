package dev.jev.wechatmood.hook

import android.app.Activity
import android.app.DatePickerDialog
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.*
import dev.jev.wechatmood.reply.ReplyProtocol
import dev.jev.wechatmood.search.*
import dev.jev.wechatmood.glass.GlassMaterial
import dev.jev.wechatmood.glass.LiquidGlass
import dev.jev.wechatmood.glass.LiquidGlassSpinner
import java.time.LocalDate
import java.time.format.DateTimeFormatter

internal data class SearchForm(val text: String, val start: LocalDate?, val end: LocalDate,
    val sender: SearchSender, val member: String, val mode: SearchMode) {
    fun request(scope: SearchScope) = SearchRequest(scope, text, SearchDates.of(start, end), sender, member.trim(), mode)
}

/** Native in-chat panel controls. It owns only transient form/results and never caches message text. */
internal class ConversationSearchView(private val activity: Activity, private val theme: ReplyTheme,
    private val group: Boolean, private val search: (SearchForm, SearchCursor?) -> Unit,
    private val ask: (SearchForm, List<SearchHit>) -> Unit,
    private val original: (SearchRequest, SearchHit) -> Unit,
    private val jump: (SearchHit) -> Unit) {
    val root = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private fun glassInput(view: EditText, radiusDp: Float = 12f) {
        val surface = LiquidGlass.surface(view, radiusDp = radiusDp, fill = theme.card,
            tintAlpha = GlassMaterial.SURFACE_TINT_ALPHA, border = theme.border)
        view.background = surface
        LiquidGlass.bindActivityBackdrop(view, surface)
    }
    private val query = EditText(activity).apply {
        hint = "例如：她上次说的那家店叫什么？"
        textSize = 15f; setTextColor(theme.ink); setHintTextColor(theme.muted)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        minLines = 2; maxLines = 3; filters = arrayOf(InputFilter.LengthFilter(256)); isSaveEnabled = false
        setPadding(theme.dp(12), theme.dp(10), theme.dp(12), theme.dp(10))
        glassInput(this)
    }
    private val mode = LiquidGlassSpinner(activity).apply {
        adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item,
            SearchMode.entries.map { if (it == SearchMode.QUESTION) "按问题找线索" else "按关键词精确搜索" })
        setSelection(SearchMode.entries.indexOf(SearchMode.QUESTION))
    }
    private var startDate: LocalDate? = null
    private var endDate: LocalDate = LocalDate.now()
    private val dateLabel = theme.label("日期：不限 — 今天", 12f, theme.muted)
    private val sender = LiquidGlassSpinner(activity).apply {
        adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item, SearchSender.entries.map { it.label })
    }
    private val member = EditText(activity).apply {
        hint = "群成员微信 ID（可选）"; textSize = 13f; setSingleLine(true)
        inputType = InputType.TYPE_CLASS_TEXT; filters = arrayOf(InputFilter.LengthFilter(128)); isSaveEnabled = false
        setPadding(theme.dp(10), theme.dp(8), theme.dp(10), theme.dp(8))
        glassInput(this, 10f)
        visibility = if (group) View.VISIBLE else View.GONE
    }
    private val status = theme.label("仅在当前会话、已核对的微信账号中本地搜索。关键词搜索不会发送聊天内容。", 12f, theme.muted).apply {
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        setPadding(0, theme.dp(6), 0, theme.dp(4))
    }
    private val searchButton = action("本地搜索")
    private val nextButton = action("再看 20 条", quiet = true).apply { visibility = View.GONE }
    private val askButton = action("用模型回答 · 先预览发送内容")
    private val answer = theme.label("", 14f).apply { visibility = View.GONE; setPadding(0, theme.dp(8), 0, theme.dp(4)) }
    private val answers = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private val results = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private var lastRequest: SearchRequest? = null
    private var hits = emptyList<SearchHit>()
    private var cursor: SearchCursor? = null
    private var lastForm: SearchForm? = null
    private var running = false
    private var modelRunning = false

    init {
        root.addView(theme.label("在当前聊天里找消息，并回到原文核对。", 14f, theme.muted).apply {
            setPadding(0, 0, 0, theme.dp(8))
        })
        root.addView(mode, LinearLayout.LayoutParams(-1, theme.dp(48)))
        root.addView(query, LinearLayout.LayoutParams(-1, -2).apply { topMargin = theme.dp(6) })
        val dates = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(action("起始日期", quiet = true) { chooseDate(start = true) }, LinearLayout.LayoutParams(-1, theme.dp(44)))
            addView(action("不限起始日", quiet = true) { startDate = null; renderDates() }, LinearLayout.LayoutParams(-1, theme.dp(40)))
            addView(action("结束日期", quiet = true) { chooseDate(start = false) }, LinearLayout.LayoutParams(-1, theme.dp(44)))
        }
        root.addView(dateLabel, LinearLayout.LayoutParams(-1, -2).apply { topMargin = theme.dp(6) })
        root.addView(dates, LinearLayout.LayoutParams(-1, -2))
        root.addView(sender, LinearLayout.LayoutParams(-1, theme.dp(48)))
        root.addView(member, LinearLayout.LayoutParams(-1, theme.dp(44)).apply { topMargin = theme.dp(4) })
        root.addView(status, LinearLayout.LayoutParams(-1, -2).apply { topMargin = theme.dp(4) })
        root.addView(searchButton, LinearLayout.LayoutParams(-1, theme.dp(48)).apply { topMargin = theme.dp(4) })
        root.addView(nextButton, LinearLayout.LayoutParams(-1, theme.dp(48)))
        root.addView(askButton, LinearLayout.LayoutParams(-1, theme.dp(48)).apply { topMargin = theme.dp(4) })
        root.addView(answer, LinearLayout.LayoutParams(-1, -2))
        root.addView(answers, LinearLayout.LayoutParams(-1, -2))
        root.addView(results, LinearLayout.LayoutParams(-1, -2).apply { topMargin = theme.dp(4) })
        searchButton.setOnClickListener { submit(null) }
        nextButton.setOnClickListener { cursor?.let { submit(it) } }
        askButton.setOnClickListener {
            val form = runCatching { form() }.getOrElse { showMessage(it.message ?: "搜索条件无效"); return@setOnClickListener }
            if (hits.isEmpty() || lastForm != form || lastRequest?.scope?.talker == null) {
                showMessage("请先完成本地搜索")
            } else ask(form, hits)
        }
        renderDates()
    }

    private fun action(text: String, quiet: Boolean = false, click: () -> Unit = {}) =
        theme.action(text, quiet = quiet, onClick = click).apply { gravity = Gravity.CENTER }

    private fun chooseDate(start: Boolean) {
        val selected = if (start) startDate ?: LocalDate.of(2000, 1, 1) else endDate
        DatePickerDialog(activity, { _, year, month, day ->
            val date = LocalDate.of(year, month + 1, day)
            if (start) startDate = date else endDate = date
            renderDates()
        }, selected.year, selected.monthValue - 1, selected.dayOfMonth).show()
    }

    private fun renderDates() {
        val format = DateTimeFormatter.ISO_LOCAL_DATE
        dateLabel.text = "日期：${startDate?.format(format) ?: "不限"} — ${endDate.format(format)}（含结束日）"
    }

    private fun form(): SearchForm = SearchForm(query.text.toString().trim(), startDate, endDate,
        SearchSender.entries.getOrElse(sender.selectedItemPosition) { SearchSender.ALL }, member.text.toString(),
        SearchMode.entries.getOrElse(mode.selectedItemPosition) { SearchMode.QUESTION })

    private fun submit(page: SearchCursor?) {
        if (running || modelRunning) return
        val value = runCatching { form() }.getOrElse { showMessage(it.message ?: "搜索条件无效"); return }
        if (value.text.isBlank()) { query.requestFocus(); showMessage("输入一个问题或关键词"); return }
        if (page == null) {
            hits = emptyList(); cursor = null; lastRequest = null; results.removeAllViews()
            lastForm = value
            answer.visibility = View.GONE; answers.removeAllViews()
        }
        running = true; updateActions()
        status.text = "正在只读搜索当前聊天…"
        search(value, page)
    }

    fun showPage(page: SearchPage, append: Boolean) {
        running = false
        if (!append) { hits = emptyList(); results.removeAllViews() }
        lastRequest = page.request; cursor = page.next; hits = hits + page.hits
        page.hits.forEach(::addHit)
        status.text = if (hits.isEmpty()) "没有匹配消息。试试更短的店名、地点或群成员，再调整日期。"
            else "找到 ${hits.size} 条${if (page.next != null) " · 还有更多" else ""}。点消息查看前后原文，或定位到微信列表。"
        updateActions()
    }

    fun fail(message: String) {
        running = false; status.text = message
        updateActions()
    }

    fun setSearchStatus(message: String) { status.text = message }

    fun setModelBusy(value: Boolean) {
        modelRunning = value
        askButton.text = if (value) "模型正在核对片段…" else "用模型回答 · 先预览发送内容"
        askButton.isEnabled = !value && !running && hits.isNotEmpty()
        searchButton.isEnabled = !value && !running
        nextButton.isEnabled = !value && !running && cursor != null
        if (value) status.text = "正在请求你已确认的少量命中片段。再次进入本地搜索前会先结束本次请求。"
    }

    fun showMessage(message: String) { Toast.makeText(activity, message, Toast.LENGTH_SHORT).show() }

    fun showAnswer(value: SearchAnswer) {
        answer.text = "${value.text}${if (value.citations.isEmpty()) "\n\n没有可核验的引用。" else "\n\n依据：${value.citations.size} 条原消息"}"
        answer.visibility = View.VISIBLE
        answers.removeAllViews()
        value.citations.forEach { hit -> answers.addView(hitCard(hit, "引用 · #${hit.message.id} · 查看原文", "定位到微信")) }
        status.text = "回答只引用了本次确认发送的片段。请点引用核对完整原文。"
    }

    private fun addHit(hit: SearchHit) {
        val date = ReplyProtocol.formatTime(hit.message.time)
        val text = hit.message.text.replace(Regex("\\s+"), " ").take(240)
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL; setPadding(theme.dp(10), theme.dp(8), theme.dp(10), theme.dp(8))
            background = theme.shape(theme.card, 12, theme.border)
            isFocusable = true; isClickable = true
            contentDescription = "${hit.message.speaker}，$date，$text"
            addView(theme.label("$date · ${hit.message.speaker} · #${hit.message.id}", 12f, theme.muted))
            addView(theme.label(text + if (hit.message.text.length > text.length) "…" else "", 14f).apply { setPadding(0, theme.dp(4), 0, 0) })
            setOnClickListener { lastRequest?.let { request -> original(request, hit) } }
            addView(action("查看原文", quiet = true) { lastRequest?.let { request -> original(request, hit) } },
                LinearLayout.LayoutParams(-1, theme.dp(40)))
            addView(action("定位到微信", quiet = true) { jump(hit) }, LinearLayout.LayoutParams(-1, theme.dp(40)))
        }
        results.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = theme.dp(5) })
    }

    private fun hitCard(hit: SearchHit, title: String, jumpLabel: String) = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL; setPadding(theme.dp(10), theme.dp(8), theme.dp(10), theme.dp(8))
        background = theme.shape(theme.card, 12, theme.border)
        addView(action(title, quiet = true) { lastRequest?.let { request -> original(request, hit) } },
            LinearLayout.LayoutParams(-1, theme.dp(44)))
        addView(action(jumpLabel, quiet = true) { jump(hit) }, LinearLayout.LayoutParams(-1, theme.dp(44)))
    }

    private fun updateActions() {
        searchButton.isEnabled = !running && !modelRunning; searchButton.text = if (running) "搜索中…" else "本地搜索"
        nextButton.visibility = if (cursor == null) View.GONE else View.VISIBLE
        nextButton.isEnabled = !running && !modelRunning && cursor != null
        askButton.isEnabled = !running && !modelRunning && hits.isNotEmpty()
    }
}
