package dev.jev.wechatmood.hook

import android.graphics.Color
import android.os.Build
import android.view.View
import android.view.Window
import android.view.WindowManager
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
        val statusColor: Int, val systemUi: Int, val flags: Int,
        val lightStatus: Boolean, val statusContrast: Boolean,
    )
    private val bars = WindowCompat.getInsetsController(window, window.decorView)
    private var snapshot: Snapshot? = null

    fun enter() {
        if (snapshot != null) return
        snapshot = Snapshot(window.statusBarColor, window.decorView.systemUiVisibility, window.attributes.flags,
            bars.isAppearanceLightStatusBars, Build.VERSION.SDK_INT >= 29 && window.isStatusBarContrastEnforced)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN or WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS)
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        window.statusBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= 29) window.isStatusBarContrastEnforced = false
        bars.isAppearanceLightStatusBars = !dark
        bars.show(WindowInsetsCompat.Type.statusBars())
    }

    fun restore() {
        val saved = snapshot ?: return
        snapshot = null
        WindowCompat.setDecorFitsSystemWindows(window, normalDecorFitsSystemWindows)
        val mask = WindowManager.LayoutParams.FLAG_FULLSCREEN or WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS or
            WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS
        window.setFlags(saved.flags, mask)
        window.statusBarColor = saved.statusColor
        if (Build.VERSION.SDK_INT >= 29) window.isStatusBarContrastEnforced = saved.statusContrast
        window.decorView.systemUiVisibility = saved.systemUi
        bars.isAppearanceLightStatusBars = saved.lightStatus
    }
}
