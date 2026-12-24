package dev.jev.wechatmood.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AnalysisCacheSettingsUiTest {
    @Test fun customClearCountAcceptsPositiveIntegersIncludingBothBoundaries() {
        for (count in listOf(1, 100, 500, 1000, 5000, 1_000_000)) {
            assertEquals(count, analysisCacheClearCount(count.toString()))
        }
        assertEquals(100, analysisCacheClearCount(" 100 "))
    }

    @Test fun customClearCountRejectsZeroNegativeTooLargeAndOverflowingValues() {
        for (value in listOf("0", "-1", "1000001", Int.MAX_VALUE.toString(), "999999999999999999999")) {
            assertNull(value, analysisCacheClearCount(value))
        }
    }

    @Test fun customClearCountRejectsEmptyFractionalAndNonnumericInput() {
        for (value in listOf("", " \t\n", "1.5", "1e3", "1,000", "abc", "100 条", "1 00")) {
            assertNull(value, analysisCacheClearCount(value))
        }
    }
}
