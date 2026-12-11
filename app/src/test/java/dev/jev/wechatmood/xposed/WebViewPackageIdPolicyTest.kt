package dev.jev.wechatmood.xposed

import org.junit.Assert.*
import org.junit.Test

class WebViewPackageIdPolicyTest {
    private val provider = "com.google.android.webview"
    private fun missing(name: String = provider) = RuntimeException("Package not found: $name")

    @Test fun pmResultsReturnOnlyTheRequestedProviderUid() {
        for (name in listOf(provider, "com.android.webview", "com.android.chrome", "com.google.android.webview.beta",
            "com.google.android.webview.dev", "com.google.android.webview.canary", "com.google.android.webview.debug",
            "com.chrome.beta", "com.chrome.dev", "com.chrome.canary")) {
            assertEquals(10123, WebViewPackageIdPolicy.providerUid(name, name, 10123))
            assertNull(WebViewPackageIdPolicy.providerUid(name, name, null))
            assertNull(WebViewPackageIdPolicy.providerUid(name, null, 10123))
            assertNull(WebViewPackageIdPolicy.providerUid(name, name, -1))
            assertNull(WebViewPackageIdPolicy.providerUid(name, "com.tencent.mm", 10123))
        }
    }

    @Test fun providerAllowlistRejectsHostX5AndPackageNameLookalikes() {
        for (name in listOf(null, "", "com.tencent.mm", "com.tencent.tbs", "com.tencent.smtt",
            "$provider.evil", "evil.$provider", "Com.google.android.webview", "$provider ")) {
            assertFalse(WebViewPackageIdPolicy.isProvider(name))
            assertNull(WebViewPackageIdPolicy.providerUid(name, name, 10123))
        }
    }

    @Test fun successfulOrUnrelatedLookupsDoNotQueryOrChangeAssets() {
        for (failure in listOf(null, IllegalStateException("different problem"), SecurityException("denied"),
            Exception("Package not found: $provider"), missing("com.android.webview"))) {
            assertNull(WebViewPackageIdPolicy.rescueResourceId(provider, provider, true, failure,
                { error("Must not inspect unrelated lookups") }, { error("Must not mutate unrelated lookups") }))
        }
    }

    @Test fun rescueRequiresReportCreationAndTheActualLoadedProvider() {
        for ((name, loaded, creating) in listOf(Triple(provider, provider, false), Triple(provider, null, true),
            Triple(provider, "com.android.webview", true), Triple("com.tencent.mm", "com.tencent.mm", true),
            Triple("com.tencent.tbs", "com.tencent.tbs", true))) {
            assertNull(WebViewPackageIdPolicy.rescueResourceId(name, loaded, creating, missing(name),
                { error("Must not query assets outside the provider/report scope") }, { error("Must not change assets") }))
        }
    }

    @Test fun existingAssignmentNeedsNoAssetMutation() {
        assertEquals(0x24, WebViewPackageIdPolicy.rescueResourceId(provider, provider, true, missing(),
            { mapOf(1 to "android", 0x24 to provider, 0x7f to "com.tencent.mm") }, { error("Already assigned") }))
    }

    @Test fun rescueReadsTheAssignmentAfterAddingAssetsRatherThanReturningUidOrAssetCookie() {
        val assigned = linkedMapOf(1 to "android", 0x7f to "com.tencent.mm")
        var additions = 0
        val uid = 10123
        val assetCookie = 11
        val result = WebViewPackageIdPolicy.rescueResourceId(provider, provider, true, missing(), { assigned }) {
            additions++
            assigned[0x24] = provider
        }
        assertEquals(1, additions)
        assertEquals(0x24, result)
        assertNotEquals(uid, result)
        assertNotEquals(assetCookie, result)
        assertEquals("com.tencent.mm", assigned[0x7f])
    }

    @Test fun absentOrInvalidAssignmentNeverReportsARescue() {
        for (assigned in listOf(emptyMap(), mapOf(0 to provider), mapOf(1 to provider), mapOf(-1 to provider),
            mapOf(10123 to provider), mapOf(0x100 to provider), mapOf(0x24 to "other"))) {
            var additions = 0
            assertNull(WebViewPackageIdPolicy.rescueResourceId(provider, provider, true, missing(), { assigned }) { additions++ })
            assertEquals(1, additions)
        }
    }

    @Test fun failedAssetLoadDoesNotBecomeAFabricatedPackageId() {
        val failure = IllegalStateException("APK is inaccessible")
        val thrown = assertThrows(IllegalStateException::class.java) {
            WebViewPackageIdPolicy.rescueResourceId(provider, provider, true, missing(), { emptyMap() }) { throw failure }
        }
        assertSame(failure, thrown)
    }

    @Test fun creationScopeRestoresStateAfterNestedCallsAndErrors() {
        val scope = ReportWebViewCreationScope()
        assertFalse(scope.active)
        assertEquals("created", scope.create {
            assertTrue(scope.active)
            assertThrows(IllegalStateException::class.java) { scope.create<Unit> { error("Constructor failed") } }
            assertTrue(scope.active)
            "created"
        })
        assertFalse(scope.active)
        assertThrows(IllegalStateException::class.java) { scope.create<Unit> { error("Settings failed") } }
        assertFalse(scope.active)
    }

    @Test fun otherThreadsNeverInheritTheReportCreationScope() {
        val scope = ReportWebViewCreationScope()
        var otherThreadActive = true
        scope.create {
            val thread = Thread { otherThreadActive = scope.active }
            thread.start()
            thread.join()
            assertTrue(scope.active)
        }
        assertFalse(otherThreadActive)
        assertFalse(scope.active)
    }
}
