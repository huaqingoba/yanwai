package dev.jev.wechatmood.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.DialogInterface
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.core.widget.doAfterTextChanged
import dev.jev.wechatmood.hook.AppDialog
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.core.PanelColor
import dev.jev.wechatmood.memory.FactFreshness
import dev.jev.wechatmood.memory.FactEdit
import dev.jev.wechatmood.memory.LearningTrack
import dev.jev.wechatmood.memory.MemoryFact
import dev.jev.wechatmood.memory.MemoryMessage
import dev.jev.wechatmood.memory.MemoryFreshness
import dev.jev.wechatmood.memory.MemoryStorage
import dev.jev.wechatmood.memory.ManualProfileFact
import dev.jev.wechatmood.memory.ProfileFactEvidence
import dev.jev.wechatmood.memory.ProfileSource
import dev.jev.wechatmood.memory.UnconfirmedProfileFact
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/** Platform widgets work with both the settings activity's theme and the host's resources. */
internal class ContactEditorUi(
    private val activity: Activity,
    private val scope: CoroutineScope,
    private val current: () -> Boolean,
    private val store: suspend (String, Bundle) -> Bundle?,
    private val onSaved: () -> Unit = {},
    private val readSources: suspend (Set<Long>) -> List<MemoryMessage> = { emptyList() },
) {
    private var dialog: Editor? = null
    private var reading: Job? = null
    private var readRevision = 0L

    /** The same editor can live inside a retained drawer page instead of a dialog. */
    fun show(track: LearningTrack, title: String, embedded: LinearLayout? = null) {
        if (embedded != null && dialog?.hasChanges() == true) return
        reading?.cancel()
        val revision = ++readRevision
        val label = if (track == LearningTrack.STYLE) "口吻" else "档案"
        reading = scope.readContactEditor(track, transport = {
            store("memory_edit_get", Bundle().apply { putString("track", track.name) })?.let { data ->
                ContactReadReply(data.getBoolean("enabled", true),
                    data.getString(if (track == LearningTrack.STYLE) "style" else "facts"), data.getString("unconfirmed") ?: "[]")
            }
        }, ownsDrawer = { current() && revision == readRevision }) { result ->
            // A refresh must not replace text typed while its Binder read was in flight.
            if (embedded != null && dialog?.hasChanges() == true) return@readContactEditor
            fun editor() = Editor(title, embedded, { show(track, title, embedded) }).also { dialog = it }
            fun problem(message: String, canRetry: Boolean = false) {
                if (embedded != null && dialog == null) {
                    embedded.removeAllViews()
                    val theme = AppDialog(activity).theme
                    embedded.addView(theme.label(message, 13f))
                    if (canRetry) {
                        val retry = theme.action("重试") {}
                        retry.setOnClickListener {
                            retry.isEnabled = false
                            show(track, title, embedded)
                        }
                        embedded.addView(retry)
                    }
                }
                toast(message)
            }
            when (result) {
                is ContactRead.Style -> style(editor(), result.text)
                is ContactRead.Profile -> profile(editor(), result.facts, result.unconfirmed)
                ContactRead.Problem.DISABLED -> problem("请先打开「口吻与档案」总开关")
                ContactRead.Problem.CONNECTION, ContactRead.Problem.FORMAT -> {
                    val message = if (result == ContactRead.Problem.FORMAT) "${label}数据格式错误" else "${label}暂时不可读，设置服务连接失败"
                    problem(message, canRetry = true)
                }
            }
        }
    }

    fun dismiss() { ++readRevision; reading?.cancel(); dialog?.close() }

    private suspend fun request(method: String, args: Bundle): Bundle = try {
        val result = store(method, args) ?: error("设置服务暂时不可用")
        if (method == "memory_profile_review_all") {
            val candidateCount = args.getString("candidates")?.toByteArray(Charsets.UTF_8)?.size ?: 0
            val sourceCount = args.getString("sources")?.toByteArray(Charsets.UTF_8)?.size ?: 0
            val confirmed = result.getString("confirmed")?.let(::JSONArray)?.length() ?: 0
            val failures = result.getString("failures")?.let(::JSONArray)?.length() ?: 0
            MoodLog.i("CONTACT_EDITOR_BATCH_REVIEW_RESPONSE saved=${result.getBoolean("saved")} " +
                "count=${result.getInt("count")} confirmed=$confirmed failures=$failures " +
                "candidateBytes=$candidateCount sourceBytes=$sourceCount")
        }
        result
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        MoodLog.w("CONTACT_EDITOR_WRITE_FAILED method=$method error=${error.javaClass.simpleName}")
        throw error
    }

    private suspend fun evidence(fact: MemoryFact? = null, candidate: UnconfirmedProfileFact? = null): ProfileFactEvidence {
        require((fact == null) != (candidate == null))
        val args = Bundle().apply {
            fact?.let { putString("fact", it.json().toString()) }
            candidate?.let { putString("candidate", it.json().toString()) }
        }
        val raw = request("memory_profile_evidence", args).getString("evidence")
            ?: error("未收到依据")
        return ProfileFactEvidence.read(org.json.JSONObject(raw))
    }

    private suspend fun evidenceSources(candidates: List<UnconfirmedProfileFact>): List<ProfileSource> {
        val ids = candidates.flatMapTo(linkedSetOf()) { it.evidenceIds() }
        // Saved attribution and evidence are also merged by the service. Missing history must not
        // prevent an explicit manual confirmation, or require a separate IPC for every candidate.
        val originals = try { readSources(ids) }
            catch (error: CancellationException) { throw error }
            catch (_: Exception) { emptyList() }
        return originals.filter { it.id in ids }.distinctBy { it.id }.map { message ->
            val excerpt = if (message.image == null) message.text.take(160) else null
            ProfileSource(message.id, message.speaker, message.time, excerpt,
                complete = message.complete && excerpt?.length == message.text.length, voice = message.voice)
        }
    }

    private fun style(editor: Editor, original: String) {
        val input = editor.input(original, MemoryStorage.STYLE_MAX_CHARS, "我的口吻").apply {
            minLines = 4
            maxLines = 8
        }
        val count = TextView(editor.context).apply {
            gravity = Gravity.END
            editor.style?.bodyText(this, secondary = true)
        }
        fun countChars() { count.text = "${input.length()} / ${MemoryStorage.STYLE_MAX_CHARS} 字" }
        countChars()
        input.doAfterTextChanged { countChars() }
        editor.body.addView(input)
        editor.body.addView(count)
        fun dirty() = input.text.toString() != original
        editor.open("保存", ::dirty) {
            if (!dirty()) { editor.dismiss(); return@open }
            val text = input.text.toString()
            editor.confirm("保存口吻", SAVE_MESSAGE, "保存") {
                editor.write({
                    val result = request("memory_style_save", Bundle().apply {
                        putString("expected", original)
                        putString("text", text)
                    })
                    requireNotNull(result.getString("style")) { "未收到保存结果" }
                }) { saved ->
                    toast("口吻已保存，共 ${saved.length} 字")
                    editor.dismiss()
                }
            }
        }
    }

    private class FactRow(var fact: MemoryFact, val input: EditText, val important: ProfileFlagToggle,
        val longTerm: ProfileFlagToggle, val header: TextView, val view: LinearLayout, var pinButton: Button? = null) {
        // 成员筛选刷新时用 label 更新显示文本；header 就是它。
        val label: TextView get() = header
        fun changed() = input.text.toString() != fact.text || important.checked != fact.important ||
            longTerm.checked != fact.isLongTerm
    }

    private fun profile(editor: Editor, facts: List<MemoryFact>, unconfirmed: List<UnconfirmedProfileFact>) {
        val rows = mutableListOf<FactRow>()
        fun dp(value: Int) = editor.style?.theme?.dp(value) ?:
            (value * editor.context.resources.displayMetrics.density).toInt()
        var selectedMember: String? = null
        var selectedTopic: String? = null
        var selectedFreshness: FactFreshness? = null
        var memberQuery = ""
        var fuzzy = false
        var memberNames = profileFactMembers(facts).associate { it.speaker to it.name }
        // Keep these inputs outside filterBar: rebuilding chips must never replace a focused input.
        val memberSearchInput = editor.input("", 256, "搜索成员昵称 / wxid").apply {
            hint = "搜索成员昵称 / wxid"
            inputType = InputType.TYPE_CLASS_TEXT
            isSingleLine = true
            minHeight = dp(48)
        }
        val fuzzySwitch = Switch(editor.context).apply {
            text = "模糊搜索"
            isChecked = false
            isSaveEnabled = false
            minHeight = dp(48)
            editor.style?.bodyText(this)
        }
        val memberSearch = LinearLayout(editor.context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (memberNames.isNotEmpty()) View.VISIBLE else View.GONE
            addView(memberSearchInput, LinearLayout.LayoutParams(-1, -2))
            addView(fuzzySwitch, LinearLayout.LayoutParams(-1, -2))
        }
        editor.body.addView(memberSearch)
        val filterBar = LinearLayout(editor.context).apply { orientation = LinearLayout.VERTICAL }
        editor.body.addView(filterBar)
        val filterCount = TextView(editor.context).apply {
            editor.style?.bodyText(this, secondary = true)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        editor.body.addView(filterCount)
        val groupProfile = memberNames.isNotEmpty()
        val candidateCards = linkedMapOf<UnconfirmedProfileFact, LinearLayout>()
        val candidateLabels = mutableMapOf<UnconfirmedProfileFact, TextView>()
        val candidateMembers = mutableMapOf<UnconfirmedProfileFact, ProfileCandidateMembers>()
        val review = LinearLayout(editor.context).apply { orientation = LinearLayout.VERTICAL }
        val reviewTitle = TextView(editor.context).apply { editor.style?.bodyText(this, secondary = true) }
        review.addView(reviewTitle)
        fun visibleCandidates() = candidateCards.filterValues { it.visibility == View.VISIBLE }.keys.toList()
        fun removeReviewed(candidate: UnconfirmedProfileFact) {
            candidateMembers.remove(candidate)
            candidateLabels.remove(candidate)
            candidateCards.remove(candidate)?.let { card ->
                card.visibility = View.GONE
                review.removeView(card)
            }
        }
        var confirmVisible: () -> Unit = {}
        var updateReviewedFacts: (List<MemoryFact>) -> Unit = {}
        val reviewAll = editor.button("一键写入") { confirmVisible() }.also(review::addView)
        editor.body.addView(review)
        fun updateReview() {
            candidateCards.forEach { (candidate, card) ->
                val matches = candidateMembers[candidate]?.matches(selectedMember, memberQuery, fuzzy, memberNames)
                    ?: memberQuery.isBlank()
                card.visibility = if (matches) View.VISIBLE else View.GONE
            }
            val visibleCount = visibleCandidates().size
            reviewTitle.text = "待确认 · $visibleCount 条\n以下候选未写入档案，请核对聊天原文。"
            reviewAll.text = "一键写入 $visibleCount 条"
            reviewAll.visibility = if (visibleCount == 0) View.GONE else View.VISIBLE
            review.visibility = if (visibleCount == 0) View.GONE else View.VISIBLE
        }
        confirmVisible = {
            val selected = visibleCandidates()
            if (selected.isNotEmpty()) {
                MoodLog.i("CONTACT_EDITOR_BATCH_REVIEW_OPEN candidates=${selected.size}")
                val summary = selected.take(6).joinToString("\n") { "${it.topic}：${it.text}" } +
                    if (selected.size > 6) "\n另有 ${selected.size - 6} 条" else ""
                editor.confirm("一键写入 ${selected.size} 条待确认档案？", summary, "全部写入") {
                    MoodLog.i("CONTACT_EDITOR_BATCH_REVIEW_CONFIRMED candidates=${selected.size}")
                    editor.write({
                        val originals = evidenceSources(selected)
                        val result = request("memory_profile_review_all", Bundle().apply {
                            putString("candidates", JSONArray(selected.map { it.json() }).toString())
                            putString("sources", JSONArray(originals.map { it.json() }).toString())
                        })
                        check(result.getBoolean("saved")) { "未收到批量确认结果" }
                        val confirmed = JSONArray(requireNotNull(result.getString("confirmed"))).let { values ->
                            (0 until values.length()).map { values.getString(it) }.toSet()
                        }
                        val failures = JSONArray(requireNotNull(result.getString("failures"))).let { values ->
                            (0 until values.length()).map(values::getJSONObject).associate {
                                it.getString("candidate") to it.getString("reason")
                            }
                        }
                        check(confirmed.size == result.getInt("count") && confirmed.intersect(failures.keys).isEmpty() &&
                            (confirmed + failures.keys).toSet() == selected.map { it.key }.toSet()) {
                            "批量确认结果不完整，请刷新后核对"
                        }
                        // Refresh independently of the write result: a read failure must not make saved cards retryable.
                        val savedFacts = if (confirmed.isEmpty()) null else try {
                            val fresh = request("memory_edit_get", Bundle().apply { putString("track", LearningTrack.PROFILE.name) })
                            val values = JSONArray(requireNotNull(fresh.getString("facts")))
                            (0 until values.length()).map { MemoryFact.read(values.getJSONObject(it)) }
                        } catch (error: CancellationException) { throw error }
                        catch (_: Exception) { null }
                        Triple(confirmed, failures, savedFacts)
                    }) { (confirmed, failures, savedFacts) ->
                        selected.filter { it.key in confirmed }.forEach(::removeReviewed)
                        if (savedFacts != null) updateReviewedFacts(savedFacts) else updateReview()
                        toast(buildString {
                            append("已写入 ${confirmed.size} 条档案")
                            if (failures.isNotEmpty()) append("，${failures.size} 条失败：${failures.values.first()}")
                            if (confirmed.isNotEmpty() && savedFacts == null) append("，档案列表暂未刷新")
                        })
                    }
                }
            }
        }
        if (unconfirmed.isNotEmpty()) {
            for (candidate in unconfirmed) {
                val card = LinearLayout(editor.context).apply { orientation = LinearLayout.VERTICAL }
                candidateCards[candidate] = card
                card.addView(TextView(editor.context).apply {
                    text = "待确认 · ${candidate.topic}\n${candidate.text}\n${candidate.reason} · 待核对消息 ${candidate.sourceIds.sorted().joinToString("、")}"
                    editor.style?.bodyText(this, secondary = true)
                })
                card.addView(TextView(editor.context).apply {
                    text = "成员信息读取中…"
                    visibility = if (groupProfile) View.VISIBLE else View.GONE
                    editor.style?.bodyText(this, secondary = true)
                    candidateLabels[candidate] = this
                })
                val actions = LinearLayout(editor.context).apply { gravity = Gravity.END }
                actions.addView(editor.button("查看依据") {
                    editor.showEvidence("查看依据") { evidence(candidate = candidate) }
                })
                actions.addView(editor.button("确认写入") {
                    editor.confirm("确认写入这条档案？", "${candidate.topic}：${candidate.text}", "确认写入") {
                        editor.write({
                            val result = request("memory_profile_review", Bundle().apply {
                                putString("candidate", candidate.json().toString())
                                putString("decision", "confirm")
                                putString("sources", JSONArray(evidenceSources(listOf(candidate)).map { it.json() }).toString())
                            })
                            check(result.getBoolean("saved")) { "未收到确认结果" }
                        }) {
                            removeReviewed(candidate)
                            updateReview()
                            toast("已确认写入档案")
                            editor.dismiss()
                        }
                    }
                })
                actions.addView(editor.button("忽略", destructive = true) {
                    editor.confirm("忽略这条候选？", "忽略后不会写入档案。", "忽略", destructive = true) {
                        editor.write({
                            val result = request("memory_profile_review", Bundle().apply {
                                putString("candidate", candidate.json().toString())
                                putString("decision", "ignore")
                                putString("sources", "[]")
                            })
                            check(result.getBoolean("saved")) { "未收到忽略结果" }
                        }) {
                            removeReviewed(candidate)
                            updateReview()
                            toast("已忽略这条候选")
                            editor.dismiss()
                        }
                    }
                })
                card.addView(actions)
                review.addView(card)
            }
        }
        updateReview()
        val empty = TextView(editor.context).apply {
            text = "还没有整理出档案。"
            editor.style?.bodyText(this, secondary = true)
        }
        editor.body.addView(empty)
        val addForm = LinearLayout(editor.context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        val addTopic = editor.input("", ManualProfileFact.MAX_TOPIC_CHARS, "事实主题").apply {
            hint = "事实主题"
        }
        val addText = editor.input("", FactEdit.MAX_CHARS, "事实内容").apply {
            hint = "例如：对花生过敏"
            minLines = 2
            maxLines = 4
        }
        val addImportant = ProfileFlagToggle(editor.context, "重要", "重要（优先级标记）", editor.style,
            minimalSurface = editor.isEmbedded)
        val addLongTerm = ProfileFlagToggle(editor.context, "长期有效", "长期有效", editor.style,
            minimalSurface = editor.isEmbedded)
        addForm.addView(TextView(editor.context).apply {
            text = "新增事实与手写联系人背景分开保存。保存前会再次确认。"
            editor.style?.bodyText(this, secondary = true)
        })
        addForm.addView(addTopic)
        addForm.addView(addText)
        addForm.addView(LinearLayout(editor.context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(addImportant, LinearLayout.LayoutParams(0, -2, 1f))
            addView(addLongTerm, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(8) })
        })
        editor.body.addView(addForm)
        var saveNew: () -> Unit = {}
        val addAction = editor.button("新增事实") {
            addForm.visibility = if (addForm.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            if (addForm.visibility == View.VISIBLE) addTopic.requestFocus()
        }
        editor.body.addView(addAction)
        val filteredEmpty = TextView(editor.context).apply {
            text = "当前筛选没有档案。"
            editor.style?.bodyText(this, secondary = true)
        }
        editor.body.addView(filteredEmpty)
        fun updateCount() {
            val visibleCount = rows.count { it.view.visibility == View.VISIBLE }
            empty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
            filteredEmpty.visibility = if (rows.isEmpty() || visibleCount > 0) View.GONE else View.VISIBLE
            filterBar.visibility = if (rows.isEmpty()) View.GONE else View.VISIBLE
            filterCount.visibility = if (rows.isEmpty()) View.GONE else View.VISIBLE
            filterCount.text = "当前显示 $visibleCount / ${rows.size} 条"
            val filtered = selectedMember != null || selectedTopic != null || selectedFreshness != null || memberQuery.isNotBlank()
            editor.setTitle("${editor.heading}（${if (filtered) visibleCount else rows.size} 条）")
        }
        fun heading(fact: MemoryFact): String {
            val topic = if (fact.speaker.startsWith("群成员 · ")) "${profileFactTopic(fact)}（群成员 · ${
                fact.memberName.takeIf(String::isNotBlank)?.let { "$it · " }.orEmpty()
            }${fact.wxid ?: fact.speaker.removePrefix("群成员 · ")})"
                else profileFactTopic(fact)
            val labels = listOfNotNull(if (fact.important) "重要" else null,
                if (fact.entryId.isNotBlank()) "用户新增事实" else null).joinToString(" · ")
            val freshness = MemoryFreshness.info(fact)
            val dateKind = if (fact.entryId.isNotBlank()) "录入" else "来源"
            val sources = fact.origins.map { it.label }.distinct()
            val conflict = fact.conflicts.takeIf { it.isNotEmpty() }
                ?.let { "\n另有 ${it.size} 条群/私聊来源存在不同结论，编辑后会统一覆盖" }.orEmpty()
            return "${labels.takeIf { it.isNotBlank() }?.let { "$it · " }.orEmpty()}$topic\n${freshness.label} · $dateKind ${MemoryFreshness.dateLabel(fact.time)}" +
                sources.takeIf { it.isNotEmpty() }?.let { "\n来源：${it.joinToString("；")}" }.orEmpty() + conflict
        }
        var refreshRows: () -> Unit = {}
        fun filterChip(label: String, selected: Boolean, onClick: () -> Unit) =
            TextView(editor.context).apply {
                text = label
                gravity = Gravity.CENTER
                val theme = editor.style?.theme
                val density = resources.displayMetrics.density
                val horizontal = theme?.dp(10) ?: (10 * density).toInt()
                val vertical = theme?.dp(7) ?: (7 * density).toInt()
                minHeight = theme?.dp(40) ?: (40 * density).toInt()
                isSelected = selected
                setTypeface(typeface, if (selected) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
                setPadding(horizontal, vertical, horizontal, vertical)
                if (theme != null) {
                    editor.style?.bodyText(this, secondary = !selected)
                    background = theme.shape(if (selected) PanelColor.alpha(theme.soft, 0.16f) else Color.TRANSPARENT,
                        12, PanelColor.alpha(theme.border, 0.28f))
                }
                setOnClickListener { onClick() }
            }
        fun addFilterRow(title: String, options: List<Pair<String, Boolean>>, select: (Int) -> Unit) {
            filterBar.addView(TextView(editor.context).apply {
                text = title
                editor.style?.bodyText(this, secondary = true)
            })
            val row = LinearLayout(editor.context).apply { orientation = LinearLayout.HORIZONTAL }
            options.forEachIndexed { index, (label, selected) ->
                row.addView(filterChip(label, selected) { select(index) })
            }
            filterBar.addView(HorizontalScrollView(editor.context).apply {
                isHorizontalScrollBarEnabled = false
                addView(row)
            })
        }
        fun rebuildFilters() {
            val currentFacts = rows.map { it.fact }
            filterBar.removeAllViews()
            if (currentFacts.isEmpty()) return
            val members = profileFactMembers(currentFacts)
            if (members.isNotEmpty()) {
                val memberFactCount = members.sumOf { it.count }
                val options = listOf(null to "全部成员 $memberFactCount") + members.map { it.speaker to "${it.name} ${it.count}" }
                addFilterRow("按成员", options.map { (member, label) -> label to (selectedMember == member) }) { index ->
                    selectedMember = options[index].first
                    refreshRows()
                }
            }
            val groups = profileFactGroups(currentFacts)
            val topics = listOf(null to "全部 ${currentFacts.size}") + groups.map { it.topic to "${it.topic} ${it.facts.size}" }
            addFilterRow("按分组", topics.map { (topic, label) -> label to (selectedTopic == topic) }) { index ->
                selectedTopic = topics[index].first
                refreshRows()
            }
            val freshnessOptions = listOf<Pair<FactFreshness?, String>>(
                null to "全部 ${currentFacts.size}",
                FactFreshness.EXPIRED to "已过期 ${currentFacts.count { MemoryFreshness.info(it).state == FactFreshness.EXPIRED }}",
                FactFreshness.CONFIRMED to "已确认 ${currentFacts.count { MemoryFreshness.info(it).state == FactFreshness.CONFIRMED }}",
                FactFreshness.FRESH to "新鲜 ${currentFacts.count { MemoryFreshness.info(it).state == FactFreshness.FRESH }}",
            )
            addFilterRow("按新鲜度", freshnessOptions.map { (freshness, label) ->
                label to (selectedFreshness == freshness)
            }) { index ->
                selectedFreshness = freshnessOptions[index].first
                refreshRows()
            }
        }
        refreshRows = {
            val currentFacts = rows.map { it.fact }
            memberNames = profileFactMembers(currentFacts).associate { it.speaker to it.name }
            memberSearch.visibility = if (memberNames.isNotEmpty()) View.VISIBLE else View.GONE
            if (selectedMember != null && currentFacts.none { it.speaker == selectedMember }) selectedMember = null
            val visibleFacts = filterProfileFacts(currentFacts, selectedTopic, selectedFreshness, member = selectedMember)
                .filter { fact -> profileMemberQueryMatches(memberQuery,
                    fact.memberName.takeIf(String::isNotBlank) ?: memberNames[fact.speaker], fact.speaker, fuzzy) }.toSet()
            rows.forEach { row ->
                row.view.visibility = if (row.fact in visibleFacts) View.VISIBLE else View.GONE
                val topic = profileFactDisplayTopic(row.fact, selectedMember)
                val freshness = MemoryFreshness.info(row.fact)
                row.label.text = "$topic\n${freshness.label} · 来源 ${MemoryFreshness.dateLabel(row.fact.time)}" +
                    row.fact.origins.map { it.label }.distinct().takeIf { it.isNotEmpty() }
                        ?.let { "\n来源：${it.joinToString("；")}" }.orEmpty() +
                    row.fact.conflicts.takeIf { it.isNotEmpty() }?.let { conflicts ->
                        "\n存在不同来源结论：${conflicts.joinToString("；") { "${it.source} · ${it.text}" }}"
                    }.orEmpty()
                row.input.contentDescription = topic
            }
            updateReview()
            updateCount()
            rebuildFilters()
        }
        memberSearchInput.doAfterTextChanged {
            memberQuery = it?.toString().orEmpty()
            refreshRows()
        }
        fuzzySwitch.setOnCheckedChangeListener { _, checked ->
            fuzzy = checked
            refreshRows()
        }
        fun commit(edits: List<FactEdit>) {
            editor.write({
                val args = Bundle().apply { putString("edits", JSONArray(edits.map { it.json() }).toString()) }
                check(request("memory_facts_save", args).getBoolean("saved")) { "未收到保存结果" }
            }) {
                for (edit in edits) {
                    val row = rows.first { it.fact.key == edit.expected.key }
                    val value = edit.replacement
                    if (value == null) {
                        editor.body.removeView(row.view)
                        rows.remove(row)
                    } else {
                        row.fact = value
                        row.header.text = heading(value)
                        row.input.setText(value.text)
                        row.important.checked = value.important
                        row.longTerm.checked = value.isLongTerm
                        row.pinButton?.text = if (value.important) "取消置顶" else "置顶"
                    }
                }
                refreshRows()
                toast(if (edits.singleOrNull()?.text == null && edits.size == 1) "已删除这条档案" else "已保存 ${edits.size} 条档案")
            }
        }
        fun save(changed: List<FactRow>) {
            val invalid = changed.firstOrNull { it.input.text.toString().trim().length !in 1..FactEdit.MAX_CHARS }
            if (invalid != null) {
                invalid.input.requestFocus()
                invalid.input.error = "请输入 1～${FactEdit.MAX_CHARS} 字，移除条目请点「删除」"
                return
            }
            val edits = changed.map { FactEdit(it.fact, it.input.text.toString(), it.important.checked, it.longTerm.checked) }
            editor.confirm("保存 ${edits.size} 条档案", SAVE_MESSAGE, "保存") { commit(edits) }
        }
        fun addFactRow(fact: MemoryFact) {
            val view = LinearLayout(editor.context).apply { orientation = LinearLayout.VERTICAL }
            val topic = profileFactDisplayTopic(fact)
            val freshness = MemoryFreshness.info(fact)
            val header = TextView(editor.context).apply {
                text = heading(fact)
                editor.style?.bodyText(this, secondary = freshness.requiresConfirmation)
                if (freshness.requiresConfirmation) setTextColor(0xffb26a00.toInt())
            }
            view.addView(header)
            val input = editor.input(fact.text, FactEdit.MAX_CHARS, topic)
            view.addView(input)
            val important = ProfileFlagToggle(editor.context, "重要", "重要（优先级标记）", editor.style,
                fact.important, editor.isEmbedded)
            val longTerm = ProfileFlagToggle(editor.context, "长期有效", "长期有效", editor.style,
                fact.isLongTerm, editor.isEmbedded)
            view.addView(LinearLayout(editor.context).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(important, LinearLayout.LayoutParams(0, -2, 1f))
                addView(longTerm, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(8) })
            })
            val row = FactRow(fact, input, important, longTerm, header, view)
            rows.add(row)
            val actionButtons = mutableListOf<Button>()
            actionButtons += editor.button("查看依据") {
                editor.showEvidence("查看依据") { evidence(fact = row.fact) }
            }
            val history = row.fact.historyWithCurrent()
            if (history.size > 1) actionButtons += editor.button("版本 ${history.size}") {
                val previous = history.dropLast(1).asReversed().filterNot {
                    it.text == row.fact.text && it.messageId == row.fact.messageId && it.time == row.fact.time
                }
                AppDialog.builder(editor.context).setTitle("选择要恢复的历史版本")
                    .setItems(previous.map { "${MemoryFreshness.dateLabel(it.time)} · ${it.text}" }.toTypedArray()) { _, index ->
                        val version = previous[index]
                        editor.confirm("恢复这个历史版本？", "${topic}：${version.text}", "恢复") {
                            editor.write({
                                val result = request("memory_fact_restore", Bundle().apply {
                                    putString("expected", row.fact.json().toString())
                                    putString("versionId", version.id)
                                })
                                MemoryFact.read(JSONObject(requireNotNull(result.getString("fact"))))
                            }) { restored ->
                                row.fact = restored
                                row.input.setText(restored.text)
                                toast("已恢复历史版本")
                                editor.dismiss()
                            }
                        }
                    }.show()
            }
            if (freshness.requiresConfirmation) actionButtons += editor.button("仍有效") {
                val currentTopic = profileFactDisplayTopic(row.fact, selectedMember)
                editor.confirm("确认这条档案仍有效？", "$currentTopic：${row.fact.text}", "仍有效") {
                    editor.write({
                        val result = request("memory_fact_keep", Bundle().apply {
                            putString("expected", row.fact.json().toString())
                        })
                        MemoryFact.read(JSONObject(requireNotNull(result.getString("fact"))))
                    }) { kept ->
                        row.fact = kept
                        toast("已确认仍有效")
                        editor.dismiss()
                    }
                }
            }
            actionButtons += editor.button("删除", destructive = true) {
                val currentTopic = profileFactDisplayTopic(row.fact, selectedMember)
                editor.confirm("删除这条档案？", "$currentTopic：${row.fact.text}", "删除", destructive = true) {
                    commit(listOf(FactEdit(row.fact, null)))
                }
            }
            row.pinButton = editor.button(if (fact.important) "取消置顶" else "置顶") {
                row.important.checked = !row.important.checked
                save(listOf(row))
            }
            actionButtons += requireNotNull(row.pinButton)
            actionButtons += editor.button("保存") { if (row.changed()) save(listOf(row)) }
            val actions = LinearLayout(editor.context).apply { orientation = LinearLayout.VERTICAL }
            val gap = dp(4)
            actionButtons.chunked(3).forEachIndexed { rowIndex, buttons ->
                actions.addView(LinearLayout(editor.context).apply {
                    gravity = Gravity.CENTER
                    isBaselineAligned = false
                    buttons.forEachIndexed { index, button ->
                        button.apply {
                            gravity = Gravity.CENTER
                            setHorizontallyScrolling(false)
                            minHeight = maxOf(minHeight, dp(48))
                        }
                        addView(button, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                            if (index > 0) marginStart = gap
                        })
                    }
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (rowIndex > 0) topMargin = gap
                })
            }
            view.addView(actions)
            editor.body.addView(view)
        }
        updateReviewedFacts = { saved ->
            val byKey = saved.associateBy { it.key }
            for (row in rows.toList()) {
                // Leave unsaved inputs and their revision untouched, so saving cannot clobber a newer fact.
                if (!row.changed() && byKey[row.fact.key] != row.fact) {
                    editor.body.removeView(row.view)
                    rows.remove(row)
                }
            }
            val shownKeys = rows.mapTo(hashSetOf()) { it.fact.key }
            val shownOrigins = rows.flatMap { it.fact.origins }.mapTo(hashSetOf()) { it.contact to it.factKey }
            for (fact in sortProfileFacts(saved)) {
                if (fact.key !in shownKeys && fact.origins.none { (it.contact to it.factKey) in shownOrigins }) addFactRow(fact)
            }
            refreshRows()
        }
        for (fact in sortProfileFacts(facts)) addFactRow(fact)
        saveNew = {
            val topic = addTopic.text.toString().trim()
            val text = addText.text.toString().trim()
            if (topic.length !in 1..ManualProfileFact.MAX_TOPIC_CHARS) {
                addTopic.error = "请输入 1～${ManualProfileFact.MAX_TOPIC_CHARS} 字主题"
            } else if (text.length !in 1..FactEdit.MAX_CHARS) {
                addText.error = "请输入 1～${FactEdit.MAX_CHARS} 字事实"
            } else {
                editor.confirm("确认新增事实？", "$topic：$text\n\n保存后会作为独立的用户事实使用。", "保存") {
                    val entryId = java.util.UUID.randomUUID().toString()
                    editor.write({
                        val result = request("memory_fact_add", Bundle().apply {
                            putString("entryId", entryId)
                            putString("topic", topic)
                            putString("text", text)
                            putBoolean("important", addImportant.checked)
                            putBoolean("longTerm", addLongTerm.checked)
                        })
                        check(result.getBoolean("saved")) { "未收到保存结果" }
                        MemoryFact.read(JSONObject(requireNotNull(result.getString("fact"))))
                    }) {
                        toast("已新增事实")
                        editor.dismiss()
                    }
                }
            }
        }
        addForm.addView(LinearLayout(editor.context).apply {
            gravity = Gravity.END
            addView(editor.button("取消") {
                addTopic.setText("")
                addText.setText("")
                addImportant.checked = false
                addLongTerm.checked = false
                addForm.visibility = View.GONE
            })
            addView(editor.button("保存新增") { saveNew() })
        })
        refreshRows()
        fun hasNewDraft() = addForm.visibility == View.VISIBLE &&
            (addTopic.text.isNotBlank() || addText.text.isNotBlank() || addImportant.checked || addLongTerm.checked)
        editor.open("保存全部", { rows.any { it.changed() } || hasNewDraft() }) {
            val changed = rows.filter { it.changed() }
            if (changed.isNotEmpty()) save(changed) else if (hasNewDraft()) saveNew() else editor.dismiss()
        }
        if (unconfirmed.isNotEmpty()) editor.readCandidateMembers(unconfirmed) { candidate, members ->
            if (candidate !in candidateCards) return@readCandidateMembers
            candidateMembers[candidate] = members
            candidateLabels[candidate]?.apply {
                text = members.label
                visibility = if (groupProfile || members.speakers.isNotEmpty()) View.VISIBLE else View.GONE
            }
            updateReview()
        }
    }

    private inner class Editor(val heading: String, private val embedded: LinearLayout? = null,
        private val refresh: () -> Unit, val style: AppDialog? = AppDialog.forHost(activity)) {
        private val window = if (embedded == null) object : AlertDialog(activity, style?.platformTheme ?: 0) {
            override fun cancel() { this@Editor.cancel() }
        } else null
        val context get() = window?.context ?: activity
        private val header = style?.title(heading)
        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            if (style == null) {
                val pad = (20 * resources.displayMetrics.density).toInt()
                setPadding(pad, pad / 2, pad, 0)
            } else style.spaceItems(this)
            isFocusableInTouchMode = true
        }
        private var dirty: () -> Boolean = { false }
        private var confirmation: AlertDialog? = null
        private var evidenceDialog: AlertDialog? = null
        private var evidenceJob: Job? = null
        private var candidateMembersJob: Job? = null
        private var writing = false
        private var closed = false
        private var saveButton: TextView? = null
        val isEmbedded get() = embedded != null
        val isShowing get() = !closed && (window?.isShowing ?: current())
        fun hasChanges() = writing || dirty()

        init {
            if (window != null) {
                window.setTitle(heading)
                header?.let(window::setCustomTitle)
                val scroll = ScrollView(context).apply { addView(body) }
                window.setView(style?.content(scroll) ?: scroll)
                window.setOnDismissListener { candidateMembersJob?.cancel(); confirmation?.dismiss(); evidenceDialog?.dismiss() }
            } else {
                embedded?.removeAllViews()
                header?.let { embedded?.addView(it) }
                embedded?.addView(body, LinearLayout.LayoutParams(-1, -2))
            }
        }

        fun setTitle(title: CharSequence?) { window?.setTitle(title); header?.text = title }
        fun dismiss() {
            candidateMembersJob?.cancel()
            evidenceJob?.cancel()
            evidenceDialog?.dismiss()
            if (embedded == null) close()
            else { dirty = { false }; body.post { refresh() } }
        }
        fun close() { closed = true; candidateMembersJob?.cancel(); evidenceJob?.cancel(); evidenceDialog?.dismiss(); confirmation?.dismiss(); window?.dismiss() }

        fun readCandidateMembers(candidates: List<UnconfirmedProfileFact>, update: (UnconfirmedProfileFact, ProfileCandidateMembers) -> Unit) {
            candidateMembersJob?.cancel()
            candidateMembersJob = scope.launch {
                val originals = try {
                    readSources(candidates.flatMap { it.sourceIds }.filter { it > 0 }.toSet()).associateBy { it.id }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { emptyMap() }
                for (candidate in candidates) {
                    if (!isShowing || !current() || dialog !== this@Editor) return@launch
                    val saved = try { evidence(candidate = candidate).sources }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { candidate.sourceIds.map { ProfileSource(it) } }
                    if (!isShowing || !current() || dialog !== this@Editor) return@launch
                    val sources = saved.map { source -> originals[source.id]?.let(source::withOriginal) ?: source }
                    update(candidate, profileCandidateMembers(candidate, sources))
                }
            }
        }

        /** Evidence is a separate window, so opening it never rebuilds or replaces editor inputs. */
        fun showEvidence(title: String, load: suspend () -> ProfileFactEvidence) {
            if (writing || !current()) return
            evidenceJob?.cancel()
            evidenceDialog?.dismiss()
            evidenceJob = scope.launch {
                try {
                    var value = load()
                    val originals = readSources(value.sources.map { it.id }.filter { it > 0 }.toSet())
                        .associateBy { it.id }
                    if (originals.isNotEmpty()) value = value.copy(sources = value.sources.map { source ->
                        originals[source.id]?.let(source::withOriginal) ?: source
                    })
                    if (!isShowing || !current()) return@launch
                    val text = TextView(context).apply {
                        text = value.description()
                        setTextIsSelectable(true)
                        style?.bodyText(this)
                    }
                    val scroll = ScrollView(context).apply { addView(text) }
                    evidenceDialog = AppDialog.builder(context).setTitle(title).setView(scroll)
                        .setPositiveButton("关闭", null).show()
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { if (isShowing) toast("依据读取失败：${e.message ?: "原文未保存"}") }
            }
        }

        fun input(original: String, max: Int, label: String) = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            gravity = Gravity.TOP or Gravity.START
            textSize = 14f
            contentDescription = label
            isSaveEnabled = false
            setText(original)
            filters = arrayOf(InputFilter.LengthFilter(max))
            style?.input(this)
            val panelStyle = style
            if (isEmbedded && panelStyle != null) {
                fun surface(focused: Boolean) = panelStyle.theme.shape(
                    PanelColor.alpha(panelStyle.theme.soft, 0.10f), 12,
                    PanelColor.alpha(if (focused) panelStyle.theme.accent else panelStyle.theme.border, 0.28f))
                background = surface(false)
                setOnFocusChangeListener { _, focused -> background = surface(focused) }
            }
        }

        fun button(label: String, destructive: Boolean = false, action: () -> Unit) =
            Button(context, null, android.R.attr.borderlessButtonStyle).apply {
                text = label
                style?.button(this, destructive)
                setOnClickListener { action() }
            }

        fun open(action: String, hasChanges: () -> Boolean, save: () -> Unit) {
            dirty = hasChanges
            if (window == null) {
                saveButton = button(action) { save() }.also { embedded?.addView(it) }
                return
            }
            window.setButton(AlertDialog.BUTTON_POSITIVE, action, null as DialogInterface.OnClickListener?)
            window.setButton(AlertDialog.BUTTON_NEGATIVE, "关闭", null as DialogInterface.OnClickListener?)
            window.setCanceledOnTouchOutside(true)
            style?.decorate(window)
            window.show()
            window.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { save() }
            window.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener { cancel() }
        }

        private fun cancel() {
            if (writing) return
            if (!dirty()) close()
            else confirm("放弃本次修改？", null, "放弃", destructive = true) { close() }
        }

        fun confirm(title: String, message: String?, action: String, destructive: Boolean = false, confirmed: () -> Unit) {
            if (writing || confirmation?.isShowing == true || !current()) return
            confirmation = AppDialog.builder(context, destructive).setTitle(title).setMessage(message)
                .setNegativeButton("取消", null)
                .setPositiveButton(action) { _, _ -> if (isShowing && current()) confirmed() }.show()
        }

        private fun enable(view: View, enabled: Boolean) {
            if (view is ViewGroup) for (i in 0 until view.childCount) enable(view.getChildAt(i), enabled)
            else if (view is EditText || view is Button) view.isEnabled = enabled
        }

        fun <T> write(operation: suspend () -> T, success: (T) -> Unit) {
            if (writing) return
            writing = true
            enable(body, false)
            saveButton?.isEnabled = false
            window?.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = false
            window?.getButton(AlertDialog.BUTTON_NEGATIVE)?.isEnabled = false
            scope.launch {
                try {
                    val result = operation()
                    if (isShowing && current()) { success(result); onSaved() }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { if (isShowing) toast("保存失败：${e.message ?: "写入本地存储失败"}") }
                finally {
                    writing = false
                    enable(body, true)
                    saveButton?.isEnabled = true
                    window?.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = true
                    window?.getButton(AlertDialog.BUTTON_NEGATIVE)?.isEnabled = true
                }
            }
        }
    }

    private fun toast(message: String) = Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
    private companion object {
        const val SAVE_MESSAGE = "保存后立即生效，并会用于后续生成的回复。确定保存吗？"
    }
}

/** A host-independent checkable chip; it avoids the host's CheckBox drawable and width defaults. */
private class ProfileFlagToggle(
    context: android.content.Context,
    private val label: String,
    accessibleLabel: String,
    style: AppDialog?,
    initialChecked: Boolean = false,
    private val minimalSurface: Boolean = false,
) : Button(context, null, android.R.attr.borderlessButtonStyle) {
    private val density = resources.displayMetrics.density
    private val accent = style?.theme?.accent ?: resolveColor(android.R.attr.colorAccent, 0xff20685c.toInt())
    private val ink = style?.theme?.ink ?: resolveColor(android.R.attr.textColorPrimary, 0xff182b24.toInt())
    private val muted = style?.theme?.muted ?: resolveColor(android.R.attr.textColorSecondary, 0xff586b62.toInt())
    private val surface = style?.theme?.card ?: resolveColor(android.R.attr.colorBackground,
        if (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES)
            0xff1c2a24.toInt() else 0xfffcfdfc.toInt())
    private val soft = style?.theme?.soft ?: blend(surface, accent, 0.14f)
    private val border = style?.theme?.border ?: blend(surface, ink, 0.16f)

    var checked: Boolean = initialChecked
        set(value) {
            if (field == value) return
            field = value
            renderState()
        }

    init {
        textSize = 13f
        minWidth = dp(76)
        minHeight = dp(44)
        setPadding(dp(8), dp(6), dp(8), dp(6))
        backgroundTintList = null
        stateListAnimator = null
        contentDescription = accessibleLabel
        background = RippleDrawable(
            ColorStateList.valueOf((accent and 0x00ffffff) or 0x22000000),
            StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_selected), shape(
                    if (minimalSurface) PanelColor.alpha(soft, 0.16f) else soft,
                    if (minimalSurface) PanelColor.alpha(accent, 0.42f) else accent))
                addState(intArrayOf(), shape(
                    if (minimalSurface) PanelColor.alpha(surface, 0.10f) else surface,
                    if (minimalSurface) PanelColor.alpha(border, 0.30f) else border))
            }, null
        )
        setTextColor(ColorStateList(
            arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf(android.R.attr.state_selected), intArrayOf()),
            intArrayOf(muted, accent, ink)
        ))
        setOnClickListener { checked = !checked }
        renderState()
    }

    private fun renderState() {
        isSelected = checked
        text = if (checked) "✓ $label" else label
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R)
            stateDescription = if (checked) "已选中" else "未选中"
    }

    private fun dp(value: Int) = (value * density).toInt()

    private fun resolveColor(attribute: Int, fallback: Int): Int {
        val value = TypedValue()
        if (!context.theme.resolveAttribute(attribute, value, true)) return fallback
        if (value.resourceId != 0) return runCatching {
            context.getColorStateList(value.resourceId).defaultColor
        }.getOrDefault(value.data)
        return value.data
    }

    private fun shape(fill: Int, stroke: Int) = GradientDrawable().apply {
        cornerRadius = dp(12).toFloat()
        setColor(fill)
        setStroke(dp(1).coerceAtLeast(1), stroke)
    }

    private fun blend(background: Int, foreground: Int, fraction: Float) = Color.rgb(
        (Color.red(background) * (1 - fraction) + Color.red(foreground) * fraction).toInt(),
        (Color.green(background) * (1 - fraction) + Color.green(foreground) * fraction).toInt(),
        (Color.blue(background) * (1 - fraction) + Color.blue(foreground) * fraction).toInt(),
    )
}
