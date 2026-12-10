package dev.jev.wechatmood.hook

/** WeChat also stores inline smileys and Unicode emoji as type 1 messages. */
internal object MessageEmoji {
    private val smileys = ("微笑 撇嘴 色 发呆 得意 流泪 害羞 闭嘴 睡 大哭 尴尬 发怒 调皮 呲牙 惊讶 难过 囧 抓狂 吐 " +
        "偷笑 愉快 白眼 傲慢 困 惊恐 流汗 憨笑 悠闲 奋斗 咒骂 疑问 嘘 晕 衰 骷髅 敲打 再见 擦汗 抠鼻 " +
        "鼓掌 坏笑 左哼哼 右哼哼 哈欠 鄙视 委屈 快哭了 阴险 亲亲 可怜 菜刀 西瓜 啤酒 咖啡 猪头 玫瑰 凋谢 " +
        "嘴唇 爱心 心碎 蛋糕 炸弹 便便 月亮 太阳 拥抱 强 弱 握手 胜利 抱拳 勾引 拳头 OK 合十 跳跳 发抖 " +
        "怄火 转圈 高兴 口罩 笑脸 生病 脸红 破涕为笑 恐惧 失望 无语 嘿哈 捂脸 奸笑 机智 皱眉 耶 吃瓜 " +
        "加油 汗 天啊 Emm 社会社会 旺柴 好的 哇 打脸 加油加油 翻白眼 666 让我看看 叹气 苦涩 裂开 " +
        "烟花 爆竹 庆祝 礼物 红包 福 双手合十").split(' ').toSet()

    private const val KEYCAP = """[#*0-9]\uFE0F?\u20E3"""
    // Android's ICU tracks the device's emoji version. JVMs without this property use Unicode 15 Emoji=Yes.
    private val emoji = try {
        Regex("""$KEYCAP|(?![#*0-9])\p{Emoji}""")
    } catch (_: java.util.regex.PatternSyntaxException) {
        Regex("$KEYCAP|[" +
            "©®‼⁉™ℹ↔-↙↩↪⌚⌛⌨⏏⏩-⏳⏸-⏺Ⓜ▪▫▶◀◻-◾☀-☄☎☑☔☕☘☝☠" +
            "☢☣☦☪☮☯☸-☺♀♂♈-♓♟♠♣♥♦♨♻♾♿⚒-⚗⚙⚛⚜⚠⚡⚧⚪⚫⚰⚱⚽⚾⛄⛅⛈⛎⛏" +
            "⛑⛓⛔⛩⛪⛰-⛵⛷-⛺⛽✂✅✈-✍✏✒✔✖✝✡✨✳✴❄❇❌❎❓-❕❗❣❤➕-➗" +
            "➡➰➿⤴⤵⬅-⬇⬛⬜⭐⭕〰〽㊗㊙🀄🃏🅰🅱🅾🅿🆎🆑-🆚🇦-🇿🈁🈂🈚🈯🈲-🈺🉐🉑🌀-🌡" +
            "🌤-🎓🎖🎗🎙-🎛🎞-🏰🏳-🏵🏷-📽📿-🔽🕉-🕎🕐-🕧🕯🕰🕳-🕺🖇🖊-🖍🖐🖕🖖🖤🖥🖨🖱🖲🖼🗂-🗄🗑-🗓🗜-🗞🗡🗣🗨" +
            "🗯🗳🗺-🙏🚀-🛅🛋-🛒🛕-🛗🛜-🛥🛩🛫🛬🛰🛳-🛼🟠-🟫🟰🤌-🤺🤼-🥅🥇-🧿🩰-🩼🪀-🪈🪐-🪽🪿-🫅🫎-🫛🫠-🫨🫰-🫸]")
    }

    fun onlyEmoji(text: String): Boolean {
        var index = 0
        var seen = false
        while (index < text.length) {
            val cp = text.codePointAt(index)
            when {
                Character.isWhitespace(cp) -> index += Character.charCount(cp)
                cp == '['.code -> {
                    val end = text.indexOf(']', index + 1)
                    if (end < 0 || text.substring(index + 1, end) !in smileys) return false
                    index = end + 1
                    seen = true
                }
                seen && (cp == 0x200D || cp == 0xFE0F || cp in 0xE0020..0xE007F) -> index += Character.charCount(cp)
                else -> {
                    val match = emoji.matchAt(text, index) ?: return false
                    index = match.range.last + 1
                    seen = true
                }
            }
        }
        return seen
    }
}
