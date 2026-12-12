package dev.jev.wechatmood.hook

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import android.widget.TextView
import androidx.core.graphics.Insets
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat

/** One drawer owns this transient state; retained report pages only bind their current action. */
internal class ReplyReportFullscreen(
    private val headerViews: List<View>,
    private val canEnter: () -> Boolean,
    private val applyWindow: (Boolean) -> Unit,
) {
    var isFullscreen = false
        private set
    val label get() = if (isFullscreen) "退出全屏" else "全屏"
    private var action: TextView? = null
    private var toolbar: View? = null
    private var backKeyDown = false
    private var closed = false

    fun bindAction(view: TextView) {
        unbindAction()
        action = view
        view.text = label
        view.setOnClickListener { toggle() }
    }

    fun unbindAction() {
        action?.setOnClickListener(null)
        action = null
        toolbar?.visibility = View.VISIBLE
        toolbar = null
    }

    fun bindToolbar(view: View) {
        toolbar?.visibility = View.VISIBLE
        toolbar = view
        view.visibility = if (isFullscreen) View.GONE else View.VISIBLE
    }

    fun onBackPressed(): Boolean {
        if (!isFullscreen) return false
        restore()
        return true
    }

    /** Consume the entire key sequence; restoring on DOWN would leak UP to the drawer. */
    fun onBackKey(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode != KeyEvent.KEYCODE_BACK) return false
        return when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (isFullscreen) backKeyDown = true
                backKeyDown
            }
            KeyEvent.ACTION_UP -> {
                val consumed = backKeyDown || isFullscreen
                backKeyDown = false
                if (consumed && !event.isCanceled) onBackPressed()
                consumed
            }
            else -> backKeyDown || isFullscreen
        }
    }

    fun toggle() {
        if (closed) return
        if (isFullscreen) restore()
        else if (canEnter()) {
            isFullscreen = true
            try { apply() }
            catch (error: Throwable) {
                try { restore() } catch (cleanup: Throwable) { error.addSuppressed(cleanup) }
                throw error
            }
        }
    }

    fun onPageChanged(page: ReplyPage) {
        if (page != ReplyPage.DETAIL) restore()
    }

    fun restore() {
        if (!isFullscreen) return
        isFullscreen = false
        apply()
    }

    fun close() {
        try { restore() } finally { closed = true; unbindAction() }
    }

    private fun apply() {
        headerViews.forEach { it.visibility = if (isFullscreen) View.GONE else View.VISIBLE }
        toolbar?.visibility = if (isFullscreen) View.GONE else View.VISIBLE
        action?.text = label
        applyWindow(isFullscreen)
    }
}

/** Insets belong to the content, while its background continues beneath the visible bars. */
internal object ReplyReportFullscreenInsets {
    fun resolve(insets: WindowInsetsCompat?, fallback: Insets = Insets.NONE): Insets {
        val bars = insets?.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.statusBars() or
            WindowInsetsCompat.Type.navigationBars() or WindowInsetsCompat.Type.captionBar() or
            WindowInsetsCompat.Type.displayCutout()) ?: Insets.NONE
        val transient = insets?.getInsets(WindowInsetsCompat.Type.ime() or
            WindowInsetsCompat.Type.mandatorySystemGestures()) ?: Insets.NONE
        return Insets.of(maxOf(bars.left, transient.left, fallback.left),
            maxOf(bars.top, transient.top, fallback.top),
            maxOf(bars.right, transient.right, fallback.right),
            maxOf(bars.bottom, transient.bottom, fallback.bottom))
    }
}

/** Keep vertical safe space in HTML while preserving the reader's existing horizontal spacing. */
internal class ReplyReportFullscreenContent(
    private val view: View,
    private val reader: View? = null,
    private val applyHtmlInsets: (Insets) -> Unit,
) {
    private data class Snapshot(val background: Drawable?, val padding: Insets,
        val fitsSystemWindows: Boolean, val clipToOutline: Boolean, val readerPadding: Insets?)
    private fun padding(target: View) = Insets.of(target.paddingLeft, target.paddingTop, target.paddingRight, target.paddingBottom)
    private val authoredPadding = padding(view)
    private var snapshot: Snapshot? = null

    fun enter(background: Int) {
        if (snapshot == null) snapshot = Snapshot(view.background, padding(view), view.fitsSystemWindows, view.clipToOutline,
            reader?.let(::padding))
        // The document, including its gradient, must start at the top of the window.
        view.fitsSystemWindows = false
        view.clipToOutline = false
        view.setPadding(view.paddingLeft, 0, view.paddingRight, 0)
        reader?.setPadding(reader.paddingLeft, 0, reader.paddingRight, 0)
        // setBackgroundColor can mutate the saved ColorDrawable in place.
        view.background = ColorDrawable(background)
    }

    fun applyInsets(safe: Insets) {
        if (snapshot == null) return
        view.setPadding(authoredPadding.left + safe.left, 0, authoredPadding.right + safe.right, 0)
        applyHtmlInsets(safe)
    }

    fun restore() {
        val saved = snapshot ?: return
        try { applyHtmlInsets(Insets.NONE) } finally {
            snapshot = null
            view.background = saved.background
            view.fitsSystemWindows = saved.fitsSystemWindows
            view.clipToOutline = saved.clipToOutline
            view.setPadding(saved.padding.left, saved.padding.top, saved.padding.right, saved.padding.bottom)
            saved.readerPadding?.let { reader?.setPadding(it.left, it.top, it.right, it.bottom) }
        }
    }
}

/** Expand the existing window into the system bars, then restore its complete layout policy. */
@Suppress("DEPRECATION")
internal class ReplyReportFullscreenWindow(
    private val window: Window,
    private val normalDecorFitsSystemWindows: Boolean,
) {
    private data class Snapshot(
        val statusColor: Int, val navigationColor: Int, val systemUi: Int, val flags: Int,
        val lightStatus: Boolean, val lightNavigation: Boolean,
        val statusContrast: Boolean, val navigationContrast: Boolean,
        val width: Int, val height: Int, val dimAmount: Float, val cutoutMode: Int, val fitInsetsTypes: Int,
    )
    private val bars = WindowCompat.getInsetsController(window, window.decorView)
    private var snapshot: Snapshot? = null
    private var backCallback: OnBackInvokedCallback? = null

    fun enter(dark: Boolean) {
        if (snapshot == null) {
            val layout = window.attributes
            snapshot = Snapshot(window.statusBarColor, window.navigationBarColor,
                window.decorView.systemUiVisibility, layout.flags,
                bars.isAppearanceLightStatusBars, bars.isAppearanceLightNavigationBars,
                Build.VERSION.SDK_INT >= 29 && window.isStatusBarContrastEnforced,
                Build.VERSION.SDK_INT >= 29 && window.isNavigationBarContrastEnforced,
                layout.width, layout.height, layout.dimAmount, layout.layoutInDisplayCutoutMode,
                if (Build.VERSION.SDK_INT >= 30) layout.fitInsetsTypes else 0)
            WindowCompat.setDecorFitsSystemWindows(window, false)
            window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN or WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS or
                WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION or WindowManager.LayoutParams.FLAG_DIM_BEHIND or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS)
            window.addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_INSET_DECOR or WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= 30)
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                if (Build.VERSION.SDK_INT >= 30) fitInsetsTypes = 0
            }
            window.setDimAmount(0f)
            window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            window.statusBarColor = Color.TRANSPARENT
            window.navigationBarColor = Color.TRANSPARENT
            if (Build.VERSION.SDK_INT >= 29) {
                window.isStatusBarContrastEnforced = false
                window.isNavigationBarContrastEnforced = false
            }
        }
        // A retained page may finish loading another skin without starting a new fullscreen session.
        bars.isAppearanceLightStatusBars = !dark
        bars.isAppearanceLightNavigationBars = !dark
        bars.show(WindowInsetsCompat.Type.systemBars())
    }

    /** Modern dialog gestures may bypass KEYCODE_BACK and Dialog.onBackPressed entirely. */
    fun bindBack(onBack: () -> Unit) {
        if (Build.VERSION.SDK_INT < 33 || backCallback != null) return
        val callback = OnBackInvokedCallback { onBack() }
        window.onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_OVERLAY, callback)
        backCallback = callback
    }

    fun restore() {
        if (Build.VERSION.SDK_INT >= 33) backCallback?.let {
            window.onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it)
            backCallback = null
        }
        val saved = snapshot ?: return
        snapshot = null
        WindowCompat.setDecorFitsSystemWindows(window, normalDecorFitsSystemWindows)
        val mask = WindowManager.LayoutParams.FLAG_FULLSCREEN or WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS or
            WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION or WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_INSET_DECOR or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or WindowManager.LayoutParams.FLAG_DIM_BEHIND
        window.setFlags(saved.flags, mask)
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = saved.cutoutMode
            if (Build.VERSION.SDK_INT >= 30) fitInsetsTypes = saved.fitInsetsTypes
        }
        window.setDimAmount(saved.dimAmount)
        window.setLayout(saved.width, saved.height)
        window.statusBarColor = saved.statusColor
        window.navigationBarColor = saved.navigationColor
        if (Build.VERSION.SDK_INT >= 29) {
            window.isStatusBarContrastEnforced = saved.statusContrast
            window.isNavigationBarContrastEnforced = saved.navigationContrast
        }
        window.decorView.systemUiVisibility = saved.systemUi
        bars.isAppearanceLightStatusBars = saved.lightStatus
        bars.isAppearanceLightNavigationBars = saved.lightNavigation
    }
}
