package dev.jev.wechatmood.hook

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.view.MenuItem
import android.view.View
import android.widget.PopupMenu
import android.widget.Toast
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import dev.jev.wechatmood.core.AnalysisInput
import dev.jev.wechatmood.core.ManualAnalysis
import dev.jev.wechatmood.core.HookHealth
import dev.jev.wechatmood.core.MoodLog
import org.luckypray.dexkit.DexKitBridge
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.WeakHashMap

/** Extend the host bubble menu and provide the same analysis actions on our own card. */
internal enum class MessageMenuAddShape { ICON_ARGUMENT, STANDARD_MENU }

/** Match both the module's icon overload and Android/WeChat's standard Menu.add overload. */
internal fun messageMenuAddShape(method: Method, menuItemType: Class<*>, drawableType: Class<*>): MessageMenuAddShape? {
    if (!menuItemType.isAssignableFrom(method.returnType)) return null
    val intType = Int::class.javaPrimitiveType ?: return null
    return when {
        method.parameterTypes.contentEquals(arrayOf(intType, CharSequence::class.java, drawableType)) ->
            MessageMenuAddShape.ICON_ARGUMENT
        method.parameterTypes.contentEquals(arrayOf(intType, intType, intType, CharSequence::class.java)) ->
            MessageMenuAddShape.STANDARD_MENU
        else -> null
    }
}

object MessageMenu {
    private const val ITEM_ID = 0x4a455601
    private const val REPLY_ITEM_ID = 0x4a455602
    private const val CLOSE_ITEM_ID = 0x4a455603
    private const val COPY_RESULT_ITEM_ID = 0x4a455604
    private const val SHARE_RESULT_ITEM_ID = 0x4a455605
    private const val HISTORY_ITEM_ID = 0x4a455606
    private const val CLEAR_POST_HISTORY_ITEM_ID = 0x4a455607
    private const val CLEAR_ALL_HISTORY_ITEM_ID = 0x4a455608
    private const val WEB_RESULT_ITEM_ID = 0x4a455609
    private const val CLOSE = "关闭卡片"
    private const val REANALYZE = "重新分析"
    private data class Target(val view: WeakReference<View>, val input: AnalysisInput? = null,
        val reply: MessageMetadata? = null, val force: Boolean = false, val epoch: String = ReplyDatabaseHistory.pendingAccountScope())
    // Bind callbacks to the actual menu item, not a global last-pressed message.
    private val targets = Collections.synchronizedMap(WeakHashMap<MenuItem, Target>())

    class HookPoints(val create: List<Method>, val select: List<Method>)

    fun showCardMenu(view: View, input: AnalysisInput): Boolean = runCatching {
        val target = Target(WeakReference(view), input, force = true)
        val mood = dev.jev.wechatmood.core.MoodStore.get(input.key)?.takeUnless { it.intentFailed }
        val historyStore = ChatAnalysisHistory.store(view.context)
        val historyRecords = historyStore.load(input.key)
        val hasResult = mood != null
        val hasHistory = historyRecords.isNotEmpty() || hasResult
        val items = CardMenuModel.items(CardMenuAvailability(hasResult, hasHistory, historyStore.postCount() > 0))
        CardActionMenu.show(view, items) { item ->
            val current = target.view.get() ?: return@show
            if (target.epoch != ReplyDatabaseHistory.pendingAccountScope()) {
                Toast.makeText(current.context, "消息已变化，请重新长按目标消息", Toast.LENGTH_SHORT).show()
                return@show
            }
            runCatching {
                when (item.action) {
                    CardMenuAction.COPY -> {
                        val result = requireNotNull(mood)
                        val text = ChatAnalysisPresentation.shareText(result, input)
                        (current.context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager)
                            .setPrimaryClip(android.content.ClipData.newPlainText("聊天分析结果", text))
                        Toast.makeText(current.context, "已复制分析结果", Toast.LENGTH_SHORT).show()
                    }
                    CardMenuAction.SHARE -> {
                        val send = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(android.content.Intent.EXTRA_TEXT, ChatAnalysisPresentation.shareText(requireNotNull(mood), input))
                        }
                        val activity = current.context.activityOrNull()
                        if (activity != null) activity.startActivity(android.content.Intent.createChooser(send, "分享分析结果"))
                        else current.context.startActivity(android.content.Intent.createChooser(send, "分享分析结果")
                            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                    CardMenuAction.HISTORY -> {
                        if (hasResult && historyRecords.isEmpty()) ChatAnalysisHistory.recordIfChanged(current.context, input,
                            requireNotNull(mood), ensureStored = true)
                        AnalysisHistoryDialog(current.context.activityOrNull() ?: return@runCatching, historyStore,
                            input.key, AnalysisHistoryKind.CHAT).show()
                    }
                    CardMenuAction.WEB -> dev.jev.wechatmood.report.AnalysisCardExport.generate(view, input)
                    CardMenuAction.EXPORT_IMAGE -> dev.jev.wechatmood.report.AnalysisCardExport.exportImage(view, input)
                    CardMenuAction.REANALYZE -> select(item.itemId, target)
                    CardMenuAction.CLEAR_POST -> {
                        if (hasResult && historyStore.load(input.key).isEmpty())
                            ChatAnalysisHistory.recordIfChanged(current.context, input, requireNotNull(mood), ensureStored = true)
                        AnalysisHistoryDialog(current.context.activityOrNull() ?: return@runCatching, historyStore,
                            input.key, AnalysisHistoryKind.CHAT).confirmClearPostHistory()
                    }
                    CardMenuAction.CLEAR_ALL ->
                        AnalysisHistoryDialog(current.context.activityOrNull() ?: return@runCatching, historyStore,
                            input.key, AnalysisHistoryKind.CHAT).confirmClearAllHistory()
                    CardMenuAction.CLOSE -> select(item.itemId, target)
                }
            }.onFailure { MoodLog.e("CARD_MENU_ACTION_FAILED 分析卡菜单操作失败", it) }
        }
    }.onFailure { MoodLog.e("CARD_MENU_FAILED 无法打开分析卡菜单", it) }.getOrDefault(false)

    /** Same fixed nine actions and ordering for chat and Moments analysis cards. */
    fun showCardMenu(view: View, reanalyze: () -> Unit, close: () -> Unit,
        copyResult: (() -> Unit)? = null, shareResult: (() -> Unit)? = null,
        history: (() -> Unit)? = null, clearPostHistory: (() -> Unit)? = null,
        clearAllHistory: (() -> Unit)? = null, generateWeb: (() -> Unit)? = null,
        exportImage: (() -> Unit)? = null,
        hasResult: Boolean = copyResult != null, hasHistory: Boolean = history != null,
        hasAnyHistory: Boolean = clearAllHistory != null): Boolean = runCatching {
        val actions = mapOf(
            CardMenuAction.COPY to copyResult, CardMenuAction.SHARE to shareResult,
            CardMenuAction.HISTORY to history, CardMenuAction.WEB to generateWeb,
            CardMenuAction.EXPORT_IMAGE to exportImage,
            CardMenuAction.CLEAR_POST to clearPostHistory, CardMenuAction.CLEAR_ALL to clearAllHistory,
        )
        CardActionMenu.show(view, CardMenuModel.items(CardMenuAvailability(hasResult, hasHistory, hasAnyHistory))) { item ->
            runCatching {
                when (item.action) {
                    CardMenuAction.REANALYZE -> reanalyze()
                    CardMenuAction.CLOSE -> close()
                    else -> actions[item.action]?.invoke()
                }
            }.onFailure { MoodLog.e("CARD_MENU_ACTION_FAILED 分析卡菜单操作失败", it) }
        }
    }.onFailure { MoodLog.e("CARD_MENU_FAILED 无法打开分析卡菜单", it) }.getOrDefault(false)

    private fun select(id: Int, target: Target) {
        val view = target.view.get() ?: return
        runCatching {
            val accepted = target.epoch == ReplyDatabaseHistory.pendingAccountScope() && when (id) {
                REPLY_ITEM_ID -> target.reply?.let { MessageSniffer.suggestReply(view, it) } == true
                CLOSE_ITEM_ID -> target.input?.let { MessageSniffer.closeCard(view, it) } == true
                ITEM_ID -> target.input?.let { MessageSniffer.analyzeMessage(view, it, target.force) } == true
                else -> false
            }
            if (!accepted) Toast.makeText(view.context, "消息已变化，请重新长按目标消息", Toast.LENGTH_SHORT).show()
        }.onFailure { MoodLog.e("MESSAGE_MENU_ACTION_FAILED 单条消息操作失败", it) }
    }

    /** Share the chat-binding scan's bridge; parsing a large host APK twice is unnecessary. */
    fun locate(bridge: DexKitBridge, loader: ClassLoader): HookPoints = runCatching {
        val create = bridge.findMethod {
            matcher { usingStrings("MicroMsg.ChattingItem", "msg is null!") }
        }.mapNotNull { runCatching { it.getMethodInstance(loader) }.getOrNull() }
        val select = bridge.findMethod {
            matcher { usingStrings("MicroMsg.ChattingItem", "context item select failed, null dataTag") }
        }.mapNotNull { runCatching { it.getMethodInstance(loader) }.getOrNull() }
        HookPoints(create, select)
    }.onFailure { MoodLog.e("MESSAGE_MENU_LOCATE_FAILED 消息菜单定位失败", it) }
        .getOrElse { HookPoints(emptyList(), emptyList()) }

    fun install(points: List<HookPoints>) {
        val hooks = mutableListOf<XC_MethodHook.Unhook>()
        runCatching {
            val builders = points.flatMap { it.create }.distinct().filter {
                it.declaringClass.name.startsWith("com.tencent.mm.ui.chatting.viewitems.") &&
                    it.parameterCount >= 2 && View::class.java.isAssignableFrom(it.parameterTypes[1])
            }
            val handlers = points.flatMap { it.select }.distinct().filter {
                it.declaringClass.name.startsWith("com.tencent.mm.ui.chatting.viewitems.") &&
                    it.parameterCount >= 1 && MenuItem::class.java.isAssignableFrom(it.parameterTypes[0]) &&
                    it.returnType == Void.TYPE
            }
            check(builders.isNotEmpty() && handlers.isNotEmpty()) { "当前微信未找到消息菜单创建或选择入口" }
            // Install click handling first so there can never be an action without a handler.
            for (method in handlers) hooks += XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val item = param.args[0] as? MenuItem ?: return
                    if (item.itemId != ITEM_ID && item.itemId != CLOSE_ITEM_ID && item.itemId != REPLY_ITEM_ID) return
                    val target = targets.remove(item) ?: return
                    param.result = null
                    select(item.itemId, target)
                    runCatching { finishSelection(param.thisObject) }
                        .onFailure { MoodLog.e("MESSAGE_MENU_CLEANUP_FAILED 消息菜单收尾失败", it) }
                }
            })
            for (method in builders) hooks += XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    runCatching {
                        val view = param.args[1] as? View ?: return@runCatching
                        val input = MessageSniffer.inputForView(view)?.takeIf { ManualAnalysis.identity(it) != null }
                        val replyTarget = MessageSniffer.replyTargetForView(view)
                        if (input == null && replyTarget == null) return@runCatching
                        val menu = param.args[0] ?: return@runCatching
                        if (containsItem(menu, ITEM_ID) || containsItem(menu, REPLY_ITEM_ID)) return@runCatching
                        val icon = IntentIcon(view.resources.displayMetrics.density,
                            view.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
                                android.content.res.Configuration.UI_MODE_NIGHT_YES)
                        if (input != null) {
                            val force = BubbleDecorator.cardRow(view, input.key) != null
                            val item = addItem(menu, ITEM_ID, if (force) REANALYZE else "翻译意图", icon)
                            targets[item] = Target(WeakReference(view), input, force = force)
                            if (force) {
                                val close = addItem(menu, CLOSE_ITEM_ID, CLOSE, icon)
                                targets[close] = Target(WeakReference(view), input)
                            }
                        }
                        if (replyTarget != null) {
                            val reply = addItem(menu, REPLY_ITEM_ID, "帮我回", icon)
                            targets[reply] = Target(WeakReference(view), reply = replyTarget)
                        }
                    }.onFailure { MoodLog.e("MESSAGE_MENU_BUILD_FAILED 无法添加翻译意图菜单", it) }
                }
            })
            HookHealth.record(
                HookHealth.KEY_MESSAGE_MENU,
                true,
                ("LOCATE_MATCH；hook 已安装 builders=${builders.size} handlers=${handlers.size}\n" +
                    builders.joinToString("\n") { it.toGenericString() } + "\n" +
                    handlers.joinToString("\n") { it.toGenericString() }).trim(),
                "MessageMenu builders/select handlers",
            )
            MoodLog.i("MESSAGE_MENU_READY 翻译意图菜单已连接：${builders.size}/${handlers.size}")
        }.onFailure {
            hooks.forEach { hook -> runCatching { hook.unhook() } }
            HookHealth.record(HookHealth.KEY_MESSAGE_MENU, false,
                "未命中或 hook 安装失败：${it.javaClass.simpleName} ${it.message.orEmpty()}",
                "MessageMenu builders/select handlers")
            MoodLog.e("MESSAGE_MENU_HOOK_FAILED 翻译意图菜单未适配", it)
        }
    }

    private fun containsItem(menu: Any, id: Int): Boolean {
        val intType = Int::class.javaPrimitiveType ?: return false
        val find = menu.javaClass.methods.firstOrNull {
            it.name == "findItem" && it.parameterTypes.contentEquals(arrayOf(intType)) &&
                MenuItem::class.java.isAssignableFrom(it.returnType)
        } ?: return false
        return runCatching { find.invoke(menu, id) != null }.getOrDefault(false)
    }

    private fun addItem(menu: Any, id: Int, title: CharSequence, icon: Drawable): MenuItem {
        val methods = menu.javaClass.methods
        val iconAdd = methods.firstOrNull {
            messageMenuAddShape(it, MenuItem::class.java, Drawable::class.java) == MessageMenuAddShape.ICON_ARGUMENT
        }
        if (iconAdd != null) {
            iconAdd.isAccessible = true
            return iconAdd.invoke(menu, id, title, icon) as? MenuItem
                ?: error("消息菜单未返回新增选项")
        }
        val standardAdd = methods.firstOrNull {
            messageMenuAddShape(it, MenuItem::class.java, Drawable::class.java) == MessageMenuAddShape.STANDARD_MENU
        } ?: error("消息菜单没有受支持的 add 签名")
        standardAdd.isAccessible = true
        val item = standardAdd.invoke(menu, 0, id, 0, title) as? MenuItem
            ?: error("消息菜单未返回新增选项")
        item.setIcon(icon)
        return item
    }

    private fun fields(type: Class<*>): List<Field> =
        generateSequence(type) { it.superclass }.takeWhile { it != Any::class.java }
            .flatMap { it.declaredFields.asSequence() }.filter { !Modifier.isStatic(it.modifiers) }
            .onEach { it.isAccessible = true }.toList()

    /** The host selection handler normally invokes these two menu/selection cleanup callbacks. */
    private fun finishSelection(handler: Any): Boolean {
        val listener = fields(handler.javaClass).firstOrNull {
            View.OnLongClickListener::class.java.isAssignableFrom(it.type)
        }?.get(handler) ?: return false
        val callbacks = fields(listener.javaClass).filter { field ->
            val type = field.type
            !type.isInterface && Modifier.isAbstract(type.modifiers) &&
                type.declaredMethods.filter { Modifier.isAbstract(it.modifiers) }.singleOrNull()?.let {
                    it.parameterCount == 0 && it.returnType == Void.TYPE
                } == true
        }
        if (callbacks.isEmpty()) return false
        callbacks.forEach { field ->
            val callback = field.get(listener) ?: return@forEach
            val method = field.type.declaredMethods.single { Modifier.isAbstract(it.modifiers) }
            method.isAccessible = true
            method.invoke(callback)
        }
        return true
    }

    /** Runtime drawable avoids looking up module resources from WeChat's resource table. */
    private class IntentIcon(density: Float, dark: Boolean) : Drawable() {
        private val size = (24 * density).toInt()
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (dark) 0xFFE8E8E8.toInt() else 0xFF333333.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 1.8f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        override fun draw(canvas: Canvas) {
            val saved = canvas.save()
            canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
            canvas.scale(bounds.width() / 24f, bounds.height() / 24f)
            canvas.drawPath(Path().apply {
                moveTo(5f, 3f); lineTo(19f, 3f); quadTo(21f, 3f, 21f, 5f)
                lineTo(21f, 15f); quadTo(21f, 17f, 19f, 17f)
                lineTo(10f, 17f); lineTo(5f, 21f); lineTo(5f, 17f)
                quadTo(3f, 17f, 3f, 15f); lineTo(3f, 5f); quadTo(3f, 3f, 5f, 3f)
            }, paint)
            canvas.drawLine(7f, 8f, 17f, 8f, paint)
            canvas.drawLine(7f, 12f, 14f, 12f, paint)
            canvas.restoreToCount(saved)
        }
        override fun getIntrinsicWidth() = size
        override fun getIntrinsicHeight() = size
        override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
        override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter; invalidateSelf() }
        @Deprecated("Deprecated in Android")
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }
}
