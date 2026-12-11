package dev.jev.wechatmood.hook

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class ReplyDrawerTasksTest {
    @Test fun closingCancelsDrawerWorkWhileExplicitHostSaveCanComplete() = runBlocking {
        val parent = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val tasks = ReplyDrawerTasks(parent)
        val saveGate = CompletableDeferred<Unit>()
        var saved = false
        val save = parent.launch { saveGate.await(); saved = true }
        val generation = tasks.scope.launch { awaitCancellation() }
        val history = tasks.scope.launch { awaitCancellation() }
        try {
            tasks.close()
            assertTrue(generation.isCancelled)
            assertTrue(history.isCancelled)
            assertTrue(parent.isActive)
            saveGate.complete(Unit); save.join()
            assertTrue(saved)
        } finally { parent.cancel() }
    }

    @Test fun lateUncancellableResultCannotWriteAfterClosingOrIntoAReplacementDrawer() = runBlocking {
        val parent = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val tasks = ReplyDrawerTasks(parent)
        val result = CompletableDeferred<Unit>()
        var writes = 0
        val request = tasks.scope.launch {
            withContext(NonCancellable) {
                result.await()
                if (tasks.active { true }) writes++
            }
        }
        try {
            assertTrue(tasks.active { true })
            assertFalse(tasks.active { false })
            tasks.close(); tasks.close()
            result.complete(Unit); request.join()
            assertEquals(0, writes)
            assertFalse(tasks.active { true })
        } finally { parent.cancel() }
    }
}
