package dev.jev.wechatmood.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WeatherRefreshTest {
    @Test fun optionsAndDefaultAreStable() {
        assertEquals(listOf(5, 10, 15, 30, 60), WeatherRefresh.OPTIONS)
        assertEquals(15, WeatherRefresh.DEFAULT)
        assertTrue(WeatherRefresh.DEFAULT in WeatherRefresh.OPTIONS)
    }

    @Test fun invalidValuesFallBackToFifteenMinutes() {
        assertEquals(15, WeatherRefresh.normalize(0))
        assertEquals(15, WeatherRefresh.normalize(-1))
        assertEquals(15, WeatherRefresh.normalize(20))
        assertEquals(5, WeatherRefresh.normalize(5))
        assertEquals(60, WeatherRefresh.normalize(60))
    }
}
