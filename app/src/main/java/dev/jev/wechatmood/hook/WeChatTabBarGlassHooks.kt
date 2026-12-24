package dev.jev.wechatmood.hook

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.glass.WeChatTabBarGlassView
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

internal object WeChatTabBarGlassHooks {
    private const val LOG_TAG = "WECHAT_TABBAR_GLASS"
    private const val LAUNCHER_CLASS = "com.tencent.mm.ui.LauncherUI"
    private const val TAB_CLASS = "com.tencent.mm.ui.LauncherUIBottomTabView"
    private const val PAGER_CLASS = "com.tencent.mm.ui.base.CustomViewPager"
    private const val LOG_INTERVAL_MS = 10_000L

    private data class AttachedState(
        val overlay: WeakReference<WeChatTabBarGlassView>,
        val row: WeakReference<LinearLayout>,
        val background: Drawable?,
        val backgroundTint: ColorStateList?,
        val elevation: Float,
        val rowBackground: Drawable?,
        val source: WeakReference<View>,
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val installed = AtomicBoolean(false)
    private val lock = Any()
    private val activities = Collections.newSetFromMap(WeakHashMap<Activity, Boolean>())
    private val attached = WeakHashMap<ViewGroup, AttachedState>()
    private val logTimes = mutableMapOf<String, Long>()

    fun install(classLoader: ClassLoader) {
        if (!installed.compareAndSet(false, true)) return
        try {
            val launcher = XposedHelpers.findClassIfExists(LAUNCHER_CLASS, classLoader)
            if (launcher == null) {
                warn("launcher-class-missing")
                return
            }
            XposedHelpers.findAndHookMethod(launcher, "onResume", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    safe("launcher-resume") {
                        (param.thisObject as? Activity)?.let(::onResume)
                    }
                }
            })
            XposedHelpers.findAndHookMethod(launcher, "onPause", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    safe("launcher-pause") {
                        (param.thisObject as? Activity)?.let(::onPause)
                    }
                }
            })
            XposedHelpers.findAndHookMethod(launcher, "onDestroy", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    safe("launcher-destroy") {
                        (param.thisObject as? Activity)?.let(::onPause)
                    }
                }
            })
            val tab = XposedHelpers.findClassIfExists(TAB_CLASS, classLoader)
            if (tab == null) warn("tab-class-missing") else {
                XposedHelpers.findAndHookMethod(tab, "setTo", Int::class.javaPrimitiveType!!,
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            safe("set-to") {
                                val bar = param.thisObject as? ViewGroup ?: return@safe
                                val index = param.args.firstOrNull() as? Int ?: return@safe
                                mainHandler.post { safe("selection") { updateSelection(bar, index, true) } }
                            }
                        }
                    })
            }
        } catch (error: Throwable) {
            warn("install", error)
        }
    }

    fun refreshAll() {
        mainHandler.post {
            val current = synchronized(lock) { activities.toList() }
            current.forEach { activity -> safe("settings-refresh") { synchronize(activity) } }
        }
    }

    private fun onResume(activity: Activity) {
        mainHandler.post {
            safe("attach") {
                synchronized(lock) { activities.add(activity) }
                synchronize(activity)
            }
        }
    }

    private fun onPause(activity: Activity) {
        mainHandler.post {
            safe("detach") {
                synchronized(lock) { activities.remove(activity) }
                removeActivity(activity)
            }
        }
    }

    private fun synchronize(activity: Activity) {
        if (!ModulePrefs.wechatTabBarGlassEnabled) {
            removeActivity(activity)
            return
        }
        if (activity.isFinishing || activity.isDestroyed) {
            removeActivity(activity)
            return
        }
        val decor = activity.window?.decorView ?: return
        val bar = findNamedView(decor, TAB_CLASS) as? ViewGroup
        if (bar == null) {
            warn("tab-view-missing")
            return
        }
        val source = findNamedView(decor, PAGER_CLASS)
        if (source == null) {
            warn("pager-source-missing")
            return
        }
        val forceCpu = isDescendant(bar, source)
        if (forceCpu) warn("pager-source-contains-target-cpu-fallback")
        synchronized(lock) {
            val current = attached[bar]
            if (current != null && current.source.get() === source && current.overlay.get()?.parent === bar) {
                val count = findTabRow(bar)?.childCount ?: 0
                val index = readSelectedIndex(bar)
                if (index != null && count > 0) current.overlay.get()?.selectTab(index, count, false)
                return
            }
            if (current != null) restore(bar, current)
            attach(bar, source, forceCpu)
        }
    }

    private fun attach(bar: ViewGroup, source: View, forceCpu: Boolean) {
        val row = findTabRow(bar)
        if (row == null || row.childCount <= 0) {
            warn("tab-row-missing")
            return
        }
        val overlay = WeChatTabBarGlassView(bar.context)
        val state = AttachedState(WeakReference(overlay), WeakReference(row), bar.background,
            bar.backgroundTintList, bar.elevation, row.background, WeakReference(source))
        try {
            bar.setBackgroundColor(Color.TRANSPARENT)
            bar.backgroundTintList = null
            row.setBackgroundColor(Color.TRANSPARENT)
            overlay.bindBackdrop(source, forceCpu)
            bar.addView(overlay, 0, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            synchronized(lock) { attached[bar] = state }
            readSelectedIndex(bar)?.let { overlay.selectTab(it, row.childCount, false) }
        } catch (error: Throwable) {
            try {
                if (overlay.parent === bar) bar.removeView(overlay)
                overlay.bindBackdrop(source)
                bar.background = state.background
                bar.backgroundTintList = state.backgroundTint
                bar.elevation = state.elevation
                row.background = state.rowBackground
            } catch (_: Throwable) {
            }
            warn("attach", error)
        }
    }

    private fun removeActivity(activity: Activity) {
        val decor = runCatching { activity.window?.decorView?.rootView }.getOrNull() ?: return
        val states = synchronized(lock) {
            attached.entries.filter { it.key.rootView === decor }.map { it.key to it.value }
        }
        states.forEach { (bar, state) -> restore(bar, state) }
    }

    private fun restore(bar: ViewGroup, state: AttachedState) {
        try {
            synchronized(lock) { if (attached[bar] === state) attached.remove(bar) }
            state.overlay.get()?.let { overlay ->
                (overlay.parent as? ViewGroup)?.removeView(overlay)
            }
            state.row.get()?.background = state.rowBackground
            bar.background = state.background
            bar.backgroundTintList = state.backgroundTint
            bar.elevation = state.elevation
        } catch (error: Throwable) {
            warn("restore", error)
        }
    }

    private fun updateSelection(bar: ViewGroup, index: Int, animate: Boolean) {
        val row = findTabRow(bar) ?: return
        synchronized(lock) { attached[bar]?.overlay?.get() }?.selectTab(index, row.childCount, animate)
    }

    private fun readSelectedIndex(bar: ViewGroup): Int? = runCatching {
        XposedHelpers.callMethod(bar, "getCurIdx") as? Int
    }.getOrNull()

    private fun findTabRow(root: ViewGroup): LinearLayout? {
        for (index in 0 until root.childCount) {
            val child = root.getChildAt(index)
            if (child is LinearLayout && child.orientation == LinearLayout.HORIZONTAL && child.childCount > 0) {
                return child
            }
        }
        return null
    }

    private fun findNamedView(root: View, className: String): View? {
        if (root.javaClass.name == className) return root
        if (root !is ViewGroup) return null
        for (index in 0 until root.childCount) {
            findNamedView(root.getChildAt(index), className)?.let { return it }
        }
        return null
    }

    private fun isDescendant(target: View, candidateAncestor: View): Boolean {
        var current: View? = target
        while (current != null) {
            if (current === candidateAncestor) return true
            current = current.parent as? View
        }
        return false
    }

    private inline fun safe(stage: String, action: () -> Unit) {
        try {
            action()
        } catch (error: Throwable) {
            warn(stage, error)
        }
    }

    private fun warn(stage: String, error: Throwable? = null) {
        try {
            val now = android.os.SystemClock.elapsedRealtime()
            synchronized(logTimes) {
                if (now - (logTimes[stage] ?: -LOG_INTERVAL_MS) < LOG_INTERVAL_MS) return
                logTimes[stage] = now
            }
            val message = "$LOG_TAG stage=$stage${error?.let { " reason=${it.javaClass.simpleName}" }.orEmpty()}"
            runCatching { MoodLog.w(message) }
            runCatching { XposedBridge.log(message) }
        } catch (_: Throwable) {
        }
    }
}
