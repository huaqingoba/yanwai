package dev.jev.wechatmood.reply

import android.content.Context
import dev.jev.wechatmood.BuildConfig
import dev.jev.wechatmood.core.KnowledgeModeProvider
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.voice.VoiceState

/** Original MIT sources are bundled, pinned and read locally, never fetched at chat time. */
class ReplyKnowledge internal constructor(readText: (String) -> String) {
    private class Group(paths: List<String>, readText: (String) -> String) {
        private val full by lazy {
            paths.joinToString("\n\n") { path -> "## 来源：$path\n${readText(path)}" }
        }

        fun load(): String = full

        fun loadFor(sample: String): String {
            val original = load()
            return try {
                ReplyKnowledgeSelector.select(original, sample).ifBlank { original }
            } catch (e: RuntimeException) {
                MoodLog.w("REPLY_KNOWLEDGE_SELECT_FAILED ${e.javaClass.simpleName}")
                original
            }
        }
    }

    private val goutou = Group(ReplyKnowledgeCatalog.goutou, readText)
    private val guanxi = Group(ReplyKnowledgeCatalog.guanxi, readText)

    internal fun forMode(mode: ReplyKnowledgeMode, sample: String): String {
        val persona = if (mode.trimGoutou) goutou.loadFor(sample) else goutou.load()
        val relationship = if (mode.trimGuanxi) guanxi.loadFor(sample) else guanxi.load()
        fun sent(text: String, full: String) = if (text == full) "全量" else "裁剪"
        MoodLog.i("REPLY_KNOWLEDGE 档位=${mode.label} 狗头军师=${sent(persona, goutou.load())} 关系攻略师=${sent(relationship, guanxi.load())}")
        return "$persona\n\n$relationship"
    }

    companion object {
        const val SOURCE_URL = "https://github.com/shengjidaguai-china/goutoujunshi"
        const val REVISION = "6db7354a4002dc7c448a9c87ffdad8132570c9d3"
        private var cached: ReplyKnowledge? = null

        @Synchronized private fun bundled(context: Context): ReplyKnowledge {
            cached?.let { return it }
            val module = if (context.packageName == BuildConfig.APPLICATION_ID) context else
                context.createPackageContext(BuildConfig.APPLICATION_ID, Context.CONTEXT_IGNORE_SECURITY)
            val assets = module.assets
            return ReplyKnowledge { path ->
                assets.open(path).bufferedReader(Charsets.UTF_8).use { it.readText() }
            }.also { cached = it }
        }

        /** App model checks use the global mode. Host requests resolve the captured chat on each send. */
        fun forChat(context: Context, chat: ReplyContext): String {
            val mode = if (context.packageName == BuildConfig.APPLICATION_ID)
                ReplyKnowledgeMode.global(context.getSharedPreferences(ModulePrefs.FILE_NAME, Context.MODE_PRIVATE).all)
            else KnowledgeModeProvider.get(context, chat.talker).effective
            val sample = chat.messages.takeLast(24).filterNot { it.voiceState == VoiceState.FAILED }
                .joinToString("\n") { it.text }
            return bundled(context).forMode(mode, sample)
        }
    }
}
