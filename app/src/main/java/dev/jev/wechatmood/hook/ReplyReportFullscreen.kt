package dev.jev.wechatmood.hook

import android.graphics.Color
import android.os.Build
import android.view.KeyEvent
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import android.widget.TextView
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

/** Changes only the existing drawer window and restores its authored edge-to-edge policy. */
@Suppress("DEPRECATION")
internal class ReplyReportFullscreenWindow(
    private val window: Window,
    private val normalDecorFitsSystemWindows: Boolean,
    private val dark: Boolean,
) {
    private data class Snapshot(
        val statusColor: Int, val navigationColor: Int, val systemUi: Int, val flags: Int,
        val lightStatus: Boolean, val lightNavigation: Boolean,
        val statusContrast: Boolean, val navigationContrast: Boolean,
    )
    private val bars = WindowCompat.getInsetsController(window, window.decorView)
    private var snapshot: Snapshot? = null
    private var backCallback: OnBackInvokedCallback? = null

    fun enter() {
        if (snapshot != null) return
        snapshot = Snapshot(window.statusBarColor, window.navigationBarColor,
            window.decorView.systemUiVisibility, window.attributes.flags,
            bars.isAppearanceLightStatusBars, bars.isAppearanceLightNavigationBars,
            Build.VERSION.SDK_INT >= 29 && window.isStatusBarContrastEnforced,
            Build.VERSION.SDK_INT >= 29 && window.isNavigationBarContrastEnforced)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN or WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS or
            WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION)
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= 29) {
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = false
        }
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
            WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION or WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS
        window.setFlags(saved.flags, mask)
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
