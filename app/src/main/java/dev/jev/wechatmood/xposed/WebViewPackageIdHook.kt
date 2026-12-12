package dev.jev.wechatmood.xposed

import android.content.Context
import android.content.pm.PackageInfo
import android.content.res.Resources
import android.os.Process
import android.util.SparseArray
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import dev.jev.wechatmood.core.MoodLog

/**
 * On the device's Android 17 framework, getPackageId(Resources, String) looks up
 * AssetManager.getAssignedPackageIdentifiers(), then throws "Package not found".
 * Its int result is the resource package byte, NOT applicationInfo.uid.
 * Only repair a failed lookup for the provider already verified/loaded by WebViewFactory.
 */
internal object WebViewPackageIdHook {
    private var diagnosed = false
    private val creation = ReportWebViewCreationScope()
    private val installer = DeferredWebViewHookInstaller(
        dispatch = { work -> Thread({ work() }, "yanwai-webview-hook").apply { isDaemon = true }.start() },
        log = MoodLog::i,
        onFailure = MoodLog::e,
    )
    val webViewHookReady get() = installer.webViewHookReady

    fun install(context: Context) {
        try {
            installer.install(::installHook) {
                if (!diagnosed) {
                    diagnosed = true
                    logPackageQueries(context)
                }
            }
        } catch (t: Throwable) {
            // Even dispatch/class-linking failures must never escape into the host.
            runCatching { MoodLog.e("WEBVIEW_PACKAGE_ID_HOOK_UNAVAILABLE", t) }
        }
    }

    private fun installHook() {
        val delegate = XposedHelpers.findClass("android.webkit.WebViewDelegate", null)
        val method = delegate.getDeclaredMethod("getPackageId", Resources::class.java, String::class.java)
        check(method.returnType == Int::class.javaPrimitiveType) { "Unsupported WebViewDelegate return type" }
        // Track our own registration; older Xposed APIs do not expose hasHooks().
        XposedBridge.hookMethod(method, object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                if (!creation.active || !param.hasThrowable()) return
                val name = param.args.getOrNull(1) as? String ?: return
                if (!WebViewPackageIdPolicy.isProvider(name)) return
                val resources = param.args.firstOrNull() as? Resources ?: return
                runCatching {
                    val factory = XposedHelpers.findClass("android.webkit.WebViewFactory", null)
                    val provider = XposedHelpers.callStaticMethod(factory, "getLoadedPackageInfo") as? PackageInfo
                        ?: return
                    val application = provider.applicationInfo ?: return
                    val id = WebViewPackageIdPolicy.rescueResourceId(name, provider.packageName, creation.active,
                        param.throwable, assignedPackages = {
                            @Suppress("UNCHECKED_CAST")
                            val assigned = XposedHelpers.callMethod(resources.assets, "getAssignedPackageIdentifiers") as SparseArray<String>
                            (0 until assigned.size()).associate { assigned.keyAt(it) to assigned.valueAt(it) }
                        }, addProviderAssets = {
                            val base = requireNotNull(application.sourceDir?.takeIf(String::isNotBlank))
                            val paths = (listOf(base) + application.splitSourceDirs.orEmpty()).distinct()
                            for (path in paths) {
                                val cookie = XposedHelpers.callMethod(resources.assets, "addAssetPathAsSharedLibrary", path) as Int
                                check(cookie > 0) { "WebView provider asset path could not be added" }
                            }
                        }) ?: return
                    // Re-run the actual framework lookup to confirm the repaired AssetManager agrees.
                    val original = XposedBridge.invokeOriginalMethod(param.method, param.thisObject, param.args)
                    check(original == id) { "WebView provider resource package ID changed" }
                    param.result = id // Also clears only this failed delegate invocation's throwable.
                    MoodLog.i("WEBVIEW_PACKAGE_ID_RESCUE package=$name uid=${application.uid} resourceId=$id via=shared-assets")
                }.onFailure { MoodLog.e("WEBVIEW_PACKAGE_ID_RESCUE_FAILED package=$name", it) }
            }
        })
        runCatching { MoodLog.i("WEBVIEW_PACKAGE_ID_HOOK signature=getPackageId(Resources,String):int scope=report-creation") }
    }

    fun <T> creatingReportWebView(block: () -> T): T = creation.create(block)

    @Suppress("DEPRECATION")
    private fun logPackageQueries(context: Context) {
        val name = "com.google.android.webview"
        val userId = XposedHelpers.callStaticMethod(android.os.UserHandle::class.java, "getUserId", Process.myUid()) as Int
        fun log(via: String, query: () -> PackageInfo?) {
            runCatching(query).fold(onSuccess = { info ->
                val uid = WebViewPackageIdPolicy.providerUid(name, info?.packageName, info?.applicationInfo?.uid)
                MoodLog.i("WEBVIEW_PACKAGE_QUERY package=$name flags=0 user=$userId via=$via result=${if (info == null) "null" else "found"} uid=$uid")
            }, onFailure = {
                MoodLog.i("WEBVIEW_PACKAGE_QUERY package=$name flags=0 user=$userId via=$via result=${it.javaClass.name} cause=${it.cause?.javaClass?.name ?: "none"}")
            })
        }
        log("pm") { context.packageManager.getPackageInfo(name, 0) }
        log("ipm") {
            val thread = XposedHelpers.findClass("android.app.ActivityThread", null)
            val manager = XposedHelpers.callStaticMethod(thread, "getPackageManager")
            // Binder still uses WeChat's calling UID: this is a comparison, not a visibility bypass.
            val flags: Any = if (android.os.Build.VERSION.SDK_INT >= 33) 0L else 0
            XposedHelpers.callMethod(manager, "getPackageInfo", name, flags, userId) as? PackageInfo
        }
    }
}
