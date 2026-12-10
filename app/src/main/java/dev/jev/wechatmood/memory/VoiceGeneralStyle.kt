package dev.jev.wechatmood.memory

import android.content.Context
import android.os.Bundle

/**
 * 通用口吻：用户在宿主面板「通用 ▾」里手写的一段口吻说明。
 *
 * 存储位置是模块自己的 prefs（[MemoryStorage.FILE]）里的专用键 [KEY]，
 * 与联系人专属口吻（存在每个联系人文档的 `ownStyle`）分开：这份是全局的一份，
 * 只在联系人还没有专属口吻时由 [dev.jev.wechatmood.reply.ReplyProtocol] 兜底使用。
 *
 * 读写入口有三个：
 * - 模块进程内：[read] / [write]（设置页、整理流程可用）。
 * - 微信进程（宿主面板）：[dispatchGet] / [dispatchPut]，经 SettingsProvider 落到模块进程。
 */
object VoiceGeneralStyle {
    /** 模块 prefs 专用键。改名会让用户已写的通用口吻丢失，保持稳定。 */
    const val KEY = "voice_general_style"

    /** 编辑框与落盘的共同上限；口吻段落注入本身还会按 2000 字截断，这里留足余量。 */
    const val MAX_CHARS = 1200

    fun read(ctx: Context): String =
        MemoryStorage.prefs(ctx).getString(KEY, null).orEmpty().trim()

    /** 写入并返回实际落盘的内容；空白视为删除这条设置。 */
    @Synchronized fun write(ctx: Context, text: String?): String {
        val cleaned = text.orEmpty().trim().take(MAX_CHARS)
        val prefs = MemoryStorage.prefs(ctx)
        val saved = if (cleaned.isEmpty()) prefs.edit().remove(KEY).commit()
        else prefs.edit().putString(KEY, cleaned).commit()
        check(saved)
        return cleaned
    }

    /** 宿主面板读：除文本外还回传上限，编辑框据此设置长度过滤。 */
    fun dispatchGet(ctx: Context): Bundle = Bundle().apply {
        putString(KEY, read(ctx))
        putInt("max", MAX_CHARS)
    }

    /** 宿主面板写：[Bundle] 里的 [KEY] 为空串表示清除通用口吻。 */
    @Synchronized fun dispatchPut(ctx: Context, extras: Bundle?): Bundle {
        val saved = write(ctx, extras?.getString(KEY))
        return Bundle().apply {
            putString(KEY, saved)
            putBoolean("saved", true)
        }
    }
}
