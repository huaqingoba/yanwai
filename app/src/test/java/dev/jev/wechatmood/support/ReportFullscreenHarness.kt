@file:Suppress("UNUSED_PARAMETER")

package dev.jev.wechatmood.support

import dev.jev.wechatmood.hook.ReplyPage
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.commons.ClassRemapper
import org.objectweb.asm.commons.Remapper
import java.lang.reflect.InvocationTargetException

/** Executes the production state and window policy with recording framework objects, offline. */
internal class ReportFullscreenHarness(var dark: Boolean = false, sdk: Int = 35, normalDecorFits: Boolean = false) {
    val headers = List(5) { FullscreenView() }
    var toolbar = FullscreenView()
        private set
    val web = FullscreenWebView()
    val window = FullscreenWindow()
    var action = FullscreenText()
        private set
    var page = ReplyPage.DETAIL
    var ownsDrawer = true
    val changes = mutableListOf<Boolean>()
    var failEntry = false
    val content = FullscreenView().apply {
        setPadding(20, 16, 20, 16)
        fitsSystemWindows = true
        clipToOutline = true
    }
    val reader = FullscreenView().apply { setPadding(48, 36, 48, 36) }
    var background = 0xff0a0a0f.toInt()
    private val loader = object : ClassLoader(ReportFullscreenHarness::class.java.classLoader) {
        private val replacements = mapOf(
            "android/view/View" to FullscreenView::class.java,
            ("android/view/View" + '$' + "OnClickListener") to FullscreenClick::class.java,
            "android/widget/TextView" to FullscreenText::class.java,
            "android/webkit/WebView" to FullscreenWebView::class.java,
            "android/webkit/ValueCallback" to FullscreenValueCallback::class.java,
            "android/view/Window" to FullscreenWindow::class.java,
            "android/view/KeyEvent" to FullscreenKeyEvent::class.java,
            "android/graphics/drawable/Drawable" to FullscreenDrawable::class.java,
            "android/graphics/drawable/ColorDrawable" to FullscreenColorDrawable::class.java,
            "android/window/OnBackInvokedCallback" to FullscreenBackCallback::class.java,
            "android/window/OnBackInvokedDispatcher" to FullscreenBackDispatcherApi::class.java,
            ("android/view/WindowManager" + '$' + "LayoutParams") to FullscreenWindowAttributes::class.java,
            ("android/os/Build" + '$' + "VERSION") to FullscreenVersion::class.java,
            "androidx/core/view/WindowCompat" to FullscreenWindowCompat::class.java,
            "androidx/core/graphics/Insets" to FullscreenInsets::class.java,
            "androidx/core/view/WindowInsetsCompat" to FullscreenInsetsCompat::class.java,
            ("androidx/core/view/WindowInsetsCompat" + '$' + "Type") to FullscreenInsetType::class.java,
            "androidx/core/view/WindowInsetsControllerCompat" to FullscreenInsetsController::class.java,
        ).mapValues { it.value.name.replace('.', '/') }

        override fun loadClass(name: String, resolve: Boolean): Class<*> = synchronized(this) {
            if (!name.startsWith("dev.jev.wechatmood.hook.ReplyReportFullscreen") &&
                !name.startsWith("dev.jev.wechatmood.report.ReportWebSafeArea")) return super.loadClass(name, resolve)
            val type = findLoadedClass(name) ?: run {
                val bytes = requireNotNull(parent.getResourceAsStream(name.replace('.', '/') + ".class")).use { it.readBytes() }
                val writer = ClassWriter(0)
                ClassReader(bytes).accept(ClassRemapper(writer, object : Remapper() {
                    override fun map(internalName: String) = replacements[internalName] ?: internalName
                }), 0)
                val rewritten = writer.toByteArray()
                defineClass(name, rewritten, 0, rewritten.size)
            }
            if (resolve) resolveClass(type)
            type
        }
    }
    private val policy = loader.loadClass("dev.jev.wechatmood.hook.ReplyReportFullscreenWindow")
        .declaredConstructors.single().newInstance(window, normalDecorFits)
    private val htmlPolicy = loader.loadClass("dev.jev.wechatmood.report.ReportWebSafeArea")
        .declaredConstructors.single().newInstance({ web })
    private val contentPolicy = loader.loadClass("dev.jev.wechatmood.hook.ReplyReportFullscreenContent")
        .declaredConstructors.single { it.parameterCount == 3 }.newInstance(content, reader,
            { safe: FullscreenInsets -> invoke(htmlPolicy, "applyInsets", safe.top, safe.bottom); Unit })
    private val type = loader.loadClass("dev.jev.wechatmood.hook.ReplyReportFullscreen")
    private val state: Any

    init {
        FullscreenVersion.SDK_INT = sdk
        window.decorFitsSystemWindows = normalDecorFits
        val canEnter: () -> Boolean = { ownsDrawer && page == ReplyPage.DETAIL }
        val apply: (Boolean) -> Unit = { enabled ->
            changes += enabled
            if (enabled) {
                invoke(contentPolicy, "enter", background)
                invoke(policy, "enter", this.dark)
            } else {
                invoke(policy, "restore")
                invoke(contentPolicy, "restore")
            }
            if (enabled && failEntry) error("partial entry")
        }
        state = type.declaredConstructors.single().newInstance(headers, canEnter, apply)
        invoke(state, "bindAction", action)
        invoke(state, "bindToolbar", toolbar)
    }

    val fullscreen get() = invoke(state, "isFullscreen") as Boolean
    val label get() = invoke(state, "getLabel") as String
    fun toggle() { invoke(state, "toggle") }
    fun click() { action.performClick() }
    fun changePage(target: ReplyPage) { page = target; invoke(state, "onPageChanged", target) }
    fun restore() { invoke(state, "restore") }
    fun back() = invoke(state, "onBackPressed") as Boolean
    fun key(action: Int, keyCode: Int = 4, canceled: Boolean = false) =
        invoke(state, "onBackKey", keyCode, FullscreenKeyEvent(action, canceled)) as Boolean
    fun bindGesture() { invoke(policy, "bindBack", { back(); Unit }) }
    fun release() { restore(); invoke(state, "unbindAction") }
    fun close() { invoke(state, "close") }
    fun refreshSkin() { invoke(contentPolicy, "enter", background); invoke(policy, "enter", dark) }
    fun prepareHtml(html: String) = invoke(htmlPolicy, "prepare", html) as String
    fun pageFinished() { invoke(htmlPolicy, "onPageFinished") }
    fun applyInsets(insets: FullscreenInsetsCompat, fallback: FullscreenInsets = FullscreenInsets.NONE): FullscreenInsets {
        val type = loader.loadClass("dev.jev.wechatmood.hook.ReplyReportFullscreenInsets")
        val safe = invoke(requireNotNull(type.getField("INSTANCE").get(null)), "resolve", insets, fallback) as FullscreenInsets
        invoke(contentPolicy, "applyInsets", safe)
        return safe
    }
    fun bindNewAction(): FullscreenText {
        val previous = action
        toolbar = FullscreenView()
        action = FullscreenText()
        invoke(state, "bindAction", action)
        invoke(state, "bindToolbar", toolbar)
        return previous
    }

    private fun invoke(target: Any, name: String, vararg args: Any): Any? = try {
        target.javaClass.methods.single { it.name == name && it.parameterCount == args.size }.invoke(target, *args)
    } catch (error: InvocationTargetException) { throw error.targetException }
}

fun interface FullscreenClick { fun onClick(view: FullscreenView) }
open class FullscreenView {
    var visibility = 0
    var systemUiVisibility = 0x2000
    var background: FullscreenDrawable? = FullscreenColorDrawable(0xfff0f0f0.toInt())
    var fitsSystemWindows = false
    var clipToOutline = false
    var paddingLeft = 0
        private set
    var paddingTop = 0
        private set
    var paddingRight = 0
        private set
    var paddingBottom = 0
        private set
    fun setPadding(left: Int, top: Int, right: Int, bottom: Int) {
        paddingLeft = left; paddingTop = top; paddingRight = right; paddingBottom = bottom
    }
    fun setBackgroundColor(color: Int) {
        val current = background
        if (current is FullscreenColorDrawable) current.color = color else background = FullscreenColorDrawable(color)
    }
    private var click: FullscreenClick? = null
    fun setOnClickListener(listener: FullscreenClick?) { click = listener }
    fun performClick(): Boolean { val listener = click ?: return false; listener.onClick(this); return true }
}
open class FullscreenDrawable(var color: Int)
class FullscreenColorDrawable(color: Int) : FullscreenDrawable(color)
class FullscreenText : FullscreenView() { var text: CharSequence = "" }
fun interface FullscreenValueCallback { fun onReceiveValue(value: String?) }
class FullscreenWebView : FullscreenView() {
    val scripts = mutableListOf<String>()
    fun evaluateJavascript(script: String, callback: FullscreenValueCallback?) { scripts += script }
}
class FullscreenKeyEvent(val action: Int, val isCanceled: Boolean = false)
fun interface FullscreenBackCallback { fun onBackInvoked() }
interface FullscreenBackDispatcherApi {
    fun registerOnBackInvokedCallback(priority: Int, callback: FullscreenBackCallback)
    fun unregisterOnBackInvokedCallback(callback: FullscreenBackCallback)
}
class FullscreenBackDispatcher : FullscreenBackDispatcherApi {
    val callbacks = linkedSetOf<FullscreenBackCallback>()
    var registrations = 0
    var removals = 0
    override fun registerOnBackInvokedCallback(priority: Int, callback: FullscreenBackCallback) { callbacks += callback; registrations++ }
    override fun unregisterOnBackInvokedCallback(callback: FullscreenBackCallback) { callbacks -= callback; removals++ }
    fun gesture() { callbacks.last().onBackInvoked() }
}
class FullscreenVersion { companion object { @JvmField var SDK_INT = 35 } }
class FullscreenWindowAttributes {
    @JvmField var flags = 0x8c000702.toInt()
    @JvmField var width = 1080
    @JvmField var height = 2800
    @JvmField var dimAmount = 0.32f
    @JvmField var layoutInDisplayCutoutMode = 0
    var fitInsetsTypes = 7
}
class FullscreenWindow {
    var attributes = FullscreenWindowAttributes()
    val decorView = FullscreenView()
    val bars = FullscreenInsetsController()
    val onBackInvokedDispatcher = FullscreenBackDispatcher()
    @JvmName("getOnBackInvokedDispatcher")
    fun backDispatcherApi(): FullscreenBackDispatcherApi = onBackInvokedDispatcher
    var statusBarColor = 0xff345678.toInt()
    var navigationBarColor = 0xff876543.toInt()
    var isStatusBarContrastEnforced = true
    var isNavigationBarContrastEnforced = true
    var decorFitsSystemWindows = false
    val decorPolicies = mutableListOf<Boolean>()
    val layouts = mutableListOf<Pair<Int, Int>>()
    fun setLayout(width: Int, height: Int) { attributes.width = width; attributes.height = height; layouts += width to height }
    fun setDimAmount(amount: Float) { attributes.dimAmount = amount }
    fun clearFlags(flags: Int) { attributes.flags = attributes.flags and flags.inv() }
    fun addFlags(flags: Int) { attributes.flags = attributes.flags or flags }
    fun setFlags(flags: Int, mask: Int) { attributes.flags = (attributes.flags and mask.inv()) or (flags and mask) }
}
class FullscreenInsetsController {
    var isAppearanceLightStatusBars = true
    var isAppearanceLightNavigationBars = true
    val shown = mutableListOf<Int>()
    fun show(types: Int) { shown += types }
}
class FullscreenWindowCompat {
    companion object {
        @JvmStatic fun getInsetsController(window: FullscreenWindow, view: FullscreenView) = window.bars
        @JvmStatic fun setDecorFitsSystemWindows(window: FullscreenWindow, fits: Boolean) {
            window.decorPolicies += fits
            window.decorFitsSystemWindows = fits
        }
    }
}
data class FullscreenInsets(@JvmField val left: Int, @JvmField val top: Int,
    @JvmField val right: Int, @JvmField val bottom: Int) {
    companion object {
        @JvmField val NONE = FullscreenInsets(0, 0, 0, 0)
        @JvmStatic fun of(left: Int, top: Int, right: Int, bottom: Int) = FullscreenInsets(left, top, right, bottom)
    }
}
class FullscreenInsetsCompat(val values: Map<Int, FullscreenInsets>, val hiddenTypes: Int = 0) {
    val ignoringVisibility = mutableListOf<Int>()
    fun getInsets(types: Int) = combine(types and hiddenTypes.inv())
    fun getInsetsIgnoringVisibility(types: Int): FullscreenInsets {
        check(types and 8 == 0) { "IME insets cannot ignore visibility" }
        ignoringVisibility += types
        return combine(types)
    }
    private fun combine(types: Int): FullscreenInsets {
        val chosen = values.filterKeys { it and types != 0 }.values
        return FullscreenInsets(chosen.maxOfOrNull { it.left } ?: 0, chosen.maxOfOrNull { it.top } ?: 0,
            chosen.maxOfOrNull { it.right } ?: 0, chosen.maxOfOrNull { it.bottom } ?: 0)
    }
}
class FullscreenInsetType {
    companion object {
        @JvmStatic fun systemBars() = 3
        @JvmStatic fun statusBars() = 1
        @JvmStatic fun navigationBars() = 2
        @JvmStatic fun captionBar() = 4
        @JvmStatic fun ime() = 8
        @JvmStatic fun mandatorySystemGestures() = 32
        @JvmStatic fun displayCutout() = 128
    }
}
