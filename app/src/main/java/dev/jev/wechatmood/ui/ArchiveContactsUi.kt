package dev.jev.wechatmood.ui

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.text.Editable
import android.text.SpannableString
import android.text.TextWatcher
import android.text.style.BackgroundColorSpan
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import dev.jev.wechatmood.R
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.core.ReplyContextScope
import dev.jev.wechatmood.core.ReplyContextSwitches
import dev.jev.wechatmood.core.SettingsProvider
import dev.jev.wechatmood.databinding.ArchiveContactsBinding
import dev.jev.wechatmood.memory.LearningTrack
import dev.jev.wechatmood.memory.MemoryFreshness
import dev.jev.wechatmood.memory.MemoryStorage
import dev.jev.wechatmood.memory.VoiceGeneralStyle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.security.MessageDigest
import java.time.Instant
import java.time.format.DateTimeFormatter

/** Contact archive browser with global reply-context usage controls. */
class ArchiveContactsUi(
    private val activity: AppCompatActivity,
    private val binding: ArchiveContactsBinding,
    private val scope: CoroutineScope,
    private val onSearchQueryChanged: (String) -> Unit = {},
) {
    private val localState = activity.getSharedPreferences(LOCAL_STATE_PREFS, Context.MODE_PRIVATE)
    private var contacts = emptyList<ArchiveContact>()
    private var generalStyle = ""
    private var expanded = emptySet<String>()
    private var favoriteKeys = ArchiveLocalStateCodec.decodeFavorites(localState.getString(KEY_FAVORITES, null))
    private var histories = emptyMap<String, List<ArchiveChangeRecord>>()
    private var selectedCategory: String? = null
    private var sortMode = ArchiveSortMode.RECENTLY_UPDATED
    private var styleUsage = ReplyContextSwitches.DEFAULT_STYLE
    private var profileUsage = ReplyContextSwitches.DEFAULT_PROFILE
    private var usageSaving = false
    private var loading = false
    private var failed = false
    private var load: Job? = null

    init {
        binding.archiveSearch.setSaveEnabled(false)
        binding.archiveSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val query = s?.toString().orEmpty()
                render()
                onSearchQueryChanged(query)
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        binding.archiveSortButton.setOnClickListener {
            sortMode = if (sortMode == ArchiveSortMode.RECENTLY_UPDATED) ArchiveSortMode.DEFAULT
                else ArchiveSortMode.RECENTLY_UPDATED
            render()
        }
        binding.archiveRefreshButton.setOnClickListener { onShown() }
        onSearchQueryChanged(binding.archiveSearch.text?.toString().orEmpty())
        render()
    }

    fun onShown() {
        if (load?.isActive == true) return
        loading = true
        failed = false
        render()
        load = scope.launch {
            try {
                val usage = withContext(Dispatchers.IO) {
                    ModulePrefs.reload(force = true)
                    ModulePrefs.styleUsage to ModulePrefs.profileUsage
                }
                styleUsage = usage.first
                profileUsage = usage.second
                val snapshot = withContext(Dispatchers.IO) {
                    val rows = MemoryStorage.contacts(activity, LearningTrack.PROFILE)
                    val styleUpdatedAt = MemoryStorage.contacts(activity, LearningTrack.STYLE)
                        .associate { it.key to it.lastOrganized }
                    val archives = ContactArchivePresentation.aggregate(rows.map { contact ->
                        val facts = contact.book.facts.values.map { fact ->
                            ArchiveFact(fact.topic, fact.text, fact.time, fact.origins.map { it.label }.distinct())
                        }
                        ArchiveContactSource(
                            key = contact.key,
                            label = contact.label,
                            rawName = contact.rawName,
                            wxid = contact.talker,
                            facts = facts,
                            personalStyle = contact.ownStyle,
                            updatedAt = maxOf(contact.lastOrganized, facts.maxOfOrNull { it.updatedAt } ?: 0L,
                                styleUpdatedAt[contact.key] ?: 0L),
                            lastOrganizedAt = contact.lastOrganized,
                            styleUpdatedAt = styleUpdatedAt[contact.key] ?: 0L,
                        )
                    })
                    val byKey = archives.associateByTo(linkedMapOf()) { it.key }
                    rows.filter { it.key !in byKey }.forEach { contact ->
                        val previous = ArchiveChangeHistory.decode(localState.getString(historyKey(contact.key), null))
                        if (previous != null && (previous.facts.isNotEmpty() || previous.records.isNotEmpty())) {
                            byKey[contact.key] = ArchiveContact(
                                key = contact.key,
                                displayName = contact.label,
                                label = contact.label,
                                rawName = contact.rawName,
                                wxid = contact.talker,
                                facts = emptyList(),
                                personalStyle = contact.ownStyle,
                                updatedAt = maxOf(contact.lastOrganized, styleUpdatedAt[contact.key] ?: 0L),
                                lastOrganizedAt = contact.lastOrganized,
                                styleUpdatedAt = styleUpdatedAt[contact.key] ?: 0L,
                            )
                        }
                    }
                    val orderedArchives = rows.mapNotNull { byKey[it.key] }
                    orderedArchives to VoiceGeneralStyle.read(activity)
                }
                contacts = snapshot.first
                generalStyle = snapshot.second
                expanded = expanded.intersect(contacts.mapTo(hashSetOf()) { it.key })
                selectedCategory?.let { if (it !in ContactArchivePresentation.categories(contacts)) selectedCategory = null }
                captureChanges(contacts)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                failed = true
            } finally {
                loading = false
                render()
            }
        }
    }

    private fun captureChanges(current: List<ArchiveContact>) {
        val editor = localState.edit()
        val nextHistories = linkedMapOf<String, List<ArchiveChangeRecord>>()
        val now = System.currentTimeMillis()
        current.forEach { contact ->
            val key = historyKey(contact.key)
            val previous = ArchiveChangeHistory.decode(localState.getString(key, null))
            val next = ArchiveChangeHistory.observe(previous, contact.facts, now)
            nextHistories[contact.key] = next.records
            if (previous == null || previous != next) editor.putString(key, ArchiveChangeHistory.encode(next))
        }
        editor.apply()
        histories = nextHistories
    }

    private fun render() {
        binding.archiveContactsList.removeAllViews()
        binding.archiveSortButton.text = if (sortMode == ArchiveSortMode.RECENTLY_UPDATED) "排序：最近更新" else "排序：默认"
        renderCategoryChips()

        val query = binding.archiveSearch.text?.toString().orEmpty()
        val searched = ContactArchivePresentation.filter(contacts, query)
        val categorized = ContactArchivePresentation.filterByCategory(searched, selectedCategory)
        val visible = ContactArchivePresentation.sort(categorized, favoriteKeys, sortMode)
        binding.archiveContactsStatus.text = when {
            loading -> "正在读取本机联系人口吻与档案…"
            failed -> "读取失败，请点击「刷新」重试。"
            contacts.isEmpty() -> "还没有联系人保存口吻或档案。"
            visible.isEmpty() && query.isNotBlank() -> "没有找到匹配的联系人或档案内容，试试名字、备注或微信号。"
            visible.isEmpty() && selectedCategory != null -> "没有联系人包含「$selectedCategory」类别的档案。"
            visible.isEmpty() -> "没有符合当前筛选的联系人。"
            else -> {
                val facts = visible.sumOf { it.facts.size }
                val styles = visible.count { it.personalStyle.isNotBlank() }
                val prefix = if (query.isBlank() && selectedCategory == null) "共" else "找到"
                val category = selectedCategory?.let { " · 类别：$it" }.orEmpty()
                "$prefix ${visible.size} 位联系人 · 档案 $facts 条 · 有专属口吻 $styles 位$category"
            }
        }
        addUsageOverview(visible.size)
        if (!loading && !failed) {
            val favoriteContacts = visible.filter { it.key in favoriteKeys }
            val otherContacts = visible.filterNot { it.key in favoriteKeys }
            ContactArchivePresentation.groupByInitial(favoriteContacts).forEach { group ->
                addGroupHeading("★ 常用 · ${group.initial}", "收藏联系人，${group.initial} 开头")
                group.contacts.forEach(::addContactCard)
            }
            ContactArchivePresentation.groupByInitial(otherContacts).forEach { group ->
                addGroupHeading(group.initial, "${group.initial} 开头的联系人")
                group.contacts.forEach(::addContactCard)
            }
        }
    }

    private fun addGroupHeading(label: String, description: String) {
        binding.archiveContactsList.addView(text(label, 13f, R.color.text_secondary, medium = true, top = 3).apply {
            contentDescription = description
            setPadding(dp(4), dp(4), dp(4), dp(4))
        })
    }

    private fun renderCategoryChips() {
        binding.archiveCategoryChips.removeAllViews()
        addCategoryChip("全部", null)
        ContactArchivePresentation.categories(contacts).forEach { addCategoryChip(it, it) }
    }

    private fun addCategoryChip(label: String, category: String?) {
        val selected = selectedCategory == category
        binding.archiveCategoryChips.addView(MaterialButton(activity).apply {
            text = if (selected) "✓ $label" else label
            textSize = 12f
            isAllCaps = false
            isCheckable = true
            isChecked = selected
            minHeight = dp(36)
            minWidth = dp(48)
            setPadding(dp(10), 0, dp(10), 0)
            contentDescription = if (category == null) "筛选全部档案类别" else "筛选档案类别：$category"
            setOnClickListener {
                selectedCategory = category
                render()
            }
        }, LinearLayout.LayoutParams(-2, -2).apply {
            marginEnd = dp(6)
        })
    }

    private fun addContactCard(contact: ArchiveContact) {
        val isExpanded = contact.key in expanded
        val query = binding.archiveSearch.text?.toString().orEmpty()
        val card = com.google.android.material.card.MaterialCardView(activity).apply {
            radius = dp(16).toFloat()
            cardElevation = 0f
            setCardBackgroundColor(ContextCompat.getColor(activity, R.color.panel_surface))
            strokeWidth = dp(1)
            strokeColor = ContextCompat.getColor(activity, R.color.outline_subtle)
            isClickable = false
            isFocusable = false
        }
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val heading = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        heading.addView(text(contact.displayName, 18f, R.color.text_primary, medium = true, query = query),
            LinearLayout.LayoutParams(0, -2, 1f))
        val favorite = favoriteButton(contact)
        heading.addView(favorite, LinearLayout.LayoutParams(dp(48), dp(44)).apply { marginStart = dp(4) })
        content.addView(heading)

        val identifiers = mutableListOf<String>()
        contact.rawName.takeIf { it.isNotBlank() && it != contact.displayName }?.let { identifiers += "原名：$it" }
        contact.wxid.takeIf { it.isNotBlank() && it != contact.displayName }?.let { identifiers += "微信号：$it" }
        if (identifiers.isNotEmpty()) content.addView(text(identifiers.joinToString(" · "), 12f,
            R.color.text_secondary, top = 2, query = query))

        content.addView(text(
            "档案 ${contact.facts.size} 条 · ${if (contact.personalStyle.isNotBlank()) "有专属口吻" else "无专属口吻"}",
            13f, R.color.text_secondary, top = 6,
        ))
        content.addView(text("当前全局用途（所有联系人共享）：${globalUsageSummary(styleUsage, profileUsage)}",
            12f, R.color.text_secondary, top = 3))
        val tidyTimes = buildList {
            if (contact.lastOrganizedAt > 0) add("档案整理：${formatTime(contact.lastOrganizedAt)}")
            if (contact.styleUpdatedAt > 0) add("口吻整理：${formatTime(contact.styleUpdatedAt)}")
        }
        if (tidyTimes.isNotEmpty()) content.addView(text(tidyTimes.joinToString(" · "), 11f,
            R.color.text_secondary, top = 3))

        val stylePreview = contact.personalStyle.ifBlank { generalStyle }
        if (stylePreview.isNotBlank()) {
            val label = if (contact.personalStyle.isNotBlank()) "口吻：" else "通用口吻："
            val trimmed = stylePreview.trim()
            val preview = trimmed.take(72).let { if (trimmed.length > 72) "$it…" else it }
            content.addView(text("$label$preview", 13f, R.color.text_secondary, top = 4, maxLines = 2, query = query))
        } else if (contact.personalStyle.isBlank()) {
            content.addView(text("无专属口吻（使用通用口吻）", 13f, R.color.text_secondary, top = 4))
        }

        val summaryContact = if (query.isBlank()) contact else {
            val matching = contact.facts.filter { fact ->
                ContactArchivePresentation.highlightRanges(fact.topic, query).isNotEmpty() ||
                    ContactArchivePresentation.highlightRanges(fact.text, query).isNotEmpty()
            }
            contact.copy(facts = matching.ifEmpty { contact.facts })
        }
        val summary = ContactArchivePresentation.factSummary(summaryContact, 112)
        if (summary.isNotBlank()) content.addView(text("档案摘要：$summary", 13f,
            R.color.text_secondary, top = 6, maxLines = 2, query = query))

        val expand = MaterialButton(activity).apply {
            text = if (isExpanded) "⌃ 收起详情" else "⌄ 展开完整档案与口吻"
            isAllCaps = false
            textSize = 13f
            minHeight = dp(42)
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            contentDescription = if (isExpanded) "收起 ${contact.displayName} 的档案详情" else "展开 ${contact.displayName} 的档案详情"
            setOnClickListener {
                expanded = if (isExpanded) expanded - contact.key else expanded + contact.key
                render()
            }
        }
        content.addView(expand, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        if (isExpanded) addFullDetails(content, contact)
        card.addView(content)
        binding.archiveContactsList.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
    }

    private fun favoriteButton(contact: ArchiveContact) = MaterialButton(activity).apply {
        val favorite = contact.key in favoriteKeys
        text = if (favorite) "★" else "☆"
        textSize = 22f
        isAllCaps = false
        minWidth = dp(48)
        minHeight = dp(44)
        setPadding(0, 0, 0, 0)
        contentDescription = if (favorite) "取消收藏 ${contact.displayName}" else "收藏并置顶 ${contact.displayName}"
        setOnClickListener {
            favoriteKeys = if (contact.key in favoriteKeys) favoriteKeys - contact.key else favoriteKeys + contact.key
            localState.edit().putString(KEY_FAVORITES, ArchiveLocalStateCodec.encodeFavorites(favoriteKeys)).apply()
            render()
        }
    }

    private fun addFullDetails(content: LinearLayout, contact: ArchiveContact) {
        val query = binding.archiveSearch.text?.toString().orEmpty()
        content.addView(text("档案记录", 16f, R.color.text_primary, medium = true, top = 12))
        if (contact.facts.isEmpty()) {
            content.addView(text("暂无档案记录。", 14f, R.color.text_secondary, top = 6))
        } else {
            contact.facts.forEachIndexed { index, fact ->
                val topic = fact.topic.ifBlank { "档案 ${index + 1}" }
                content.addView(text(topic, 14f, R.color.text_primary, medium = true,
                    top = if (index == 0) 6 else 12, query = query))
                content.addView(text(fact.text, 14f, R.color.text_secondary, top = 3, query = query))
                if (fact.sources.isNotEmpty()) content.addView(text("来源：${fact.sources.joinToString("；")}",
                    11f, R.color.text_secondary, top = 2))
            }
        }

        content.addView(text("变化记录", 16f, R.color.text_primary, medium = true, top = 18))
        val records = histories[contact.key].orEmpty().takeLast(5).asReversed()
        if (records.isEmpty()) {
            content.addView(text("暂无变化记录。首次查看会建立本地快照；之后打开或点击刷新时比较档案。",
                12f, R.color.text_secondary, top = 5))
        } else {
            records.forEach { record ->
                content.addView(text("检测时间：${formatTime(record.at)}", 11f, R.color.text_secondary, top = 8))
                record.changes.take(4).forEach { change ->
                    val detail = when (change.kind) {
                        ArchiveChangeKind.ADDED -> "${change.topic}：${change.after}"
                        ArchiveChangeKind.MODIFIED -> "${change.topic}：${change.before} → ${change.after}"
                        ArchiveChangeKind.REMOVED -> "${change.topic}：${change.before}"
                    }.take(150)
                    content.addView(text("${change.kind.label} · $detail", 12f, R.color.text_secondary, top = 2))
                }
                if (record.changes.size > 4) content.addView(text("另有 ${record.changes.size - 4} 项变化", 11f,
                    R.color.text_secondary, top = 2))
            }
        }

        content.addView(text("口吻", 16f, R.color.text_primary, medium = true, top = 18))
        val styleText = when {
            contact.personalStyle.isNotBlank() -> contact.personalStyle
            generalStyle.isNotBlank() -> "无专属口吻，使用通用口吻：\n$generalStyle"
            else -> "无专属口吻（使用通用口吻）；当前未设置通用口吻。"
        }
        content.addView(text(styleText, 14f, R.color.text_secondary, top = 6, query = query))

        content.addView(MaterialButton(activity).apply {
            text = "导出此联系人的口吻与档案"
            isAllCaps = false
            minHeight = dp(44)
            contentDescription = "导出 ${contact.displayName} 的档案和口吻，仅包含此联系人"
            setOnClickListener {
                val original = contacts.firstOrNull { it.key == contact.key } ?: contact
                showExportConfirmation(original)
            }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
    }

    private fun showExportConfirmation(contact: ArchiveContact) {
        com.google.android.material.dialog.MaterialAlertDialogBuilder(activity)
            .setTitle("导出口吻与档案")
            .setMessage("只导出此联系人的整理后档案事实和口吻说明。联系人标识会脱敏，不包含原始聊天消息全文或 API Key。")
            .setNegativeButton("取消", null)
            .setPositiveButton("分享文本") { _, _ -> exportContact(contact) }
            .show()
    }

    private fun exportContact(contact: ArchiveContact) {
        scope.launch {
            try {
                val document = withContext(Dispatchers.IO) {
                    ModulePrefs.reload(force = true)
                    val stored = MemoryStorage.contacts(activity, LearningTrack.PROFILE)
                        .firstOrNull { it.key == contact.key }
                    val facts = stored?.book?.facts?.values?.map { fact ->
                        val freshness = MemoryFreshness.info(fact)
                        ArchiveContactExportFact(
                            topic = fact.topic,
                            text = fact.text,
                            validity = archiveFactValidity(fact.validity?.name, freshness.state.name, freshness.ttlDays),
                            updatedAt = fact.time,
                        )
                    } ?: contact.facts.map { fact ->
                        ArchiveContactExportFact(fact.topic, fact.text, "未知", fact.updatedAt)
                    }
                    buildArchiveContactExport(
                        contact = contact.copy(personalStyle = stored?.ownStyle ?: contact.personalStyle),
                        generalStyle = generalStyle,
                        facts = facts,
                        styleUsage = ModulePrefs.styleUsage,
                        profileUsage = ModulePrefs.profileUsage,
                        generatedAt = System.currentTimeMillis(),
                    )
                }
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, "联系人口吻与档案（已脱敏）")
                    putExtra(Intent.EXTRA_TEXT, document)
                }
                activity.startActivity(Intent.createChooser(send, "导出口吻与档案"))
                Toast.makeText(activity, "已准备脱敏文本，仅包含所选联系人的整理内容。", Toast.LENGTH_SHORT).show()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                Toast.makeText(activity, "导出失败，请重试。", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun addUsageOverview(visibleCount: Int) {
        val card = com.google.android.material.card.MaterialCardView(activity).apply {
            radius = dp(14).toFloat()
            cardElevation = 0f
            setCardBackgroundColor(ContextCompat.getColor(activity, R.color.panel_surface))
            strokeWidth = dp(1)
            strokeColor = ContextCompat.getColor(activity, R.color.outline_subtle)
        }
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(8))
        }
        content.addView(text("当前用途为全局设置", 14f, R.color.text_primary, medium = true))
        content.addView(text("所有联系人共享：${globalUsageSummary(styleUsage, profileUsage)}", 12f,
            R.color.text_secondary, top = 3))
        content.addView(MaterialButton(activity).apply {
            text = if (usageSaving) "正在保存…" else "批量设置用途（全局）"
            isAllCaps = false
            minHeight = dp(42)
            isEnabled = !usageSaving
            contentDescription = "设置全局口吻和档案用途，不按联系人筛选"
            setOnClickListener { showUsageDialog(visibleCount) }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        card.addView(content)
        binding.archiveContactsList.addView(card, 0,
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
    }

    private fun showUsageDialog(visibleCount: Int) {
        var selectedStyle = styleUsage
        var selectedProfile = profileUsage
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        fun addSwitchGroup(title: String, current: ReplyContextSwitches,
            update: (ReplyContextSwitches) -> Unit) {
            content.addView(text(title, 14f, R.color.text_primary, medium = true, top = 6))
            var selected = current
            ReplyContextScope.entries.chunked(2).forEach { scopes ->
                val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
                scopes.forEach { scene ->
                    row.addView(Switch(activity).apply {
                        text = scene.label
                        isChecked = selected.includes(scene)
                        minHeight = dp(42)
                        setPadding(dp(2), 0, dp(2), 0)
                        contentDescription = "${title}用于${scene.label}"
                        setOnCheckedChangeListener { _, checked ->
                            if (selected.includes(scene) != checked) selected = selected.toggle(scene)
                            update(selected)
                        }
                    }, LinearLayout.LayoutParams(0, dp(44), 1f))
                }
                content.addView(row, LinearLayout.LayoutParams(-1, dp(44)))
            }
        }
        addSwitchGroup("口吻", selectedStyle) { selectedStyle = it }
        addSwitchGroup("档案", selectedProfile) { selectedProfile = it }
        com.google.android.material.dialog.MaterialAlertDialogBuilder(activity)
            .setTitle("批量设置用途（全局）")
            .setMessage("口吻与档案各有聊天分析、聊天回复、朋友圈分析、朋友圈回复四个独立开关。设置对全部联系人生效；当前筛选显示 $visibleCount 位联系人仅供参考。")
            .setView(content)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存全局用途") { _, _ -> saveGlobalUsage(selectedStyle, selectedProfile, visibleCount) }
            .show()
    }

    private fun saveGlobalUsage(style: ReplyContextSwitches, profile: ReplyContextSwitches, visibleCount: Int) {
        if (usageSaving) return
        usageSaving = true
        render()
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    saveGlobalContextUsage(style, profile) { selectedStyle, selectedProfile ->
                        SettingsProvider.save(activity) {
                            putString(ReplyContextSwitches.STYLE_KEY, selectedStyle.wire)
                            putString(ReplyContextSwitches.PROFILE_KEY, selectedProfile.wire)
                        }
                    }
                }
                if (result.saved) {
                    styleUsage = style
                    profileUsage = profile
                    Toast.makeText(activity,
                        "已更新口吻和档案用途开关；全部联系人共享（当前筛选 $visibleCount 位）。",
                        Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(activity, "用途保存失败，请重试。", Toast.LENGTH_SHORT).show()
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                Toast.makeText(activity, "用途保存失败，请重试。", Toast.LENGTH_SHORT).show()
            } finally {
                usageSaving = false
                render()
            }
        }
    }

    private fun text(value: String, size: Float, color: Int, medium: Boolean = false,
        top: Int = 0, maxLines: Int = Int.MAX_VALUE, query: String = "") = TextView(activity).apply {
        val ranges = ContactArchivePresentation.highlightRanges(value, query)
        text = if (ranges.isEmpty()) value else SpannableString(value).apply {
            val background = ContextCompat.getColor(activity, R.color.status_success_bg)
            ranges.forEach { range -> setSpan(BackgroundColorSpan(background), range.first, range.last + 1,
                SpannableString.SPAN_EXCLUSIVE_EXCLUSIVE) }
        }
        textSize = size
        setTextColor(ContextCompat.getColor(activity, color))
        if (medium) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setLineSpacing(dp(3).toFloat(), 1f)
        this.maxLines = maxLines
        if (maxLines != Int.MAX_VALUE) ellipsize = android.text.TextUtils.TruncateAt.END
        isSaveEnabled = false
        if (top > 0) layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) }
    }

    private fun formatTime(timestamp: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(timestamp))

    private fun historyKey(contactKey: String) = "${KEY_HISTORY_PREFIX}$contactKey"
    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()

    private companion object {
        const val LOCAL_STATE_PREFS = "contact_archive_ui_state"
        const val KEY_FAVORITES = "favorite_contact_keys"
        const val KEY_HISTORY_PREFIX = "contact_history_"
    }
}

internal data class ArchiveContactExportFact(
    val topic: String,
    val text: String,
    val validity: String,
    val updatedAt: Long,
)

internal data class GlobalContextUsageSaveResult(val saved: Boolean, val updatedSettingCount: Int)

internal fun saveGlobalContextUsage(
    style: ReplyContextSwitches,
    profile: ReplyContextSwitches,
    save: (ReplyContextSwitches, ReplyContextSwitches) -> Boolean,
): GlobalContextUsageSaveResult {
    val saved = save(style, profile)
    return GlobalContextUsageSaveResult(saved, if (saved) 2 else 0)
}

internal fun globalUsageSummary(style: ReplyContextSwitches, profile: ReplyContextSwitches): String =
    "口吻：${style.label} · 档案：${profile.label}"

internal fun buildArchiveContactExport(
    contact: ArchiveContact,
    generalStyle: String,
    facts: List<ArchiveContactExportFact>,
    styleUsage: ReplyContextSwitches,
    profileUsage: ReplyContextSwitches,
    generatedAt: Long,
): String = buildString {
    val anonymousId = MessageDigest.getInstance("SHA-256")
        .digest(contact.key.toByteArray(Charsets.UTF_8)).take(6).joinToString("") { "%02x".format(it) }
    appendLine("# 言外 · 联系人口吻与档案")
    appendLine("- 联系人标识：联系人-$anonymousId（已脱敏）")
    appendLine("- 生成时间：${DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochMilli(generatedAt))}")
    appendLine("- 当前全局用途：${globalUsageSummary(styleUsage, profileUsage)}")
    appendLine("- 导出范围：整理后的档案与口吻说明；不含原始聊天消息全文或 API Key。")
    appendLine()
    appendLine("## 档案事实")
    if (facts.isEmpty()) appendLine("（暂无档案记录）")
    facts.forEachIndexed { index, fact ->
        appendLine("### ${fact.topic.ifBlank { "档案 ${index + 1}" }}")
        appendLine("- 内容：${fact.text}")
        appendLine("- 有效性：${fact.validity.ifBlank { "未知" }}")
        appendLine("- 依据时间：${fact.updatedAt.takeIf { it > 0 }?.let {
            DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochMilli(it))
        } ?: "未知"}")
    }
    appendLine()
    appendLine("## 口吻")
    when {
        contact.personalStyle.isNotBlank() -> {
            appendLine("专属口吻（整理后的说明）：")
            appendLine(contact.personalStyle.trim())
        }
        generalStyle.isNotBlank() -> {
            appendLine("该联系人没有单独设置口吻；以下为通用口吻兜底（非联系人专属）：")
            appendLine(generalStyle.trim())
        }
        else -> appendLine("该联系人没有单独设置口吻，当前也没有可用的通用口吻兜底。")
    }
}.trimEnd()

private fun archiveFactValidity(validity: String?, state: String, ttlDays: Int?): String {
    val stateLabel = when (state) {
        "FRESH" -> "有效，待复核"
        "EXPIRED" -> "已过期，建议复核"
        "CONFIRMED" -> "已确认有效"
        "STALE" -> "已变化，待核对"
        "ARCHIVED" -> "已结束，保留原文"
        else -> "未知"
    }
    val validityLabel = validity?.takeIf(String::isNotBlank) ?: "自动判断"
    val duration = ttlDays?.let { "$it 天复核" } ?: "长期"
    return "$validityLabel · $stateLabel · $duration"
}
