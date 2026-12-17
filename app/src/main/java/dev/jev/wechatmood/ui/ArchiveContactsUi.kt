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
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import dev.jev.wechatmood.glass.LiquidGlassDialogBuilder
import dev.jev.wechatmood.glass.LiquidGlassCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.jev.wechatmood.R
import dev.jev.wechatmood.databinding.ArchiveContactsBinding
import dev.jev.wechatmood.memory.LearningTrack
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

/** Read-only contact archive and voice-style browser shown above the existing management controls. */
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
                val snapshot = withContext(Dispatchers.IO) {
                    val rows = MemoryStorage.contacts(activity, LearningTrack.PROFILE)
                    val styleUpdatedAt = MemoryStorage.contacts(activity, LearningTrack.STYLE)
                        .associate { it.key to it.lastOrganized }
                    val archives = ContactArchivePresentation.aggregate(rows.map { contact ->
                        val facts = contact.book.facts.values.map { ArchiveFact(it.topic, it.text, it.time) }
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
        val card = LiquidGlassCardView(activity).apply {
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
            text = "导出此联系人档案"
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
        LiquidGlassDialogBuilder(activity)
            .setTitle("导出联系人档案")
            .setMessage("只会导出「${contact.displayName}」的档案事实和口吻。没有专属口吻时，会注明通用口吻兜底。")
            .setNegativeButton("取消", null)
            .setPositiveButton("分享文本") { _, _ ->
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, "${contact.displayName} 的联系人档案")
                    putExtra(Intent.EXTRA_TEXT, ArchiveContactExport.text(contact, generalStyle))
                }
                runCatching { activity.startActivity(Intent.createChooser(send, "导出联系人档案")) }
                    .onSuccess { Toast.makeText(activity, "分享内容仅包含所选联系人。", Toast.LENGTH_SHORT).show() }
                    .onFailure { Toast.makeText(activity, "无法打开系统分享面板。", Toast.LENGTH_SHORT).show() }
            }
            .show()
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
