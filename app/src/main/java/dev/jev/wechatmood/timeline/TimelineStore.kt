package dev.jev.wechatmood.timeline

import android.content.Context
import android.os.Bundle
import dev.jev.wechatmood.core.ModulePrefs
import org.json.JSONObject

/** The module process owns saved per-contact visibility decisions. */
internal object TimelineStore {
    const val CHOICES_GET = "timeline_choices_get"
    const val CHOICE_SET = "timeline_choice_set"
    const val FACTS = "timeline_facts"
    private const val PREFIX = "timeline.choice."

    fun dispatch(ctx: Context, method: String, account: String?, extras: Bundle?): Bundle {
        val args = requireNotNull(extras)
        val scope = TimelineScope(requireNotNull(account), requireNotNull(args.getString("talker")))
        val prefs = ctx.getSharedPreferences(ModulePrefs.FILE_NAME, Context.MODE_PRIVATE)
        val prefix = "$PREFIX${scope.key}."
        if (method == CHOICES_GET) {
            val choices = JSONObject()
            prefs.all.forEach { (key, value) ->
                if (key.startsWith(prefix) && value is String && key.substring(prefix.length).matches(Regex("[0-9a-f]{64}")))
                    choices.put(key.substring(prefix.length), value)
            }
            return Bundle().apply { putString("choices", choices.toString()) }
        }
        require(method == CHOICE_SET)
        val kind = requireNotNull(args.getString("kind"))
        require(kind.matches(Regex("(?:first-readable|media:[\\p{L}]+:[01]|topic:[\\p{L}]+|invitation|experience|fact:[0-9a-f]{64})")))
        val eventId = requireNotNull(args.getString("eventId"))
        require(eventId == scope.eventId(kind)) { "回忆卡片来源无效" }
        val visibility = TimelineVisibility.valueOf(requireNotNull(args.getString("visibility")))
        val key = prefix + eventId
        val existing = prefs.getString(key, null)
        require(existing != TimelineVisibility.DELETED.name || visibility == TimelineVisibility.DELETED) { "已删除的卡片不能恢复" }
        check(prefs.edit().putString(key, visibility.name).commit()) { "回忆显示设置保存失败" }
        return Bundle().apply { putBoolean("saved", true) }
    }
}
