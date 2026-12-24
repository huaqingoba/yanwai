package dev.jev.wechatmood.hook

import android.app.Activity
import android.app.AlertDialog
import android.app.DatePickerDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.text.InputType
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.View
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import dev.jev.wechatmood.datatools.ContactCategory
import dev.jev.wechatmood.datatools.ContactRecord
import dev.jev.wechatmood.datatools.DataQuery
import dev.jev.wechatmood.datatools.ExportFormat
import dev.jev.wechatmood.datatools.GroupActivity
import dev.jev.wechatmood.datatools.GroupMember
import dev.jev.wechatmood.datatools.GroupRecord
import dev.jev.wechatmood.datatools.MessageHit
import dev.jev.wechatmood.datatools.MessageKind
import dev.jev.wechatmood.datatools.MessageOrder
import dev.jev.wechatmood.datatools.QueryPage
import dev.jev.wechatmood.datatools.WeChatDataExport
import dev.jev.wechatmood.datatools.WeChatDataRepository
import dev.jev.wechatmood.datatools.WeChatWriteActions
import dev.jev.wechatmood.datatools.WriteResult
import dev.jev.wechatmood.datatools.remarkConfirmationText
import dev.jev.wechatmood.datatools.sendConfirmationText
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.reply.ReplyProtocol
import dev.jev.wechatmood.search.FtsHit
import dev.jev.wechatmood.search.LocalFtsIndex
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate

/** A native in-chat screen. Database reads and confirmed write operations run off the UI thread. */
internal class WeChatDataToolsView(private val activity: Activity, account: String?) {
    private val theme = ReplyTheme(activity)
    private val repository = WeChatDataRepository.inWeChat(account)
    private val writeActions = WeChatWriteActions.inWeChat(account)
    private val writeNotice = "查询只读；写操作（发送消息、修改备注）只在你在确认弹窗点确认后才执行。"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var activeTask: Job? = null
    private val container = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    val root = ScrollView(activity).apply { isFillViewport = false }
    private val content = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setPadding(theme.dp(2), 0, theme.dp(2), theme.dp(12)) }
    private val status = theme.label(writeNotice, 12f, theme.muted).apply {
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        setPadding(0, theme.dp(4), 0, theme.dp(7))
    }
    private val list = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private val messageResults = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private val search = input("搜索昵称、备注或微信号", 128)
    private val category = androidx.appcompat.widget.AppCompatSpinner(activity)
    private val talker = input("会话 ID（群以 @chatroom 结尾）", 256)
    private val keyword = input("聊天关键词（% 和 _ 按普通字符搜索）", 256)
    private val kind = androidx.appcompat.widget.AppCompatSpinner(activity)
    private val range = androidx.appcompat.widget.AppCompatSpinner(activity)
    private val fromLabel = theme.label("自定义起始日期：不限", 12f, theme.muted)
    private val toLabel = theme.label("自定义结束日期：今天", 12f, theme.muted)
    private val queryStatus = theme.label("", 12f, theme.muted)
    private val writeTalker = input("会话 ID（支持 wxid / @chatroom）", 256)
    private val writeMessage = input("消息文本（可多行）", 8192).apply { maxLines = 6; minLines = 3 }
    private val remarkUsername = input("联系人 username / wxid", 256)
    private val newRemark = input("新备注名", 128)
    private val currentRemark = theme.label("当前备注：未在本页读取", 12f, theme.muted)
    private val ftsKeyword = input("全文关键词", 256)
    private val ftsTalker = input("可选会话 ID（群以 @chatroom 结尾）", 256)
    private val ftsRange = androidx.appcompat.widget.AppCompatSpinner(activity)
    private val ftsStatus = theme.label("", 12f, theme.muted)
    private val ftsResults = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private var screen = Screen.CONTACTS
    private var contactPage = 0
    private var groupPage = 0
    private var messagePage = 0
    private var selectedCategory = ContactCategory.ALL
    private var selectedRange = 3
    private var customStart: LocalDate? = null
    private var customEnd: LocalDate? = null
    private var currentQuery: DataQuery? = null
    private var currentResults = emptyList<MessageHit>()
    private var totalMessages = 0L
    private var snapshot: dev.jev.wechatmood.datatools.DataSnapshot? = null
    private var lastContacts = emptyList<ContactRecord>()
    private var lastGroups = emptyList<GroupRecord>()
    private var lastMembers = emptyList<GroupMember>()
    private var selectedGroup: GroupRecord? = null
    private var selectedGroupActivity: GroupActivity? = null
    private var groupMemberOffset = 0
    private var ftsPage = 0
    private var ftsTotal = 0L
    private var ftsIndex: LocalFtsIndex? = null

    private var writeBusy = false
    private var sendButton: TextView? = null
    private var remarkButton: TextView? = null
    private enum class Screen { CONTACTS, GROUPS, GROUP_DETAIL, MESSAGES, WRITE, FULL_TEXT }

    init {
        category.adapter = spinner(ContactCategory.entries.map { it.label })
        kind.adapter = spinner(MessageKind.entries.map { it.label })
        range.adapter = spinner(listOf("最近 7 天", "最近 30 天", "最近 90 天", "全部时间", "自定义日期"))
        ftsRange.adapter = spinner(listOf("最近 7 天", "最近 30 天", "最近 90 天", "全部时间"))
        val outer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val navigation = horizontal()
        navigation.addView(action("联系人分类") { screen = Screen.CONTACTS; contactPage = 0; renderContacts() }, weighted())
        navigation.addView(action("群聊列表") { screen = Screen.GROUPS; groupPage = 0; renderGroups() }, weighted())
        navigation.addView(action("聊天记录") { screen = Screen.MESSAGES; renderMessagesForm() }, weighted())
        navigation.addView(action("发送与备注") { screen = Screen.WRITE; renderWriteForm() }, weighted())
        navigation.addView(action("全文检索") { screen = Screen.FULL_TEXT; ftsPage = 0; renderFtsForm() }, weighted())
        outer.addView(navigation)
        container.addView(status)
        container.addView(content, LinearLayout.LayoutParams(-1, -2))
        outer.addView(container)
        root.addView(outer)
        renderContacts()
    }

    private fun input(hintText: String, max: Int) = EditText(activity).apply {
        hint = hintText; textSize = 14f; setTextColor(theme.ink); setHintTextColor(theme.muted)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        maxLines = 2; filters = arrayOf(android.text.InputFilter.LengthFilter(max)); isSaveEnabled = false
        setPadding(theme.dp(10), theme.dp(8), theme.dp(10), theme.dp(8))
        background = theme.shape(theme.card, 10, theme.border)
    }

    private fun spinner(values: List<String>) = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item, values)
    private fun weighted() = LinearLayout.LayoutParams(0, theme.dp(44), 1f).apply { marginEnd = theme.dp(4) }
    private fun horizontal() = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; isBaselineAligned = false }
    private fun action(text: String, onClick: () -> Unit): TextView = theme.action(text, quiet = true, onClick = onClick)
    private fun line() = View(activity).apply { background = theme.shape(theme.border, 1) }

    private fun clear(title: String) {
        content.removeAllViews()
        content.addView(theme.label(title, 16f, bold = true), LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = theme.dp(8) })
        list.removeAllViews()
    }

    private fun renderContacts() {
        screen = Screen.CONTACTS
        clear("联系人分类 · ${selectedCategory.label}")
        content.addView(category)
        selectedCategory = ContactCategory.entries.getOrElse(category.selectedItemPosition) { ContactCategory.ALL }
        category.setSelection(ContactCategory.entries.indexOf(selectedCategory))
        category.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                val next = ContactCategory.entries.getOrElse(position) { ContactCategory.ALL }
                if (next != selectedCategory) { selectedCategory = next; contactPage = 0; loadContacts() }
            }
        }
        content.addView(search, spaced())
        content.addView(action("搜索联系人") { contactPage = 0; loadContacts() }, spaced())
        content.addView(queryStatus, spaced())
        content.addView(pager(contactPage, { if (contactPage > 0) { contactPage -= 50; loadContacts() } },
            { contactPage += 50; loadContacts() }), spaced())
        content.addView(list, spaced())
        loadContacts()
    }

    private fun loadContacts(): Unit = runTask("正在读取联系人…") {
        list.removeAllViews()
        val page = repository.contacts(selectedCategory, search.text.toString(), contactPage, 50)
        if (!page.available) { showFailure(page.error.orEmpty()); return@runTask }
        lastContacts = page.items
        page.warnings.forEach(::warning)
        setStatus("${selectedCategory.label}：${page.total} 条 · ${page.offset + 1}–${page.offset + page.items.size}")
        page.items.forEach { contact ->
            list.addView(row(contact.displayName, listOfNotNull(contact.nickname?.let { "昵称：$it" },
                contact.remark?.let { "备注：$it" }, "微信号：${contact.alias.orEmpty().ifBlank { "未知" }}", "ID：${contact.username}").joinToString("\n")) {
                showContact(contact)
            })
        }
        if (page.items.isEmpty()) list.addView(theme.label(page.error ?: "此分类没有可核验的数据。", 13f, theme.muted))
        updatePager("联系人", page.total, page.offset, page.items.size, 50,
            { if (contactPage >= 50) { contactPage -= 50; loadContacts() } },
            { if (page.hasMore) { contactPage += 50; loadContacts() } })
    }

    private fun showContact(contact: ContactRecord) {
        screen = Screen.CONTACTS
        clear("联系人详情")
        list.addView(theme.label("显示名：${contact.displayName}\n昵称：${contact.nickname.orEmpty()}\n备注名：${contact.remark.orEmpty()}\n微信号：${contact.alias.orEmpty()}\n微信 ID：${contact.username}\n本机好友标记：${contact.isFriend?.let { if (it) "是（候选）" else "否 / 未知" } ?: "未知"}\n黑名单标记：${contact.isBlacklisted?.let { if (it) "是" else "否（本地 type）" } ?: "未知"}\n来源：${contact.source}\n\n远端「我关注 / 关注我」关系无法由本机联系人表确认。", 14f))
        list.addView(action("查此联系人的聊天记录") {
            prefillTalker(contact.username)
        }, spaced())
        list.addView(action("发消息给 TA") {
            prefillWriteTalker(contact.username, contact.remark)
        }, spaced())
        list.addView(action("返回联系人分类") { renderContacts() }, spaced())
        content.addView(list)
    }

    private fun renderGroups() {
        screen = Screen.GROUPS
        clear("全部群聊")
        content.addView(search, spaced())
        content.addView(action("搜索群聊") { groupPage = 0; loadGroups() }, spaced())
        content.addView(queryStatus, spaced())
        content.addView(pager(groupPage, { if (groupPage > 0) { groupPage -= 50; loadGroups() } },
            { groupPage += 50; loadGroups() }), spaced())
        content.addView(action("近 7 天活跃群排行") { showActiveGroups() }, spaced())
        content.addView(list, spaced())
        loadGroups()
    }

    private fun loadGroups(): Unit = runTask("正在读取群聊…") {
        list.removeAllViews()
        val page = repository.groups(search.text.toString(), groupPage, 50)
        if (!page.available) { showFailure(page.error.orEmpty()); return@runTask }
        lastGroups = page.items
        page.warnings.forEach(::warning)
        setStatus("群聊：${page.total} 个 · 群成员与活跃度只按本地可读数据统计")
        page.items.forEach { group -> row(group.displayName, "群 ID：${group.chatroomId}\n成员数：${group.memberCount?.toString() ?: "未知"}\n群主：${group.owner ?: "未知"}") {
            openGroup(group)
        }.also(list::addView) }
        if (page.items.isEmpty()) list.addView(theme.label("没有可读群聊。若数据库尚未捕获，请先打开微信聊天或群资料页。", 13f, theme.muted))
        updatePager("群聊", page.total, page.offset, page.items.size, 50,
            { if (groupPage >= 50) { groupPage -= 50; loadGroups() } },
            { if (page.hasMore) { groupPage += 50; loadGroups() } })
    }

    private fun openGroup(group: GroupRecord) {
        selectedGroup = group
        selectedGroupActivity = null
        groupMemberOffset = 0
        screen = Screen.GROUP_DETAIL
        clear("群聊详情 · ${group.displayName}")
        content.addView(list)
        loadGroupDetails(group)
    }

    private fun loadGroupDetails(group: GroupRecord): Unit = runTask("正在读取群成员和近 7 天活跃度…") {
        list.removeAllViews()
        list.addView(queryStatus)
        list.addView(action("查询此群聊天记录") {
            prefillTalker(group.chatroomId)
        }, spaced())
        list.addView(action("发消息到此群") {
            prefillWriteTalker(group.chatroomId)
        }, spaced())
        list.addView(action("读取最近 7 天活跃度") { loadGroupDetails(group) }, spaced())
        list.addView(action("重新读取成员列表") { loadGroupDetails(group) }, spaced())
        list.addView(action("查此群最近消息") {
            selectedRange = 3
            prefillTalker(group.chatroomId)
            runMessageQuery()
        }, spaced())
        list.addView(action("返回群聊列表") { renderGroups() }, spaced())
        val members = repository.members(group.chatroomId, groupMemberOffset, 100)
        val active = repository.activity(7, chatroomId = group.chatroomId, limit = 1)
        if (!members.available) warning(members.error.orEmpty()) else {
            lastMembers = members.items
            list.addView(theme.label("成员 ${members.total} 人 · 当前显示 ${groupMemberOffset + 1}–${groupMemberOffset + members.items.size}", 13f, bold = true), spaced())
            members.items.forEach { member -> list.addView(row(member.displayName ?: member.username,
                "微信 ID：${member.username}\n群主：${member.isOwner?.let { if (it) "是" else "否" } ?: "未知"}") {
                prefillWriteTalker(member.username)
            }) }
            members.warnings.forEach(::warning)
            if (members.hasMore) list.addView(action("下一页群成员") {
                groupMemberOffset += 100; loadGroupDetails(group)
            }, spaced())
        }
        if (!active.available) warning(active.error.orEmpty()) else {
            selectedGroupActivity = active.items.firstOrNull()
            val item = active.items.firstOrNull()
            list.addView(theme.label(item?.let { "近 7 天：${it.messageCount} 条消息 · ${it.activeSenders} 个可识别发送者 · ${it.unknownSenderMessages} 条发送者未知" }
                ?: "近 7 天没有可读消息。", 13f), spaced())
            active.warnings.forEach(::warning)
        }
    }

    private fun showActiveGroups() {
        screen = Screen.GROUPS
        clear("近 7 天活跃群排行")
        content.addView(list)
        runTask("正在统计近 7 天群聊消息…") {
            list.removeAllViews()
            val page = repository.activity(7, limit = 50)
            if (!page.available) { showFailure(page.error.orEmpty()); return@runTask }
            setStatus("按本机近 7 天消息条数降序排列 · 群聊 ${page.total} 个")
            page.warnings.forEach(::warning)
            page.items.forEach { active ->
                row("${active.displayName} · ${active.messageCount} 条",
                    "可识别发送者 ${active.activeSenders} · 发送者未知 ${active.unknownSenderMessages}\n${active.chatroomId}") {
                    openGroup(GroupRecord(active.chatroomId, active.displayName))
                }.also(list::addView)
            }
            if (page.items.isEmpty()) list.addView(theme.label("最近 7 天没有可读群聊消息。", 13f, theme.muted))
            list.addView(action("返回群聊列表") { renderGroups() }, spaced())
        }
    }

    private fun prefillTalker(value: String) {
        talker.setText(value)
        screen = Screen.MESSAGES
        messagePage = 0
        snapshot = null
        currentQuery = null
        currentResults = emptyList()
        totalMessages = 0
        renderMessagesForm()
    }

    private fun prefillWriteTalker(value: String, remark: String? = null) {
        writeTalker.setText(value)
        remarkUsername.setText(value)
        currentRemark.text = "当前备注：${remark?.ifBlank { "无" } ?: "未在本页读取"}"
        screen = Screen.WRITE
        renderWriteForm()
    }

    private fun renderWriteForm() {
        screen = Screen.WRITE
        clear("发送与备注")
        status.text = "查询只读；写操作（发送消息、修改备注）只在你在确认弹窗点确认后才执行。"
        list.addView(theme.label("所有写操作都会先显示确认弹窗；取消或返回不会执行写入。", 12f, theme.muted))
        list.addView(theme.label("发送消息", 15f, bold = true), spaced())
        list.addView(writeTalker, spaced())
        list.addView(writeMessage, spaced())
        sendButton = action("发送") { confirmSendText() }
        list.addView(sendButton, spaced())
        list.addView(theme.label("消息发送失败会显示微信返回的结构化原因；本页不支持引用、群 @、图片、文件或名片发送。", 11.5f, theme.muted), spaced())
        list.addView(theme.label("修改联系人备注名", 15f, bold = true), spaced())
        list.addView(remarkUsername, spaced())
        list.addView(currentRemark, spaced())
        list.addView(newRemark, spaced())
        remarkButton = action("修改备注") { confirmRemark() }
        list.addView(remarkButton, spaced())
        setWriteBusy(writeBusy)
        content.addView(list, spaced())
    }

    private fun renderFtsForm() {
        screen = Screen.FULL_TEXT
        clear("全文检索")
        list.addView(theme.label("本机 FTS5 索引；微信库只读，首次使用需先建立索引。", 12f, theme.muted))
        list.addView(ftsKeyword, spaced())
        list.addView(ftsTalker, spaced())
        list.addView(ftsRange, spaced())
        list.addView(horizontal().apply {
            addView(action("搜索") { ftsPage = 0; runFtsSearch() }, weighted())
            addView(action("建立索引") { runFtsRebuild() }, weighted())
            addView(action("取消") { activeTask?.cancel(); setStatus("已请求取消当前操作") }, weighted())
        }, spaced())
        list.addView(ftsStatus, spaced())
        list.addView(horizontal().apply {
            addView(action("上一页") { if (ftsPage >= 20) { ftsPage -= 20; runFtsSearch() } }, weighted())
            addView(action("下一页") { if ((ftsPage + 20).toLong() < ftsTotal) { ftsPage += 20; runFtsSearch() } }, weighted())
        }, spaced())
        list.addView(ftsResults, spaced())
        content.addView(list, spaced())
        if (!ModulePrefs.localFtsEnabled) {
            ftsStatus.text = "请先在言外 App 设置里开启本地全文检索"
        }
    }

    private fun runFtsSearch() {
        if (!ModulePrefs.localFtsEnabled) {
            ftsStatus.text = "请先在言外 App 设置里开启本地全文检索"
            Toast.makeText(activity, "请先在言外 App 设置里开启本地全文检索", Toast.LENGTH_SHORT).show()
            return
        }
        val query = ftsKeyword.text.toString().trim()
        if (query.isBlank()) {
            ftsStatus.text = "请输入全文关键词"
            return
        }
        runTask("正在搜索本地全文索引…") {
            val index = openFtsIndex()
            if (withContext(Dispatchers.IO) { index.documentCount() } == 0L) {
                ftsResults.removeAllViews()
                ftsTotal = 0
                ftsStatus.text = "索引为空，请先点击“建立索引”"
                setStatus("索引为空，请先建立索引")
                return@runTask
            }
            val page = withContext(Dispatchers.IO) {
                index.search(query, talker = ftsTalker.text.toString().trim().takeIf(String::isNotBlank),
                    limit = 20, offset = ftsPage)
            }
            ftsTotal = page.total
            ftsResults.removeAllViews()
            page.items.forEach { ftsResults.addView(ftsRow(it)) }
            ftsStatus.text = if (page.total == 0L) "没有匹配结果" else
                "共 ${page.total} 条 · 当前 ${page.offset + 1}–${page.offset + page.items.size} 条"
            setStatus("本地全文检索完成：${page.total} 条")
            if (page.items.isEmpty()) ftsResults.addView(theme.label("没有匹配结果。", 13f, theme.muted))
        }
    }

    private fun runFtsRebuild() {
        if (!ModulePrefs.localFtsEnabled) {
            ftsStatus.text = "请先在言外 App 设置里开启本地全文检索"
            Toast.makeText(activity, "请先在言外 App 设置里开启本地全文检索", Toast.LENGTH_SHORT).show()
            return
        }
        val talker = ftsTalker.text.toString().trim().takeIf(String::isNotBlank)
        val nowSec = System.currentTimeMillis() / 1000
        val startTimeSec = when (ftsRange.selectedItemPosition) {
            0 -> nowSec - 7 * 24 * 60 * 60
            1 -> nowSec - 30 * 24 * 60 * 60
            2 -> nowSec - 90 * 24 * 60 * 60
            else -> null
        }
        runTask("正在从微信只读读取消息并建立索引…") {
            val index = openFtsIndex()
            val result = index.rebuildFromWeChatMessages(repository, talker = talker, startTimeSec = startTimeSec,
                endTimeSec = nowSec, batchSize = 100) { progress ->
                activity.runOnUiThread {
                    ftsStatus.text = "已读取 ${progress.read} 条，已建立 ${progress.indexed} 条"
                }
            }
            ftsPage = 0
            ftsTotal = 0
            ftsResults.removeAllViews()
            ftsStatus.text = "索引建立完成：${result.indexed} 条"
            setStatus("索引建立完成：${result.indexed} 条")
        }
    }

    private suspend fun openFtsIndex(): LocalFtsIndex = withContext(Dispatchers.IO) {
        ftsIndex ?: LocalFtsIndex.open(activity).also {
            it.ensureSchema()
            ftsIndex = it
        }
    }

    private fun ftsRow(hit: FtsHit): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(theme.dp(11), theme.dp(9), theme.dp(11), theme.dp(9))
        background = theme.shape(theme.card, 11, theme.border)
        isClickable = true
        isFocusable = true
        addView(theme.label("${hit.doc.talker} · ${ReplyProtocol.formatTime(hit.doc.ts * 1000)}", 14f, bold = true))
        addView(theme.label(hit.snippet, 12f, theme.muted).apply {
            text = highlighted(hit.snippet)
            setPadding(0, theme.dp(3), 0, 0)
        })
        setOnClickListener { showFtsDocument(hit) }
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = theme.dp(5) }
    }

    private fun highlighted(value: String): SpannableString {
        val result = SpannableString(value)
        var start = value.indexOf('[')
        while (start >= 0) {
            val end = value.indexOf(']', start + 1)
            if (end < 0) break
            result.setSpan(ForegroundColorSpan(theme.accent), start, end + 1, SpannableString.SPAN_EXCLUSIVE_EXCLUSIVE)
            result.setSpan(StyleSpan(Typeface.BOLD), start, end + 1, SpannableString.SPAN_EXCLUSIVE_EXCLUSIVE)
            start = value.indexOf('[', end + 1)
        }
        return result
    }

    private fun showFtsDocument(hit: FtsHit) {
        AlertDialog.Builder(activity)
            .setTitle("${hit.doc.talker} · ${ReplyProtocol.formatTime(hit.doc.ts * 1000)}")
            .setMessage(hit.doc.text)
            .setNegativeButton("关闭", null)
            .setPositiveButton("复制全文") { _, _ -> copy(hit.doc.text, "聊天记录") }
            .show()
    }

    private fun setWriteBusy(busy: Boolean) {
        writeBusy = busy
        sendButton?.isEnabled = !busy
        remarkButton?.isEnabled = !busy
    }

    private fun setStatus(message: String) {
        status.text = if (message.isBlank()) writeNotice else "$message\n$writeNotice"
    }

    private fun confirmSendText() {
        if (writeBusy) return
        val target = writeTalker.text.toString().trim()
        val text = writeMessage.text.toString()
        if (target.isBlank() || text.isBlank()) {
            showFailure("请输入接收人和消息内容")
            return
        }
        setWriteBusy(true)
        val preview = ScrollView(activity).apply {
            isFillViewport = true
            addView(theme.label(sendConfirmationText(target, text).let { if (it.length > 200) it.take(200) + "…" else it }, 14f))
        }
        AlertDialog.Builder(activity)
            .setTitle("确认发送")
            .setView(preview)
            .setNegativeButton("取消") { _, _ -> setWriteBusy(false) }
            .setPositiveButton("确认发送") { _, _ -> runWriteTask("正在发送消息…") { writeActions.sendText(target, text) } }
            .setOnCancelListener { setWriteBusy(false) }
            .show()
    }

    private fun confirmRemark() {
        if (writeBusy) return
        val username = remarkUsername.text.toString().trim()
        val remark = newRemark.text.toString()
        if (username.isBlank()) {
            showFailure("请输入联系人 username / wxid")
            return
        }
        setWriteBusy(true)
        AlertDialog.Builder(activity)
            .setTitle("确认修改备注")
            .setMessage(remarkConfirmationText(username, remark))
            .setNegativeButton("取消") { _, _ -> setWriteBusy(false) }
            .setPositiveButton("确认修改") { _, _ -> runWriteTask("正在保存联系人备注…") { writeActions.updateRemark(username, remark) } }
            .setOnCancelListener { setWriteBusy(false) }
            .show()
    }

    private fun runWriteTask(label: String, block: suspend () -> WriteResult) {
        setStatus(label)
        activeTask?.cancel()
        activeTask = scope.launch {
            try {
                val result = block()
                setStatus(result.message)
                Toast.makeText(activity, result.message, Toast.LENGTH_SHORT).show()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                showFailure(error.message ?: "微信写操作失败，请重试")
            } finally {
                setWriteBusy(false)
            }
        }
    }

    private fun renderMessagesForm() {
        screen = Screen.MESSAGES
        clear("聊天记录查询")
        list.addView(theme.label("本机只读查询 · 时间范围包含起始秒、不含结束秒", 12f, theme.muted))
        list.addView(talker, spaced())
        list.addView(keyword, spaced())
        list.addView(kind, spaced())
        list.addView(range, spaced())
        list.addView(action("设置自定义起止日期") { chooseStartDate() }, spaced())
        list.addView(fromLabel, spaced())
        list.addView(action("设置自定义结束日期") { chooseEndDate() }, spaced())
        list.addView(toLabel, spaced())
        range.setSelection(selectedRange)
        range.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                selectedRange = position
                if (position == 4) { fromLabel.visibility = View.VISIBLE; toLabel.visibility = View.VISIBLE }
                else { fromLabel.visibility = View.GONE; toLabel.visibility = View.GONE }
            }
        }
        list.addView(action("查询消息") { messagePage = 0; runMessageQuery() }, spaced())
        list.addView(queryStatus, spaced())
        list.addView(horizontal().apply {
            addView(action("上一页") { if (messagePage >= 50) { messagePage -= 50; runMessageQuery() } }, weighted())
            addView(action("下一页") { if ((messagePage + 50).toLong() < totalMessages) { messagePage += 50; runMessageQuery() } }, weighted())
        }, spaced())
        list.addView(theme.label("导出当前页或全部匹配结果：", 13f, bold = true), spaced())
        list.addView(horizontal().apply {
            ExportFormat.entries.forEach { format -> addView(action("本页 ${format.label}") { export(format, all = false) }, weighted()) }
        }, spaced())
        list.addView(horizontal().apply {
            ExportFormat.entries.forEach { format -> addView(action("全部 ${format.label}") { export(format, all = true) }, weighted()) }
        }, spaced())
        if (selectedRange == 4) { fromLabel.visibility = View.VISIBLE; toLabel.visibility = View.VISIBLE }
        else { fromLabel.visibility = View.GONE; toLabel.visibility = View.GONE }
        content.addView(list, spaced())
        content.addView(messageResults, spaced())
        messageResults.removeAllViews()
        currentQuery?.let { runMessageQuery(it) }
    }

    private fun chooseStartDate() {
        val initial = customStart ?: LocalDate.now().minusDays(7)
        DatePickerDialog(activity, { _, year, month, day ->
            customStart = LocalDate.of(year, month + 1, day); fromLabel.text = "自定义起始日期：$customStart"
        }, initial.year, initial.monthValue - 1, initial.dayOfMonth).show()
    }

    private fun chooseEndDate() {
        val initial = customEnd ?: LocalDate.now()
        DatePickerDialog(activity, { _, year, month, day ->
            customEnd = LocalDate.of(year, month + 1, day); toLabel.text = "自定义结束日期：$customEnd"
        }, initial.year, initial.monthValue - 1, initial.dayOfMonth).show()
    }

    private fun buildQuery(): DataQuery {
        val now = System.currentTimeMillis() / 1000
        val dateStart: Long?
        val dateEnd: Long?
        when (selectedRange) {
            0 -> { dateStart = now - 7 * 86_400L; dateEnd = now + 1 }
            1 -> { dateStart = now - 30 * 86_400L; dateEnd = now + 1 }
            2 -> { dateStart = now - 90 * 86_400L; dateEnd = now + 1 }
            4 -> {
                val dates = dev.jev.wechatmood.datatools.DataDates.inclusive(customStart, customEnd ?: LocalDate.now())
                dateStart = dates.startSec; dateEnd = dates.endSec
            }
            else -> { dateStart = null; dateEnd = null }
        }
        return DataQuery(talker.text.toString().trim(), keyword.text.toString(),
            MessageKind.entries.getOrElse(kind.selectedItemPosition) { MessageKind.ALL }, dateStart, dateEnd,
            MessageOrder.NEWEST_FIRST, 50, messagePage, if (messagePage == 0) null else snapshot)
    }

    private fun runMessageQuery(query: DataQuery? = null) = runTask("正在只读查询聊天记录…") {
        val request = query ?: buildQuery()
        val page = repository.messages(request)
        if (!page.available) { showFailure(page.error.orEmpty()); return@runTask }
        currentQuery = request.copy(snapshot = page.snapshot)
        snapshot = page.snapshot
        currentResults = page.items
        totalMessages = page.total
        setStatus("聊天消息：共 ${page.total} 条 · 本页 ${page.offset + 1}–${page.offset + page.items.size}")
        queryStatus.text = "匹配 ${page.total} 条 · 第 ${page.offset / 50 + 1} 页${if (page.hasMore) " · 还有下一页" else ""}"
        messageResults.removeAllViews()
        messageResults.addView(theme.label("匹配 ${page.total} 条；每页最多 200 条。点消息可查看完整可读正文并复制。", 12f, theme.muted))
        page.warnings.forEach { warning -> messageResults.addView(theme.label("说明：$warning", 11.5f, theme.muted)) }
        page.items.forEach(::showMessageRow)
        if (page.items.isEmpty()) messageResults.addView(theme.label("当前筛选条件没有匹配消息。", 13f, theme.muted))
    }

    private fun showMessageRow(hit: MessageHit) {
        val time = if (hit.createTimeSec > 0) ReplyProtocol.formatTime(hit.createTimeSec * 1000) else "时间未知"
        row("$time · ${hit.sender ?: hit.talker} · ${hit.typeLabel}", "${hit.text.take(160)}${if (hit.text.length > 160) "…" else ""}") {
            AppDialog.builder(activity).setTitle("${hit.typeLabel} · $time")
                .setMessage(buildString {
                    append("会话：${hit.talker}\n发送人：${hit.sender ?: "未知"}\n消息 ID：${hit.msgId}\n类型：${hit.type} · ${hit.typeLabel}\n\n${hit.text}")
                    hit.quotedText?.let { append("\n\n引用 ${hit.quotedSender.orEmpty()}：\n$it") }
                    hit.voiceTranscript?.let { append("\n\n语音转写：\n$it") }
                })
                .setPositiveButton("复制内容") { _, _ -> copy(hit.text, "消息内容") }
                .setNegativeButton("关闭", null).show()
        }.also(messageResults::addView)
    }

    private fun export(format: ExportFormat, all: Boolean) = runTask("正在准备 ${if (all) "全部匹配结果" else "当前页"}导出…") {
        var selectedQuery = currentQuery
        if (selectedQuery == null) {
            val initial = repository.messages(buildQuery())
            if (!initial.available) { showFailure(initial.error.orEmpty()); return@runTask }
            selectedQuery = buildQuery().copy(snapshot = initial.snapshot)
            currentQuery = selectedQuery
            snapshot = initial.snapshot
            currentResults = initial.items
            totalMessages = initial.total
        }
        val first = requireNotNull(selectedQuery)
        val rows = if (!all) currentResults else {
            val gathered = ArrayList<MessageHit>()
            var offset = 0
            var stable = first
            while (true) {
                if (gathered.size >= 50_000) throw IllegalStateException("匹配结果超过 50,000 条，请增加关键词或缩短时间范围后导出")
                val page = repository.messages(stable.copy(limit = 200, offset = offset))
                if (!page.available) throw IllegalStateException(page.error ?: "读取后续页失败")
                if (stable.snapshot != null && page.snapshot != stable.snapshot) throw IllegalStateException("微信数据快照已变化，请重新查询后导出")
                stable = stable.copy(snapshot = page.snapshot)
                gathered += page.items
                if (!page.hasMore) break
                offset = requireNotNull(page.nextCursor)
            }
            gathered
        }
        val subject = first.talker.ifBlank { "全部会话" }
        val result = WeChatDataExport.save(activity, rows, format, subject, first.startTimeSec, first.endTimeSec)
        if (result.error != null || result.path == null) { showFailure(result.error ?: "导出失败"); return@runTask }
        setStatus("已导出 ${result.rows} 条 · ${result.bytes} 字节 · ${if (result.usedFallback) "应用私有目录" else "下载目录"}")
        AppDialog.builder(activity).setTitle("${format.label} 导出完成")
            .setMessage("${result.rows} 条记录\n\n${result.path}")
            .setPositiveButton("复制保存路径") { _, _ -> copy(result.path, "导出路径") }
            .setNegativeButton("关闭", null).show()
    }

    private fun row(title: String, subtitle: String, onClick: () -> Unit): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL; setPadding(theme.dp(11), theme.dp(9), theme.dp(11), theme.dp(9))
        background = theme.shape(theme.card, 11, theme.border); isClickable = true; isFocusable = true
        addView(theme.label(title, 14f, bold = true))
        if (subtitle.isNotBlank()) addView(theme.label(subtitle, 12f, theme.muted).apply { setPadding(0, theme.dp(3), 0, 0) })
        setOnClickListener { runCatching(onClick).onFailure { showFailure("页面操作失败：${it.javaClass.simpleName}") } }
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = theme.dp(5) }
    }

    private fun spaced() = LinearLayout.LayoutParams(-1, -2).apply { topMargin = theme.dp(5) }

    private fun pager(offset: Int, previous: () -> Unit, next: () -> Unit) = horizontal().apply {
        addView(action("上一页") { previous() }, weighted())
        addView(action("从 $offset 开始") {}, weighted())
        addView(action("下一页") { next() }, weighted())
    }

    private fun updatePager(title: String, total: Long, offset: Int, size: Int, pageSize: Int,
        previous: () -> Unit, next: () -> Unit) {
        val row = horizontal().apply {
            addView(action("上一页") { previous() }, weighted())
            addView(action("$title ${if (total == 0L) 0 else offset / pageSize + 1} / ${((total + pageSize - 1) / pageSize).coerceAtLeast(1)}") {}, weighted())
            addView(action("下一页") { next() }, weighted())
        }
        content.addView(row, spaced())
        if (size == 0 && total == 0L) return
    }

    private fun warning(value: String) {
        list.addView(theme.label("说明：$value", 11.5f, theme.muted).apply { setPadding(0, theme.dp(4), 0, theme.dp(4)) })
    }

    private fun showFailure(message: String) {
        setStatus(message)
        queryStatus.text = message
        list.addView(theme.label(message.ifBlank { "微信数据暂不可用，请先在微信打开聊天或联系人页后再试。" }, 13f, theme.error))
        MoodLog.w("WECHAT_DATA_UI query_unavailable")
    }

    private fun runTask(label: String, block: suspend () -> Unit) {
        activeTask?.cancel()
        setStatus(label)
        activeTask = scope.launch {
            try { block() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Throwable) {
                MoodLog.w("WECHAT_DATA_UI failed=${error.javaClass.simpleName}")
                showFailure(error.message ?: "微信数据暂时无法读取，请重试")
            }
        }
    }

    private fun copy(value: String?, label: String) {
        if (value.isNullOrBlank()) return
        runCatching {
            (activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                .setPrimaryClip(ClipData.newPlainText(label, value))
        }.onSuccess { Toast.makeText(activity, "${label}已复制", Toast.LENGTH_SHORT).show() }
            .onFailure { showFailure("复制失败，请长按文本手动选择") }
    }

    fun dispose() { activeTask?.cancel(); activeTask = null; ftsIndex?.close(); ftsIndex = null; scope.cancel() }
}
