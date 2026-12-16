package dev.jev.wechatmood.xposed

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class HookInitializationStepsTest {
    private val steps = listOf("MoodLog.init", "ENVIRONMENT", "ModulePrefs.init", "MODULE_LOADED",
        "ModulePrefs.report", "ReplyDatabaseHistory.install", "MessageSniffer.install", "WebViewPackageIdHook.install")
    private val critical = setOf("ModulePrefs.init", "MessageSniffer.install")

    @Test fun everyFailedInstallationStillRunsAllLaterStepsIncludingForErrors() {
        for (failedStep in steps) for (failure in listOf(IllegalStateException("failed"), LinkageError("failed"))) {
            val failures = mutableListOf<Pair<String, Throwable>>()
            val initialization = HookInitializationSteps { name, error -> failures += name to error }
            val attempted = mutableListOf<String>()
            val ready = steps.associateWith { name -> initialization.run(name) {
                attempted += name
                if (name == failedStep) throw failure
            } }
            assertEquals(steps, attempted)
            assertEquals(listOf(failedStep to failure), failures)
            assertEquals(steps.associateWith { it != failedStep }, ready)
            assertEquals(failedStep !in critical, critical.all { ready[it] == true })
        }
    }

    @Test fun brokenFailureLoggingCannotStopTheFollowingInstallation() {
        val initialization = HookInitializationSteps { _, _ -> throw AssertionError("logging failed") }
        assertFalse(initialization.run("first") { throw LinkageError("hook failed") })
        var reached = false
        assertTrue(initialization.run("next") { reached = true })
        assertTrue(reached)
    }

    @Test fun retriesOnlyRepeatFailedStepsAndDoNotDuplicateSuccessfulHooks() {
        val initialization = HookInitializationSteps { _, _ -> }
        val attempts = mutableMapOf<String, Int>()
        fun attempt(fail: Boolean) = steps.map { name -> initialization.run(name) {
            attempts[name] = attempts.getOrDefault(name, 0) + 1
            if (fail && name == "ModulePrefs.init") error("settings unavailable")
        } }
        assertFalse(attempt(true).all { it })
        assertTrue(attempt(false).all { it })
        assertEquals(steps.associateWith { if (it == "ModulePrefs.init") 2 else 1 }, attempts)
    }

    @Test fun actualInitializerDefersWebViewUntilAfterMessageSnifferAndOnlyRequiresCoreSteps() {
        val source = File("src/main/java/dev/jev/wechatmood/xposed/HookEntry.kt").readText()
        val initializer = source.substringAfter("@Synchronized private fun initialize(")
        var previous = -1
        for (step in steps) {
            val index = initializer.indexOf("initialization.run(\"$step\")")
            assertTrue("Missing or reordered isolated step: $step", index > previous)
            previous = index
        }
        val sniffer = initializer.indexOf("MessageSniffer.install(context)")
        val webView = initializer.indexOf("WebViewPackageIdHook.install(context)")
        val installed = initializer.indexOf("installed = prefsReady && snifferReady")
        assertTrue(sniffer >= 0 && sniffer < webView && webView < installed)
        assertTrue(initializer.contains("val prefsReady = initialization.run(\"ModulePrefs.init\")"))
        assertTrue(initializer.contains("val snifferReady = initialization.run(\"MessageSniffer.install\")"))
        assertFalse(initializer.contains("installed = true"))
    }

    @Test fun messageSnifferOnlyMarksInstalledAfterStartingItsWorker() {
        val source = File("src/main/java/dev/jev/wechatmood/hook/MessageSniffer.kt").readText()
        val install = source.substringAfter("fun install(context: Context) {").substringBefore("private val fieldCache")
        val worker = install.indexOf("Thread({")
        val started = install.indexOf(").start()", worker)
        val installed = install.indexOf("installed = true")
        assertTrue("Failed context access or thread startup must remain retryable",
            worker >= 0 && started > worker && started < installed)
    }
}
