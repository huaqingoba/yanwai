package dev.jev.wechatmood.report

import dev.jev.wechatmood.reply.ReplyMessage
import dev.jev.wechatmood.voice.VoiceState
import org.json.JSONArray
import org.json.JSONObject

/** Local snapshots of final citations only; never persist voice sources, account IDs or credentials. */
internal object ReportEvidence {
    private const val MAX_CHARACTERS = 300

    fun citedIds(findings: Any): Set<String> = linkedSetOf<String>().apply {
        fun collect(node: Any?) {
            when (node) {
                is JSONObject -> node.keys().forEach { key ->
                    if (key == "evidence_ids") {
                        val ids = node.optJSONArray(key)
                        for (i in 0 until (ids?.length() ?: 0)) (ids?.opt(i) as? String)?.let(::add)
                    } else collect(node.opt(key))
                }
                is JSONArray -> for (i in 0 until node.length()) collect(node.opt(i))
            }
        }
        collect(findings)
    }

    fun capture(findings: JSONObject, messages: List<ReplyMessage>): JSONObject {
        val cited = citedIds(findings)
        return JSONObject().apply {
            for (message in messages) {
                val id = message.id.toString()
                if (id !in cited || has(id)) continue
                val text = if (message.voice != null && message.voiceState != VoiceState.READY) "[语音未转写]" else message.text
                val truncated = text.codePointCount(0, text.length) > MAX_CHARACTERS
                put(id, JSONObject().apply {
                    put("speaker", message.speaker)
                    put("text", if (truncated) text.substring(0, text.offsetByCodePoints(0, MAX_CHARACTERS)) else text)
                    if (message.time > 0) put("time", message.time)
                    if (truncated) put("truncated", true)
                })
            }
        }
    }
}
