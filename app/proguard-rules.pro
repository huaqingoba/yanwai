# assets/xposed_init is read by the framework outside R8's reachability graph.
-keep,allowoptimization class dev.jev.wechatmood.xposed.HookEntry {
    public <init>();
    public void handleLoadPackage(de.robv.android.xposed.callbacks.XC_LoadPackage$LoadPackageParam);
}
-keepclassmembers,allowoptimization class * extends de.robv.android.xposed.XC_MethodHook {
    protected void beforeHookedMethod(de.robv.android.xposed.XC_MethodHook$MethodHookParam);
    protected void afterHookedMethod(de.robv.android.xposed.XC_MethodHook$MethodHookParam);
}

# Keep the Binder wire interface, descriptor and generated dispatch/proxy entry points.
-keep,allowoptimization interface dev.jev.wechatmood.core.ISettingsConnection { *; }
-keep,allowoptimization class dev.jev.wechatmood.core.ISettingsConnection$Stub { *; }
-keep,allowoptimization class dev.jev.wechatmood.core.ISettingsConnection$Stub$Proxy { *; }

# Android creates these by their manifest/component names (including host-side explicit Intents).
-keep,allowoptimization class dev.jev.wechatmood.MainActivity { public <init>(); }
-keep,allowoptimization class dev.jev.wechatmood.ui.ReportViewActivity { public <init>(); }
-keep,allowoptimization class dev.jev.wechatmood.ui.ReportListActivity { public <init>(); }
-keep,allowoptimization class dev.jev.wechatmood.report.ReportApplication { public <init>(); }
-keep,allowoptimization class dev.jev.wechatmood.core.SettingsProvider { public <init>(); }
-keep,allowoptimization class dev.jev.wechatmood.core.SettingsConnectionService { public <init>(); }
-keep,allowoptimization class dev.jev.wechatmood.memory.ContactRecoveryJob { public <init>(); }
-keep,allowoptimization class dev.jev.wechatmood.report.ReportJobService { public <init>(); }
-keep,allowoptimization class dev.jev.wechatmood.report.ReportCancelReceiver { public <init>(); }

# WorkManager stores the worker class name and creates it reflectively after process recreation.
-keep,allowoptimization class dev.jev.wechatmood.report.ReportWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}

# DexKit's own consumer rule: JNI entry points/token and their descriptor types, not its entire API.
-keepclasseswithmembers,includedescriptorclasses class org.luckypray.dexkit.** {
    native <methods>;
    long token;
}
