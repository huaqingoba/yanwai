package dev.jev.wechatmood.reply

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class ReplyKnowledgeCatalogTest {
    private val assets = listOf(File("src/main/assets"), File("app/src/main/assets")).first { it.isDirectory }
    private val catalog = ReplyKnowledgeCatalog
    private fun read(path: String) = File(assets, path).readText()
    private fun full(paths: List<String>, readText: (String) -> String = ::read) =
        paths.joinToString("\n\n") { "## 来源：$it\n${readText(it)}" }

    @Test fun `groups cover every bundled source exactly once in stable order`() {
        fun files(directory: String) = File(assets, "goutoujunshi/references/$directory").listFiles()!!
            .filter { it.extension == "md" }.map { it.relativeTo(assets).invariantSeparatorsPath }.sorted()
        val numbered = files("knowledge")
        assertEquals((1..28).toList(), numbered.map { it.substringAfterLast('/').substringBefore('-').toInt() })
        assertEquals(listOf("goutoujunshi/SKILL.md") + files("practical") + numbered.take(20), catalog.goutou)
        assertEquals(numbered.drop(20), catalog.guanxi)
        val all = catalog.goutou + catalog.guanxi
        assertEquals(all.distinct(), all)
        all.forEach { assertTrue("Empty source $it", read(it).isNotBlank()) }
    }

    @Test fun `three modes inject the specified combination from actual assets`() {
        val library = ReplyKnowledge(::read)
        val sample = "周末第一次见面，想约去展览或者喝咖啡"
        val goutou = full(catalog.goutou)
        val guanxi = full(catalog.guanxi)
        val pickedGoutou = ReplyKnowledgeSelector.select(goutou, sample)
        val pickedGuanxi = ReplyKnowledgeSelector.select(guanxi, sample)
        assertTrue(pickedGoutou.length in 1 until goutou.length)
        assertTrue(pickedGuanxi.length in 1 until guanxi.length)
        assertEquals("$goutou\n\n$guanxi", library.forMode(ReplyKnowledgeMode.FULL, sample))
        assertEquals("$goutou\n\n$pickedGuanxi", library.forMode(ReplyKnowledgeMode.HALF, sample))
        val selected = library.forMode(ReplyKnowledgeMode.TRIM_BOTH, sample)
        assertEquals("$pickedGoutou\n\n$pickedGuanxi", selected)
        for (role in ReplyRelationship.entries) {
            val prompt = ReplyProtocol.systemPrompt(selected, 1, role)
            assertTrue(prompt.contains(role.guidance))
            assertTrue(prompt.endsWith(selected))
        }
    }

    @Test fun `all modes restore exact bytes of both bundled groups on empty or unmatched chats`() {
        val library = ReplyKnowledge(::read)
        val expected = (full(catalog.goutou) + "\n\n" + full(catalog.guanxi)).toByteArray()
        for (sample in listOf("", "你我他。", "qzxvqqqq vvxzzvzz")) {
            for (mode in ReplyKnowledgeMode.entries)
                assertArrayEquals("$mode / $sample", expected, library.forMode(mode, sample).toByteArray())
        }
    }

    @Test fun `a hit in one group preserves the full other group on a miss`() {
        fun source(path: String): String {
            val topic = if (path in catalog.goutou) "山间徒步" else "海岛潜水"
            return "## $topic\n" + topic.repeat(60)
        }
        val library = ReplyKnowledge(::source)
        val goutou = full(catalog.goutou, ::source)
        val guanxi = full(catalog.guanxi, ::source)
        val pickedGoutou = ReplyKnowledgeSelector.select(goutou, "山间徒步")
        val pickedGuanxi = ReplyKnowledgeSelector.select(guanxi, "海岛潜水")
        assertTrue(pickedGoutou.length < goutou.length && pickedGuanxi.length < guanxi.length)
        assertEquals("$pickedGoutou\n\n$guanxi", library.forMode(ReplyKnowledgeMode.TRIM_BOTH, "山间徒步"))
        assertEquals("$goutou\n\n$pickedGuanxi", library.forMode(ReplyKnowledgeMode.TRIM_BOTH, "海岛潜水"))
        assertEquals("$goutou\n\n$guanxi", library.forMode(ReplyKnowledgeMode.HALF, "山间徒步"))
    }
}
