package dev.jev.wechatmood.xposed

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.Context
import android.widget.Toast
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import dev.jev.wechatmood.BuildConfig
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.core.Diagnostics
import dev.jev.wechatmood.datatools.WeChatHostLoader
import dev.jev.wechatmood.hook.MessageSniffer
import dev.jev.wechatmood.hook.ReplyDatabaseHistory
import dev.jev.wechatmood.report.ReportBridge

/** Direct package entry, independent of the optional initZygote callback. */
class HookEntry : IXposedHookLoadPackage {
    private var installed = false
    private var announced = false
    private val initialization = HookInitializationSteps { step, error ->
        runCatching { XposedBridge.log("WeChatMood initialization failed: step=$step ${error.javaClass.name}") }
        runCatching { MoodLog.e("HOOK_INIT_FAILED step=$step", error) }
    }

    override fun handleLoadPackage(param: XC_LoadPackage.LoadPackageParam) {
        if (param.packageName != "com.tencent.mm" || param.processName != "com.tencent.mm") return
        WeChatHostLoader.classLoader = param.classLoader
        MoodLog.frameworkSink = { XposedBridge.log(it) }
        XposedBridge.log("WeChatMood ${BuildConfig.VERSION_NAME}: entered WeChat main process")
        XposedHelpers.findAndHookMethod(Application::class.java, "attach", Context::class.java,
            object : XC_MethodHook() {
                override fun afterHookedMethod(p: MethodHookParam) { initialize(p.args[0] as Context) }
            })
        // Covers module loaders that attach after Application.attach has already run.
        XposedBridge.hookAllMethods(Instrumentation::class.java, "callActivityOnResume", object : XC_MethodHook() {
            override fun afterHookedMethod(p: MethodHookParam) {
                val activity = p.args.firstOrNull() as? Activity ?: return
                if (activity.packageName != "com.tencent.mm") return
                initialize(activity.application)
                if (!installed) {
                    Toast.makeText(activity, "情绪助手初始化失败，请查看模块日志", Toast.LENGTH_LONG).show()
                    return
                }
                runCatching {
                    ReportBridge.migrateLegacy(activity)
                    MessageSniffer.resume(activity)
                    if (!announced) {
                        announced = true
                        Toast.makeText(activity, "言外已加载", Toast.LENGTH_LONG).show()
                    }
                }.onFailure { MoodLog.e("HOST_RESUME_FAILED", it) }
            }
        })
        XposedBridge.hookAllMethods(Instrumentation::class.java, "callActivityOnPause", object : XC_MethodHook() {
            override fun beforeHookedMethod(p: MethodHookParam) {
                (p.args.firstOrNull() as? Activity)?.let { MessageSniffer.pause(it) }
            }
        })
    }

    @Synchronized private fun initialize(context: Context) {
        WeChatHostLoader.classLoader = context.classLoader
        if (installed) return
        initialization.run("MoodLog.init") { MoodLog.init(context) }
        initialization.run("ENVIRONMENT") {
            MoodLog.i("ENVIRONMENT\n${Diagnostics.environment(context)}")
        }
        val prefsReady = initialization.run("ModulePrefs.init") { ModulePrefs.init(context) }
        initialization.run("HookHealth.start") { dev.jev.wechatmood.core.HookHealth.start(context) }
        initialization.run("MODULE_LOADED") {
            MoodLog.i("微信主进程已加载模块 ${BuildConfig.VERSION_NAME}")
        }
        initialization.run("ModulePrefs.report") {
            ModulePrefs.report("模块 ${BuildConfig.VERSION_NAME} 已加载，等待打开聊天")
        }
        initialization.run("ReplyDatabaseHistory.install") { ReplyDatabaseHistory.install(context.classLoader) }
        val snifferReady = initialization.run("MessageSniffer.install") { MessageSniffer.install(context) }
        initialization.run("WeChatTabBarGlassHooks.install") {
            dev.jev.wechatmood.hook.WeChatTabBarGlassHooks.install(context.classLoader)
        }
        initialization.run("WebViewPackageIdHook.install") { WebViewPackageIdHook.install(context) }
        // Optional hooks/diagnostics never disable the rest of the module.
        installed = prefsReady && snifferReady
    }
}
