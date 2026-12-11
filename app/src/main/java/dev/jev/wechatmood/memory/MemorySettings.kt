package dev.jev.wechatmood.memory

import android.content.Context
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.core.ApiCredentials
import dev.jev.wechatmood.reply.ReplySettings

/**
 * 2.33 的 `core.MyVoiceTasks.settings(ctx)` 在 2.7.7 里不存在（2.7.7 没有个人语音库）。
 * 2.7.7 的回复模型凭据统一落在 `ModulePrefs.FILE_NAME`，键名由 ReplySettings 提供，
 * 所以这里做同一个读取：地址 / Key / 模型 / 思考档位，不新增任何存储。
 */
internal object MemorySettings {
    fun model(ctx: Context): String = ctx.getSharedPreferences(ModulePrefs.FILE_NAME, Context.MODE_PRIVATE)
        .getString(ReplySettings.KEY_MODEL, "").orEmpty()

    fun settings(ctx: Context): ReplySettings {
        val prefs = ctx.getSharedPreferences(ModulePrefs.FILE_NAME, Context.MODE_PRIVATE)
        return ReplySettings.fromInput(
            prefs.getString(ReplySettings.KEY_ENDPOINT, "").orEmpty(),
            ApiCredentials.getString(prefs, ReplySettings.KEY_API_KEY, "").orEmpty(),
            prefs.getString(ReplySettings.KEY_MODEL, "").orEmpty(),
            ReplySettings.readEffort { key -> prefs.getString(key, null) },
        )
    }
}
