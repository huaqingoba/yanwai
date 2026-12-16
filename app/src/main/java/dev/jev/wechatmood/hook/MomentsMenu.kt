package dev.jev.wechatmood.hook

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.*
import androidx.core.view.WindowCompat
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import dev.jev.wechatmood.analysis.AnalysisRouter
import dev.jev.wechatmood.core.*
import dev.jev.wechatmood.reply.*
import kotlinx.coroutines.*
import org.luckypray.dexkit.DexKitBridge
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.WeakHashMap

/** Replace a Moments post's native long-press menu with a small, target-bound Yanwai action card. */
internal object MomentsMenu {
    internal data class HookPoint(val method: java.lang.reflect.Method)
    internal data class BoundTarget(val activity: Activity, val anchor: View, val row: View,
        val image: View?, val post: MomentsContext)
    private val attached = Collections.synchronizedMap(WeakHashMap<Activity, MomentsActionCard>())

    fun locate(bridge: DexKitBridge, loader: ClassLoader): List<HookPoint> = runCatching {
        bridge.findMethod {
            matcher { usingStrings("com.tencent.mm.plugin.sns.ui.item.BaseTimeLineItem\$9", "android/view/View\$OnLongClickListener") }
        }.mapNotNull { data -> runCatching { data.getMethodInstance(loader) }.getOrNull() }
            .filter { method -> method.name == "onLongClick" && method.parameterTypes.contentEquals(arrayOf(View::class.java)) &&
                method.returnType == Boolean::class.javaPrimitiveType &&
                method.declaringClass.name.startsWith("com.tencent.mm.plugin.sns.ui.item.") }
            .distinct().map(::HookPoint)
    }.onFailure { MoodLog.w("MOMENTS_LOCATE_FAILED ${it.javaClass.simpleName}") }
        .getOrDefault(emptyList())

    fun install(points: List<HookPoint>) {
        if (points.isEmpty()) {
            MoodLog.w("MOMENTS_HOOK_UNAVAILABLE 微信朋友圈长按入口未定位，已跳过朋友圈扩展")
            return
        }
        var installed = 0
        points.map { it.method }.distinct().forEach { method ->
            runCatching {
                XposedBridge.hookMethod(method, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        try {
                            val anchor = param.args.firstOrNull() as? View ?: return
                            val activity = runCatching { anchor.context.activityOrNull() }.getOrNull() ?: return
                            if (!activity.javaClass.name.contains("plugin.sns.ui")) return
                            // The target is frozen from this listener/view pair before the menu is suppressed.
                            val bound = runCatching { bindTarget(activity, param.thisObject, anchor) }.getOrNull()
                            if (bound == null) {
                                MoodLog.w("MOMENTS_TARGET_UNRESOLVED 朋友圈条目结构未识别，保留微信原生菜单")
                                return
                            }
                            val shown = runCatching {
                                attached.remove(activity)?.dismiss()
                                MomentsActionCard(activity, bound).also { card -> card.show(); attached[activity] = card }
                            }.onFailure { MoodLog.e("MOMENTS_CARD_FAILED 朋友圈浮层打开失败，保留微信原生菜单", it) }
                            if (shown.isSuccess) param.result = true
                        } catch (error: Throwable) {
                            runCatching { MoodLog.e("MOMENTS_HOOK_CALLBACK_FAILED 已保留微信原生菜单", error) }
                        }
                    }
                })
                installed++
            }.onFailure { MoodLog.w("MOMENTS_HOOK_SKIPPED ${it.javaClass.simpleName}") }
        }
        if (installed > 0) MoodLog.i("MOMENTS_HOOK_READY 朋友圈长按入口已连接 methods=$installed")
    }

    fun onDismiss(activity: Activity, card: MomentsActionCard) {
        if (attached[activity] === card) attached.remove(activity)
    }

    private fun bindTarget(activity: Activity, listener: Any, anchor: View): BoundTarget? {
        val snsInfo = findSnsInfo(listener, anchor) ?: return null
        val timeline = invokeNoArg(snsInfo, "getTimeLine") ?: return null
        val snsId = invokeNoArg(snsInfo, "getSnsId")?.toString().orEmpty()
            .ifBlank { readString(timeline, "Id").orEmpty() }.takeIf(String::isNotBlank) ?: return null
        val authorId = invokeNoArg(snsInfo, "getUserName")?.toString().orEmpty()
            .ifBlank { readString(timeline, "UserName").orEmpty() }
        val name = readString(timeline, "publicPhotoAccountNickName").orEmpty()
        val body = readString(timeline, "ContentDesc").orEmpty().trim()
        val author = name.ifBlank { visibleAuthor(anchor, authorId, body) }.ifBlank { authorId.ifBlank { "朋友圈作者" } }
        val row = rowFor(anchor)
        val image = MediaImage.imageViewIn(row, wholeRow = true)
            ?: anchor.takeIf { it is android.widget.ImageView }
        val type = (invokeNoArg(snsInfo, "getTypeFlag") as? Number)?.toInt()
        val hasPhoto = image != null || type == 2
        val time = ((invokeNoArg(snsInfo, "getCreateTime") as? Number)?.toLong() ?: 0L) * 1000L
        val comments = visibleComments(row, author, body)
        val post = MomentsContext(snsId, author, body, comments, time, hasPhoto)
        return BoundTarget(activity, anchor, row, image, post)
    }

    private fun findSnsInfo(listener: Any, anchor: View): Any? {
        val visited = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Any, Boolean>())
        fun visit(value: Any?, depth: Int): Any? {
            if (value == null || depth > 5 || !visited.add(value)) return null
            val name = value.javaClass.name
            if (name == "com.tencent.mm.plugin.sns.storage.SnsInfo") return value
            if (value is View) {
                visit(runCatching { value.tag }.getOrNull(), depth + 1)?.let { return it }
                visit(runCatching { value.getTag(0x7f0a6c41) }.getOrNull(), depth + 1)?.let { return it }
            }
            if (name.startsWith("com.tencent.mm.plugin.sns.ui.item.") ||
                name == "com.tencent.mm.plugin.sns.storage.AdSnsInfo" || name.endsWith("BaseViewHolder")) {
                for (field in fields(value.javaClass)) {
                    val type = field.type.name
                    if (type == "com.tencent.mm.plugin.sns.storage.SnsInfo" ||
                        type == "com.tencent.mm.plugin.sns.storage.AdSnsInfo" ||
                        type.endsWith("BaseViewHolder") || type.startsWith("com.tencent.mm.plugin.sns.ui.item.")) {
                        visit(runCatching { field.get(value) }.getOrNull(), depth + 1)?.let { return it }
                    }
                    if (View::class.java.isAssignableFrom(field.type))
                        visit(runCatching { field.get(value) }.getOrNull(), depth + 1)?.let { return it }
                }
            }
            return null
        }
        visit(listener, 0)?.let { return it }
        return generateSequence(anchor) { it.parent as? View }.mapNotNull { current ->
            visit(runCatching { current.tag }.getOrNull(), 0)
        }.firstOrNull()
    }

    private fun rowFor(anchor: View): View {
        var result = anchor
        var current: View = anchor
        while (true) {
            val parent = current.parent as? View ?: break
            if (parent is android.widget.ListView || parent.javaClass.name.endsWith("RecyclerView")) break
            result = parent
            current = parent
        }
        return result
    }

    private fun visibleAuthor(anchor: View, username: String, body: String): String = textViews(rowFor(anchor))
        .firstOrNull { it != username && it != body && it.length in 1..60 && !it.contains(':') &&
            !it.matches(Regex(".*(分钟前|小时前|昨天|刚刚|\u5206\u949f).*")) }.orEmpty()

    private fun visibleComments(row: View, author: String, body: String): List<String> = textViews(row)
        .asSequence().map(String::trim).filter { it.length in 2..180 && it != author && it != body }
        .filterNot { it in setOf("赞", "评论", "删除", "转发", "全文", "收起", "展开") }
        .filterNot { it.matches(Regex("(\u521a\u521a|\u6628\u5929|\\d{1,2}:\\d{2}|\\d+\u5206\u949f\u524d).*")) }
        .distinct().take(6).toList()

    private fun textViews(root: View): List<String> = buildList {
        fun visit(view: View, depth: Int) {
            if (depth > 24 || size > 1000 || !view.isShown) return
            (view as? TextView)?.text?.toString()?.trim()?.takeIf(String::isNotBlank)?.let(::add)
            if (view is ViewGroup) for (index in 0 until view.childCount) visit(view.getChildAt(index), depth + 1)
        }
        visit(root, 0)
    }

    private fun invokeNoArg(receiver: Any, name: String): Any? = runCatching {
        receiver.javaClass.methods.firstOrNull { it.name == name && it.parameterCount == 0 }?.invoke(receiver)
    }.getOrNull()

    private fun readString(receiver: Any, name: String): String? = runCatching {
        generateSequence(receiver.javaClass) { it.superclass }.flatMap { it.declaredFields.asSequence() }
            .firstOrNull { it.name == name }?.apply { isAccessible = true }?.get(receiver) as? String
    }.getOrNull()

    private fun fields(type: Class<*>): List<Field> = generateSequence(type) { it.superclass }
        .takeWhile { it != Any::class.java }.flatMap { it.declaredFields.asSequence() }
        .filterNot { Modifier.isStatic(it.modifiers) }.onEach { runCatching { it.isAccessible = true } }.toList()

    private fun Context.activityOrNull(): Activity? = when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext.activityOrNull()
        else -> null
    }

}

internal class MomentsActionCard(private val activity: Activity, private val target: MomentsMenu.BoundTarget) {
    private val density = activity.resources.displayMetrics.density
    private val dark = activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    private val prefs = activity.getSharedPreferences(ModulePrefs.FILE_NAME, Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val dialog = Dialog(activity)
    private val text = TextView(activity)
    private var identity = ReplyIdentitySetting()
    private var historyLimit = ReplyHistoryLimit.DEFAULT
    private var knowledgeLabel = "知识库：读取中…"
    private val analysisEffort = dev.jev.wechatmood.core.ThinkingEffortControl(ModulePrefs::analysisSettings,
        { ModulePrefs.saveEffort(ModulePrefs.EffortScope.ANALYSIS, it) },
        effortOf = { it?.intent?.llm?.effort ?: ThinkingEffort.MINIMAL }, labelPrefix = "分析思考")
    private val replyEffort = dev.jev.wechatmood.core.ThinkingEffortControl(ModulePrefs::analysisSettings,
        ModulePrefs::saveThinkingEffort, labelPrefix = "思考")
    private val memoryEffort = dev.jev.wechatmood.core.ThinkingEffortControl(ModulePrefs::analysisSettings,
        { ModulePrefs.saveEffort(ModulePrefs.EffortScope.MEMORY, it) },
        effortOf = { it?.memoryEffort ?: ThinkingEffort.MINIMAL }, labelPrefix = "整理思考")

    fun show() {
        val theme = ReplyTheme(activity)
        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(14))
            background = GradientDrawable().apply {
                cornerRadius = dp(22).toFloat()
                setColor(if (dark) 0xE824292D.toInt() else 0xEAF8F9FA.toInt())
                setStroke(dp(1), if (dark) 0x557A8588 else 0x44FFFFFF)
            }
            elevation = dp(18).toFloat()
        }
        column.addView(theme.label("朋友圈 · ${target.post.author}", 16f, theme.ink, bold = true),
            LinearLayout.LayoutParams(-1, -2))
        column.addView(theme.label("长按这条朋友圈", 12f, theme.muted).apply { setPadding(0, dp(3), 0, dp(10)) })
        val grid = android.widget.GridLayout(activity).apply { columnCount = 2; rowCount = 2 }
        listOf(
            "◉" to "分析意图", "↗" to "帮我回", "⚙" to "参数设置", "×" to "关闭卡片",
        ).forEachIndexed { index, (icon, title) ->
            val button = TextView(activity).apply {
                text = "$icon\n$title"; textSize = 14f; gravity = Gravity.CENTER
                setTextColor(theme.ink); minHeight = dp(72); setPadding(dp(8), dp(6), dp(8), dp(6))
                background = theme.shape(if (dark) 0x442F3B40 else 0x77FFFFFF, 16, theme.border)
                isClickable = true; isFocusable = true
                setOnClickListener {
                    when (index) {
                        0 -> analyze()
                        1 -> launchReply()
                        2 -> showParameters()
                        else -> dismiss()
                    }
                }
            }
            val params = android.widget.GridLayout.LayoutParams().apply {
                width = 0; height = dp(72); columnSpec = android.widget.GridLayout.spec(index % 2, 1f)
                rowSpec = android.widget.GridLayout.spec(index / 2); setMargins(dp(4), dp(4), dp(4), dp(4))
            }
            grid.addView(button, params)
        }
        column.addView(grid)
        text.textSize = 13f; text.setTextColor(theme.ink); text.setLineSpacing(dp(3).toFloat(), 1f)
        text.visibility = View.GONE; text.setPadding(dp(4), dp(10), dp(4), dp(2)); text.setTextIsSelectable(true)
        column.addView(text, LinearLayout.LayoutParams(-1, -2))
        dialog.setContentView(column)
        dialog.setOnDismissListener { MomentsMenu.onDismiss(activity, this); scope.cancel() }
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(0.12f)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            if (Build.VERSION.SDK_INT >= 31) {
                addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                setBackgroundBlurRadius(dp(28))
            }
            attributes = attributes.apply { gravity = Gravity.CENTER; width = minOf(dp(340), (activity.resources.displayMetrics.widthPixels * .88f).toInt()); height = -2 }
            WindowCompat.setDecorFitsSystemWindows(this, true)
            setLayout(minOf(dp(340), (activity.resources.displayMetrics.widthPixels * .88f).toInt()), -2)
        }
    }

    fun dismiss() { if (dialog.isShowing) dialog.dismiss() }

    private fun analyze() {
        if (!dialog.isShowing) return
        text.visibility = View.VISIBLE; text.text = "正在读取朋友圈文字与配图…"
        scope.launch {
            try {
                val settings = withContext(Dispatchers.IO) {
                    if (ModulePrefs.analysisSettings() == null) ModulePrefs.reload(force = true)
                    ModulePrefs.analysisSettings()
                } ?: error("言外设置尚未连接")
                val mediaEnabled = settings.analysisMediaEnabled && ModulePrefs.analysisMediaEnabled
                val capture = if (target.post.hasPhoto && mediaEnabled) runCatching {
                    target.image?.let { MediaImage.capture(it) }
                } else Result.success(null)
                val uri = capture.getOrNull()
                val unavailable = target.post.hasPhoto && mediaEnabled && (uri == null || capture.isFailure)
                val input = target.post.analysisInput(uri, unavailable)
                val result = withContext(Dispatchers.IO) {
                    AnalysisRouter.analyze(input, settings,
                        exchangeLlm = { config, payload -> ReplyHttpClient().request(config, payload) { it } },
                        mediaEnabled = { ModulePrefs.analysisMediaEnabled })
                }
                if (dialog.isShowing) text.text = render(result)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                MoodLog.w("MOMENTS_ANALYSIS_FAILED ${error.javaClass.simpleName}")
                if (dialog.isShowing) text.text = "朋友圈分析失败：${error.message ?: "请检查分析模型设置后重试"}"
            }
        }
    }

    private fun render(mood: Mood): String = buildString {
        when {
            target.post.hasPhoto && mood.detail.contains("图片未能读取") -> appendLine("图片未能读取，已改用纯文字分析。")
            target.post.hasPhoto && mood.detail.contains("模型不支持图片") -> appendLine("模型不支持图片，已改用纯文字分析。")
            target.post.hasPhoto && mood.detail.contains("图片分析已关闭") -> appendLine("图片分析已关闭，仅分析文字。")
        }
        appendLine("情绪：${mood.distribution.joinToString("、") { "${it.label} ${it.percent}%" }}")
        AnalysisCardContent.lines(mood, ModulePrefs.analysisSettings()?.cardDisplay ?: CardDisplaySettings())
            .filterNot { it.emotion || it.label == "智能分析" }
            .forEach { appendLine(it.text) }
    }.trim()

    private fun launchReply() {
        scope.launch {
            val uri = if (target.post.hasPhoto) target.image?.let { runCatching { MediaImage.capture(it) }.getOrNull() } else null
            val context = target.post.replyContext(historyLimit, uri)
            val host = withContext(Dispatchers.Main.immediate) { MessageSniffer.suggestMomentsReply(context, identity, historyLimit) }
            if (host) dismiss()
            else if (dialog.isShowing) text.apply { visibility = View.VISIBLE; text = "帮我回面板暂不可用，请在微信中重试。" }
        }
    }

    private fun showParameters() {
        val theme = ReplyTheme(activity)
        val panel = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(8), dp(4), dp(8), dp(4)) }
        panel.addView(theme.label("修改后立即用于本条朋友圈", 12f, theme.muted), LinearLayout.LayoutParams(-1, -2))
        fun action(label: String, onClick: () -> Unit) {
            val row = TextView(activity).apply {
                text = label; textSize = 14f; setTextColor(theme.ink); gravity = Gravity.CENTER_VERTICAL
                minHeight = dp(48); setPadding(dp(12), 0, dp(12), 0)
                background = theme.shape(if (dark) 0x332F3B40 else 0x55FFFFFF, 12)
                setOnClickListener { onClick() }
            }
            panel.addView(row, LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, dp(3), 0, dp(3)) })
        }
        fun effortRow(control: dev.jev.wechatmood.core.ThinkingEffortControl) {
            lateinit var row: TextView
            row = TextView(activity).apply {
                text = control.label; textSize = 14f; setTextColor(theme.ink); gravity = Gravity.CENTER_VERTICAL
                minHeight = dp(48); setPadding(dp(12), 0, dp(12), 0); background = theme.shape(if (dark) 0x332F3B40 else 0x55FFFFFF, 12)
                setOnClickListener {
                    if (control.saving) return@setOnClickListener
                    PopupMenu(activity, this).apply {
                        ThinkingEffort.entries.forEach { menu.add(0, it.ordinal, it.ordinal, it.label) }
                        setOnMenuItemClickListener { item ->
                            val selected = ThinkingEffort.entries.getOrNull(item.itemId) ?: return@setOnMenuItemClickListener false
                            scope.launch { control.select(selected) { if (dialog.isShowing) row.text = control.label }; row.text = control.label }
                            true
                        }
                        show()
                    }
                }
            }
            panel.addView(row, LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, dp(3), 0, dp(3)) })
        }
        effortRow(analysisEffort); effortRow(replyEffort); effortRow(memoryEffort)
        action("回复条数：${variantCount()} 条") {
            PopupMenu(activity, panel.getChildAt(3)).apply {
                listOf(1, 2, 3, 5).forEach { menu.add(0, it, it, "$it 条") }
                setOnMenuItemClickListener { item ->
                    prefs.edit().putInt(ReplySettings.KEY_VARIANT_COUNT, ReplySettings.variantsOf(item.itemId)).apply()
                    ModulePrefs.reload(force = true); showParameters(); true
                }; show()
            }
        }
        action("身份角色：${identity.relationship.displayLabel(identity.customText)}") { chooseIdentity() }
        action("最近历史条数：$historyLimit") {
            val options = (ReplyHistorySelection.OPTIONS + ReplyHistoryLimit.DEFAULT).distinct().sorted()
            AppDialog.builder(activity).setTitle("最近历史条数").setItems(options.map(Int::toString).toTypedArray()) { _, index ->
                historyLimit = options[index]; showParameters()
            }.setNegativeButton("取消", null).show()
        }
        action(knowledgeLabel) { chooseKnowledge() }
        val scroll = ScrollView(activity).apply { addView(panel) }
        AppDialog.builder(activity).setTitle("朋友圈参数设置")
            .setView(scroll)
            .setNegativeButton("完成", null).show()
    }

    private fun chooseIdentity() {
        val choices = ReplyRelationship.entries.filter { it != ReplyRelationship.UNSPECIFIED }
        AppDialog.builder(activity).setTitle("选择身份角色")
            .setItems(choices.map { it.displayLabel() }.toTypedArray()) { _, index ->
                val picked = choices[index]
                if (picked == ReplyRelationship.OTHER) {
                    val input = EditText(activity).apply { hint = "例如：多年同事"; filters = arrayOf(android.text.InputFilter.LengthFilter(ReplyRelationship.MAX_CUSTOM_LENGTH)) }
                    AppDialog.builder(activity).setTitle("自定义身份").setView(input)
                        .setNegativeButton("取消", null)
                        .setPositiveButton("保存") { _, _ -> identity = ReplyIdentitySetting(picked, input.text.toString()); showParameters() }
                        .show()
                } else { identity = ReplyIdentitySetting(picked); showParameters() }
            }.setNegativeButton("取消", null).show()
    }

    private fun chooseKnowledge() {
        scope.launch {
            try {
                val current = withContext(Dispatchers.IO) { KnowledgeModeProvider.getGlobal(activity) }
                val options = ReplyKnowledgeMode.entries
                AppDialog.builder(activity).setTitle("知识库")
                    .setItems(options.map { it.label }.toTypedArray()) { _, index -> scope.launch {
                        try {
                            val selected = withContext(Dispatchers.IO) { KnowledgeModeProvider.putGlobal(activity, options[index]) }
                            knowledgeLabel = "知识库：${selected.label}"
                            showParameters()
                        } catch (error: Exception) { MoodLog.w("MOMENTS_KNOWLEDGE_SAVE_FAILED ${error.javaClass.simpleName}") }
                    } }.setNegativeButton("取消", null).show()
                knowledgeLabel = "知识库：${current.label}"
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { MoodLog.w("MOMENTS_KNOWLEDGE_READ_FAILED ${error.javaClass.simpleName}") }
        }
    }

    private fun variantCount() = ReplySettings.variantsOf(prefs.getInt(ReplySettings.KEY_VARIANT_COUNT, ReplySettings.DEFAULT_VARIANTS))
    private fun dp(value: Int) = (value * density).toInt()
}
