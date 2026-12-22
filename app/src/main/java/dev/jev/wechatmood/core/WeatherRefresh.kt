package dev.jev.wechatmood.core

/** Shared cadence policy for the module and WeChat's settings snapshot. */
internal object WeatherRefresh {
    const val KEY = "weather_refresh_minutes"
    const val DEFAULT = 15
    val OPTIONS = listOf(5, 10, 15, 30, 60)

    fun normalize(value: Int): Int = if (value in OPTIONS) value else DEFAULT
}
