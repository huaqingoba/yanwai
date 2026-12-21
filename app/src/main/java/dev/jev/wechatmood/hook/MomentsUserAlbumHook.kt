package dev.jev.wechatmood.hook

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.view.Menu
import android.view.MenuItem
import android.widget.Toast
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import dev.jev.wechatmood.BuildConfig
import dev.jev.wechatmood.R
import dev.jev.wechatmood.core.MoodLog
import java.lang.reflect.InvocationTargetException
import java.util.WeakHashMap

/** The legacy personal album has its own MMActivity menu and ListView adapter. */
internal object MomentsUserAlbumHook {
    private const val ACTIVITY_NAME = "com.tencent.mm.plugin.sns.ui.SnsUserUI"
    private const val CONFIG_KEY = "clicfg_sns_flutter_self_page"
    private const val MENU_ID = 0x4d4d43
    private val main = Handler(Looper.getMainLooper())
    // Accessed only on the main thread; values never retain the Activity.
    private val menuStates = WeakHashMap<Activity, MomentsUserAlbumToggle.MenuState>()
    private val menuLogStates = WeakHashMap<Activity, String>()
    private val failureStates = WeakHashMap<Activity, MutableMap<String, String>>()
    private var flutterOverrideLogState: String? = null
    private var installAttempted = false

    @Synchronized
    fun install(context: Context) {
        if (installAttempted) return
        installAttempted = true
        installFlutterSelfAlbumOverride(context)
        runCatching {
            val activityClass = Class.forName(ACTIVITY_NAME, false, context.classLoader)
            val hooks = XposedBridge.hookAllMethods(activityClass, "onResume", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.hasThrowable()) return
                    val activity = param.thisObject as? Activity ?: return
                    main.post { ensureMenu(activity) }
                }
            })
            check(hooks.isNotEmpty()) { "onResume hook not found" }
        }.onFailure {
            MoodLog.w("MOMENTS_USER_ALBUM_HOOK_FAILED class=$ACTIVITY_NAME error=${failureText(it)}")
        }
    }

    private fun installFlutterSelfAlbumOverride(context: Context) {
        val methodNames = listOf("lb2.e", "jb2.d")
        var found = 0
        var hooks = 0
        val loaders = sequenceOf(context.classLoader, ClassLoader.getSystemClassLoader()).distinct()
        var routeGetterHooks = 0
        for (loader in loaders) {
            for (className in methodNames) {
                val configClass = runCatching { Class.forName(className, false, loader) }.getOrNull() ?: continue
                val methodName = if (className == "lb2.e") "a" else "lj"
                val parameterTypes = if (className == "lb2.e") {
                    arrayOf(String::class.java, String::class.java, Boolean::class.javaPrimitiveType,
                        Boolean::class.javaPrimitiveType)
                } else {
                    arrayOf(String::class.java, String::class.java, Boolean::class.javaPrimitiveType)
                }
                val signatures = runCatching {
                    configClass.declaredMethods.filter { method ->
                        method.name == methodName && method.returnType == String::class.java &&
                            method.parameterTypes.contentEquals(parameterTypes)
                    }
                }.onFailure {
                    MoodLog.w("MOMENTS_USER_ALBUM_FLUTTER_OVERRIDE_LOCATE_FAILED class=$className " +
                        "error=${failureText(it)}")
                }.getOrDefault(emptyList())
                if (signatures.isEmpty()) continue
                found++
                for (method in signatures) {
                    val installed = runCatching {
                        XposedBridge.hookMethod(method, object : XC_MethodHook() {
                            override fun afterHookedMethod(param: MethodHookParam) {
                                if (param.hasThrowable()) return
                                val key = param.args.firstOrNull() as? String ?: return
                                val original = param.result as? String
                                val overridden = MomentsUserAlbumToggle.overrideFlutterSelfPage(key, original)
                                if (overridden != original) {
                                    param.result = overridden
                                    logFlutterOverride(found = true)
                                }
                            }
                        })
                        1
                    }.onFailure {
                        MoodLog.w("MOMENTS_USER_ALBUM_FLUTTER_OVERRIDE_HOOK_FAILED class=$className " +
                            "method=${method.name} error=${failureText(it)}")
                    }.getOrDefault(0)
                    hooks += installed
                    if (className == "jb2.d") routeGetterHooks += installed
                }
            }
        }
        logFlutterOverride(found = routeGetterHooks > 0)
        if (found == 0 || hooks == 0 || routeGetterHooks == 0) {
            MoodLog.w("MOMENTS_USER_ALBUM_FLUTTER_OVERRIDE_LOCATE_FAILED key=$CONFIG_KEY " +
                "found=$found hooks=$hooks routeGetterHooks=$routeGetterHooks")
        }
    }

    @Synchronized private fun logFlutterOverride(found: Boolean) {
        val state = "found=$found"
        if (flutterOverrideLogState != state) {
            flutterOverrideLogState = state
            MoodLog.i("MOMENTS_USER_ALBUM_FLUTTER_OVERRIDE key=$CONFIG_KEY value=0 $state")
        }
    }

    private fun ensureMenu(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        runCatching {
            val enabled = MomentsFilterState.showCached(activity)
            val darkTheme = activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
                Configuration.UI_MODE_NIGHT_YES
            val state = MomentsUserAlbumToggle.MenuState(enabled, darkTheme)
            val type = activity.javaClass
            val menu = type.getMethod("getMenu").invoke(activity) as? Menu
            val item = menu?.findItem(MENU_ID)
            if (MomentsUserAlbumToggle.needsMenuUpdate(item != null, menuStates[activity], state)) {
                val module = activity.createPackageContext(BuildConfig.APPLICATION_ID, Context.CONTEXT_IGNORE_SECURITY)
                val icon = module.resources.getDrawable(R.drawable.ic_moments_cached, activity.theme).mutate()
                icon.setTint(state.iconTint)
                val add = type.getMethod(
                    "addIconOptionMenu", Int::class.javaPrimitiveType!!, String::class.java,
                    Drawable::class.java, MenuItem.OnMenuItemClickListener::class.java,
                )
                // A null menu can mean MMActivity is still materializing its options. Remove by ID
                // before adding so a later onResume cannot accumulate pending entries either.
                if (item != null || menuStates.containsKey(activity)) {
                    type.getMethod("removeOptionMenu", Int::class.javaPrimitiveType!!).invoke(activity, MENU_ID)
                }
                val listener = MenuItem.OnMenuItemClickListener {
                    toggle(activity)
                    true
                }
                add.invoke(activity, MENU_ID, state.description, icon, listener)
                menuStates[activity] = state
            }
            // MMActivity uses the supplied text for accessibility; also update the MenuItem
            // when the host exposes its already materialized menu.
            (menu?.findItem(MENU_ID))?.contentDescription = state.description
            failureStates[activity]?.remove("MENU")
            val logState = "ready:$enabled"
            if (menuLogStates.put(activity, logState) != logState) {
                MoodLog.i("MOMENTS_USER_ALBUM_MENU ready=true menuId=$MENU_ID enabled=$enabled")
            }
        }.onFailure {
            menuLogStates.remove(activity)
            logFailure(activity, "MENU", it)
        }
    }

    private fun toggle(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        runCatching {
            val next = MomentsUserAlbumToggle.nextEnabled(MomentsFilterState.showCached(activity))
            MomentsFilterState.saveShowCached(activity, next)
            ensureMenu(activity)
            runCatching {
                Toast.makeText(activity, MomentsUserAlbumToggle.toastText(next), Toast.LENGTH_SHORT).show()
            }.onFailure { logFailure(activity, "TOAST", it) }
            val refreshed = MomentsUserAlbumRefresh.refresh(activity) { logFailure(activity, "REFRESH", it) }
            if (refreshed) failureStates[activity]?.remove("REFRESH")
            MoodLog.i("MOMENTS_USER_ALBUM_TOGGLE enabled=$next refresh=$refreshed page=SnsUserUI")
        }.onFailure { logFailure(activity, "TOGGLE", it) }
    }

    private fun logFailure(activity: Activity, operation: String, error: Throwable) {
        val failure = failureText(error)
        val states = failureStates.getOrPut(activity) { mutableMapOf() }
        if (states.put(operation, failure) != failure) {
            MoodLog.w("MOMENTS_USER_ALBUM_${operation}_FAILED page=SnsUserUI error=$failure")
        }
    }

    private fun failureText(error: Throwable): String {
        val cause = if (error is InvocationTargetException) error.targetException ?: error else error
        return "${cause.javaClass.name}:${cause.message.orEmpty()}"
    }
}
