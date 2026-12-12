package dev.jev.wechatmood.report

import dev.jev.wechatmood.hook.MessageMetadata
import dev.jev.wechatmood.reply.ReplyHttpClient
import dev.jev.wechatmood.reply.ReplyFailureKind
import dev.jev.wechatmood.reply.ReplyMessage
import dev.jev.wechatmood.reply.ReplyRequestFailure
import dev.jev.wechatmood.reply.ReplySettings
import dev.jev.wechatmood.voice.VoiceSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class ReportTest {
    @get:Rule val temp = TemporaryFolder()
    private val recent = ReportRange.fixed[1]
    private val first = 9007199254740993L
    private fun sample(n: Int = 10, range: ReportRange = recent) = ReportSample("friend", range, n, (0 until n).map {
        ReplyMessage(first + it, if (it % 2 == 0) "我" else "对方", 1000L + it, "原文 $it")
    }.takeLast(range.actual(n)))
    private fun refs() = JSONArray().put(first.toString()).put((first + 1).toString())
    private fun claim() = JSONObject().put("text", "双方确认了时间").put("evidence_ids", refs())
    private fun score(value: Int) = JSONObject().put("score", value).put("basis", "对方回应了邀约").put("evidence_ids", refs())
    private fun signal(level: String) = JSONObject().put("type", "重复追问").put("severity", level)
        .put("basis", "请求暂停之后再次追问").put("evidence_ids", refs())
    private fun findings() = JSONObject()
        .put("initiative", score(100)).put("beloved", score(0)).put("cold", JSONObject.NULL)
        .put("symmetry", score(7).put("effective_samples", 1)).put("power", claim())
        .put("attachment", JSONObject().put("type", "倾向寻求确认").put("basis", "主动询问见面意愿").put("evidence_ids", refs()))
        .put("sternberg", JSONObject().put("passion", score(3)).put("intimacy", score(7))
            .put("commitment", JSONObject.NULL).put("type", JSONObject.NULL))
        .put("danger", JSONArray().put(signal("low")).put(signal("high")).put(signal("medium")))
        .put("advice", JSONObject().put("diagnosis", claim()).put("stop", claim()).put("start", claim()).put("red_line", claim()))
        .put("summary", claim()).put("insufficient_reasons", JSONObject().put("cold", "没有连续回避同一问题的记录")
            .put("sternberg.commitment", "双方未谈到长期安排").put("sternberg.type", "承诺维度尚缺明确表态"))
    private fun envelope(content: String) = JSONObject().put("choices", JSONArray().put(JSONObject()
        .put("finish_reason", "stop").put("message", JSONObject().put("content", content)))).toString()

    @Test fun rangesCountAndSliceTheSameCompleteTalkerSnapshot() {
        val room = "a@chatroom"
        fun row(i: Int) = MessageMetadata(1, 0, "member:\n原文$i", room, i.toLong(), i * 1000L)
        val long = "长".repeat(49000)
        val rows = (1..5010).map(::row).reversed() + row(1) + listOf(
            row(5011).copy(talker = "another"), row(5012).copy(type = 47), row(0),
            row(5013).copy(content = "member:\n"), row(5014).copy(content = "member:\n$long"))
        withReportHistory(room, rows) { history, _ ->
            val all = history.read(ReportRange.fixed.last())
            assertEquals(5014, history.total)
            assertEquals(5011, all.messages.size)
            assertEquals(listOf(1L, 5014L), listOf(all.messages.first().id, all.messages.last().id))
            assertTrue(all.messages.first().speaker.contains("member"))
            assertEquals(long, all.messages.last().text)
            assertEquals(5014000L, all.messages.last().time)
            for (range in ReportRange.fixed + ReportRange.custom("5000")!!) {
                val selected = history.read(range)
                assertEquals(range.requested?.minus(2) ?: 5011, selected.messages.size)
                assertEquals(all.messages.last(), selected.messages.last())
                assertTrue(range.optionLabel(history.total).contains("聊天记录共 5014 条"))
            }
        }
        assertEquals("最近 300 条（聊天记录共 42 条）", recent.optionLabel(42))
        assertEquals(42, sample(42).messages.size)
        assertEquals(1, ReportRange.custom("1")!!.requested)
        assertEquals("custom", ReportRange.custom("300")!!.key)
        assertEquals("300条", ReportRange.restore(null, 200).shortLabel)
        assertEquals("200条", ReportRange.restore("custom", 200).shortLabel)
        assertEquals("全部", ReportRange.restore("all", 200).shortLabel)
        for (bad in listOf("", "-1", "+1", "0", "1.0", "5001", "999999999999")) assertNull(ReportRange.custom(bad))
    }

    @Test fun senderIdentityAndRecentWindowArePreservedInTheModelInput() {
        val group = "room@chatroom"
        val rows = listOf(MessageMetadata(1, 0, "我:\n哪天见", group, 7, 20),
            MessageMetadata(1, 1, "周六", group, 8, 30), MessageMetadata(1, 0, "member:\n好的", group, 10, 40))
        val selection = withReportHistory(group, rows) { history, _ ->
            assertEquals(listOf("群成员 · 我", "我", "群成员 · member"), history.read(ReportRange.fixed.last()).messages.map { it.speaker })
            history.read(ReportRange.custom("2")!!)
        }
        val payload = ReportAnalyzer.payload(selection, ReplySettings.empty())
        val user = JSONObject(payload.getJSONArray("messages").getJSONObject(1).getString("content"))
        assertTrue(user.getBoolean("group_chat"))
        assertEquals(2, user.getInt("actual_count"))
        assertEquals("8", user.getJSONArray("messages").getJSONObject(0).getString("id"))
        assertEquals("好的", user.getJSONArray("messages").getJSONObject(1).getString("text"))
        assertFalse(user.toString().contains("哪天见"))
    }

    @Test fun shortSelectionsSaveTheReasonWithoutCredentialsOrATransportCall() = runBlocking {
        val http = ReplyHttpClient(Call.Factory { error("unexpected HTTP request") })
        for (selection in listOf(sample(0), sample(9), sample(300, ReportRange.custom("1")!!))) {
            val result = ReportAnalyzer.analyze(selection, "对方", ReplySettings.empty(), http)
            val json = result.toJson()
            assertTrue(result.insufficient && json.getBoolean("insufficient"))
            assertTrue(json.getString("insufficient_reason").contains("${selection.messages.size} 条"))
            assertTrue(json.isNull("model") && json.isNull("initiative"))
            assertEquals(selection.messages.size, json.getInt("actual_count"))
            assertTrue(ReportHtml.render(result).replace(Regex("<[^>]+>"), "").contains(result.insufficientReason!!))
        }
    }

    @Test fun tenMessagesUseOneConfiguredRequestAndKeepExactIdsAndUnknownVoiceContent() = runBlocking {
        val base = sample()
        val voice = VoiceSource(base.talker, first, 1000, 1, "private-token")
        val selected = base.copy(messages = listOf(base.messages.first().copy(voice = voice, text = "private voice payload")) + base.messages.drop(1))
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(envelope(findings().toString())))
            val config = ReplySettings.fromInput(server.url("/v1").toString(), "test-key", "chat-model")
            val result = ReportAnalyzer.analyze(selected, "小林", config, ReplyHttpClient(recordUsage = { _, _ -> }))
            val call = server.takeRequest()
            assertEquals("/v1/chat/completions", call.path)
            assertEquals("Bearer test-key", call.getHeader("Authorization"))
            assertEquals(1, server.requestCount)
            val payload = JSONObject(call.body.readUtf8())
            val messages = payload.getJSONArray("messages")
            assertTrue(messages.getJSONObject(0).getString("content").contains("本次 10 条消息"))
            val data = JSONObject(messages.getJSONObject(1).getString("content"))
            assertEquals(10, data.getInt("actual_count"))
            val rows = data.getJSONArray("messages")
            assertEquals(10, rows.length())
            val row = rows.getJSONObject(0)
            assertEquals(first.toString(), row.get("id"))
            assertEquals("我", row.getString("speaker"))
            assertEquals(1000L, row.getLong("time"))
            assertTrue(row.isNull("text"))
            assertFalse(data.toString().contains("private"))
            assertFalse(result.insufficient)
            assertEquals("chat-model", result.model)
            assertEquals(10, result.count)
            assertEquals(300, result.range.requested)
            val saved = result.toJson().getJSONObject("evidence_messages")
            assertEquals(setOf(first.toString(), (first + 1).toString()), saved.keys().asSequence().toSet())
            assertEquals("[语音未转写]", saved.getJSONObject(first.toString()).getString("text"))
            assertEquals("原文 1", saved.getJSONObject((first + 1).toString()).getString("text"))
            assertFalse(saved.toString().contains("private"))
        }
    }

    @Test fun explicitProviderRejectionsAndServiceRetriesNeverResendTheReport() {
        for ((code, error) in listOf(400 to "unknown field reasoning_effort", 503 to "busy")) {
            MockWebServer().use { server ->
                server.enqueue(MockResponse().setResponseCode(code).setHeader("Retry-After", "0").setBody(error))
                server.enqueue(MockResponse().setBody(envelope(findings().toString())))
                val settings = ReplySettings.fromInput(server.url("/v1").toString(), "test", "model")
                assertThrows(ReplyRequestFailure::class.java) {
                    runBlocking { ReportAnalyzer.analyze(sample(), "对方", settings, ReplyHttpClient(recordUsage = { _, _ -> })) }
                }
                assertEquals(1, server.requestCount)
                if (code == 400) {
                    server.takeRequest()
                    runBlocking { ReportAnalyzer.analyze(sample(), "对方", settings, ReplyHttpClient(recordUsage = { _, _ -> })) }
                    val manual = JSONObject(server.takeRequest().body.readUtf8())
                    assertFalse(manual.has("reasoning_effort") || manual.has("thinking"))
                    assertEquals(settings.model, manual.getString("model"))
                    assertEquals(2, server.requestCount)
                }
            }
        }
    }

    @Test fun invalidMetricsAndUntraceableConclusionsAreDroppedWithoutDiscardingTheirSiblings() {
        val edits = listOf<Pair<String, (JSONObject) -> Unit>>(
            "initiative" to { it.getJSONObject("initiative").put("score", 101) },
            "symmetry" to { it.getJSONObject("symmetry").put("effective_samples", 6) },
            "symmetry" to { it.getJSONObject("symmetry").put("effective_samples", 2) },
            "symmetry" to { it.getJSONObject("symmetry").put("evidence_ids", JSONArray().put(first.toString())) },
            "advice.start" to { it.getJSONObject("advice").getJSONObject("start").put("evidence_ids", JSONArray().put("1")) },
            "sternberg.intimacy" to { it.getJSONObject("sternberg").getJSONObject("intimacy").put("evidence_ids", JSONArray()) },
            "summary" to { it.getJSONObject("summary").remove("evidence_ids") },
            "attachment" to { it.remove("attachment") },
        )
        for ((path, edit) in edits) {
            val checked = ReportAnalyzer.parse(envelope(findings().also(edit).toString()), sample())
            val parent = if ('.' in path) checked.getJSONObject(path.substringBefore('.')) else checked
            assertTrue(path, parent.isNull(path.substringAfterLast('.')))
            assertTrue(checked.getJSONObject("insufficient_reasons").getString(path).contains(path))
            assertEquals(0, checked.getJSONObject("beloved").getInt("score"))
            // The normalized result must remain renderable and serializable after partial acceptance.
            assertTrue(ReportHtml.render(ReportResult("friend", "林", 1, recent, 10, 10, "model", checked)).contains("关系分析报告"))
        }
        val good = findings().toString()
        for (bad in listOf("~~~json\n$good\n~~~", "$good 附言", "{'a':1}", "{a:3}", "{\"a\":1,}", "{\"a\":1,\"a\":2}")) {
            assertThrows(Exception::class.java) { ReportJson(bad).read() }
        }
    }

    @Test fun reportFailureDistinguishesJsonMissingFieldsValidationAndTruncationAcrossHttp() {
        fun onlyInitiative(edit: (JSONObject) -> Unit) = insufficientFindings()
            .put("initiative", score(73).also(edit))
        val cases = listOf(
            envelope("{not json}") to ReplyFailureKind.REPORT_JSON,
            envelope("{}") to ReplyFailureKind.REPORT_FIELDS,
            envelope(onlyInitiative { it.remove("evidence_ids") }.toString()) to ReplyFailureKind.REPORT_FIELDS,
            envelope(onlyInitiative { it.put("score", 101) }.toString()) to ReplyFailureKind.REPORT_VALIDATION,
            envelope(insufficientFindings().put("initiative", false).toString()) to ReplyFailureKind.REPORT_VALIDATION,
            envelope(onlyInitiative { it.put("score", -1) }.toString()) to ReplyFailureKind.REPORT_VALIDATION,
            envelope(onlyInitiative { it.put("score", 1.5) }.toString()) to ReplyFailureKind.REPORT_VALIDATION,
            envelope(findings().toString().dropLast(1)) to ReplyFailureKind.TRUNCATED,
            JSONObject(envelope("{")).also { it.getJSONArray("choices").getJSONObject(0).put("finish_reason", "length") }
                .toString() to ReplyFailureKind.TRUNCATED,
            JSONObject(envelope("{}")).also { it.getJSONArray("choices").getJSONObject(0).put("finish_reason", "content_filter") }
                .toString() to ReplyFailureKind.REPORT_REFUSED,
            "{\"choices\":[]}" to ReplyFailureKind.REPORT_RESPONSE
        )
        MockWebServer().use { server ->
            val config = ReplySettings.fromInput(server.url("/v1").toString(), "test-key", "chat-model")
            var expectedRequests = 0
            for ((body, kind) in cases) {
                server.enqueue(MockResponse().setBody(body))
                val retry = kind in setOf(ReplyFailureKind.REPORT_JSON, ReplyFailureKind.REPORT_FIELDS,
                    ReplyFailureKind.REPORT_VALIDATION, ReplyFailureKind.TRUNCATED)
                if (retry) server.enqueue(MockResponse().setBody(body))
                expectedRequests += if (retry) 2 else 1
                val error = assertThrows(ReplyRequestFailure::class.java) {
                    runBlocking { ReportAnalyzer.analyze(sample(), "林", config, ReplyHttpClient(recordUsage = { _, _ -> })) }
                }
                assertEquals(body, kind, error.kind)
                assertFalse(error.message.orEmpty().contains("not json"))
                assertEquals(if (retry) 1 else 0, error.retryCount)
            }
            assertEquals(expectedRequests, server.requestCount)
        }
        val missing = assertThrows(ReplyRequestFailure::class.java) {
            ReportAnalyzer.parse(envelope(insufficientFindings().put("summary", claim().also { it.remove("evidence_ids") }).toString()), sample())
        }
        assertTrue(missing.message.orEmpty().contains("summary.evidence_ids"))
    }

    private fun insufficientFindings() = JSONObject().apply {
        val reasons = JSONObject()
        for (key in findings().keys().asSequence().filter { it != "insufficient_reasons" }) {
            put(key, JSONObject.NULL)
            reasons.put(key, "只有一方提及此事，缺少对方的回应")
        }
        put("insufficient_reasons", reasons)
    }

    @Test fun invalidEvidenceIdsAreRemovedAndAtLeastOneValidIdIsEnough() {
        val raw = findings().apply {
            getJSONObject("summary").put("evidence_ids", JSONArray().put("does-not-exist").put(first.toString())
                .put(first.toString()).put(123).put(false).put(JSONObject.NULL))
        }
        val checked = ReportAnalyzer.parse(envelope(raw.toString()), sample())
        assertEquals(JSONArray().put(first.toString()).toString(), checked.getJSONObject("summary").getJSONArray("evidence_ids").toString())
        assertEquals(100, checked.getJSONObject("initiative").getInt("score"))
    }

    @Test fun numericStringsAndIntegralDecimalsAreConvertedWithoutRounding() {
        val raw = findings().apply {
            getJSONObject("initiative").put("score", "73")
            getJSONObject("beloved").put("score", " 0.0 ")
            getJSONObject("symmetry").put("score", "7.0").put("effective_samples", "1")
            getJSONObject("sternberg").getJSONObject("passion").put("score", "3e0")
        }
        val checked = ReportAnalyzer.parse(envelope(raw.toString()), sample())
        assertEquals(73, checked.getJSONObject("initiative").get("score"))
        assertEquals(0, checked.getJSONObject("beloved").get("score"))
        assertEquals(7, checked.getJSONObject("symmetry").get("score"))
        assertEquals(1, checked.getJSONObject("symmetry").get("effective_samples"))
        assertEquals(3, checked.getJSONObject("sternberg").getJSONObject("passion").get("score"))
        for (value in listOf("73 分", "73.1", "100.00000000000000001", "NaN", "Infinity", true)) {
            val invalid = insufficientFindings().put("initiative", score(73).put("score", value))
            val error = assertThrows(ReplyRequestFailure::class.java) { ReportAnalyzer.parse(envelope(invalid.toString()), sample()) }
            assertEquals("initiative.score", error.reportField)
            assertTrue(error.message.orEmpty().contains("0-100"))
            assertTrue(error.message.orEmpty().contains(value.toString()))
        }
    }

    @Test fun stringBooleansNormalizeOnlyAtScalarBoundaries() {
        assertEquals(true, ReportJson.scalar("true"))
        assertEquals(false, ReportJson.scalar(" FALSE "))
        assertEquals("truthy", ReportJson.scalar("truthy"))
        val checked = ReportAnalyzer.parse(envelope(findings().apply { getJSONObject("summary").put("text", "true") }.toString()), sample())
        assertEquals("true", checked.getJSONObject("summary").get("text"))
    }

    @Test fun invalidDangerItemIsDroppedWhileOtherLevelsNormalizeAndRemain() {
        val raw = findings().put("danger", JSONArray().put(signal("critical")).put(signal("HIGH"))
            .put(signal("中风险")).put(signal("low")))
        val danger = ReportAnalyzer.parse(envelope(raw.toString()), sample()).getJSONArray("danger")
        assertEquals(listOf("high", "medium", "low"), (0 until danger.length()).map { danger.getJSONObject(it).getString("severity") })
        val allBad = ReportAnalyzer.parse(envelope(findings().put("danger", JSONArray().put(signal("critical"))).toString()), sample())
        assertTrue(allBad.isNull("danger"))
        assertTrue(allBad.getJSONObject("insufficient_reasons").getString("danger").contains("danger[0].severity"))
    }

    @Test fun extraFieldsAndMissingNullExplanationsDoNotDiscardValidFindings() {
        val raw = findings().apply {
            put("extra", "ignored")
            getJSONObject("initiative").put("extra", false)
            getJSONObject("insufficient_reasons").remove("cold")
            getJSONObject("insufficient_reasons").put("orphan", "不应留下的多余说明")
            getJSONObject("insufficient_reasons").put("sternberg.type", "数据不足。")
        }
        val checked = ReportAnalyzer.parse(envelope(raw.toString()), sample())
        assertFalse(checked.has("extra") || checked.getJSONObject("initiative").has("extra"))
        val reasons = checked.getJSONObject("insufficient_reasons")
        assertFalse(reasons.has("orphan"))
        assertTrue(reasons.getString("cold").contains("模型将 cold 留空"))
        assertTrue(reasons.getString("sternberg.type").contains("未提供可核对"))
    }

    @Test fun exactNumericEvidenceIdsKeepAllDigitsAboveDoublePrecision() {
        val raw = findings().apply { getJSONObject("summary").put("evidence_ids", JSONArray().put(first)) }
        val checked = ReportAnalyzer.parse(envelope(raw.toString()), sample())
        assertEquals(first.toString(), checked.getJSONObject("summary").getJSONArray("evidence_ids").get(0))
    }

    @Test fun completelyNonJsonFailsWithLocationAndExpectedSyntax() {
        val error = assertThrows(ReplyRequestFailure::class.java) { ReportAnalyzer.parse(envelope("这不是 JSON"), sample()) }
        assertEquals(ReplyFailureKind.REPORT_JSON, error.kind)
        assertTrue(error.message.orEmpty().contains("第 1 行第 1 列"))
        assertTrue(error.message.orEmpty().contains("应为对象、数组"))
    }

    @Test fun invalidWholeReportGetsOneRelaxedRetryWithSameModelAndFrozenEvidence() = runBlocking {
        val onlyClaim = insufficientFindings().put("summary", claim())
        onlyClaim.getJSONObject("summary").put("evidence_ids", first.toString())
        val wrapped = JSONObject().put("report", onlyClaim)
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(envelope("这不是 JSON")))
            server.enqueue(MockResponse().setBody(envelope("```json\n$wrapped\n```")))
            val settings = ReplySettings.fromInput(server.url("/v1").toString(), "test-key", "chat-model")
            val report = ReportAnalyzer.analyze(sample(), "林", settings, ReplyHttpClient(recordUsage = { _, _ -> }))
            assertEquals(first.toString(), report.findings.getJSONObject("summary").getJSONArray("evidence_ids").getString(0))
            assertEquals(2, server.requestCount)
            val before = JSONObject(server.takeRequest().body.readUtf8())
            val after = JSONObject(server.takeRequest().body.readUtf8())
            assertEquals(before.getString("model"), after.getString("model"))
            assertEquals(before.getJSONArray("messages").getJSONObject(1).toString(), after.getJSONArray("messages").getJSONObject(1).toString())
            assertTrue(after.getJSONArray("messages").getJSONObject(0).getString("content").contains("上次校验问题"))
        }
    }

    @Test fun secondInvalidReportFailsWithSpecificFieldValueAndRetryCount() = runBlocking {
        val invalid = insufficientFindings().put("initiative", score(73).put("score", "73 分"))
        MockWebServer().use { server ->
            repeat(2) { server.enqueue(MockResponse().setBody(envelope(invalid.toString()))) }
            val settings = ReplySettings.fromInput(server.url("/v1").toString(), "test-key", "chat-model")
            val error = try {
                ReportAnalyzer.analyze(sample(), "林", settings, ReplyHttpClient(recordUsage = { _, _ -> }))
                error("invalid report accepted")
            } catch (e: ReplyRequestFailure) { e }
            assertEquals(2, server.requestCount)
            assertEquals(1, error.retryCount)
            assertEquals("initiative.score", error.reportField)
            assertTrue(error.message.orEmpty().contains("initiative.score 应为 0-100 的整数，实际收到 \"73 分\""))
            assertTrue(error.message.orEmpty().contains("已重试 1 次"))
            server.takeRequest()
            val correction = JSONObject(server.takeRequest().body.readUtf8()).getJSONArray("messages")
                .getJSONObject(0).getString("content")
            assertTrue(correction.contains("initiative.score"))
            assertFalse(correction.contains("73 分"))
        }
    }

    @Test fun relaxedRetryStillRejectsAllInventedEvidenceAndDoesNotInventIds() {
        val raw = insufficientFindings().put("summary", claim().put("evidence_ids", JSONArray().put("made-up-id")))
        val error = assertThrows(ReplyRequestFailure::class.java) { ReportAnalyzer.parse(envelope(raw.toString()), sample(), relaxed = true) }
        assertEquals(ReplyFailureKind.REPORT_VALIDATION, error.kind)
        assertEquals("summary.evidence_ids", error.reportField)
        assertTrue(error.message.orEmpty().contains("made-up-id"))
    }

    @Test fun truncatedFirstOutputCanRecoverOnTheSecondAttempt() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(envelope(findings().toString().dropLast(1))))
            server.enqueue(MockResponse().setBody(envelope(findings().toString())))
            val settings = ReplySettings.fromInput(server.url("/v1").toString(), "test-key", "chat-model")
            val report = ReportAnalyzer.analyze(sample(), "林", settings, ReplyHttpClient(recordUsage = { _, _ -> }))
            assertEquals(2, server.requestCount)
            assertEquals(100, report.findings.getJSONObject("initiative").getInt("score"))
        }
    }

    @Test fun partialAcceptanceDoesNotTriggerAnExtraModelRequest() = runBlocking {
        val partial = findings().apply {
            getJSONObject("initiative").put("score", "73 分")
            getJSONObject("summary").put("evidence_ids", JSONArray().put("wrong-id").put(first.toString()))
        }
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(envelope(partial.toString())))
            val settings = ReplySettings.fromInput(server.url("/v1").toString(), "test-key", "chat-model")
            val report = ReportAnalyzer.analyze(sample(), "林", settings, ReplyHttpClient(recordUsage = { _, _ -> }))
            assertEquals(1, server.requestCount)
            assertTrue(report.findings.isNull("initiative"))
            assertEquals(first.toString(), report.findings.getJSONObject("summary").getJSONArray("evidence_ids").getString(0))
        }
    }

    @Test fun groupSymmetryNeedsSelfAndOneOtherSpeakerAndTriangleTypeNeedsAllAxes() {
        val group = sample().copy(talker = "room@chatroom", messages = sample().messages.mapIndexed { index, message ->
            message.copy(speaker = if (index == 3) "其他成员" else message.speaker)
        })
        val raw = findings().apply {
            getJSONObject("symmetry").put("evidence_ids", refs().put((first + 3).toString()))
            getJSONObject("sternberg").put("type", claim())
        }
        val checked = ReportAnalyzer.parse(envelope(raw.toString()), group)
        assertTrue(checked.isNull("symmetry"))
        assertTrue(checked.getJSONObject("sternberg").isNull("type"))
        assertEquals(7, checked.getJSONObject("sternberg").getJSONObject("intimacy").getInt("score"))
        val reasons = checked.getJSONObject("insufficient_reasons")
        assertTrue(reasons.getString("symmetry").contains("对方人数 2"))
        assertTrue(reasons.getString("sternberg.type").contains("三个有效的维度分数"))
    }

    @Test fun relaxedWrappersStillRejectDuplicateKeysAndNonObjectRoots() {
        for (content in listOf("```json\n{\"summary\":null,\"summary\":null}\n```", "[]", "true", "\"text\"")) {
            assertThrows(ReplyRequestFailure::class.java) { ReportAnalyzer.parse(envelope(content), sample(), relaxed = true) }
        }
    }

    @Test fun strictReportJsonReportsIncompleteObjectsArraysAndStringsAsTruncated() {
        for (text in listOf("{", "{\"key\"", "{\"key\":", "{\"key\":[", "{\"key\":\"unfinished", "{\"key\":\"\\u12", "{\"key\":nu")) {
            assertEquals(text, ReplyFailureKind.TRUNCATED,
                assertThrows(ReplyRequestFailure::class.java) { ReportJson(text).read() }.kind)
        }
        for (text in listOf("{\"key\":1,}", "{bare:1}", "{\"key\":null} trailing", "{\"key\":null,\"key\":null}")) {
            assertEquals(text, ReplyFailureKind.REPORT_JSON,
                assertThrows(ReplyRequestFailure::class.java) { ReportJson(text).read() }.kind)
        }
    }

    @Test fun renderedPairContainsScalesCitationsAndSpecificNullReasonsAndEscapesFreeText() = runBlocking {
        val content = findings().apply { getJSONObject("summary").put("text", "</p><script>alert(1)</script>") }
        val checked = ReportAnalyzer.parse(envelope(content.toString()), sample())
        val report = ReportResult("../friend", "小林 <&>", 12345, recent, 42, 42, "test<&>", checked)
        val files = temp.newFolder()
        val htmlFile = ReportStore.save(files, report)
        val dir = htmlFile.parentFile!!
        assertEquals(File(files, "reports"), dir.parentFile)
        assertTrue(dir.name.matches(Regex("[a-f0-9]{64}")))
        assertEquals(setOf("12345.html", "12345.json"), dir.list()!!.toSet())
        val html = htmlFile.readText()
        assertEquals(3, Regex("class=\"ticks\"").findAll(html).count())
        val dots = html.substringAfter("<div class=\"dots\"").substringBefore("</div>")
        assertEquals(10, Regex("<i[ >]").findAll(dots).count())
        assertEquals(7, Regex("class=\"on\"").findAll(dots).count())
        for (label in listOf("0</span><span>50</span><span>100", "数据不足", "双方未谈到长期安排", "高风险", "中风险", "低风险",
            "停止做", "开始做", "止损红线", "小林 &lt;&amp;&gt;", "&lt;script&gt;", "test&lt;&amp;&gt;", "#$first",
            "width=device-width", "prefers-color-scheme:dark")) assertTrue(label, html.contains(label))
        assertTrue(html.contains("<script type=\"application/json\" id=\"evidence-data\">"))
        assertFalse(html.contains("<script>alert"))
        for (unsafe in listOf("http://", "https://", "<link", "@import", "url(")) assertFalse(unsafe, html.contains(unsafe))
        val json = JSONObject(File(dir, "12345.json").readText())
        assertEquals(42, json.getInt("actual_count"))
        assertEquals(first.toString(), json.getJSONObject("summary").getJSONArray("evidence_ids").get(0))

        // Simulate a stopped writer after HTML publication. Existing complete pairs survive recovery and concurrent saves.
        File(dir, ".pending").writeText("12346")
        File(dir, "12346.html").writeText("partial")
        val saved = (1..2).map { async(Dispatchers.IO) { ReportStore.save(files, report) } }.awaitAll()
        assertEquals(setOf("12346", "12347"), saved.map { it.nameWithoutExtension }.toSet())
        for (file in saved) {
            val stamp = file.nameWithoutExtension
            assertEquals(stamp.toLong(), JSONObject(File(dir, "$stamp.json").readText()).getLong("created_at"))
            assertTrue(file.readText().contains("关系分析报告"))
        }
        assertEquals(6, dir.list()!!.size)
        assertThrows(Exception::class.java) { ReportStore.save(files, report.copy(findings = JSONObject())) }
        assertEquals(6, dir.list()!!.size)
    }

    @Test fun moduleImportReads4aJsonAndRetriesWithoutDuplicatingOrOverwritingACollision() {
        val host = temp.newFolder()
        val module = temp.newFolder()
        val data = findings().apply { getJSONObject("summary").put("text", "双方约定了见面。还商量了时间。") }
        val result = ReportResult("friend", "小林", 12345, recent, 42, 42, "model", data)
        val source = ReportStore.save(host, result)
        val dir = source.parentFile!!
        val json = File(dir, "12345.json").readText()
        val firstId = ReportStore.receive(module, dir.name, json)
        assertEquals(source.readText(), firstId.file(module, "html").readText())
        assertEquals(firstId, ReportStore.receive(module, dir.name, json))
        val collision = JSONObject(json).put("contact", "林同学").toString()
        val nextId = ReportStore.receive(module, dir.name, collision)
        assertEquals(firstId.copy(stamp = firstId.stamp + 1), nextId)
        assertEquals(nextId, ReportStore.receive(module, dir.name, collision))
        val rows = ReportStore.list(module)
        assertEquals(listOf(nextId, firstId), rows.map { it.id })
        assertEquals(listOf("林同学", "小林"), rows.map { it.contact })
        assertEquals("最近 300 条", rows.first().range)
        assertEquals(42, rows.first().count)
        assertEquals("双方约定了见面。", rows.first().summary)
        ReportStore.delete(host, firstId)
        assertTrue(ReportStore.list(host).isEmpty())
        ReportStore.delete(module, firstId)
        ReportStore.delete(module, firstId)
        for (ext in listOf("html", "json")) assertFalse(firstId.file(module, ext).exists())
        assertEquals(listOf(nextId), ReportStore.list(module).map { it.id })
    }

    @Test fun historyHandlesInsufficientEvidenceAndSkipsIncompleteCorruptOrRedirectedPairs() {
        val files = temp.newFolder()
        val reason = "本次只有 3 条可用消息，关系分析至少需要 10 条。"
        val data = findings().put("summary", JSONObject.NULL)
        data.getJSONObject("insufficient_reasons").put("summary", "缺少对方回应。")
        val result = ReportResult("friend", "小林", 1700000000000, recent, 3, 3, null, data, reason)
        val file = ReportStore.save(files, result)
        ReportStore.save(files, result.copy(insufficientReason = null, createdAt = result.createdAt + 1))
        val dir = file.parentFile!!
        File(dir, "1.json").writeText("{}")
        File(dir, "2.html").writeText("uncommitted")
        File(dir, "3.html").writeText("bad pair")
        File(dir, "3.json").writeText("{")
        File(dir, ".pending").writeText("5")
        val interruptedDelete = File(dir, "5.html").apply { writeText("removal interrupted after JSON unlink") }
        val outside = temp.newFile()
        Files.createSymbolicLink(File(dir, "4.html").toPath(), outside.toPath())
        File(dir, "4.json").writeText(result.toJson().put("created_at", 4L).toString())
        assertNull(ReportId.parse("../reports", "1"))
        assertNull(ReportId.parse(dir.name, "../3"))
        assertNull(ReportId.parse(dir.name, "-1"))
        assertNull(ReportId.parse(dir.name, "01"))
        assertThrows(IllegalArgumentException::class.java) { ReportStore.open(files, ReportId(dir.name, 4)) }
        val rows = ReportStore.list(files)
        assertFalse(interruptedDelete.exists())
        assertEquals(listOf("缺少对方回应。", reason), rows.map { it.summary })
        assertTrue(rows.first().title.startsWith("小林 · "))
    }

    @Test fun conversationHistoryFiltersByTalkerEvenWhenContactsHaveTheSameName() {
        val files = temp.newFolder()
        val report = ReportResult("friend-a", "小林", 1000, recent, 42, 42, "model", findings())
        ReportStore.save(files, report)
        ReportStore.save(files, report.copy(talker = "friend-b"))
        ReportStore.save(files, report.copy(createdAt = 2000))

        val first = ReportStore.list(files, "friend-a")
        val other = ReportStore.list(files, "friend-b").single()
        assertEquals(listOf(2000L, 1000L), first.map { it.id.stamp })
        assertFalse(other.id in first.map { it.id })
        assertEquals((first + other).toSet(), ReportStore.list(files).toSet())
        assertTrue(ReportStore.list(files, "no-reports").isEmpty())
        first.forEach { ReportStore.delete(files, it.id) }
        assertTrue(ReportStore.list(files, "friend-a").isEmpty())
        assertEquals(listOf(other), ReportStore.list(files))
    }

    @Test fun oldReportUsesTheCurrentViewerThemeAndStandaloneHtmlKeepsItsOwnInsets() {
        val files = temp.newFolder()
        val report = ReportResult("friend", "小林", 12345, recent, 42, 42, "model", findings())
        val saved = ReportStore.save(files, report)
        val standalone = saved.readText()
        assertTrue(standalone.contains("prefers-color-scheme:dark"))
        assertTrue(standalone.contains("--page-padding:12px 16px"))
        saved.writeText("<html><body>旧版白底</body></html>")
        val row = ReportStore.list(files).single()
        for ((dark, background) in listOf(false to "#FFFFFF", true to "#1E1F22")) {
            val (title, html) = ReportStore.forDisplay(files, row.id, dark)
            assertEquals(row.title, title)
            assertTrue(html.contains("--bg:$background;"))
            assertTrue(html.contains("--page-padding:0}"))
            assertTrue(html.contains("双方确认了时间"))
            assertFalse(html.contains("旧版白底"))
        }
        assertEquals("<html><body>旧版白底</body></html>", saved.readText())
    }

    @Test fun downloadUsesSafeContactNamePreservesTheOriginalHtmlAndKeepsRepeatedCopies() {
        val files = temp.newFolder()
        val downloads = temp.newFolder()
        val result = ReportResult("friend", "../林/同学:*?", 12345, recent, 42, 42, "model", findings())
        ReportStore.save(files, result)
        val report = ReportStore.list(files).single()
        val name = ReportDownloads.filename(report)
        assertTrue(name.startsWith("yanwai-report-_林_同学___-") && name.endsWith(".html"))
        assertFalse(name.contains('/'))
        val html = report.html.readText()
        val first = ReportDownloads.copyToDirectory(html, downloads, name)
        val second = ReportDownloads.copyToDirectory(html, downloads, name)
        assertEquals(name, first.name)
        assertEquals("${name.removeSuffix(".html")} (1).html", second.name)
        assertArrayEquals(html.toByteArray(Charsets.UTF_8), first.readBytes())
        ReportStore.delete(files, report.id)
        // 产物被删后导出在读取阶段失败（save() 先 readText 再落地）。
        assertThrows(java.io.IOException::class.java) { report.html.readText() }
        assertEquals(setOf(first, second), downloads.listFiles()!!.toSet())
        assertArrayEquals(first.readBytes(), second.readBytes())
    }

    @Test fun wholeNullSectionsRetainTheirReasonsAndEmptyDangerIsDistinctFromUnknown() {
        val empty = JSONObject().put("insufficient_reasons", JSONObject())
        val reasons = empty.getJSONObject("insufficient_reasons")
        for (key in findings().keys().asSequence().filter { it != "insufficient_reasons" }) {
            empty.put(key, JSONObject.NULL)
            reasons.put(key, "只有一方提及此事，缺少对方的回应")
        }
        fun render() = ReportHtml.render(ReportResult("friend", "林", 12345, recent, 10, 10, "model",
            ReportAnalyzer.parse(envelope(empty.toString()), sample())))
        assertEquals(10, Regex("只有一方提及此事").findAll(render()).count())
        assertFalse(render().contains("未列出有证据支持的危险信号"))
        empty.put("danger", JSONArray())
        reasons.remove("danger")
        assertTrue(render().contains("未列出有证据支持的危险信号"))
    }
}
