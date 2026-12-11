package dev.jev.wechatmood.xposed

/** Package identifiers in resource IDs are one byte. They are unrelated to Linux app UIDs. */
internal object WebViewPackageIdPolicy {
    private val providers = setOf(
        "com.google.android.webview", "com.google.android.webview.beta", "com.google.android.webview.dev",
        "com.google.android.webview.canary", "com.google.android.webview.debug", "com.android.webview",
        "com.android.chrome", "com.chrome.beta", "com.chrome.dev", "com.chrome.canary",
    )

    fun isProvider(packageName: String?) = packageName in providers

    /** Validate PM/IPM diagnostic results without ever using a UID as a resource package ID. */
    fun providerUid(packageName: String?, resultPackageName: String?, uid: Int?): Int? =
        uid?.takeIf { isProvider(packageName) && resultPackageName == packageName && it >= 0 }

    fun rescueResourceId(packageName: String?, loadedProvider: String?, reportCreation: Boolean, failure: Throwable?,
        assignedPackages: () -> Map<Int, String>, addProviderAssets: () -> Unit): Int? {
        if (!reportCreation || !isProvider(packageName) || packageName != loadedProvider ||
            failure !is RuntimeException || failure.message != "Package not found: $packageName") return null
        fun assignedId() = assignedPackages().entries.firstOrNull {
            it.value == packageName && it.key in 2..0xff // 0 is invalid; 1 belongs to android.
        }?.key
        assignedId()?.let { return it }
        addProviderAssets()
        return assignedId()
    }
}

/** Only our synchronous constructor/settings calls may repair assets; X5 calls remain outside this scope. */
internal class ReportWebViewCreationScope {
    private val depth = ThreadLocal<Int>()
    val active get() = (depth.get() ?: 0) > 0

    fun <T> create(block: () -> T): T {
        val previous = depth.get() ?: 0
        depth.set(previous + 1)
        try { return block() }
        finally { if (previous == 0) depth.remove() else depth.set(previous) }
    }
}
