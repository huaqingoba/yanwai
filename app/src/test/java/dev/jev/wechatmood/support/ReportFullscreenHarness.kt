@file:Suppress("UNUSED_PARAMETER")

package dev.jev.wechatmood.support

import dev.jev.wechatmood.hook.ReplyPage
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.commons.ClassRemapper
import org.objectweb.asm.commons.Remapper
import java.lang.reflect.InvocationTargetException

/** Executes the production state and window policy with recording framework objects, offline. */
internal class ReportFullscreenHarness(dark: Boolean = false, sdk: Int = 35, normalDecorFits: Boolean = false) {
    val headers = List(5) { FullscreenView() }
    var toolbar = FullscreenView()
        private set
    val web = FullscreenView()
    val window = FullscreenWindow()
    var action = FullscreenText()
        private set
    var page = ReplyPage.DETAIL
    var ownsDrawer = true
    val changes = mutableListOf<Boolean>()
    var failEntry = false
    private val loader = object : ClassLoader(ReportFullscreenHarness::class.java.classLoader) {
        private val replacements = mapOf(
            "android/view/View" to FullscreenView::class.java,
            ("android/view/View" + '$' + "OnClickListener") to FullscreenClick::class.java,
            "android/widget/TextView" to FullscreenText::class.java,
            "android/view/Window" to FullscreenWindow::class.java,
            "android/view/KeyEvent" to FullscreenKeyEvent::class.java,
            "android/window/OnBackInvokedCallback" to FullscreenBackCallback::class.java,
            "android/window/OnBackInvokedDispatcher" to FullscreenBackDispatcherApi::class.java,
            ("android/view/WindowManager" + '$' + "LayoutParams") to FullscreenWindowAttributes::class.java,
            ("android/os/Build" + '$' + "VERSION") to FullscreenVersion::class.java,
            "androidx/core/view/WindowCompat" to FullscreenWindowCompat::class.java,
            ("androidx/core/view/WindowInsetsCompat" + '$' + "Type") to FullscreenInsetType::class.java,
            "androidx/core/view/WindowInsetsControllerCompat" to FullscreenInsetsController::class.java,
        ).mapValues { it.value.name.replace('.', '/') }

        override fun loadClass(name: String, resolve: Boolean): Class<*> = synchronized(this) {
            if (!name.startsWith("dev.jev.wechatmood.hook.ReplyReportFullscreen")) return super.loadClass(name, resolve)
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
        .declaredConstructors.single().newInstance(window, normalDecorFits, dark)
    private val type = loader.loadClass("dev.jev.wechatmood.hook.ReplyReportFullscreen")
    private val state: Any

    init {
        FullscreenVersion.SDK_INT = sdk
        window.decorFitsSystemWindows = normalDecorFits
        val canEnter: () -> Boolean = { ownsDrawer && page == ReplyPage.DETAIL }
        val apply: (Boolean) -> Unit = { enabled ->
            changes += enabled
            invoke(policy, if (enabled) "enter" else "restore")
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
    private var click: FullscreenClick? = null
    fun setOnClickListener(listener: FullscreenClick?) { click = listener }
    fun performClick(): Boolean { val listener = click ?: return false; listener.onClick(this); return true }
}
class FullscreenText : FullscreenView() { var text: CharSequence = "" }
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
class FullscreenWindowAttributes { @JvmField var flags = 0x8c000502.toInt() }
class FullscreenWindow {
    val attributes = FullscreenWindowAttributes()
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
class FullscreenInsetType { companion object { @JvmStatic fun systemBars() = 3 } }
