package dev.jev.wechatmood.report

import dev.jev.wechatmood.reply.ReplyMessage
import dev.jev.wechatmood.voice.VoiceSource
import dev.jev.wechatmood.voice.VoiceState
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ReportEvidenceTest {
    @get:Rule val temp = TemporaryFolder()
    private val first = "9007199254740993"
    private val second = "9007199254740994"
    private fun data() = JSONObject(javaClass.getResource("/report/report-fixture.json")!!.readText())
    private fun keys(json: JSONObject) = json.keys().asSequence().toSet()
    private fun inline(html: String): JSONObject {
        val matches = Regex("""<script type="application/json" id="evidence-data">([\s\S]*?)</script>""").findAll(html).toList()
        assertEquals(1, matches.size)
        return JSONObject(matches.single().groupValues[1])
    }
    private fun snapshot(text: String = "周六见", time: Long = 1796112000000L) = JSONObject()
        .put(first, JSONObject().put("speaker", "我").put("text", text).put("time", time))

    @Test fun capturesOnlyDeduplicatedFinalReferencesAcrossNestedFindings() {
        val findings = JSONObject().put("summary", JSONObject().put("evidence_ids", JSONArray(listOf(first, first))))
            .put("advice", JSONObject().put("start", JSONObject().put("evidence_ids", JSONArray(listOf(second)))))
            .put("danger", JSONArray().put(JSONObject().put("evidence_ids", JSONArray(listOf(first, "missing")))))
        val messages = listOf(ReplyMessage(first.toLong(), "我", 1234, "周六见"),
            ReplyMessage(second.toLong(), "小林", 0, "好的"), ReplyMessage(7, "小林", 3456, "未引用的原文"))
        val saved = ReportEvidence.capture(findings, messages + messages.first().copy(text = "重复记录"))
        assertEquals(setOf(first, second), keys(saved))
        assertEquals(setOf("speaker", "text", "time"), keys(saved.getJSONObject(first)))
        assertEquals("周六见", saved.getJSONObject(first).getString("text"))
        assertEquals(1234L, saved.getJSONObject(first).getLong("time"))
        assertEquals(setOf("speaker", "text"), keys(saved.getJSONObject(second)))
        assertFalse(saved.toString().contains("未引用") || saved.toString().contains("重复记录"))
        assertEquals(0, ReportEvidence.capture(JSONObject(), messages).length())
    }

    @Test fun truncatesAtThreeHundredCodePointsWithoutSplittingEmojiAndMarksOnlyLongBodies() {
        val text = "字".repeat(299) + "😀" + "最后不保存"
        val findings = data()
        val messages = listOf(ReplyMessage(first.toLong(), "我", 0, text),
            ReplyMessage(second.toLong(), "小林", 0, "字".repeat(300)))
        val saved = ReportEvidence.capture(findings, messages)
        val long = saved.getJSONObject(first)
        assertEquals("字".repeat(299) + "😀", long.getString("text"))
        assertEquals(300, long.getString("text").codePointCount(0, long.getString("text").length))
        assertTrue(long.getBoolean("truncated"))
        assertFalse(saved.getJSONObject(second).has("truncated"))
        for (skin in ReportSkin.entries) {
            val html = ReportRenderer.render(data().put("evidence_messages", saved), skin = skin)
            assertTrue(inline(html).getJSONObject(first).getBoolean("truncated"))
            assertTrue(html.contains("已截断（仅保存前 300 字）"))
            assertFalse(html.contains("最后不保存"))
        }
    }

    @Test fun voiceSnapshotsKeepTranscriptsOrAnExplicitUnknownWithoutPrivateVoiceSources() {
        val voice = VoiceSource("private-account", first.toLong(), 1000, 1, "private-file-token")
        val messages = listOf(ReplyMessage(first.toLong(), "我", 1000, "private-audio", voice),
            ReplyMessage(second.toLong(), "小林", 1001, "已有转写", voice.copy(id = second.toLong()), VoiceState.READY))
        val saved = ReportEvidence.capture(data(), messages)
        assertEquals("[语音未转写]", saved.getJSONObject(first).getString("text"))
        assertEquals("已有转写", saved.getJSONObject(second).getString("text"))
        assertFalse(saved.toString().contains("private"))
        for (id in keys(saved)) assertEquals(setOf("speaker", "text", "time"), keys(saved.getJSONObject(id)))
    }

    @Test fun bothSkinsWrapEveryVisibleIdAndInlineAnExactSafelyEscapedMapping() {
        val attack = "</script><ScRiPt>alert(1)</ScRiPt><!-- & \"引号\"\n换行\\斜线\u2028\u2029"
        val mapping = snapshot(attack).apply { getJSONObject(first).put("speaker", "小林 <&> \"同学\"\n") }
        for (skin in ReportSkin.entries) for (dark in listOf(null, false, true)) {
            val html = ReportRenderer.render(data().put("evidence_messages", mapping), dark, skin)
            val body = html.substringAfter("<body>").substringBefore("<script")
            val ids = Regex("""<span class="evidence-id" data-msg-id="([^"]+)"[^>]*>#([^<]+)</span>""").findAll(body).toList()
            assertTrue(ids.isNotEmpty())
            for (id in ids) assertEquals(id.groupValues[1], id.groupValues[2])
            assertFalse(Regex("""#[0-9]{10,}""").containsMatchIn(body.replace(Regex("""<span class="evidence-id"[^>]*>[^<]*</span>"""), "")))
            val restored = inline(html)
            assertEquals(mapping.toString(), restored.toString())
            assertEquals(attack, restored.getJSONObject(first).getString("text"))
            assertFalse(html.contains(attack) || html.contains("<ScRiPt>") || html.contains("<!-- &"))
            assertTrue(html.contains("\\u003c") && html.contains("\\u2028") && html.contains("\\u2029"))
            assertTrue(html.contains("body.textContent = message.text"))
            assertFalse(html.contains("innerHTML"))
        }
    }

    @Test fun messageIdsStayHtmlEscapedInAttributesAndVisibleLabels() {
        val id = "\"><img src=x onerror='x'>&"
        val html = ReportEvidenceHtml.id(id)
        assertTrue(html.contains("data-msg-id=\"&quot;&gt;&lt;img src=x onerror=&#39;x&#39;&gt;&amp;\""))
        assertFalse(html.contains("<img"))
    }

    @Test fun oldReportsAndAbsentIdsRenderDistinctNonemptyFallbacksInBothSkins() {
        for (skin in ReportSkin.entries) {
            val legacy = ReportRenderer.render(data(), skin = skin)
            assertEquals(0, inline(legacy).length())
            assertTrue(legacy.contains("data-legacy=\"true\""))
            assertTrue(legacy.contains("这条消息的原文未保存在报告中"))
            val current = ReportRenderer.render(data().put("evidence_messages", JSONObject()), skin = skin)
            assertEquals(0, inline(current).length())
            assertTrue(current.contains("data-legacy=\"false\""))
            assertTrue(current.contains("未找到这条消息的原文"))
        }
    }

    @Test fun storedJsonBothViewersAndDownloadedHtmlRetainEvidenceWithoutAnyExternalResource() {
        val mapping = snapshot("原文 \"引用\"\n下一行")
        val original = data().put("evidence_messages", mapping)
        val id = ReportStore.receive(temp.root, "a".repeat(64), original.toString())
        assertEquals(mapping.toString(), JSONObject(id.file(temp.root, "json").readText()).getJSONObject("evidence_messages").toString())
        val downloads = temp.newFolder()
        for (skin in ReportSkin.entries) for (dark in listOf(null, false, true)) {
            val (_, rendered) = ReportStore.forDisplay(temp.root, id, dark, skin)
            val embedded = ReportWebContent.embedChart(rendered) { File("src/main/assets/$it").readText() }
            val saved = ReportDownloads.copyToDirectory(embedded, downloads, "${skin.id}-$dark.html").readText()
            assertEquals(embedded, saved)
            assertEquals(mapping.toString(), inline(saved).toString())
            for (forbidden in listOf("http://", "https://", "file:///android_asset/", "<script src="))
                assertFalse(forbidden, saved.contains(forbidden, ignoreCase = true))
            assertTrue(saved.contains("Chart.js v4.5.1"))
        }
    }

    @Test fun exportsBothSkinsAndLegacyCasesForOfflineJavascriptInteractionTests() {
        val directory = File("build/evidence-fixtures").apply { mkdirs() }
        val text = "</script> \"原文\"\n" + "字".repeat(301)
        val mapping = ReportEvidence.capture(data(), listOf(ReplyMessage(first.toLong(), "小林", 1796112000000, text)))
        for (skin in ReportSkin.entries) {
            for ((name, report) in listOf("current" to data().put("evidence_messages", mapping), "legacy" to data(),
                "missing" to data().put("evidence_messages", JSONObject()))) {
                val html = ReportWebContent.embedChart(ReportRenderer.render(report, skin = skin)) { File("src/main/assets/$it").readText() }
                File(directory, "${skin.id}-$name.html").writeText(html)
                assertTrue(html.contains("id=\"evidence-interaction\""))
            }
        }
    }
}
