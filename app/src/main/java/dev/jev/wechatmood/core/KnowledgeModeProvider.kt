package dev.jev.wechatmood.core

import android.content.Context
import android.os.Bundle
import dev.jev.wechatmood.reply.ChatKnowledgeMode
import dev.jev.wechatmood.reply.ReplyKnowledgeMode

/** Both values come from one snapshot of module prefs. Zero on the wire means follow global. */
object KnowledgeModeProvider {
    const val GET = "knowledge_mode_get"
    const val PUT = "knowledge_mode_put"
    const val GLOBAL_GET = "knowledge_mode_global_get"
    const val GLOBAL_PUT = "knowledge_mode_global_put"
    private const val FOLLOW = 0

    @Synchronized fun dispatch(context: Context, method: String, args: Bundle): Bundle {
        val talker = args.getString("talker").orEmpty()
        val prefs = context.getSharedPreferences(ModulePrefs.FILE_NAME, Context.MODE_PRIVATE)
        if (method == GLOBAL_GET || method == GLOBAL_PUT) {
            if (method == GLOBAL_PUT) {
                val mode = requireNotNull(ReplyKnowledgeMode.parse(args.getInt("mode", -1))) { "无效的知识库档位" }
                check(SettingsProvider.save(context) {
                    putInt(ReplyKnowledgeMode.KEY, mode.id)
                    // An explicit global choice also makes existing chat overrides follow it.
                    ReplyKnowledgeMode.overrideKeys(prefs.all.keys).forEach(::remove)
                }) { "知识库档位保存失败，请重试" }
            }
            return Bundle().apply { putInt("global", ReplyKnowledgeMode.global(prefs.all).id) }
        }
        if (method == PUT) {
            val key = ReplyKnowledgeMode.chatKey(talker)
            val id = args.getInt("mode", -1)
            val editor = prefs.edit()
            if (id == FOLLOW) editor.remove(key)
            else editor.putInt(key, requireNotNull(ReplyKnowledgeMode.parse(id)) { "无效的知识库档位" }.id)
            check(editor.commit()) { "知识库档位保存失败，请重试" }
        } else require(method == GET)
        val state = ChatKnowledgeMode.read(prefs.all, talker)
        return Bundle().apply {
            putInt("global", state.global.id)
            putInt("override", state.chatOverride?.id ?: FOLLOW)
        }
    }

    fun get(context: Context, talker: String): ChatKnowledgeMode = call(context, GET, talker, null)

    fun put(context: Context, talker: String, mode: ReplyKnowledgeMode?): ChatKnowledgeMode =
        call(context, PUT, talker, mode?.id ?: FOLLOW)

    fun getGlobal(context: Context): ReplyKnowledgeMode = global(context, GLOBAL_GET)
    fun putGlobal(context: Context, mode: ReplyKnowledgeMode): ReplyKnowledgeMode = global(context, GLOBAL_PUT, mode.id)

    private fun global(context: Context, method: String, id: Int? = null): ReplyKnowledgeMode {
        val args = Bundle().apply { if (id != null) putInt("mode", id) }
        val result = checkNotNull(SettingsTransport.call(context, method, null, args)) { "无法读取知识库档位，请重试" }
        return requireNotNull(ReplyKnowledgeMode.parse(result.getInt("global", -1)))
    }

    private fun call(context: Context, method: String, talker: String, id: Int?): ChatKnowledgeMode {
        val args = Bundle().apply {
            putString("talker", talker)
            if (id != null) putInt("mode", id)
        }
        val result = checkNotNull(SettingsTransport.call(context, method, null, args)) { "无法读取知识库档位，请重试" }
        val global = requireNotNull(ReplyKnowledgeMode.parse(result.getInt("global", -1)))
        val overrideId = result.getInt("override", -1)
        return ChatKnowledgeMode(global, if (overrideId == FOLLOW) null else requireNotNull(ReplyKnowledgeMode.parse(overrideId)))
    }
}
