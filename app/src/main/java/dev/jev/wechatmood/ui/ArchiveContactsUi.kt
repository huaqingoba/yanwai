package dev.jev.wechatmood.ui

import android.graphics.Typeface
import android.text.Editable
import android.text.TextWatcher
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.card.MaterialCardView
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

/** Read-only contact archive and voice-style browser shown above the existing management controls. */
class ArchiveContactsUi(
    private val activity: AppCompatActivity,
    private val binding: ArchiveContactsBinding,
    private val scope: CoroutineScope,
    private val onSearchQueryChanged: (String) -> Unit = {},
) {
    private var contacts = emptyList<ArchiveContact>()
    private var generalStyle = ""
    private var expanded = emptySet<String>()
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
                    val archives = ContactArchivePresentation.aggregate(rows.map { contact ->
                        ArchiveContactSource(
                            key = contact.key,
                            label = contact.label,
                            rawName = contact.rawName,
                            wxid = contact.talker,
                            facts = contact.book.facts.values.map { ArchiveFact(it.topic, it.text) },
                            personalStyle = contact.ownStyle,
                        )
                    })
                    archives to VoiceGeneralStyle.read(activity)
                }
                contacts = snapshot.first
                generalStyle = snapshot.second
                expanded = expanded.intersect(contacts.mapTo(hashSetOf()) { it.key })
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

    private fun render() {
        binding.archiveContactsList.removeAllViews()
        val query = binding.archiveSearch.text?.toString().orEmpty()
        val visible = ContactArchivePresentation.filter(contacts, query)
        binding.archiveContactsStatus.text = when {
            loading -> "正在读取本机联系人口吻与档案…"
            failed -> "读取失败，请离开后重新打开「档案」页重试。"
            contacts.isEmpty() -> "还没有联系人保存口吻或档案。"
            visible.isEmpty() -> "没有找到匹配的联系人，试试名字、备注或微信号。"
            else -> {
                val facts = visible.sumOf { it.facts.size }
                val styles = visible.count { it.personalStyle.isNotBlank() }
                val prefix = if (query.isBlank()) "共" else "找到"
                "$prefix ${visible.size} 位联系人 · 档案 $facts 条 · 有专属口吻 $styles 位"
            }
        }
        if (!loading && !failed) visible.forEach(::addContactCard)
    }

    private fun addContactCard(contact: ArchiveContact) {
        val isExpanded = contact.key in expanded
        val card = MaterialCardView(activity).apply {
            radius = dp(16).toFloat()
            cardElevation = 0f
            setCardBackgroundColor(ContextCompat.getColor(activity, R.color.panel_surface))
            strokeWidth = dp(1)
            strokeColor = ContextCompat.getColor(activity, R.color.outline_subtle)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                expanded = if (isExpanded) expanded - contact.key else expanded + contact.key
                render()
            }
        }
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        content.addView(text(contact.displayName, 18f, R.color.text_primary, medium = true))
        val identifiers = listOfNotNull(
            contact.rawName.takeIf { it.isNotBlank() && it != contact.displayName }?.let { "原名：$it" },
            contact.wxid.takeIf { it.isNotBlank() && it != contact.displayName }?.let { "微信号：$it" },
        )
        if (identifiers.isNotEmpty()) content.addView(text(identifiers.joinToString(" · "), 12f, R.color.text_secondary, top = 3))
        content.addView(text(
            "档案 ${contact.facts.size} 条 · ${if (contact.personalStyle.isNotBlank()) "有专属口吻" else "无专属口吻"}",
            13f, R.color.text_secondary, top = 7,
        ))
        val stylePreview = contact.personalStyle.ifBlank { generalStyle }
        if (stylePreview.isNotBlank()) {
            val label = if (contact.personalStyle.isNotBlank()) "口吻：" else "通用口吻："
            val preview = stylePreview.trim().take(72).let { if (stylePreview.trim().length > 72) "$it…" else it }
            content.addView(text("$label$preview", 13f, R.color.text_secondary, top = 4, maxLines = 2))
        } else if (contact.personalStyle.isBlank()) {
            content.addView(text("无专属口吻（使用通用口吻）", 13f, R.color.text_secondary, top = 4))
        }
        content.addView(text(if (isExpanded) "收起详情" else "展开查看完整档案与口吻", 12f,
            R.color.text_secondary, top = 8))
        if (isExpanded) addFullDetails(content, contact)
        card.addView(content)
        binding.archiveContactsList.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
    }

    private fun addFullDetails(content: LinearLayout, contact: ArchiveContact) {
        content.addView(text("档案记录", 16f, R.color.text_primary, medium = true, top = 14))
        if (contact.facts.isEmpty()) {
            content.addView(text("暂无档案记录。", 14f, R.color.text_secondary, top = 6))
        } else {
            contact.facts.forEachIndexed { index, fact ->
                val topic = fact.topic.ifBlank { "档案 ${index + 1}" }
                content.addView(text(topic, 14f, R.color.text_primary, medium = true, top = if (index == 0) 6 else 12))
                content.addView(text(fact.text, 14f, R.color.text_secondary, top = 3))
            }
        }

        content.addView(text("口吻", 16f, R.color.text_primary, medium = true, top = 18))
        val styleText = when {
            contact.personalStyle.isNotBlank() -> contact.personalStyle
            generalStyle.isNotBlank() -> "无专属口吻，使用通用口吻：\n$generalStyle"
            else -> "无专属口吻（使用通用口吻）；当前未设置通用口吻。"
        }
        content.addView(text(styleText, 14f, R.color.text_secondary, top = 6))
    }

    private fun text(value: String, size: Float, color: Int, medium: Boolean = false,
        top: Int = 0, maxLines: Int = Int.MAX_VALUE) = TextView(activity).apply {
        text = value
        textSize = size
        setTextColor(ContextCompat.getColor(activity, color))
        if (medium) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setLineSpacing(dp(3).toFloat(), 1f)
        this.maxLines = maxLines
        if (maxLines != Int.MAX_VALUE) ellipsize = android.text.TextUtils.TruncateAt.END
        isSaveEnabled = false
        if (top > 0) layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) }
    }

    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()
}
