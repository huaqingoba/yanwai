package dev.jev.wechatmood.xposed

import java.util.concurrent.atomic.AtomicBoolean

/** Dispatch only; reflection and package queries must never run on the initialization thread. */
internal class DeferredWebViewHookInstaller(
    private val dispatch: (() -> Unit) -> Unit,
    private val log: (String) -> Unit,
    private val onFailure: (String, Throwable) -> Unit,
) {
    private val scheduled = AtomicBoolean()
    @Volatile var webViewHookReady = false
        private set

    fun install(installHook: () -> Unit, queryPackages: () -> Unit) {
        if (webViewHookReady || !scheduled.compareAndSet(false, true)) return
        try {
            // A worker may have completed between the first readiness read and this claim.
            if (webViewHookReady) {
                scheduled.set(false)
                return
            }
            logSafely("WEBVIEW_PACKAGE_ID_INSTALL stage=begin")
            logSafely("WEBVIEW_PACKAGE_ID_INSTALL stage=deferred")
            dispatch {
                try {
                    try {
                        installHook()
                        webViewHookReady = true
                    } catch (t: Throwable) {
                        failSafely("WEBVIEW_PACKAGE_ID_HOOK_UNAVAILABLE", t)
                    } finally {
                        logSafely("WEBVIEW_PACKAGE_ID_INSTALL stage=done ready=$webViewHookReady")
                    }
                    // Readiness describes the hook, independently of optional PM/IPM diagnostics.
                    try { queryPackages() }
                    catch (t: Throwable) { failSafely("WEBVIEW_PACKAGE_QUERY_UNAVAILABLE", t) }
                } finally {
                    scheduled.set(false)
                }
            }
        } catch (t: Throwable) {
            scheduled.set(false)
            failSafely("WEBVIEW_PACKAGE_ID_HOOK_UNAVAILABLE", t)
        }
    }

    private fun logSafely(message: String) {
        try { log(message) } catch (_: Throwable) { }
    }

    private fun failSafely(message: String, error: Throwable) {
        try { onFailure(message, error) } catch (_: Throwable) { }
    }
}
