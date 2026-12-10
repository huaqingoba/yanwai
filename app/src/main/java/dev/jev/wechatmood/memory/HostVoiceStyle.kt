package dev.jev.wechatmood.memory

import android.content.Context
import android.os.Bundle
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.core.SettingsTransport

/**
 * 宿主进程读取当前联系人的口吻说明（对话注入用）。
 *
 * 三层门：总开关没开 → 直接返回空串，不发跨进程调用；账号未确认 → 空串；
 * 该联系人还没整理出口吻 → 空串。返回值会原样进 `ReplyContext.personalStyle`，
 * 空串时 `ReplyProtocol.systemPrompt` 不追加任何字符。
 */
object HostVoiceStyle {
    fun read(ctx: Context, account: String?, talker: String?): String {
        if (!ModulePrefs.conversationLearning) return ""
        if (account.isNullOrBlank() || talker.isNullOrBlank()) return ""
        return runCatching {
            val data = SettingsTransport.call(ctx, "style_read", account, Bundle().apply { putString("talker", talker) })
            data?.getString("style").orEmpty().trim()
        }.onFailure { MoodLog.w("VOICE_STYLE_READ_FAILED " + it.javaClass.simpleName) }.getOrDefault("")
    }
}
