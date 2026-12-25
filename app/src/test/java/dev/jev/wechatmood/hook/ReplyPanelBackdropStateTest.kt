package dev.jev.wechatmood.hook

import org.junit.Assert.*
import org.junit.Test

class ReplyPanelBackdropStateTest {
    @Test fun aSourceMustBeCapturedBeforeBlurCanStart() {
        val state = ReplyPanelBackdropState()
        state.style(12f)
        assertNull(state.begin())
        state.captured()
        assertEquals(12f, requireNotNull(state.begin()).sigmaPx, 0f)
    }

    @Test fun identicalStyleAndTintUpdatesReuseThePublishedFrame() {
        val state = ReplyPanelBackdropState()
        state.captured()
        state.style(12f)
        val request = requireNotNull(state.begin())
        assertTrue(state.complete(request, true))
        repeat(5) { state.style(12f); assertNull(state.begin()) }
    }

    @Test fun rapidSliderUpdatesCoalesceBehindOneWorkerAndDiscardTheOldRadius() {
        val state = ReplyPanelBackdropState()
        state.captured()
        val old = requireNotNull(state.begin())
        for (sigma in 1..40) {
            state.style(sigma.toFloat())
            assertNull(state.begin())
        }
        assertFalse(state.complete(old, true))
        val newest = requireNotNull(state.begin())
        assertEquals(40f, newest.sigmaPx, 0f)
        assertTrue(state.complete(newest, true))
        assertNull(state.begin())
    }

    @Test fun decorResizeInvalidatesThePendingCaptureWithoutClearingTheOldPublishedFrame() {
        val state = ReplyPanelBackdropState()
        state.captured()
        val old = requireNotNull(state.begin())
        state.captured()
        assertFalse(state.complete(old, true))
        val resized = requireNotNull(state.begin())
        assertTrue(resized.revision > old.revision)
        assertTrue(state.complete(resized, true))
    }

    @Test fun blurFailureDoesNotSpinAndCanRecoverOnANewCaptureOrStyle() {
        val state = ReplyPanelBackdropState()
        state.captured()
        assertFalse(state.complete(requireNotNull(state.begin()), false))
        assertNull(state.begin())
        state.captured()
        assertFalse(state.complete(requireNotNull(state.begin()), false))
        assertNull(state.begin())
        state.style(5f)
        assertTrue(state.complete(requireNotNull(state.begin()), true))
    }

    @Test fun detachingRejectsLateImagesAndNeverStartsMoreWork() {
        val state = ReplyPanelBackdropState()
        state.captured()
        val request = requireNotNull(state.begin())
        state.close()
        assertFalse(state.complete(request, true))
        state.captured()
        state.style(24f)
        assertNull(state.begin())
    }

    @Test fun aDuplicateCompletionCannotReleaseANewerWorkersTicket() {
        val state = ReplyPanelBackdropState()
        state.captured()
        val first = requireNotNull(state.begin())
        assertTrue(state.complete(first, true))
        state.style(12f)
        val second = requireNotNull(state.begin())
        assertFalse(state.complete(first, true))
        assertNull(state.begin())
        assertTrue(state.complete(second, true))
    }
}
