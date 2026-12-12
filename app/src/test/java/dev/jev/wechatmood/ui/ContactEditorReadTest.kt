package dev.jev.wechatmood.ui

import dev.jev.wechatmood.core.SettingsConnectionUnavailableException
import dev.jev.wechatmood.memory.LearningTrack
import dev.jev.wechatmood.memory.MemoryBook
import dev.jev.wechatmood.memory.MemoryFact
import dev.jev.wechatmood.memory.UnconfirmedProfileFact
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

class ContactEditorReadTest {
    private val fact = MemoryFact("饮食", "不吃辣", "不吃辣", "对方", 1, 100)
    private val success = ContactReadReply(true, "[${fact.json()}]")

    // A real launch under a SupervisorJob, on a private UI thread with its own last-resort handler.
    private class Drawer : Closeable {
        val uncaught = CopyOnWriteArrayList<Throwable>()
        private val ui = Executors.newSingleThreadExecutor { task ->
            Thread(task, "test-profile-drawer").apply {
                uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, error -> uncaught.add(error) }
            }
        }.asCoroutineDispatcher()
        private val scope = CoroutineScope(SupervisorJob() + ui)
        @Volatile var current = true
        val shown = CopyOnWriteArrayList<ContactRead>()

        fun click(transport: suspend () -> ContactReadReply?) = run {
            scope.readContactEditor(LearningTrack.PROFILE, transport, { current }, { shown.add(it) })
        }

        override fun close() {
            scope.cancel()
            ui.close()
            assertEquals("uncaught exceptions: $uncaught", 0, uncaught.size)
        }
    }

    @Test fun connectionFailureCanRetry() = runBlocking {
        Drawer().use { drawer ->
            val failed = drawer.click {
                withContext(Dispatchers.IO) { throw SettingsConnectionUnavailableException(IOException("offline")) }
            }
            failed.join()
            assertFalse(failed.isCancelled)
            assertEquals(listOf(ContactRead.Problem.CONNECTION), drawer.shown.toList())
            drawer.click { success }.join()
            assertEquals(ContactRead.Profile(listOf(fact)), drawer.shown.last())
        }
    }

    @Test fun malformedFactsCanRetry() = runBlocking {
        Drawer().use { drawer ->
            for (raw in listOf("[{", "[{}]", "[]trailing", null)) {
                val failed = drawer.click { ContactReadReply(true, raw) }
                failed.join()
                assertFalse(failed.isCancelled)
                assertEquals(ContactRead.Problem.FORMAT, drawer.shown.last())
            }
            drawer.click { success }.join()
            assertEquals(ContactRead.Profile(listOf(fact)), drawer.shown.last())
        }
    }

    @Test fun corruptStoredFactDoesNotBecomeEmptyProfile() = runBlocking {
        Drawer().use { drawer ->
            drawer.click {
                val book = MemoryBook.read("""{"facts":[null],"retired":{},"seen":[]}""")
                ContactReadReply(true, org.json.JSONArray(book.facts.values.map { it.json() }).toString())
            }.join()
            assertEquals(listOf(ContactRead.Problem.FORMAT), drawer.shown.toList())
        }
    }

    @Test fun closedDrawerIgnoresLateRead() = runBlocking {
        for (reply in listOf(success, ContactReadReply(true, "["), null)) {
            Drawer().use { drawer ->
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val job = drawer.click {
                    entered.complete(Unit)
                    release.await()
                    reply
                }
                entered.await()
                drawer.current = false
                release.complete(Unit)
                job.join()
                assertFalse(job.isCancelled)
                assertTrue(drawer.shown.isEmpty())
            }
        }
    }

    @Test fun emptyDisabledAndDisconnectedAreDistinct() = runBlocking {
        Drawer().use { drawer ->
            drawer.click { ContactReadReply(true, "[]") }.join()
            drawer.click { ContactReadReply(false, null) }.join()
            drawer.click { null }.join()
            assertEquals(listOf(ContactRead.Profile(emptyList()), ContactRead.Problem.DISABLED,
                ContactRead.Problem.CONNECTION), drawer.shown.toList())
        }
    }

    @Test fun refreshShowsSkippedCandidatesSeparatelyFromVerifiedFacts() = runBlocking {
        val candidate = UnconfirmedProfileFact("key", "居住地", "现居杭州", setOf(300))
        Drawer().use { drawer ->
            drawer.click { success.copy(unconfirmed = "[${candidate.json()}]") }.join()
            assertEquals(ContactRead.Profile(listOf(fact), listOf(candidate)), drawer.shown.single())
        }
    }

    @Test fun cancellationPropagatesWithoutOpeningEditor() = runBlocking {
        Drawer().use { drawer ->
            val job = drawer.click { throw CancellationException("drawer cancelled") }
            job.join()
            assertTrue(job.isCancelled)
            assertTrue(drawer.shown.isEmpty())
        }
    }

    @Test fun embeddedEditorNoLongerNeedsAViewButtonAndReadFailuresHaveTheirOwnRetry() {
        val editor = File("src/main/java/dev/jev/wechatmood/ui/ContactEditorUi.kt").readText()
        val show = editor.substringAfter("fun show(").substringBefore("fun dismiss()")
        assertFalse(show.contains("button: TextView") || show.contains("button?.") || show.contains("\"查看\""))
        assertTrue(show.contains("if (embedded != null && dialog?.hasChanges() == true) return"))
        assertTrue(show.contains("if (embedded != null && dialog == null)"))
        assertTrue(show.contains("val retry = theme.action(\"重试\")"))
        val retry = show.substringAfter("retry.setOnClickListener {").substringBefore("embedded.addView(retry)")
        assertTrue(retry.contains("retry.isEnabled = false"))
        assertTrue(retry.contains("show(track, title, embedded)"))
        assertTrue(show.contains("problem(message, canRetry = true)"))
        assertFalse(show.contains("请点「"))
    }
}
