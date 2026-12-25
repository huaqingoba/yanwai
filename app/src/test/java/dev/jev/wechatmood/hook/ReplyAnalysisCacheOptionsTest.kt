package dev.jev.wechatmood.hook

import dev.jev.wechatmood.core.AnalysisCacheLimits
import org.junit.Assert.*
import org.junit.Test

class ReplyAnalysisCacheOptionsTest {
    @Test fun ageAndCountChoicesKeepTheirIntendedOrderAndAllSentinel() {
        assertEquals(listOf(1, 7, 30, 90, 0), ReplyAnalysisCacheOptions.days)
        assertEquals(listOf(500, 1000, 2000, 5000), ReplyAnalysisCacheOptions.keepCounts)
        assertEquals(listOf(100, 500, 1000, 5000), ReplyAnalysisCacheOptions.clearCounts)
        assertEquals(listOf(5000 to 32L, 10000 to 64L, 20000 to 128L, 50000 to 256L, 100000 to 512L, 200000 to 1024L),
            AnalysisCacheLimits.PRESETS.map { it.capacity to it.maxMb })
    }

    @Test fun customClearCountAcceptsBothInclusiveBoundariesAndSurroundingWhitespace() {
        for ((input, expected) in listOf("1" to 1, "100" to 100, "999999" to 999999,
            "1000000" to 1000000, "  5000  " to 5000)) {
            assertEquals(input, expected, ReplyAnalysisCacheOptions.clearCount(input))
        }
    }

    @Test fun customClearCountRejectsMissingMalformedOutOfRangeAndOverflowingValues() {
        for (input in listOf("", " ", "0", "-1", "1000001", "2147483647", "2147483648",
            "999999999999999999999", "1.0", "1,000", "1e3", "5 days", "1 000")) {
            assertNull(input, ReplyAnalysisCacheOptions.clearCount(input))
        }
    }
}
