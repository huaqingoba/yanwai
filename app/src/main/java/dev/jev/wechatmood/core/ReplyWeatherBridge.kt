package dev.jev.wechatmood.core

import android.content.Context
import android.os.Bundle
import dev.jev.wechatmood.reply.ReplyAmbient
import dev.jev.wechatmood.reply.ReplyWeatherStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

internal object ReplyWeatherBridge {
    const val STATUS = "reply_weather_status"
    const val REFRESH = "reply_weather_refresh"

    suspend fun request(ctx: Context, refresh: Boolean, enable: Boolean): Pair<ReplyWeatherStatus, Boolean> =
        withContext(Dispatchers.IO) {
            val result = checkNotNull(SettingsTransport.call(ctx, if (refresh) REFRESH else STATUS,
                if (enable) ModulePrefs.KEY_WEATHER_ENABLED else null, null))
            val status = ReplyWeatherStatus(result.getBoolean(ModulePrefs.KEY_WEATHER_ENABLED),
                result.getBoolean("permitted"), ReplyEnvironment.fromBundle(result), result.getBoolean("had_weather"))
            status to result.getBoolean("refresh_failed")
        }

    /** Runs on a module Binder worker after the settings service has verified the caller. */
    fun dispatch(ctx: Context, method: String, arg: String?): Bundle {
        val refresh = method == REFRESH
        if (refresh && arg == ModulePrefs.KEY_WEATHER_ENABLED && !ModulePrefs.localWeatherEnabled(ctx)) {
            check(SettingsProvider.save(ctx) { putBoolean(ModulePrefs.KEY_WEATHER_ENABLED, true) })
        }
        val attempted = refresh && ModulePrefs.localWeatherEnabled(ctx)
        val refreshed = attempted && try {
            runBlocking { ReplyEnvironment.refresh(ctx, requireWeather = true) }
        } catch (error: Exception) {
            MoodLog.w("REPLY_WEATHER_REFRESH_FAILED ${error.javaClass.simpleName}")
            false
        }

        // The switch or permission may have changed during the location/network request.
        val enabled = ModulePrefs.localWeatherEnabled(ctx)
        val granted = ReplyEnvironment.permitted(ctx)
        val cached = if (enabled && granted) ReplyEnvironment.cachedSnapshot(ctx) else ReplyAmbient()
        val now = System.currentTimeMillis()
        val fresh = cached.fresh(now)
        return ReplyEnvironment.asBundle(fresh).apply {
            putBoolean(ModulePrefs.KEY_WEATHER_ENABLED, enabled)
            putBoolean("permitted", granted)
            // The drawer can distinguish an expired observation without receiving obsolete location data.
            putBoolean("had_weather", cached.locatedAt in 1..now && (cached.weather?.time ?: 0) in 1..now)
            putBoolean("refresh_failed", attempted && enabled && granted && (!refreshed || fresh.weather == null))
        }
    }
}
