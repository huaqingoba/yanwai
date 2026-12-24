package dev.jev.wechatmood.hook

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.text.InputType
import android.view.View
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import dev.jev.wechatmood.agent.AgentConfirmation
import dev.jev.wechatmood.agent.AgentEvent
import dev.jev.wechatmood.agent.AgentHistoryStore
import dev.jev.wechatmood.agent.AgentLoopResult
import dev.jev.wechatmood.agent.AgentSession
import dev.jev.wechatmood.agent.AgentTools
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.glass.LiquidGlassSpinner
import dev.jev.wechatmood.mcp.McpClient
import dev.jev.wechatmood.mcp.McpConfig
import dev.jev.wechatmood.mcp.McpServer
import dev.jev.wechatmood.mcp.McpToolRegistry
import dev.jev.wechatmood.mcp.McpTransport
import dev.jev.wechatmood.reply.ReplySettings
import java.util.UUID

internal class WeChatAgentView(
    private val activity: Activity,
    account: String?,
    private val registry: McpToolRegistry,
    private val mcpClient: McpClient,
    private val settings: () -> ReplySettings,
) {
    private val theme = ReplyTheme(activity)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val store = object : AgentHistoryStore {
        override suspend fun load() = ModulePrefs.agentHistory()
        override suspend fun save(value: String) = ModulePrefs.saveAgentHistory(value)
    }
    private val session = AgentSession(settings, AgentTools.inWeChat(activity, account), registry, store)
    private val rootPanel = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private val conversationPanel = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(-1, -1)
    }
    private val chatStatus = theme.label("模型：未配置 · MCP：0 个已启用", 12f, theme.muted)
    private val messages = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private val messageScroll = ScrollView(activity).apply {
        isFillViewport = true
        addView(messages)
    }
    private val toolStatus = theme.action("", quiet = true) { toggleToolDetails() }.apply { visibility = View.GONE }
    private val toolDetails = theme.label("", 12f, theme.muted).apply { visibility = View.GONE }
    private val input = EditText(activity).apply {
        hint = "向言外 Agent 提问"
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        minLines = 1
        maxLines = 4
        filters = arrayOf(android.text.InputFilter.LengthFilter(4000))
        setTextColor(theme.ink)
        setHintTextColor(theme.muted)
        background = theme.shape(theme.card, 10, theme.border)
        setPadding(theme.dp(10), theme.dp(8), theme.dp(10), theme.dp(8))
    }
    private val sendButton = theme.action("发送", primary = true) { send() }
    private val errorContainer = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
    }
    private val configView = McpConfigView(activity, mcpClient, ::onMcpConfigSaved) { showConversation() }
    private var activeJob: Job? = null
    private var refreshJob: Job? = null
    private var confirmation: CompletableDeferred<Boolean>? = null
    private var loadingHistory = true

    val root: View get() = rootPanel

    init {
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(chatStatus, LinearLayout.LayoutParams(0, -2, 1f))
            addView(theme.action("MCP 服务", quiet = true) { showConfig() }, LinearLayout.LayoutParams(-2, theme.dp(40)))
        }
        conversationPanel.addView(header)
        conversationPanel.addView(messageScroll, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = theme.dp(6) })
        conversationPanel.addView(toolStatus)
        conversationPanel.addView(toolDetails)
        conversationPanel.addView(errorContainer)
        conversationPanel.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(input, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = theme.dp(6) })
            addView(sendButton, LinearLayout.LayoutParams(-2, theme.dp(44)))
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = theme.dp(6) })
        rootPanel.addView(conversationPanel, LinearLayout.LayoutParams(-1, -1))
        configView.root.visibility = View.GONE
        rootPanel.addView(configView.root, LinearLayout.LayoutParams(-1, -1))
        scope.launch {
            session.restore()
            loadingHistory = false
            renderHistory()
            updateHeader()
        }
    }

    fun onOpened() {
        refreshJob?.cancel()
        refreshJob = scope.launch {
            setToolStatus("正在刷新 MCP 工具…", "", false)
            val tools = withContext(Dispatchers.IO) { registry.refresh() }
            updateHeader()
            setToolStatus(if (registry.lastErrors.isEmpty()) "MCP 工具已刷新：${tools.size} 个" else
                "MCP 刷新完成：${tools.size} 个工具，${registry.lastErrors.size} 个服务失败",
                registry.lastErrors.joinToString("\n"), false)
        }
    }

    fun dispose() {
        confirmation?.cancel()
        activeJob?.cancel()
        refreshJob?.cancel()
        configView.dispose()
        scope.cancel()
    }

    private fun send() {
        if (loadingHistory || activeJob?.isActive == true) return
        val text = input.text.toString().trim()
        if (text.isBlank()) return
        input.text.clear()
        clearError()
        appendMessage("user", text)
        setBusy(true)
        activeJob = scope.launch {
            try {
                val result = session.send(text, ::confirmSend, ::onAgentEvent)
                when (result) {
                    is AgentLoopResult.Completed -> Unit
                    is AgentLoopResult.Failed -> showError(result.message)
                }
                renderHistory()
            } finally {
                confirmation?.cancel()
                confirmation = null
                setBusy(false)
            }
        }
    }

    private suspend fun confirmSend(request: AgentConfirmation): Boolean {
        val pending = CompletableDeferred<Boolean>()
        confirmation = pending
        withContext(Dispatchers.Main.immediate) { showConfirmation(request, pending) }
        return try { pending.await() } finally {
            withContext(Dispatchers.Main.immediate) {
                if (confirmation === pending) confirmation = null
                messages.findViewWithTag<View>(pending)?.let(messages::removeView)
            }
        }
    }

    private fun showConfirmation(request: AgentConfirmation, pending: CompletableDeferred<Boolean>) {
        val card = LinearLayout(activity).apply {
            tag = pending
            orientation = LinearLayout.VERTICAL
            setPadding(theme.dp(12), theme.dp(10), theme.dp(12), theme.dp(10))
            background = theme.shape(theme.card, 12, theme.border)
        }
        card.addView(theme.label("将要发送到 ${request.talker}：\n${request.text}", 14f))
        card.addView(theme.label("只有点击确认后才会调用微信发送。", 12f, theme.muted), LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = theme.dp(5)
        })
        card.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(theme.action("取消", quiet = true) { pending.complete(false) }, LinearLayout.LayoutParams(0, theme.dp(42), 1f))
            addView(theme.action("确认发送", primary = true) { pending.complete(true) }, LinearLayout.LayoutParams(0, theme.dp(42), 1f))
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = theme.dp(6) })
        messages.addView(card, messageLayout())
        messageScroll.post { messageScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun onAgentEvent(event: AgentEvent) {
        when (event) {
            is AgentEvent.TextDelta -> setToolStatus("正在整理回复…", event.text, false)
            is AgentEvent.ToolCallStarted -> setToolStatus("工具调用中：${event.name}", "点击展开查看工具结果。", true)
            is AgentEvent.ToolResult -> setToolStatus("工具已返回：${event.name}", event.result, true)
            is AgentEvent.ConfirmationRequired -> setToolStatus("等待确认发送…", "请在确认卡片中选择确认或取消。", true)
            is AgentEvent.FinalReply -> setToolStatus("回复完成", "", false)
            is AgentEvent.Failure -> showError(event.message)
        }
    }

    private fun appendMessage(role: String, content: String) {
        val bubble = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(theme.dp(10), theme.dp(8), theme.dp(10), theme.dp(8))
            background = theme.shape(if (role == "user") theme.card else theme.surface, 10, theme.border)
        }
        bubble.addView(theme.label(if (role == "user") "你" else "言外 Agent", 11f, theme.muted, bold = true))
        bubble.addView(theme.label(content, 14f))
        messages.addView(bubble, messageLayout())
        messageScroll.post { messageScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun renderHistory() {
        messages.removeAllViews()
        session.history.forEach { appendMessage(it.role, it.content) }
    }

    private fun showError(message: String) {
        errorContainer.removeAllViews()
        errorContainer.addView(theme.label(message, 12f, theme.muted))
        errorContainer.addView(theme.action("复制错误", quiet = true) {
            val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return@action
            clipboard.setPrimaryClip(ClipData.newPlainText("Agent 错误", message))
        })
        errorContainer.visibility = View.VISIBLE
    }

    private fun clearError() {
        errorContainer.removeAllViews()
        errorContainer.visibility = View.GONE
    }

    private fun setBusy(busy: Boolean) {
        sendButton.isEnabled = !busy
        sendButton.text = if (busy) "处理中…" else "发送"
        input.isEnabled = !busy
        if (!busy && toolStatus.text.isNullOrBlank()) toolStatus.visibility = View.GONE
    }

    private fun setToolStatus(label: String, detail: String, expandable: Boolean) {
        toolStatus.text = label
        toolStatus.tag = expandable
        toolStatus.visibility = if (label.isBlank()) View.GONE else View.VISIBLE
        toolDetails.text = detail
        toolDetails.visibility = View.GONE
    }

    private fun toggleToolDetails() {
        if (toolStatus.tag != true) return
        toolDetails.visibility = if (toolDetails.visibility == View.VISIBLE) View.GONE else View.VISIBLE
    }

    private fun updateHeader() {
        val model = settings().model.takeIf(String::isNotBlank) ?: "未配置"
        val count = ModulePrefs.mcpServers().count(McpServer::enabled)
        chatStatus.text = "模型：$model · MCP：$count 个已启用"
    }

    private fun showConfig() {
        refreshJob?.cancel()
        conversationPanel.visibility = View.GONE
        configView.root.visibility = View.VISIBLE
        configView.reload()
    }

    private fun showConversation() {
        configView.root.visibility = View.GONE
        conversationPanel.visibility = View.VISIBLE
        updateHeader()
    }

    private fun onMcpConfigSaved() {
        updateHeader()
        onOpened()
    }

    private fun messageLayout() = LinearLayout.LayoutParams(-1, -2).apply {
        bottomMargin = theme.dp(6)
        marginStart = theme.dp(4)
        marginEnd = theme.dp(4)
    }
}

private class McpConfigView(
    private val activity: Activity,
    private val client: McpClient,
    private val onSaved: () -> Unit,
    private val onBack: () -> Unit,
) {
    private val theme = ReplyTheme(activity)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val content = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    val root = ScrollView(activity).apply { isFillViewport = true; addView(content) }
    private val serverList = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private val name = input("服务名称", 100)
    private val url = input("服务 URL（HTTP/HTTPS）", 2048)
    private val token = input("Bearer Token", 4096, secret = true)
    private val transport = LiquidGlassSpinner(activity)
    private val enabled = CheckBox(activity).apply { text = "启用服务器"; setTextColor(theme.ink); isChecked = true }
    private val clear = theme.label("Token 以密码形式编辑；留空即清除已有 Token。", 12f, theme.muted)
    private val feedback = theme.label("", 12f, theme.muted)
    private var servers = emptyList<McpServer>()
    private var selectedId: String? = null
    private var operation: Job? = null

    init {
        transport.adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item,
            McpTransport.entries.map { it.name })
        content.setPadding(theme.dp(4), 0, theme.dp(4), theme.dp(12))
        content.addView(theme.action("‹ 返回 Agent", quiet = true) { onBack() })
        content.addView(theme.label("MCP 服务", 16f, bold = true))
        content.addView(serverList)
        content.addView(theme.action("新建服务", quiet = true) { clearForm() })
        content.addView(name)
        content.addView(url)
        content.addView(transport, LinearLayout.LayoutParams(-1, theme.dp(44)))
        content.addView(token)
        content.addView(clear)
        content.addView(enabled)
        content.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(theme.action("保存", primary = true) { save() }, LinearLayout.LayoutParams(0, theme.dp(44), 1f))
            addView(theme.action("测试连接（tools/list）", quiet = true) { testConnection() },
                LinearLayout.LayoutParams(0, theme.dp(44), 1f))
        })
        content.addView(feedback)
        reload()
    }

    fun reload() {
        servers = ModulePrefs.mcpServers()
        renderServers()
    }

    fun dispose() {
        operation?.cancel()
        scope.cancel()
    }

    private fun renderServers() {
        serverList.removeAllViews()
        if (servers.isEmpty()) serverList.addView(theme.label("尚未配置 MCP 服务器", 12f, theme.muted))
        servers.forEach { server ->
            serverList.addView(theme.action("${server.name} · ${server.transport} · ${if (server.enabled) "已启用" else "已停用"}") {
                selectedId = server.id
                name.setText(server.name)
                url.setText(server.url)
                token.setText(server.bearerToken)
                transport.setSelection(McpTransport.entries.indexOf(server.transport))
                enabled.isChecked = server.enabled
                feedback.text = "已载入 ${server.name}"
            })
        }
    }

    private fun clearForm() {
        selectedId = null
        name.text.clear()
        url.text.clear()
        token.text.clear()
        transport.setSelection(0)
        enabled.isChecked = true
        feedback.text = "请输入新服务配置"
    }

    private fun save() {
        if (operation?.isActive == true) return
        val server = currentServer() ?: return
        val next = servers.filterNot { it.id == server.id } + server
        operation = scope.launch {
            feedback.text = "正在保存…"
            val saved = ModulePrefs.saveMcpServers(next)
            feedback.text = if (saved) "配置已保存" else "保存失败，请检查设置连接"
            if (saved) {
                servers = next
                renderServers()
                onSaved()
            }
        }
    }

    private fun testConnection() {
        if (operation?.isActive == true) return
        val server = currentServer() ?: return
        operation = scope.launch {
            feedback.text = "正在连接并读取 tools/list…"
            when (val result = withContext(Dispatchers.IO) { client.listTools(server) }) {
                is dev.jev.wechatmood.mcp.McpResult.Success -> feedback.text = "连接成功：${result.value.size} 个工具"
                is dev.jev.wechatmood.mcp.McpResult.Failure -> feedback.text = "连接失败：${result.message}"
            }
        }
    }

    private fun currentServer(): McpServer? {
        val serverName = name.text.toString().trim()
        val serverUrl = url.text.toString().trim()
        if (serverName.isBlank() || serverUrl.isBlank()) {
            feedback.text = "服务名称和 URL 不能为空"
            return null
        }
        return runCatching {
            McpServer(selectedId ?: UUID.randomUUID().toString(), serverName, serverUrl,
                McpTransport.entries.getOrElse(transport.selectedItemPosition) { McpTransport.HTTP },
                token.text.toString(), enabled.isChecked)
                .also { McpConfig.encode(listOf(it)) }
        }.getOrElse {
            feedback.text = it.message ?: "MCP 配置无效"
            null
        }
    }

    private fun input(hintText: String, max: Int, secret: Boolean = false) = EditText(activity).apply {
        hint = hintText
        inputType = if (secret) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        filters = arrayOf(android.text.InputFilter.LengthFilter(max))
        setTextColor(theme.ink)
        setHintTextColor(theme.muted)
        background = theme.shape(theme.card, 10, theme.border)
        setPadding(theme.dp(10), theme.dp(8), theme.dp(10), theme.dp(8))
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = theme.dp(6) }
    }
}
