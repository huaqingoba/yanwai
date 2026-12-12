package dev.jev.wechatmood.xposed

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class DeferredWebViewHookInstallerTest {
    @Test fun installReturnsBeforeAnyReflectionOrPackageQueryAndPublishesReadinessAfterRegistration() {
        val queued = mutableListOf<() -> Unit>()
        val events = mutableListOf<String>()
        val installer = DeferredWebViewHookInstaller({ queued += it }, { events += it }, { _, _ -> fail() })
        installer.install({ events += "hook" }, { events += "query" })
        assertFalse(installer.webViewHookReady)
        assertEquals(1, queued.size)
        assertFalse(events.contains("hook") || events.contains("query"))
        queued.single().invoke()
        assertTrue(installer.webViewHookReady)
        assertEquals(listOf("WEBVIEW_PACKAGE_ID_INSTALL stage=begin", "WEBVIEW_PACKAGE_ID_INSTALL stage=deferred",
            "hook", "WEBVIEW_PACKAGE_ID_INSTALL stage=done ready=true", "query"), events)
    }

    @Test fun stuckWorkerDoesNotBlockTheCallerOrAnotherInstallAttempt() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val returned = CountDownLatch(1)
        val dispatches = AtomicInteger()
        val failure = AtomicReference<Throwable?>()
        var worker: Thread? = null
        val installer = DeferredWebViewHookInstaller({ task ->
            dispatches.incrementAndGet()
            worker = Thread { task() }.apply { isDaemon = true; start() }
        }, {}, { _, error -> failure.set(error) })
        val caller = Thread {
            installer.install({ started.countDown(); release.await() }, {})
            installer.install({ error("Duplicate hook") }, {})
            returned.countDown()
        }.apply { isDaemon = true }
        try {
            caller.start()
            assertTrue("Background install did not begin", started.await(5, TimeUnit.SECONDS))
            assertTrue("Install caller waited for the hook worker", returned.await(5, TimeUnit.SECONDS))
            assertFalse(installer.webViewHookReady)
            assertEquals(1, dispatches.get())
        } finally {
            release.countDown()
            caller.join(5000)
            worker?.join(5000)
        }
        assertFalse(caller.isAlive)
        assertFalse(worker?.isAlive == true)
        assertNull(failure.get())
        assertTrue(installer.webViewHookReady)
    }

    @Test fun allHookThrowablesLeaveReadinessFalseAndStillRunDiagnostics() {
        for (failure in listOf(IllegalArgumentException("bad signature"), LinkageError("class linking"))) {
            val queued = mutableListOf<() -> Unit>()
            val errors = mutableListOf<Pair<String, Throwable>>()
            var diagnosed = false
            val installer = DeferredWebViewHookInstaller({ queued += it }, {}, { message, error -> errors += message to error })
            installer.install({ throw failure }, { diagnosed = true })
            queued.single().invoke()
            assertFalse(installer.webViewHookReady)
            assertTrue(diagnosed)
            assertEquals(listOf("WEBVIEW_PACKAGE_ID_HOOK_UNAVAILABLE" to failure), errors)
        }
    }

    @Test fun packageQueryCanHangThenFailWithoutUndoingHookReadiness() {
        val queued = mutableListOf<() -> Unit>()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val failure = LinkageError("package query failed")
        val errors = mutableListOf<Pair<String, Throwable>>()
        val installer = DeferredWebViewHookInstaller({ queued += it }, {}, { message, error -> errors += message to error })
        installer.install({}, { started.countDown(); release.await(); throw failure })
        val worker = Thread { queued.single().invoke() }.apply { isDaemon = true }
        try {
            worker.start()
            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertTrue("PM/IPM diagnostics must not delay readiness", installer.webViewHookReady)
        } finally {
            release.countDown()
            worker.join(5000)
        }
        assertFalse(worker.isAlive)
        assertTrue(installer.webViewHookReady)
        assertEquals(listOf("WEBVIEW_PACKAGE_QUERY_UNAVAILABLE" to failure), errors)
    }

    @Test fun dispatchErrorsAndBrokenLoggingNeverEscapeAndDispatchCanBeRetried() {
        var reject = true
        val queued = mutableListOf<() -> Unit>()
        val installer = DeferredWebViewHookInstaller({
            if (reject) throw OutOfMemoryError("cannot start worker")
            queued += it
        }, { throw AssertionError("diagnostic sink failed") }, { _, _ -> throw LinkageError("error sink failed") })
        installer.install({ fail() }, { fail() })
        assertFalse(installer.webViewHookReady)
        reject = false
        installer.install({}, {})
        queued.single().invoke()
        assertTrue(installer.webViewHookReady)
    }

    @Test fun concurrentOrRepeatedInstallsRegisterOnceAndARealFailureAllowsRetry() {
        val queued = mutableListOf<() -> Unit>()
        var registrations = 0
        var queries = 0
        var failHook = true
        val installer = DeferredWebViewHookInstaller({ queued += it }, {}, { _, _ -> })
        fun install() = installer.install({
            registrations++
            if (failHook) error("temporarily unavailable")
        }, { queries++ })
        repeat(10) { install() }
        assertEquals(1, queued.size)
        queued.removeAt(0).invoke()
        assertFalse(installer.webViewHookReady)
        failHook = false
        install()
        queued.removeAt(0).invoke()
        repeat(10) { install() }
        assertTrue(installer.webViewHookReady)
        assertTrue(queued.isEmpty())
        assertEquals(2, registrations)
        assertEquals(2, queries)
    }

    @Test fun androidEntryOnlyDispatchesAndWorkerOwnsClassLookupAndQueries() {
        val source = File("src/main/java/dev/jev/wechatmood/xposed/WebViewPackageIdHook.kt").readText()
        val install = source.substringAfter("fun install(context: Context) {").substringBefore("private fun installHook()")
        assertTrue(install.contains("installer.install(::installHook)"))
        assertTrue(install.contains("catch (t: Throwable)"))
        assertFalse(install.contains("findClass") || install.contains("getPackageInfo"))
        assertFalse(install.contains("@Synchronized") || install.contains("join(") || install.contains("sleep("))
        assertTrue(source.contains("Thread({ work() }, \"yanwai-webview-hook\")"))
        assertTrue(source.substringAfter("private fun installHook()").contains("findClass(\"android.webkit.WebViewDelegate\""))
    }
}
