package dev.jev.wechatmood.reply

import dev.jev.wechatmood.core.WeatherRefresh
import kotlin.math.roundToInt

internal data class ReplyWeatherStatus(
    val enabled: Boolean,
    val permitted: Boolean,
    val ambient: ReplyAmbient = ReplyAmbient(),
    val hadWeather: Boolean = ambient.weather != null,
    val refreshMinutes: Int = WeatherRefresh.DEFAULT,
) {
    val actionLabel get() = when {
        !enabled -> "开启"
        !permitted -> "去开启"
        else -> "刷新"
    }

    fun text(now: Long): String {
        if (!enabled) return "天气已关闭"
        if (!permitted) return "天气未开启，需要定位权限"
        val weather = ambient.fresh(now).weather ?: return if (hadWeather) "已过期，建议刷新" else "正在获取位置…"
        val minutes = (now - weather.time) / 60_000
        val age = if (minutes == 0L) "刚刚" else "$minutes 分钟前"
        val city = ambient.city.removeSuffix("市").ifBlank { "附近" }
        val conditions = listOfNotNull(weather.condition, "${weather.temperatureC.roundToInt()}°C").joinToString(" ")
        val icon = when (weather.code) {
            0, 1 -> "☀"
            2, 3 -> "☁"
            45, 48 -> "🌫"
            51, 53, 55, 56, 57, 61, 63, 65, 66, 67, 80, 81, 82 -> "☂"
            71, 73, 75, 77, 85, 86 -> "❄"
            95, 96, 99 -> "⚡"
            else -> "🌡"
        }
        return "$icon $city · $conditions · $age"
    }

    fun nextUpdateDelay(now: Long): Long? {
        if (!enabled || !permitted) return null
        val weather = ambient.fresh(now).weather ?: return null
        val untilNextMinute = 60_000 - (now - weather.time) % 60_000
        val untilExpiry = ReplyAmbient.MAX_AGE - (now - minOf(ambient.locatedAt, weather.time))
        return minOf(untilNextMinute, untilExpiry)
    }
}
