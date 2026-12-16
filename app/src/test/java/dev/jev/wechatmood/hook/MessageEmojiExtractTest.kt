package dev.jev.wechatmood.hook

import org.junit.Assert.assertEquals
import org.junit.Test

class MessageEmojiExtractTest {
    @Test fun extractsWeChatUnicodeJoinedFlagAndKeycapEmojiButSkipsPlainDigits() {
        assertEquals(listOf("[微笑]", "🙂", "🙂", "❤️", "👨‍👩‍👧‍👦", "🇨🇳", "1️⃣"),
            MessageEmoji.extract("[微笑] 🙂🙂 ❤️ 👨‍👩‍👧‍👦 🇨🇳 1️⃣ 123 # *"))
    }
}
