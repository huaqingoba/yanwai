package dev.jev.wechatmood.reply

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** 每组都独立使用这个选择器；无关键词和无达标段落时保留传入的原文。 */
class ReplyKnowledgeSelectorTest {
    private fun section(title: String, body: String) = "## $title\n$body"

    private val filler = "这一段是通用原则，讲的是如何保持礼貌和分寸，不针对任何具体话题。".repeat(40)

    private val knowledge = buildString {
        append(section("总则", filler))
        append("\n\n")
        append(section("冷战与试探", "对方冷战不要连环追问，先给一个低压力的台阶；可以用一件具体的小事重开话题。" + filler))
        append("\n\n")
        append(section("节日礼物", "节日礼物优先选对方提过的小物件，价位不要跳档，附一句话说明为什么选它。" + filler))
        append("\n\n")
        append(section("道歉与复盘", "道歉只讲事实和自己的部分，不要求对方立刻原谅；复盘的下一步要具体到时间。" + filler))
    }

    @Test fun cachedSectionIndexMatchesSelectionAcrossRepeatedSamples() {
        val index = ReplyKnowledgeSelector.Index(knowledge)
        repeat(5) {
            for (sample in listOf("", "量子色动力学", "冷战 低压力 台阶", "节日礼物 价位", "道歉 复盘")) {
                assertEquals(ReplyKnowledgeSelector.select(knowledge, sample), index.select(sample))
            }
        }
    }

    @Test fun `short knowledge is never rewritten`() {
        val short = "## 只有一节\n太短了。"
        assertSame(short, ReplyKnowledgeSelector.select(short, "冷战怎么办"))
    }

    @Test fun `no keywords at all returns the original string`() {
        // 全部是停用字与标点，提不出任何二元组。
        val sample = "的了是我你他她它在和就都也很不没这那什么啊吧呢吗"
        assertSame(knowledge, ReplyKnowledgeSelector.select(knowledge, sample))
        assertSame(knowledge, ReplyKnowledgeSelector.select(knowledge, ""))
    }

    @Test fun `no section reaches the score threshold returns the original string`() {
        // 关键词能提出来，但与任何段落都不相交。
        val sample = "量子色动力学 超弦理论 张量网络"
        assertSame(knowledge, ReplyKnowledgeSelector.select(knowledge, sample))
    }

    @Test fun `matching conversation keeps only relevant sections and saves characters`() {
        val sample = "对方冷战，先给一个低压力的台阶行不行"
        val picked = ReplyKnowledgeSelector.select(knowledge, sample)
        assertTrue("应裁剪：${picked.length} / ${knowledge.length}", picked.length < knowledge.length)
        assertTrue("应保留冷战场次", picked.contains("低压力的台阶"))
        assertTrue("不应保留无关段落", !picked.contains("节日礼物优先选"))
    }

    @Test fun `byte identical injection when selection falls back`() {
        val variants = 1
        val relationship = ReplyRelationship.UNSPECIFIED
        val fallbackSamples = listOf("", "的了是我你他", "量子色动力学 超弦理论")
        fallbackSamples.forEach { sample ->
            val injected = ReplyKnowledgeSelector.select(knowledge, sample)
            assertEquals("sample=$sample",
                ReplyProtocol.systemPrompt(knowledge, variants, relationship),
                ReplyProtocol.systemPrompt(injected, variants, relationship))
            assertEquals(knowledge.toByteArray().toList(), injected.toByteArray().toList())
        }
    }

    @Test fun `matching selection still produces a valid prompt`() {
        val picked = ReplyKnowledgeSelector.select(knowledge, "对方冷战，先给一个低压力的台阶")
        val prompt = ReplyProtocol.systemPrompt(picked, 1, ReplyRelationship.UNSPECIFIED)
        assertTrue(prompt.contains("低压力的台阶"))
        assertTrue(picked.length <= 1_600)
    }

    @Test fun `two matched sections share the character budget including their separator`() {
        val text = section("周末", "约会吃饭".repeat(50)) + "\n\n" + section("安排", "约会吃饭".repeat(500))
        val picked = ReplyKnowledgeSelector.select(text, "约会吃饭")
        assertTrue(picked.contains("## 安排"))
        assertEquals(1_600, picked.length)
    }

    @Test fun `latin keywords are matched case insensitively as whole words`() {
        val english = buildString {
            append(section("Usage", "Check the usage billed per call. ".repeat(80)))
            append("\n\n")
            append(section("Weather", "Weather only matters when a location is available. ".repeat(60)))
        }
        val picked = ReplyKnowledgeSelector.select(english, "please check the USAGE report")
        assertTrue(picked.contains("billed per call"))
        assertTrue(!picked.contains("Weather only matters"))
    }
}
