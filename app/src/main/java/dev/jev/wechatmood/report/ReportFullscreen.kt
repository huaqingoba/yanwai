package dev.jev.wechatmood.report

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

/** One viewer visit only. Every successful entry, including a failed partial entry, has one exit. */
internal class ReportFullscreenState(private val enter: () -> Unit, private val leave: () -> Unit) {
    var isFullscreen = false
        private set
    private var closed = false
    val label get() = if (isFullscreen) "退出全屏" else "全屏"

    fun toggle() {
        if (closed) return
        if (isFullscreen) restore() else {
            isFullscreen = true
            try { enter() }
            catch (error: Throwable) {
                try { restore() } catch (cleanup: Throwable) { error.addSuppressed(cleanup) }
                throw error
            }
        }
    }

    fun restore() {
        if (!isFullscreen) return
        isFullscreen = false
        leave()
    }

    fun close() {
        try { restore() } finally { closed = true }
    }
}

/**
 * Construct before the first inset dispatch to remember authored padding, not fitsSystemWindows'
 * temporary system padding. The caller supplies its known normal decor policy (Android has no getter).
 * Only this window is changed; in the host the drawer and Activity windows remain untouched.
 */
@Suppress("DEPRECATION")
internal class ReportFullscreenWindow(
    private val window: Window,
    private val content: View,
    private val normalDecorFitsSystemWindows: Boolean,
    private val toolbar: View,
    private val labels: List<TextView>,
    private val body: View? = null,
) {
    private data class Padding(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        constructor(view: View) : this(view.paddingLeft, view.paddingTop, view.paddingRight, view.paddingBottom)
        fun restore(view: View) = view.setPadding(left, top, right, bottom)
    }
    private data class Snapshot(
        val statusColor: Int, val navigationColor: Int, val systemUi: Int, val flags: Int,
        val lightStatus: Boolean, val lightNavigation: Boolean,
        val statusContrast: Boolean, val navigationContrast: Boolean,
        val fitsSystemWindows: Boolean, val background: Drawable?, val toolbarBackground: Drawable?,
        val labelColors: List<ColorStateList>, val bodyPadding: Padding?,
    )

    private val padding = Padding(content)
    private val bars = WindowInsetsControllerCompat(window, window.decorView)
    private var snapshot: Snapshot? = null

    fun enter(skin: ReportSkin) {
        if (snapshot != null) return
        snapshot = Snapshot(window.statusBarColor, window.navigationBarColor, window.decorView.systemUiVisibility,
            window.attributes.flags, bars.isAppearanceLightStatusBars, bars.isAppearanceLightNavigationBars,
            Build.VERSION.SDK_INT >= 29 && window.isStatusBarContrastEnforced,
            Build.VERSION.SDK_INT >= 29 && window.isNavigationBarContrastEnforced,
            content.fitsSystemWindows, content.background, toolbar.background, labels.map { it.textColors }, body?.let(::Padding))
        content.fitsSystemWindows = false
        // Keep the themed toolbar surface and action colors in both report skins.
        body?.setPadding(0, 0, 0, 0)
        ViewCompat.setOnApplyWindowInsetsListener(content) { view, insets ->
            // The root background paints behind the bars; only its children avoid their icons.
            val status = insets.getInsets(WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout())
            val navigation = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            view.setPadding(padding.left + maxOf(status.left, navigation.left), padding.top + status.top,
                padding.right + maxOf(status.right, navigation.right), padding.bottom + navigation.bottom)
            insets
        }
        window.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS or WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION)
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= 29) {
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = false
        }
        bars.show(WindowInsetsCompat.Type.systemBars())
        updateSkin(skin)
        ViewCompat.requestApplyInsets(content)
    }

    fun updateSkin(skin: ReportSkin) {
        if (snapshot == null) return
        val classic = skin == ReportSkin.CLASSIC
        content.background = ColorDrawable(if (classic) Color.WHITE else 0xff0a0a0f.toInt())
        labels.forEach { it.setTextColor(if (classic) 0xff182b24.toInt() else 0xfff5f5fa.toInt()) }
        bars.isAppearanceLightStatusBars = classic
        bars.isAppearanceLightNavigationBars = classic
    }

    fun restore() {
        val saved = snapshot ?: return
        snapshot = null
        ViewCompat.setOnApplyWindowInsetsListener(content, null)
        content.fitsSystemWindows = saved.fitsSystemWindows
        padding.restore(content)
        content.background = saved.background
        toolbar.background = saved.toolbarBackground
        labels.zip(saved.labelColors).forEach { (label, colors) -> label.setTextColor(colors) }
        body?.let { saved.bodyPadding?.restore(it) }
        WindowCompat.setDecorFitsSystemWindows(window, normalDecorFitsSystemWindows)
        val flagMask = WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS or
            WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION or WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS
        window.setFlags(saved.flags, flagMask)
        window.statusBarColor = saved.statusColor
        window.navigationBarColor = saved.navigationColor
        if (Build.VERSION.SDK_INT >= 29) {
            window.isStatusBarContrastEnforced = saved.statusContrast
            window.isNavigationBarContrastEnforced = saved.navigationContrast
        }
        window.decorView.systemUiVisibility = saved.systemUi
        bars.isAppearanceLightStatusBars = saved.lightStatus
        bars.isAppearanceLightNavigationBars = saved.lightNavigation
        ViewCompat.requestApplyInsets(content)
    }
}
