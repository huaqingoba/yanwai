package dev.jev.wechatmood.usage

import org.junit.Assert.*
import org.junit.Test

class BudgetRefreshStateTest {
    @Test fun burstChecksUseOneWorkerAndOldResultsCannotPublish() {
        val state = BudgetRefreshState()
        assertTrue(state.request())
        val old = state.ticket()
        repeat(40) { assertFalse(state.request()) }
        var published = ""
        assertFalse(state.publish(old) { published = "old" })
        assertFalse(state.finish(old))
        val latest = state.ticket()
        assertTrue(state.publish(latest) { published = "latest" })
        assertTrue(state.finish(latest))
        assertEquals("latest", published)
        assertTrue(state.request())
    }

    @Test fun pageSummaryRevokesOlderBackgroundBudgetResult() {
        val state = BudgetRefreshState()
        state.request()
        val old = state.ticket()
        var published = ""
        state.accept { published = "page" }
        assertFalse(state.publish(old) { published = "old" })
        assertEquals("page", published)
    }
}
