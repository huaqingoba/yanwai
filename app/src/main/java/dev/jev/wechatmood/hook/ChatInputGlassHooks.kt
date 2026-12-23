package dev.jev.wechatmood.hook

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.animation.ValueAnimator
import android.view.MotionEvent
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.ViewTreeObserver
import android.widget.EditText
import android.widget.RelativeLayout
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import dev.jev.wechatmood.core.HookHealth
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.glass.glasmio.GlasmioGlassBinding
import dev.jev.wechatmood.glass.glasmio.GlasmioGlassDrawable
import dev.jev.wechatmood.glass.glasmio.GlasmioMaterial
import org.luckypray.dexkit.DexKitBridge
import java.lang.reflect.Method
import java.util.WeakHashMap

/** Glasmio native-view rendering and WeKit FloatingChatFooter layout hooks. */
internal object ChatInputGlassHooks {
    // Settings key: chat_input_glass_enabled
    private const val TAG = "CHAT_INPUT_GLASS_HOOK"
    private const val FOOTER = "com.tencent.mm.pluginsdk.ui.chat.ChatFooter"
    private const val PANEL = "com.tencent.mm.pluginsdk.ui.chat.ChatFooterBottom"
    private const val APP_PANEL = "com.tencent.mm.pluginsdk.ui.chat.AppPanel"
    private const val COMMENT_FOOTER = "com.tencent.mm.plugin.sns.ui.SnsCommentFooter"
    private const val WE_BUTTON = "com.tencent.mm.ui.widget.imageview.WeImageButton"
    private const val DEFAULT_RADIUS_DP = 24f
    private const val SIDE_MARGIN_DP = 12f
    private const val BOTTOM_GAP_DP = 8f
    private const val ELEVATION_DP = 4f
    private const val PANEL_TOP_RESERVE_DP = 120f
    private const val MIN_PANEL_HEIGHT_DP = 160f

    private data class Original(
        val background: android.graphics.drawable.Drawable?,
        val backgroundTint: android.content.res.ColorStateList?,
        val elevation: Float,
        val outline: ViewOutlineProvider?,
        val clipToOutline: Boolean,
        val visibility: Int,
        val layout: ViewGroup.LayoutParams?,
        val padding: IntArray,
    )
    private data class Reparented(val panel: View, val parent: ViewGroup, val index: Int,
        val layout: ViewGroup.LayoutParams?, val id: Int, val rules: Map<View, ViewGroup.LayoutParams>)
    private class Mutation(val owner: View) {
        val originals = LinkedHashMap<View, Original>()
        val drawables = LinkedHashMap<View, GlasmioGlassDrawable>()
        val backends = LinkedHashMap<View, GlasmioGlassBinding>()
        var panel: Reparented? = null
        var baseRecyclerPadding: Int? = null
        var recycler: View? = null
        var preDraw: ViewTreeObserver.OnPreDrawListener? = null
        var attachedListener: View.OnAttachStateChangeListener? = null
        var applying = false
    }

    private val footers = WeakHashMap<View, Mutation>()
    private val commentBars = WeakHashMap<View, Mutation>()
    private val knownFooters = WeakHashMap<View, Boolean>()
    private val knownCommentBars = WeakHashMap<View, Boolean>()
    private val panelNaturalHeights = WeakHashMap<View, Int>()
    private val resizingAppPanels = WeakHashMap<View, Boolean>()
    private val temporaryPanelTranslations = WeakHashMap<Any, Pair<View, Float>>()
    private var initHooked = false
    private var snsHooked = false
    private var dispatchHooked = false
    private var methodSwitchPanel: Method? = null
    private var methodConfigPanel: Method? = null
    private var methodEnterKeyboardState: Method? = null
    private var methodRefreshBottomHeight: Method? = null
    private var methodScrollContentTo: Method? = null
    private var methodDetermineExtent: Method? = null
    private var methodFullScreenEditHeight: Method? = null
    private var lastLogAt = -10_000L
    private val pressAnimators = WeakHashMap<View, ValueAnimator>()

    @Synchronized fun install(bridge: DexKitBridge, loader: ClassLoader) {
        if (!initHooked) {
            val method = locate(bridge, loader, listOf("com.tencent.mm.pluginsdk.ui.chat"), "initSmileyBtn")
                ?.firstOrNull { it.declaringClass.name == FOOTER && it.parameterCount == 0 }
            if (method != null) installFooterHooks(method)
        }
        installFloatingHelpers(bridge, loader)
        installCommentHooks(loader)
        installPressFeedback()
        updateHealth()
    }

    private fun installFooterHooks(init: Method) {
        runCatching {
            hookAfter(init) { param -> (param.thisObject as? View)?.let(::applyFooter) }
            init.declaringClass.getDeclaredMethod("onAttachedToWindow").apply { isAccessible = true }
                .let { hookAfter(it) { param -> (param.thisObject as? View)?.let(::applyFooter) } }
            init.declaringClass.getDeclaredMethod("onDetachedFromWindow").apply { isAccessible = true }
                .let { hookAfter(it) { param -> (param.thisObject as? View)?.let(::restoreFooter) } }
            init.declaringClass.methods.firstOrNull { it.name == "getV2TBtnLayout" && it.parameterCount == 0 }
                ?.let { speechGetter -> hookAfter(speechGetter) { param ->
                    if (ModulePrefs.chatInputGlassEnabled) (param.result as? View)?.let { hideSpeechButton(param.thisObject as View, it) }
                } }
            initHooked = true
            log("footer hook installed ${init.toGenericString()}")
        }.onFailure {
            log("footer hook install failed ${it.javaClass.simpleName}", error = it)
        }
    }

    private fun installFloatingHelpers(bridge: DexKitBridge, loader: ClassLoader) {
        runCatching {
            val appPanel = Class.forName(APP_PANEL, false, loader)
            appPanel.declaredMethods.firstOrNull { it.name == "setPortHeighPx" && it.parameterCount == 1 }
                ?.let { method ->
                    method.isAccessible = true
                    XposedBridge.hookMethod(method, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val panel = param.thisObject as? View ?: return
                            val natural = param.args.firstOrNull() as? Int ?: return
                            if (natural > 0 && resizingAppPanels[panel] != true && !panelNaturalHeights.containsKey(panel))
                                panelNaturalHeights[panel] = natural
                        }
                    })
                }
        }.onFailure { log("AppPanel natural height hook unavailable", error = it) }
        if (methodSwitchPanel == null) methodSwitchPanel = locate(bridge, loader,
            listOf("com.tencent.mm.pluginsdk.ui.chat"), "MicroMsg.ChatFooter", "switchPanel: %s, %s")
            ?.firstOrNull { it.declaringClass.name == FOOTER && it.parameterCount == 3 }
        methodSwitchPanel?.let { method -> runCatching {
            XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!ModulePrefs.chatInputGlassEnabled) return
                    val footer = param.thisObject as? View ?: return
                    val state = param.args.getOrNull(0) as? Int ?: return
                    switchPanel(footer, state)
                }
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (ModulePrefs.chatInputGlassEnabled) (param.thisObject as? View)?.let { footer ->
                        footers[footer]?.let { applyFooterLayout(footer, it) }
                    }
                }
            })
        }.onFailure { log("switchPanel hook failed", error = it) } }

        if (methodRefreshBottomHeight == null) methodRefreshBottomHeight = locate(bridge, loader,
            listOf("com.tencent.mm.pluginsdk.ui.chat"), "MicroMsg.ChatFooter", "[refreshBottomHeight] keyborPx:%d")
            ?.firstOrNull { it.declaringClass.name == FOOTER }
        methodRefreshBottomHeight?.let { method -> hookAfter(method) { param ->
            if (ModulePrefs.chatInputGlassEnabled) (param.thisObject as? View)?.let { footer ->
                footers[footer]?.let { applyFooterLayout(footer, it) }
            }
        } }

        if (methodConfigPanel == null) methodConfigPanel = locate(bridge, loader,
            listOf("com.tencent.mm.pluginsdk.ui.chat"), "MicroMsg.ChatFooter", "configPanel: %s, %s, %s, %s, %s")
            ?.firstOrNull { it.declaringClass.name == FOOTER && it.parameterCount == 3 }
        methodConfigPanel?.let { method -> runCatching {
            XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!ModulePrefs.chatInputGlassEnabled) return
                    val state = param.args.getOrNull(0) as? Int ?: return
                    if (state != 2 && state != 3) return
                    val footer = param.thisObject as? View ?: return
                    if (!imeVisible(footer) || methodSwitchPanel == null) return
                    methodSwitchPanel?.invoke(footer, state, param.args[1], param.args[2])
                    param.result = null
                }
            })
        }.onFailure { log("configPanel hook failed", error = it) } }

        if (methodEnterKeyboardState == null) methodEnterKeyboardState = locate(bridge, loader,
            listOf("com.tencent.mm.pluginsdk.ui.chat"), "MicroMsg.ChatFooter", "isScrolling!! pass this event!")
            ?.firstOrNull { it.declaringClass.name == FOOTER && it.parameterCount == 0 }
        methodEnterKeyboardState?.let { method -> runCatching {
            XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!ModulePrefs.chatInputGlassEnabled || methodConfigPanel == null ||
                        imeVisible(param.thisObject as? View ?: return)) return
                    val panel = findPanel(param.thisObject as View) ?: return
                    if (panel.visibility != View.VISIBLE) return
                    methodConfigPanel?.invoke(param.thisObject, 0, true, -1)
                    param.result = null
                }
            })
        }.onFailure { log("enterKeyboardState hook failed", error = it) } }

        if (methodScrollContentTo == null) methodScrollContentTo = locate(bridge, loader,
            listOf("com.tencent.mm.pluginsdk.ui.chat"), "MicroMsg.ChattingScrollLayout",
            "scrollContentTo: y:%s, targetScroll:%s, alwaysScroll:%s")
            ?.firstOrNull { it.parameterCount == 4 }
        methodScrollContentTo?.let { method -> runCatching {
            XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!ModulePrefs.chatInputGlassEnabled) return
                    val layout = param.thisObject as? ViewGroup ?: return
                    val footer = findViews(layout, 200).firstOrNull { ChatInputGlassPolicy.isChatFooter(it.javaClass.name) } ?: return
                    val panel = findPanel(footer) ?: return
                    if (panel.visibility != View.VISIBLE || imeVisible(footer)) return
                    param.args[0] = 0
                }
            })
        }.onFailure { log("scrollContentTo hook failed", error = it) } }

        if (methodDetermineExtent == null) methodDetermineExtent = locate(bridge, loader, emptyList(),
            "MicroMsg.EmojiPanelDragIndicator", "determineExtent: parentHeight=")?.firstOrNull { it.parameterCount >= 3 }
        methodDetermineExtent?.let { method -> runCatching {
            XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (ModulePrefs.chatInputGlassEnabled && param.args.isNotEmpty()) param.args[0] = 0
                }
            })
        }.onFailure { log("determineExtent hook failed", error = it) } }

        if (methodFullScreenEditHeight == null) methodFullScreenEditHeight = locate(bridge, loader,
            listOf("com.tencent.mm.pluginsdk.ui.chat"), "updateFullScreenEdtLayoutHeight:")?.firstOrNull()
        methodFullScreenEditHeight?.let { method -> runCatching {
            XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!ModulePrefs.chatInputGlassEnabled) return
                    val footer = ownerFooter(param.thisObject) ?: return
                    val panel = findPanel(footer) ?: return
                    val panelAt = IntArray(2).also(panel::getLocationOnScreen)
                    val footerAt = IntArray(2).also(footer::getLocationOnScreen)
                    val footerInputHeight = inputHeight(panel)
                    temporaryPanelTranslations[param.thisObject] = panel to panel.translationY
                    panel.translationY += (footerAt[1] + footerInputHeight - panelAt[1]).toFloat()
                }
                override fun afterHookedMethod(param: MethodHookParam) {
                    temporaryPanelTranslations.remove(param.thisObject)?.let { (panel, translation) ->
                        panel.translationY = translation
                    }
                }
            })
        }.onFailure { log("fullscreen editor hook failed", error = it) } }
    }

    private fun installCommentHooks(loader: ClassLoader) {
        if (snsHooked) return
        runCatching {
            val type = Class.forName(COMMENT_FOOTER, false, loader)
            type.declaredConstructors.forEach { constructor ->
                constructor.isAccessible = true
                hookAfterConstructor(constructor) { param -> (param.thisObject as? View)?.let(::applyCommentFooter) }
            }
            type.declaredMethods.firstOrNull { it.name == "onLayout" && it.parameterCount == 5 }
                ?.let { hookAfter(it) { param -> (param.thisObject as? View)?.let(::applyCommentFooter) } }
            snsHooked = true
            log("Moments SnsCommentFooter located ${type.name}")
        }.onFailure { log("Moments SnsCommentFooter unavailable: ${it.javaClass.simpleName}") }
    }

    private fun installPressFeedback() {
        if (dispatchHooked) return
        runCatching {
            val dispatch = View::class.java.getDeclaredMethod("dispatchTouchEvent", MotionEvent::class.java)
            XposedBridge.hookMethod(dispatch, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!ModulePrefs.chatInputGlassEnabled) return
                    val view = param.thisObject as? View ?: return
                    if (drawableFor(view) == null) return
                    val event = param.args.firstOrNull() as? MotionEvent ?: return
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> animatePress(view, 1f, event.x, event.y)
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> animatePress(view, 0f, event.x, event.y)
                    }
                }
            })
            dispatchHooked = true
        }.onFailure { log("press feedback hook failed", error = it) }
    }

    private fun drawableFor(view: View): GlasmioGlassDrawable? =
        footers.values.firstNotNullOfOrNull { it.drawables[view] }
            ?: commentBars.values.firstNotNullOfOrNull { it.drawables[view] }

    private fun animatePress(view: View, target: Float, x: Float, y: Float) {
        val drawable = drawableFor(view) ?: return
        drawable.setPressProgress(drawable.currentPressProgress(), x, y)
        pressAnimators.remove(view)?.cancel()
        val animation = ValueAnimator.ofFloat(drawable.currentPressProgress(), target).apply {
            duration = if (target > drawable.currentPressProgress()) 100L else 180L
            addUpdateListener { drawable.setPressProgress(it.animatedValue as Float) }
            start()
        }
        pressAnimators[view] = animation
    }

    private fun locate(bridge: DexKitBridge, loader: ClassLoader, packages: List<String>, vararg strings: String): List<Method>? =
        runCatching {
            bridge.findMethod {
                if (packages.isNotEmpty()) searchPackages(*packages.toTypedArray())
                matcher { usingEqStrings(*strings) }
            }.mapNotNull { runCatching { it.getMethodInstance(loader) }.getOrNull() }
                .distinctBy { it.toGenericString() }
        }.onFailure { log("DexKit locate failed ${strings.joinToString()}: ${it.javaClass.simpleName}") }
            .getOrNull()

    private fun hookAfter(method: Method, action: (XC_MethodHook.MethodHookParam) -> Unit) {
        method.isAccessible = true
        XposedBridge.hookMethod(method, object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                runCatching { action(param) }
                    .onFailure { log("after ${method.name} failed ${it.javaClass.simpleName}", error = it) }
            }
        })
    }

    private fun hookAfterConstructor(constructor: java.lang.reflect.Constructor<*>,
        action: (XC_MethodHook.MethodHookParam) -> Unit) {
        XposedBridge.hookMethod(constructor, object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                runCatching { action(param) }
                    .onFailure { log("constructor hook failed ${it.javaClass.simpleName}", error = it) }
            }
        })
    }

    private fun applyFooter(view: View) {
        if (!ChatInputGlassPolicy.isChatFooter(view.javaClass.name)) return
        knownFooters[view] = true
        if (!ModulePrefs.chatInputGlassEnabled) return
        val mutation = synchronized(footers) {
            footers[view] ?: Mutation(view).also { state ->
                footers[view] = state
                val listener = object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) {
                        if (state.preDraw?.let { v.viewTreeObserver.isAlive } != true) {
                            val preDraw = ViewTreeObserver.OnPreDrawListener {
                                if (ModulePrefs.chatInputGlassEnabled) applyFooterLayout(v, state)
                                true
                            }
                            state.preDraw = preDraw
                            v.viewTreeObserver.addOnPreDrawListener(preDraw)
                        }
                        applyFooter(v)
                    }
                    override fun onViewDetachedFromWindow(v: View) { restoreFooter(v) }
                }
                state.attachedListener = listener
                view.addOnAttachStateChangeListener(listener)
                val preDraw = ViewTreeObserver.OnPreDrawListener { if (ModulePrefs.chatInputGlassEnabled) applyFooterLayout(view, state); true }
                state.preDraw = preDraw
                view.viewTreeObserver.addOnPreDrawListener(preDraw)
            }
        }
        if (mutation.applying) return
        mutation.applying = true
        try {
            style(view, mutation, GlasmioMaterial.RegularSmall, DEFAULT_RADIUS_DP, true)
            reparentPanel(view, mutation)
            findPanel(view)?.let { panel ->
                style(panel, mutation, GlasmioMaterial.RegularSmall, DEFAULT_RADIUS_DP, true)
                panelState(panel, mutation)
                for (nested in findViews(panel, MAX_DISCOVERY_NODES)) {
                    clearOpaqueBackground(nested, mutation)
                    if (nested is EditText) makeEditTransparent(nested, mutation)
                    if (nested.javaClass.name == WE_BUTTON) style(nested, mutation, GlasmioMaterial.Clear, 1000f, true)
                }
            }
            val descendants = findViews(view, MAX_DISCOVERY_NODES)
            val candidates = descendants.map { child ->
                val location = IntArray(2)
                runCatching { child.getLocationOnScreen(location) }
                ChatInputGlassPolicy.Candidate(child.javaClass.name,
                    child.visibility == View.VISIBLE && child.isShown,
                    location[0] + child.width * .5f, location[1] + child.height * .5f,
                    isEditText(child))
            }
            val roles = ChatInputGlassPolicy.locate(candidates)
            descendants.filter { it.javaClass.name == WE_BUTTON && it.visibility == View.VISIBLE }
                .forEach { style(it, mutation, GlasmioMaterial.Clear, 1000f, true) }
            descendants.filter(::isEditText).forEach { makeEditTransparent(it as EditText, mutation) }
            descendants.forEach { clearOpaqueBackground(it, mutation) }
            findSpeechButton(view)?.let { hideSpeechButton(view, it, mutation) }
            applyFooterLayout(view, mutation)
            log("footer surfaces=${mutation.drawables.size} buttons=${listOf(roles.voice, roles.emoji, roles.plus).count { it != null }} panel=${findPanel(view) != null}")
        } finally { mutation.applying = false }
    }

    private fun applyCommentFooter(view: View) {
        if (!ChatInputGlassPolicy.isCommentFooter(view.javaClass.name)) return
        knownCommentBars[view] = true
        if (!ModulePrefs.chatInputGlassEnabled) return
        val mutation = synchronized(commentBars) {
            commentBars[view] ?: Mutation(view).also { state ->
                commentBars[view] = state
                val listener = object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) { applyCommentFooter(v) }
                    override fun onViewDetachedFromWindow(v: View) { restoreCommentFooter(v) }
                }
                state.attachedListener = listener
                view.addOnAttachStateChangeListener(listener)
            }
        }
        if (mutation.applying) return
        mutation.applying = true
        try {
            style(view, mutation, GlasmioMaterial.RegularSmall, DEFAULT_RADIUS_DP, true)
            findViews(view, MAX_DISCOVERY_NODES).forEach { child ->
                clearOpaqueBackground(child, mutation)
                if (child is EditText) makeEditTransparent(child, mutation)
                if (child.javaClass.name == WE_BUTTON && child.visibility == View.VISIBLE)
                    style(child, mutation, GlasmioMaterial.Clear, 1000f, true)
            }
        } finally { mutation.applying = false }
    }

    private fun style(view: View, mutation: Mutation, material: GlasmioMaterial, cornerDp: Float, bindBackdrop: Boolean) {
        val original = remember(view, mutation)
        var drawable = mutation.drawables[view]
        if (drawable == null) {
            drawable = GlasmioGlassDrawable(view, material, cornerDp)
            mutation.drawables[view] = drawable
            view.background = drawable
            val padding = original.padding
            view.setPadding(padding[0], padding[1], padding[2], padding[3])
            view.backgroundTintList = null
            view.outlineProvider = ViewOutlineProvider.BACKGROUND
            view.clipToOutline = true
            view.elevation = original.elevation + view.resources.displayMetrics.density * material.shadowDp
        }
        if (bindBackdrop && view.isAttachedToWindow && mutation.backends[view] == null) {
            val source = view.rootView
            mutation.backends[view] = GlasmioGlassBinding(view, source, drawable, material) {
                ModulePrefs.glassMaterial
            }
        }
    }

    private fun remember(view: View, mutation: Mutation): Original = mutation.originals.getOrPut(view) {
        Original(view.background?.constantState?.newDrawable()?.mutate() ?: view.background,
            view.backgroundTintList, view.elevation, view.outlineProvider, view.clipToOutline,
            view.visibility, copyLayout(view.layoutParams), intArrayOf(view.paddingLeft, view.paddingTop,
                view.paddingRight, view.paddingBottom))
    }

    private fun clearOpaqueBackground(view: View, mutation: Mutation) {
        if (view === mutation.owner || view is EditText || view.javaClass.name == WE_BUTTON) return
        val background = view.background ?: return
        val opaqueColor = (background as? ColorDrawable)?.let { Color.alpha(it.color) >= 200 } == true
        val opaqueContainer = view is ViewGroup && !view.isClickable &&
            background is android.graphics.drawable.GradientDrawable
        if (!opaqueColor && !opaqueContainer) return
        remember(view, mutation)
        view.background = null
        view.backgroundTintList = null
    }

    private fun makeEditTransparent(edit: EditText, mutation: Mutation) {
        remember(edit, mutation)
        edit.background = null
        edit.backgroundTintList = null
        edit.setBackgroundColor(Color.TRANSPARENT)
    }

    private fun reparentPanel(footer: View, mutation: Mutation) {
        if (mutation.panel != null) return
        val panel = findPanel(footer) ?: return
        val oldParent = panel.parent as? ViewGroup ?: return
        val root = oldParent.parent as? RelativeLayout ?: return log("panel reparent skipped: parent=${oldParent.parent?.javaClass?.name}")
        val index = oldParent.indexOfChild(panel)
        val oldLayout = copyLayout(panel.layoutParams)
        val rules = LinkedHashMap<View, ViewGroup.LayoutParams>()
        for (i in 0 until root.childCount) {
            val child = root.getChildAt(i)
            if (child !== panel) rules[child] = copyLayout(child.layoutParams) ?: continue
        }
        mutation.panel = Reparented(panel, oldParent, index, oldLayout, panel.id, rules)
        remember(panel, mutation)
        rules.keys.forEach { remember(it, mutation) }
        oldParent.removeView(panel)
        if (panel.id == View.NO_ID) panel.id = View.generateViewId()
        val height = oldLayout?.height?.takeIf { it > 0 } ?: ViewGroup.LayoutParams.WRAP_CONTENT
        panel.visibility = View.GONE
        root.addView(panel, 0, RelativeLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height))
        for (i in 0 until root.childCount) {
            val child = root.getChildAt(i)
            if (child === panel) continue
            val lp = child.layoutParams as? RelativeLayout.LayoutParams ?: continue
            if (lp.rules[RelativeLayout.BELOW] == 0) {
                lp.addRule(RelativeLayout.BELOW, panel.id)
                child.layoutParams = lp
            }
        }
        log("ChatFooterBottom moved above input row")
    }

    private fun applyFooterLayout(footer: View, mutation: Mutation) {
        if (!footer.isAttachedToWindow || !ModulePrefs.chatInputGlassEnabled || mutation.applying) return
        val lp = footer.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        remember(footer, mutation)
        val density = footer.resources.displayMetrics.density
        val side = (SIDE_MARGIN_DP * density).toInt()
        val bottom = (BOTTOM_GAP_DP * density).toInt() + navigationInset(footer)
        val panel = findPanel(footer)
        val inputHeight = if (panel == null) footer.height else inputHeight(panel)
        val top = -(inputHeight.coerceAtLeast(0) + bottom)
        if (lp.leftMargin != side || lp.rightMargin != side || lp.bottomMargin != bottom || lp.topMargin != top) {
            lp.leftMargin = side; lp.rightMargin = side
            lp.bottomMargin = bottom; lp.topMargin = top
            footer.layoutParams = lp
        }
        if (panel != null) applyPanelHeight(footer, panel)
        applyRecyclerPadding(footer, mutation, inputHeight + bottom)
    }

    private fun applyRecyclerPadding(footer: View, mutation: Mutation, extra: Int) {
        val recycler = mutation.recycler?.takeIf { it.isAttachedToWindow } ?: run {
            val parent = footer.parent as? ViewGroup ?: return
            findViews(parent, 1800).firstOrNull { child ->
                child !== footer && (child.javaClass.name.contains("RecyclerView") ||
                    child.javaClass.name == "com.tencent.mm.ui.chatting.view.MMChattingListView")
            }?.also { mutation.recycler = it } ?: return
        }
        val base = mutation.baseRecyclerPadding ?: recycler.paddingBottom.also { mutation.baseRecyclerPadding = it }
        val target = base + extra
        if (recycler.paddingBottom == target) return
        val bottom = recycler.paddingBottom
        val atEnd = !recycler.canScrollVertically(1)
        recycler.setPadding(recycler.paddingLeft, recycler.paddingTop, recycler.paddingRight, target)
        if (atEnd && target > bottom) recycler.scrollBy(0, target - bottom)
    }

    private fun applyPanelHeight(footer: View, panel: View) {
        val lp = panel.layoutParams ?: return
        val app = findViews(footer, MAX_DISCOVERY_NODES).firstOrNull { it.javaClass.name == APP_PANEL }
        val natural = app?.let(panelNaturalHeights::get)?.takeIf { it > 0 }
            ?: invokeInt(footer, "getKeyBordHeightPX")?.takeIf { it > 0 }
            ?: lp.height.takeIf { it > 0 } ?: return
        val rootHeight = (footer.parent as? View)?.height ?: 0
        val footerPart = inputHeight(panel)
        val ime = imeHeight(footer)
        val density = footer.resources.displayMetrics.density
        val cap = if (rootHeight <= 0 || footerPart <= 0) Int.MAX_VALUE else
            (rootHeight - ime - footerPart - (PANEL_TOP_RESERVE_DP * density).toInt())
                .coerceAtLeast((MIN_PANEL_HEIGHT_DP * density).toInt())
        val height = minOf(natural, cap)
        if (lp.height != height) { lp.height = height; panel.layoutParams = lp }
        if (app != null) runCatching {
            resizingAppPanels[app] = true
            app.javaClass.methods.firstOrNull { it.name == "setPortHeighPx" && it.parameterCount == 1 }
                ?.invoke(app, height)
        }.also {
            if (app != null) resizingAppPanels.remove(app)
        }
    }

    private fun switchPanel(footer: View, state: Int) {
        val panel = findPanel(footer) ?: return
        if (state != 2 && state != 3) {
            panel.visibility = View.GONE
            return
        }
        applyPanelHeight(footer, panel)
        panel.visibility = View.VISIBLE
    }

    private fun panelState(panel: View, mutation: Mutation) {
        val originalHeight = mutation.originals[panel]?.layout?.height ?: panel.layoutParams?.height ?: 0
        if (originalHeight > 0) panelNaturalHeights[panel] = originalHeight
        if (panel.visibility != View.VISIBLE) panel.visibility = View.GONE
    }

    private fun inputHeight(panel: View): Int {
        val root = panel.parent as? ViewGroup ?: return panel.height
        return (0 until root.childCount).sumOf { index ->
            root.getChildAt(index).takeIf { it !== panel && it.visibility != View.GONE }?.height ?: 0
        }
    }

    private fun findSpeechButton(footer: View): View? = runCatching {
        footer.javaClass.methods.firstOrNull { it.name == "getV2TBtnLayout" && it.parameterCount == 0 }
            ?.invoke(footer) as? View
    }.getOrNull()

    private fun hideSpeechButton(footer: View, button: View, mutation: Mutation? = footers[footer]) {
        mutation ?: return
        remember(button, mutation)
        if (button.visibility != View.GONE) button.visibility = View.GONE
    }

    private fun findPanel(root: View): View? = findViews(root, MAX_DISCOVERY_NODES)
        .firstOrNull { ChatInputGlassPolicy.isPanel(it.javaClass.name) }

    private fun findViews(root: View, limit: Int): List<View> {
        val result = ArrayList<View>()
        fun visit(view: View, depth: Int) {
            if (depth > 24 || result.size >= limit) return
            result += view
            if (view is ViewGroup) for (i in 0 until view.childCount) visit(view.getChildAt(i), depth + 1)
        }
        visit(root, 0)
        return result
    }

    private fun isEditText(view: View): Boolean = generateSequence(view.javaClass as Class<*>) { it.superclass }
        .any { it == EditText::class.java }

    private fun navigationInset(view: View): Int {
        return try {
            val insets = view.rootWindowInsets ?: return 0
            if (Build.VERSION.SDK_INT >= 30) {
                if (insets.isVisible(android.view.WindowInsets.Type.ime())) 0
                else insets.getInsets(android.view.WindowInsets.Type.navigationBars()).bottom
            } else insets.systemWindowInsetBottom
        } catch (_: Throwable) { 0 }
    }

    private fun imeHeight(view: View): Int = try {
        if (Build.VERSION.SDK_INT >= 30) view.rootWindowInsets?.getInsets(android.view.WindowInsets.Type.ime())?.bottom ?: 0
        else 0
    } catch (_: Throwable) { 0 }

    private fun imeVisible(view: View) = imeHeight(view) > 0

    private fun ownerFooter(owner: Any?): View? {
        owner ?: return null
        return runCatching {
            generateSequence(owner.javaClass as Class<*>) { it.superclass }
                .flatMap { it.declaredFields.asSequence() }
                .firstOrNull { it.type.name == FOOTER }
                ?.also { it.isAccessible = true }?.get(owner) as? View
        }.getOrNull()
    }

    private fun invokeInt(owner: Any, method: String): Int? = runCatching {
        owner.javaClass.methods.firstOrNull { it.name == method && it.parameterCount == 0 }
            ?.invoke(owner) as? Int
    }.getOrNull()

    private fun copyLayout(params: ViewGroup.LayoutParams?): ViewGroup.LayoutParams? = when (params) {
        null -> null
        is RelativeLayout.LayoutParams -> RelativeLayout.LayoutParams(params)
        is ViewGroup.MarginLayoutParams -> ViewGroup.MarginLayoutParams(params)
        else -> ViewGroup.LayoutParams(params)
    }

    private fun restoreFooter(view: View, forget: Boolean = true) {
        if (forget) knownFooters.remove(view)
        val state = synchronized(footers) { footers.remove(view) } ?: return
        restore(state)
    }

    private fun restoreCommentFooter(view: View, forget: Boolean = true) {
        if (forget) knownCommentBars.remove(view)
        val state = synchronized(commentBars) { commentBars.remove(view) } ?: return
        restore(state)
    }

    private fun restore(state: Mutation) {
        state.preDraw?.let { listener ->
            runCatching { if (state.owner.viewTreeObserver.isAlive) state.owner.viewTreeObserver.removeOnPreDrawListener(listener) }
        }
        state.attachedListener?.let(state.owner::removeOnAttachStateChangeListener)
        state.backends.values.toList().forEach { runCatching { it.close() } }
        state.drawables.keys.toList().forEach { pressAnimators.remove(it)?.cancel() }
        state.backends.clear()
        state.drawables.values.forEach { runCatching { it.dispose() } }
        state.panel?.let { saved ->
            (saved.panel.parent as? ViewGroup)?.removeView(saved.panel)
            saved.panel.id = saved.id
            saved.parent.addView(saved.panel, saved.index.coerceIn(0, saved.parent.childCount), copyLayout(saved.layout))
            saved.rules.forEach { (view, layout) -> copyLayout(layout)?.let { view.layoutParams = it } }
            panelNaturalHeights.remove(saved.panel)
        }
        state.originals.entries.toList().asReversed().forEach { (view, original) ->
            view.background = original.background
            view.backgroundTintList = original.backgroundTint
            view.elevation = original.elevation
            view.outlineProvider = original.outline
            view.clipToOutline = original.clipToOutline
            view.visibility = original.visibility
            original.layout?.let { view.layoutParams = copyLayout(it) }
            view.setPadding(original.padding[0], original.padding[1], original.padding[2], original.padding[3])
        }
        state.recycler?.let { recycler -> state.baseRecyclerPadding?.let { recycler.setPadding(
            recycler.paddingLeft, recycler.paddingTop, recycler.paddingRight, it) } }
    }

    @Synchronized fun refreshAttached() {
        if (!ModulePrefs.chatInputGlassEnabled) {
            footers.keys.toList().forEach { restoreFooter(it, forget = false) }
            commentBars.keys.toList().forEach { restoreCommentFooter(it, forget = false) }
            return
        }
        knownFooters.keys.toList().forEach(::applyFooter)
        knownCommentBars.keys.toList().forEach(::applyCommentFooter)
        footers.keys.toList().forEach(::applyFooter)
        commentBars.keys.toList().forEach(::applyCommentFooter)
        footers.values.toList().forEach { state ->
            state.backends.values.forEach { it.refreshMaterial() }
            state.drawables.values.forEach(GlasmioGlassDrawable::refreshMaterial)
        }
        commentBars.values.toList().forEach { state ->
            state.backends.values.forEach { it.refreshMaterial() }
            state.drawables.values.forEach(GlasmioGlassDrawable::refreshMaterial)
        }
    }

    private fun updateHealth() {
        val ok = initHooked && snsHooked
        val detail = "ChatFooter.initSmileyBtn=${if (initHooked) "命中" else "未命中"}; " +
            "ChatFooterBottom/WeImageButton/EditText=按类型和位置识别; " +
            "SnsCommentFooter=${if (snsHooked) "命中" else "未命中"}; getV2TBtnLayout=${if (initHooked) "已校验" else "未校验"}"
        HookHealth.record(HookHealth.KEY_CHAT_INPUT_GLASS, ok, detail,
            listOfNotNull(methodSwitchPanel, methodRefreshBottomHeight, methodConfigPanel,
                methodEnterKeyboardState, methodScrollContentTo, methodDetermineExtent,
                methodFullScreenEditHeight).joinToString("\n") { it.toGenericString() })
    }

    private fun log(message: String, error: Throwable? = null) {
        val now = SystemClock.uptimeMillis()
        if (now - lastLogAt < LOG_INTERVAL_MS) return
        lastLogAt = now
        if (error == null) MoodLog.i("$TAG $message") else MoodLog.w("$TAG $message ${error.javaClass.simpleName}: ${error.message}")
    }

    private const val MAX_DISCOVERY_NODES = 600
    private const val LOG_INTERVAL_MS = 10_000L
}
