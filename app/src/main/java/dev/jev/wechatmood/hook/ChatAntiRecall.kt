package dev.jev.wechatmood.hook

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.TextView
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import dev.jev.wechatmood.core.HookHealth
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.core.MoodLog
import org.luckypray.dexkit.DexKitBridge
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.WeakHashMap

/** WeChat chat recall interception and the small row decoration owned by 言外. */
object ChatAntiRecall {
    private const val PREFS = "yanwai_chat_anti_recall"
    private const val RECORDS = "recall_records"
    private const val TYPE_KEY = ".sysmsg.\$type"
    private const val INVOKE_XML =
        "<sysmsg type=\"invokeMessage\"><invokeMessage><text><![CDATA[%s]]></text><timestamp><![CDATA[%s]]></timestamp><link><text><![CDATA[%s]]></text></link><preContent><![CDATA[%s]]></preContent><type><![CDATA[%s]]></type><msgSource><![CDATA[%s]]></msgSource></invokeMessage></sysmsg>"
    private const val TAG = "CHAT_ANTI_RECALL"

    @Volatile var recalled: Set<String> = emptySet()
        private set
    private var prefs: android.content.SharedPreferences? = null
    private val recordsLock = Any()
    private val dimmed = Collections.synchronizedMap(WeakHashMap<View, View>())
    private data class BadgeState(val badge: View, var anchor: View,
        val listener: ViewTreeObserver.OnPreDrawListener, val self: Boolean,
        val rowLocation: IntArray = IntArray(2), val anchorLocation: IntArray = IntArray(2))
    private val badges = Collections.synchronizedMap(WeakHashMap<View, BadgeState>())
    private val pendingOutgoing = Collections.synchronizedMap(WeakHashMap<Any, MessageMetadata>())
    private var xmlHooked = false
    private var outgoingHooked = false
    private var xmlMethod: Method? = null
    private var outgoingClass: Class<*>? = null
    private var skippedOtherLogged = false
    private var skippedSelfLogged = false

    /** Initializes the host-owned record store; hook discovery is supplied by the overload below. */
    @Synchronized
    fun install(context: Context) {
        if (prefs == null) {
            prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            recalled = prefs?.getStringSet(RECORDS, emptySet()).orEmpty().toSet()
        }
    }

    @Synchronized
    fun install(context: Context, bridge: DexKitBridge, loader: ClassLoader) {
        install(context)
        if (!xmlHooked) locateXml(bridge, loader)
        if (!outgoingHooked) locateOutgoing(bridge, loader)
        MoodLog.i("${TAG}_HOOKS xml=${if (xmlHooked) 1 else 0} outgoing=${if (outgoingHooked) 1 else 0}")
        HookHealth.record(HookHealth.KEY_CHAT_ANTI_RECALL, xmlHooked || outgoingHooked,
            "xml=${if (xmlHooked) 1 else 0} outgoing=${if (outgoingHooked) 1 else 0}",
            listOfNotNull(xmlMethod?.toGenericString(), outgoingClass?.name).joinToString("\n"))
    }

    private fun locateXml(bridge: DexKitBridge, loader: ClassLoader) {
        runCatching {
            val method = bridge.findMethod {
                searchPackages("com.tencent.mm.sdk.platformtools")
                matcher { usingStrings("MicroMsg.SDK.XmlParser", "[ %s ]") }
            }.mapNotNull { runCatching { it.getMethodInstance(loader) }.getOrNull() }
                .firstOrNull { it.parameterCount == 3 && it.returnType == Map::class.java }
                ?: return
            XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    handleXml(param)
                }
            })
            xmlMethod = method
            xmlHooked = true
            MoodLog.i("${TAG}_XML_TARGET ${method.toGenericString()}")
        }.onFailure { MoodLog.w("${TAG}_XML_LOCATE_FAILED ${it.javaClass.simpleName}") }
    }

    @Suppress("UNCHECKED_CAST")
    private fun handleXml(param: XC_MethodHook.MethodHookParam) {
        val result = param.result as? MutableMap<String, Any?> ?: return
        if (!ModulePrefs.chatAntiRecall) return
        val xml = param.args.getOrNull(0) as? String
        val root = param.args.getOrNull(1) as? String
        val typeValue = result[TYPE_KEY]
        if (typeValue != "revokemsg" && !skippedOtherLogged && xml.orEmpty().contains("revokemsg")) {
            skippedOtherLogged = true
            MoodLog.i("${TAG}_SKIPPED reason=already_handled_by_other")
        }
        val decision = ChatAntiRecallPolicy.decide(root, xml, typeValue, false,
            ModulePrefs.chatAntiRecall, ModulePrefs.chatAntiRecallOutgoing)
        if (decision == ChatAntiRecallPolicy.Decision.IGNORE || decision == ChatAntiRecallPolicy.Decision.SKIP_SELF) return
        val serverId = result[".sysmsg.revokemsg.newmsgid"]?.toString()?.toLongOrNull()
            ?: run { MoodLog.i("${TAG}_SKIPPED reason=no_message_row"); return }
        val message = ReplyDatabaseHistory.chatMessageSenderBySvrId(serverId.toString())
            ?: run { MoodLog.i("${TAG}_SKIPPED reason=no_message_row"); return }
        val isSelf = message.second == 1
        val finalDecision = ChatAntiRecallPolicy.decide(root, xml, typeValue, isSelf,
            ModulePrefs.chatAntiRecall, ModulePrefs.chatAntiRecallOutgoing)
        if (finalDecision == ChatAntiRecallPolicy.Decision.IGNORE) return
        if (finalDecision == ChatAntiRecallPolicy.Decision.SKIP_SELF) {
            if (!skippedSelfLogged) {
                skippedSelfLogged = true
                MoodLog.i("${TAG}_SKIPPED reason=self_not_enabled")
            }
            return
        }
        if (!record(message.first, serverId)) {
            MoodLog.w("${TAG}_SKIPPED reason=record_persist_failed")
            return
        }
        result[TYPE_KEY] = null
        MoodLog.i("${TAG}_RECORDED talker=${message.first} msgSvrId=$serverId self=$isSelf")
        refreshBoundRows(message.first, serverId)
    }

    private fun locateOutgoing(bridge: DexKitBridge, loader: ClassLoader) {
        runCatching {
            val anchor = bridge.findMethod {
                matcher { usingEqStrings(INVOKE_XML) }
            }.mapNotNull { runCatching { it.getMethodInstance(loader) }.getOrNull() }
                .firstOrNull() ?: return
            val type = anchor.declaringClass
            outgoingClass = type
            type.declaredConstructors.filter { it.parameterCount == 3 }.forEach { constructor ->
                constructor.isAccessible = true
                XposedBridge.hookMethod(constructor, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        MessageMetadata.read(param.args.getOrNull(0))?.let { pendingOutgoing[param.thisObject] = it }
                    }
                })
            }
            val sceneEnd = type.declaredMethods.firstOrNull {
                it.name == "onGYNetEnd" && it.parameterCount == 6 && it.returnType == Void.TYPE
            } ?: return
            sceneEnd.isAccessible = true
            XposedBridge.hookMethod(sceneEnd, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) { handleOutgoing(param) }
            })
            outgoingHooked = true
            MoodLog.i("${TAG}_OUTGOING_TARGET ${type.name}.${sceneEnd.name}${sceneEnd.parameterTypes.joinToString(prefix = "(", postfix = ")") { it.simpleName }}")
        }.onFailure { MoodLog.w("${TAG}_OUTGOING_LOCATE_FAILED ${it.javaClass.simpleName}") }
    }

    private fun handleOutgoing(param: XC_MethodHook.MethodHookParam) {
        val message = pendingOutgoing.remove(param.thisObject) ?: return
        if (!ModulePrefs.chatAntiRecall || !ModulePrefs.chatAntiRecallOutgoing || otherModuleHandled(param)) return
        val errType = (param.args.getOrNull(1) as? Number)?.toInt() ?: return
        val errCode = (param.args.getOrNull(2) as? Number)?.toInt() ?: return
        if (errType != 0 || errCode != 0 || message.isSend != 1 || message.serverId == 0L) return
        runCatching {
            val queueField = generateSequence(param.thisObject.javaClass) { it.superclass }
                .flatMap { it.declaredFields.asSequence() }
                .firstOrNull { field ->
                    field.type.isInterface && field.type.methods.any { it.name == "onSceneEnd" && it.parameterCount == 4 }
                } ?: return
            queueField.isAccessible = true
            val queue = queueField.get(param.thisObject) ?: return
            val end = queueField.type.methods.first { it.name == "onSceneEnd" && it.parameterCount == 4 }
            end.isAccessible = true
            end.invoke(queue, errType, errCode, param.args.getOrNull(3), param.thisObject)
            if (!record(message.talker, message.serverId)) {
                MoodLog.w("${TAG}_OUTGOING_FALLBACK reason=record_persist_failed")
                return@runCatching
            }
            MoodLog.i("${TAG}_RECORDED talker=${message.talker} msgSvrId=${message.serverId} self=true")
            refreshBoundRows(message.talker, message.serverId)
            param.result = null
        }.onFailure { MoodLog.w("${TAG}_OUTGOING_FALLBACK ${it.javaClass.simpleName}") }
    }

    private fun otherModuleHandled(param: XC_MethodHook.MethodHookParam): Boolean {
        if (param.result != null) return true
        return runCatching {
            generateSequence<Class<*>>(param.javaClass as Class<*>) { it.superclass }
                .flatMap { it.declaredFields.asSequence() }
                .firstOrNull { it.name == "returnEarly" }?.let {
                    it.isAccessible = true; it.getBoolean(param)
                } == true
        }.getOrDefault(false)
    }

    private fun record(talker: String, serverId: Long): Boolean {
        val key = ChatAntiRecallPolicy.encodeKey(talker, serverId)
        synchronized(recordsLock) {
            if (key in recalled) return true
            val next = recalled + key
            val saved = prefs?.edit()?.putStringSet(RECORDS, next)?.commit() == true
            if (saved) recalled = next
            return saved
        }
    }

    fun isRecalled(talker: String, serverId: Long): Boolean =
        ChatAntiRecallPolicy.encodeKey(talker, serverId) in recalled

    fun onRowRecycled(row: View) { clear(row) }

    fun onRowBound(row: View, talker: String, serverId: Long, isSelf: Boolean) {
        clear(row)
        if (!ModulePrefs.chatAntiRecall || !isRecalled(talker, serverId)) return
        val anchor = findAnchor(row) ?: return
        val content = anchor
        content.alpha = 0.4f
        dimmed[row] = content
        val badge = makeBadge(row.context)
        val size = dp(row.context, 28)
        val group = row as? ViewGroup ?: return
        val params = if (badge is TextView) {
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        } else ViewGroup.LayoutParams(size, size)
        group.addView(badge, params)
        badge.alpha = 0.4f
        val listener = ViewTreeObserver.OnPreDrawListener {
            badges[row]?.let { position(row, it) }
            true
        }
        badges[row] = BadgeState(badge, anchor, listener, isSelf)
        row.viewTreeObserver.addOnPreDrawListener(listener)
    }

    fun refreshBoundRows() {
        MessageSniffer.antiRecallBindings().forEach { binding ->
            binding.row.post {
                if (MessageSniffer.hasBoundMessage(binding.row))
                    onRowBound(binding.row, binding.talker, binding.serverId, binding.isSelf)
            }
        }
    }

    private fun refreshBoundRows(talker: String, serverId: Long) {
        MessageSniffer.antiRecallBindings().filter { it.talker == talker && it.serverId == serverId }
            .forEach { binding -> binding.row.post {
                if (MessageSniffer.hasBoundMessage(binding.row)) onRowBound(binding.row, talker, serverId, binding.isSelf)
            } }
    }

    private fun clear(row: View) {
        dimmed.remove(row)?.alpha = 1f
        val state = badges.remove(row) ?: return
        row.viewTreeObserver.takeIf { it.isAlive }?.removeOnPreDrawListener(state.listener)
        (row as? ViewGroup)?.removeView(state.badge)
    }

    private fun findAnchor(row: View): View? {
        val holder = row.tag ?: return null
        val method = generateSequence(holder.javaClass) { it.superclass }.flatMap { it.declaredMethods.asSequence() }
            .firstOrNull { it.name == "getMainContainerView" && it.parameterCount == 0 } ?: return null
        return runCatching { method.isAccessible = true; method.invoke(holder) as? View }.getOrNull()
            ?.takeIf { it !== row && it.isShown }
    }

    private fun position(row: View, state: BadgeState) {
        if (!row.isAttachedToWindow || row.width <= 0 || state.badge.measuredWidth <= 0) return
        val anchor = state.anchor.takeIf { it.isAttachedToWindow && it.width > 0 } ?: findAnchor(row) ?: return
        state.anchor = anchor
        row.getLocationOnScreen(state.rowLocation); anchor.getLocationOnScreen(state.anchorLocation)
        val left = state.anchorLocation[0] - state.rowLocation[0]
        val right = left + anchor.width
        val bottom = state.anchorLocation[1] - state.rowLocation[1] + anchor.height
        val (x, y) = ChatAntiRecallPolicy.badgePosition(row.width, row.height, left, right, bottom,
            state.badge.measuredWidth, state.badge.measuredHeight, dp(row.context, 4), state.self)
        if (state.badge.translationX != x || state.badge.translationY != y) {
            state.badge.translationX = x; state.badge.translationY = y
        }
    }

    private fun makeBadge(context: Context): View = if (ModulePrefs.chatAntiRecallBadge == "text") {
        TextView(context).apply {
            text = "已撤回"; textSize = 12f; includeFontPadding = false
            setTextColor(if (dark(context)) Color.rgb(239, 154, 154) else Color.rgb(198, 40, 40))
            val h = dp(context, 6); val v = dp(context, 3); setPadding(h, v, h, v)
            background = GradientDrawable().apply {
                cornerRadius = dp(context, 14).toFloat()
                setColor(if (dark(context)) Color.rgb(62, 28, 28) else Color.rgb(255, 205, 210))
            }
        }
    } else RecallBadgeIcon(context)

    private class RecallBadgeIcon(context: Context) : View(context) {
        private val bg = Paint(Paint.ANTI_ALIAS_FLAG)
        private val fg = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2.5f; strokeCap = Paint.Cap.ROUND }
        override fun onDraw(canvas: Canvas) {
            val dark = (resources.configuration.uiMode and 0x30) == 0x20
            bg.color = if (dark) Color.rgb(62, 28, 28) else Color.rgb(255, 205, 210)
            fg.color = if (dark) Color.rgb(239, 154, 154) else Color.rgb(198, 40, 40)
            val cx = width / 2f; val cy = height / 2f; val r = minOf(width, height) / 2f
            canvas.drawCircle(cx, cy, r, bg)
            val p = Path().apply { moveTo(cx - r * .28f, cy - r * .22f); lineTo(cx + r * .28f, cy - r * .22f); moveTo(cx - r * .18f, cy - r * .38f); lineTo(cx + r * .18f, cy - r * .38f); moveTo(cx - r * .22f, cy - r * .12f); lineTo(cx - r * .15f, cy + r * .3f); lineTo(cx + r * .15f, cy + r * .3f); lineTo(cx + r * .22f, cy - r * .12f) }
            canvas.drawPath(p, fg)
        }
    }

    private fun dark(context: Context) = (context.resources.configuration.uiMode and 0x30) == 0x20
    private fun dp(context: Context, value: Int) = (value * context.resources.displayMetrics.density).toInt()
}
