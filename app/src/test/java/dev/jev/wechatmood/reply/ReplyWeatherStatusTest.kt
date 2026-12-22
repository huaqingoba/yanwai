package dev.jev.wechatmood.reply

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReplyWeatherStatusTest {
    private val now = 10_000_000L
    private val sample = NearbyWeather(now - 12 * 60_000L, 18.2, 0)
    private val hangzhou = ReplyAmbient("杭州市", now, sample)

    @Test fun refreshMinutesDefaultsAndNormalizes() {
        assertEquals(15, ReplyWeatherStatus(true, true).refreshMinutes)
        assertEquals(5, ReplyWeatherStatus(true, true, refreshMinutes = 5).refreshMinutes)
    }

    @Test fun switchAndPermissionTakePrecedenceOverCachedWeather() {
        val off = ReplyWeatherStatus(false, false, hangzhou)
        assertEquals("天气已关闭", off.text(now))
        assertEquals("开启", off.actionLabel)
        assertNull(off.nextUpdateDelay(now))
        val denied = off.copy(enabled = true)
        assertEquals("天气未开启，需要定位权限", denied.text(now))
        assertEquals("去开启", denied.actionLabel)
        assertNull(denied.nextUpdateDelay(now))
    }

    @Test fun emptyAndFilteredExpiredSnapshotsHaveDifferentMessages() {
        val empty = ReplyWeatherStatus(true, true, ReplyAmbient("杭州市", now))
        assertEquals("正在获取位置…", empty.text(now))
        assertEquals("刷新", empty.actionLabel)
        val expired = empty.copy(hadWeather = true)
        assertEquals("已过期，建议刷新", expired.text(now))
        assertEquals("刷新", expired.actionLabel)
        assertNull(expired.nextUpdateDelay(now))
    }

    @Test fun currentWeatherUsesTheObservationTimeAndTicksAtTheNextMinute() {
        val state = ReplyWeatherStatus(true, true, hangzhou)
        assertEquals("☀ 杭州 · 晴 18°C · 12 分钟前", state.text(now))
        assertEquals("刷新", state.actionLabel)
        assertEquals(1L, state.nextUpdateDelay(now + 59_999L))
        assertEquals("☀ 杭州 · 晴 18°C · 13 分钟前", state.text(now + 60_000L))
        val justNow = state.copy(ambient = ReplyAmbient("", now, NearbyWeather(now, -1.6, 71)))
        assertEquals("❄ 附近 · 小雪 -2°C · 刚刚", justNow.text(now))
    }

    @Test fun eitherLocationOrWeatherExpiringWhileOpenUpdatesAtTheExactBoundary() {
        val boundary = now - ReplyAmbient.MAX_AGE
        for (ambient in listOf(hangzhou.copy(locatedAt = boundary + 1),
            hangzhou.copy(weather = sample.copy(time = boundary + 1)))) {
            val state = ReplyWeatherStatus(true, true, ambient)
            assertEquals(1L, state.nextUpdateDelay(now))
            assertEquals("已过期，建议刷新", state.text(now + 1))
            assertNull(state.nextUpdateDelay(now + 1))
        }
    }
}
