package dev.jev.wechatmood.ui

import dev.jev.wechatmood.ui.UsageRefreshState.Field
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class UsageRefreshStateTest {
    @Test fun refreshedMetadataCannotChangeTheOriginalAmountBehindADraft() {
        val refresh = UsageRefreshState()
        refresh.filled(Field.INPUT, 3.0)
        refresh.filled(Field.OUTPUT, 5.0)
        refresh.edit(Field.INPUT)
        refresh.begin()
        refresh.filled(Field.INPUT, 7.0)
        refresh.filled(Field.OUTPUT, 9.0)
        assertEquals(3.0, refresh.original(Field.INPUT))
        assertEquals(9.0, refresh.original(Field.OUTPUT))
        refresh.saved(Field.INPUT)
        refresh.filled(Field.INPUT, 7.0)
        assertEquals(7.0, refresh.original(Field.INPUT))
    }

    @Test fun olderRefreshCannotRenderAfterNewRefreshStartsOrSaves() {
        val refresh = UsageRefreshState()
        val first = refresh.begin()
        val second = refresh.begin()
        var rendered = ""
        fun complete(ticket: Long, value: String) { if (refresh.isCurrent(ticket)) rendered = value }
        complete(second, "new form")
        complete(first, "old form")
        assertEquals("new form", rendered)
        refresh.saved(Field.INPUT)
        val afterSave = refresh.begin()
        complete(second, "before save")
        complete(afterSave, "saved form")
        assertEquals("saved form", rendered)
    }

    @Test fun editsDuringFirstLoadOrRefreshRemainUntilThatFormIsSaved() {
        val refresh = UsageRefreshState()
        val ticket = refresh.begin()
        refresh.edit(Field.INPUT)
        refresh.edit(Field.DAILY)
        assertTrue(refresh.isCurrent(ticket))
        assertFalse(refresh.mayFill(Field.INPUT))
        assertFalse(refresh.mayFill(Field.DAILY))
        assertTrue(refresh.mayFill(Field.OUTPUT))
        refresh.begin()
        assertFalse(refresh.mayFill(Field.INPUT))
        refresh.saved(Field.INPUT, Field.OUTPUT)
        assertTrue(refresh.mayFill(Field.INPUT))
        assertFalse(refresh.mayFill(Field.DAILY))
        refresh.edit(Field.MODEL)
        assertFalse(refresh.mayFill(Field.MODEL)) // A deliberately cleared model is a draft too.
    }

    @Test fun pageUsesSingleSummaryAndChecksOwnershipBeforeFormRendering() {
        val source = File("src/main/java/dev/jev/wechatmood/ui/UsageStatsUi.kt").readText()
        assertEquals(1, "TokenUsageMonitor.pageSummary(".toRegex(RegexOption.LITERAL).findAll(source).count())
        assertFalse(source.contains("TokenUsageMonitor.snapshot("))
        assertFalse(source.contains("BudgetNotifier.checkAsync("))
        val load = source.substringAfter("private fun load()").substringBefore("private fun render(")
        assertTrue(load.indexOf("if (!refresh.isCurrent(ticket))") < load.indexOf("render(frame)"))
        assertTrue(source.contains("if (!bindingForms) refresh.edit(field)"))
        assertTrue(source.contains("refresh.mayFill(id)"))
    }
}
