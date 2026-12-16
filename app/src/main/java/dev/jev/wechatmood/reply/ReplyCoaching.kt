package dev.jev.wechatmood.reply

import org.json.JSONObject

enum class ReplyScene(val label: String) {
    CONNECT("承接"), CLARIFY("澄清"), DECLINE("拒绝"), INVITE("邀约"), CLOSE("收尾")
}

/** User-facing communication notes for one exact candidate, never the model's hidden reasoning. */
data class ReplyCoaching(val scene: ReplyScene, val goal: String, val anchor: String, val risk: String,
    val alternative: String, val practice: String) {
    init {
        require(listOf(goal, anchor, risk, practice).all { it.isNotBlank() && it.length <= 300 })
        require(alternative.isNotBlank() && alternative.length <= 2000)
    }

    fun display() = "目标：$goal\n\n承接点：$anchor\n\n风险：$risk\n\n替代说法：$alternative\n\n练习题：$practice"

    fun json(): JSONObject = JSONObject().put("scene", scene.name).put("goal", goal).put("anchor", anchor)
        .put("risk", risk).put("alternative", alternative).put("practice", practice)

    companion object {
        /** Missing or malformed optional notes must not destroy an otherwise complete reply. */
        fun read(value: Any?): ReplyCoaching? = runCatching {
            val row = value as? JSONObject ?: return null
            fun text(key: String) = (row.get(key) as? String ?: error("Invalid coaching")).trim()
            ReplyCoaching(ReplyScene.valueOf(text("scene")), text("goal"), text("anchor"), text("risk"),
                text("alternative"), text("practice"))
        }.getOrNull()

        val GUIDANCE = """
            【回复教练】
            在同一个 JSON 中增加 coaching 数组，长度与 replies 完全相同，逐项解释对应的那一条；不能把其他候选的说明套到当前候选。
            每项格式：{"scene":"CONNECT","goal":"本条沟通目标","anchor":"承接了哪句明确表达，证据不足时说明未知","risk":"适用条件或可能误解之处","alternative":"同一意思的另一种自然说法","practice":"一个可自行改写的小练习"}。
            scene 只选 CONNECT（承接）、CLARIFY（澄清）、DECLINE（拒绝）、INVITE（邀约）、CLOSE（收尾）。
            goal、anchor、risk、practice 各用一句短话，最多 300 字；alternative 最多 2000 字。reason 仍保留。
            这是给用户阅读的简明沟通说明，不输出思考过程。不能冷读、操控、制造焦虑、隐瞒事实或强行推进关系。
            尊重明确拒绝、退出和不回复的自由；不从身份标签或只言片语推断对方心理，不承诺某种说法能换来回应。
        """.trimIndent()
    }
}
