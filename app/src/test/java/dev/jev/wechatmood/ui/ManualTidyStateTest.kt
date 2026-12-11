package dev.jev.wechatmood.ui

import dev.jev.wechatmood.memory.LearningTrack
import dev.jev.wechatmood.memory.TidyPhase
import dev.jev.wechatmood.memory.TidyProgress
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class ManualTidyStateTest {
    private fun progress() = TidyProgress(UUID.randomUUID().toString(), totalBatches = 10, totalMessages = 87,
        completedBatches = 2, processedMessages = 20)

    @Test fun selectionChangesImmediatelyAndRejectsEarlierIdlePoll() {
        val state = ManualTidyState()
        val oldPoll = state.revision
        state.prepare()
        assertTrue(state.busy)
        assertFalse(state.canStart)
        assertFalse(state.canCancel)
        assertEquals("整理中…", state.buttonText)
        assertFalse(state.accept(null, oldPoll))
        state.prepared(progress())
        assertFalse(state.accept(null, oldPoll))
        assertEquals("整理中 3/10", state.buttonText)
        assertFalse(state.canStart)
        assertTrue(state.canCancel)
    }

    @Test fun reopenedPanelRestoresPersistedRunningProgress() {
        val row = JSONObject()
        val original = progress()
        original.save(row, LearningTrack.STYLE)
        val freshPanel = ManualTidyState()
        assertTrue(freshPanel.accept(TidyProgress.snapshot(JSONObject(row.toString()), LearningTrack.STYLE, true),
            freshPanel.revision))
        assertEquals(original, freshPanel.progress)
        assertEquals("整理中 3/10", freshPanel.buttonText)
        assertFalse(freshPanel.canStart)
        assertTrue(freshPanel.canCancel)
    }

    @Test fun allTerminalPhasesRestoreControlsAndRemoveCancelAction() {
        val state = ManualTidyState()
        for (phase in listOf(TidyPhase.SUCCEEDED, TidyPhase.FAILED, TidyPhase.CANCELLED)) {
            state.prepared(progress())
            assertTrue(state.busy)
            assertTrue(state.accept(requireNotNull(state.progress).copy(phase = phase), state.revision))
            assertFalse(state.busy)
            assertTrue(state.canStart)
            assertFalse(state.canCancel)
            assertEquals("整理 ▾", state.buttonText)
        }
    }

    @Test fun feedbackIsDeliveredOnceAcrossReopenAndAgainForRetryResult() {
        val running = progress()
        assertFalse(TidyFeedback.take(running))
        val failed = running.copy(phase = TidyPhase.FAILED, reason = "模型返回格式不完整")
        assertTrue(TidyFeedback.take(failed))
        assertFalse(TidyFeedback.take(TidyProgress.read(JSONObject(failed.json().toString()))))
        val retried = failed.copy(attempt = 2)
        assertTrue(TidyFeedback.take(retried))
        assertFalse(TidyFeedback.take(retried))
        assertTrue(TidyFeedback.take(retried.copy(phase = TidyPhase.SUCCEEDED)))
    }

    @Test fun dismissedConfirmationRestoresIdleAndDiscardsStalePreparationPoll() {
        val state = ManualTidyState()
        state.prepare()
        val oldPoll = state.revision
        state.prepared(null)
        assertFalse(state.busy)
        assertTrue(state.canStart)
        assertFalse(state.canCancel)
        assertFalse(state.accept(progress(), oldPoll))
    }
}
