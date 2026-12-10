package dev.jev.wechatmood.memory

import dev.jev.wechatmood.hook.MessageMetadata
import dev.jev.wechatmood.reply.FilledReplyEvidence
import dev.jev.wechatmood.reply.ReplyHistoryQuery
import dev.jev.wechatmood.reply.parseMessageCount
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.sql.DriverManager
import java.nio.ByteBuffer

class ManualTidyTest {
    private fun sample(id: Long, text: String = "消息$id") = ContactSample(
        MemoryMessage(id, 10_000 - id, "我", text), true, null, null, "text", 100_000)

    @Test fun mergeSelectsNewestIdsAndOnlyAcknowledgesTheQueuedCopyOnSuccess() {
        val pending = ConversationQueue().append(95, listOf(sample(1), sample(89), sample(95, "队列原文")))
        val records = listOf(sample(95), sample(94), sample(94), sample(99), sample(100))
        val reserved = setOf(100L)
        for (track in LearningTrack.entries) {
            val selection = ManualTidy.select(pending.flush(4, reserved), records, 4, reserved)
            assertEquals(4, selection.count)
            val batch = selection.batch(20)
            assertEquals(setOf(89L, 94L, 95L, 99L), batch.messages().map { it.id }.toSet())
            assertEquals("消息95", batch.messages().single { it.id == 95L }.text)
            // A normal capture of a history-only ID can arrive while the model is working.
            val arrived = selection.copy(queue = selection.queue.append(102, listOf(sample(94), sample(102))))
            val firstPart = batch.fitting { it.samples.size <= 2 }
            val partial = arrived.finished(firstPart)
            val row = JSONObject()
            partial.saveHistory(row, track)
            val retry = ManualTidy.read(ConversationQueue.read(partial.queue.failed(1, "网络错误").json()), row, track)
            val rest = retry.batch(20)
            assertEquals(batch.messages().map { it.id }.toSet(),
                (firstPart.messages() + rest.messages()).map { it.id }.toSet())
            assertEquals(4, firstPart.messages().size + rest.messages().size)
            val done = retry.finished(rest)
            assertEquals(listOf(1L, 94L, 102L), done.queue.pending.map { it.sent.id })
            assertEquals(setOf(89L, 95L), done.queue.receipts.keys)
            assertEquals(102L, done.queue.cursor)
            done.saveHistory(row, track)
            assertFalse(row.has(track.historyField))
            assertTrue(done.queue.manualIds.isEmpty())
        }
    }

    @Test fun historyOnlyUsesAll87AndLeavesCaptureUntouchedAcrossBatches() {
        val queue = ConversationQueue(cursor = 200, receipts = mapOf(12L to 0L))
        for (track in LearningTrack.entries) {
            var work = ManualTidy.select(queue.flush(100), (1L..87L).map { sample(it) }, 100, emptySet())
            assertEquals(87, work.count)
            assertTrue(work.queue.pendingDetails().isEmpty())
            val sent = mutableListOf<Long>()
            val row = JSONObject()
            while (work.queue.ready(0, allowAutomatic = false, hasManualHistory = work.history.isNotEmpty())) {
                work.saveHistory(row, track)
                val started = work.queue.started(hasManualHistory = true)
                work = ManualTidy.read(ConversationQueue.read(started.json()), row, track)
                val part = work.batch(20).fitting { it.samples.size <= 17 }
                sent.addAll(part.messages().map { it.id })
                work = work.finished(part)
            }
            assertEquals((1L..87L).toList(), sent.sorted())
            assertEquals(queue, work.queue)
            assertTrue(work.history.isEmpty())
        }
        assertEquals(0, ManualTidy.select(queue.flush(200), emptyList(), 200, emptySet()).count)
    }

    @Test fun newlyReservedHistoryIdsCauseAnotherReadOnlyWhenOlderRowsCouldFillTheSelection() {
        val queue = ConversationQueue().flush(3)
        val fetched = listOf(sample(9), sample(8), sample(7))
        val reserved = setOf(9L)
        val short = ManualTidy.select(queue, fetched, 3, reserved)
        assertEquals(2, short.count)
        assertTrue(short.needsOlderHistory(3, fetched, reserved))
        val older = listOf(sample(8), sample(7), sample(6))
        val full = ManualTidy.select(queue, older, 3, reserved)
        assertEquals(3, full.count)
        assertFalse(full.needsOlderHistory(3, older, reserved))
        assertFalse(short.needsOlderHistory(3, older.take(2), reserved))
    }

    private fun message(id: Long, sent: Int = 0, talker: String = "chat") =
        MessageMetadata(1, sent, "消息$id", talker, id, 10_000L - id, serverId = id + 100)

    private fun withHistory(rows: List<MessageMetadata>, inspect: (java.sql.Connection) -> Unit = {},
        test: (ReplyHistoryQuery) -> Unit) {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            db.createStatement().use { it.execute("CREATE TABLE message (msgId INTEGER, type INTEGER, isSend INTEGER, " +
                "content TEXT, talker TEXT, createTime INTEGER, imgPath TEXT, msgSvrId INTEGER)") }
            db.prepareStatement("INSERT INTO message VALUES (?, ?, ?, ?, ?, ?, ?, ?)").use { insert ->
                for (row in rows) {
                    insert.setLong(1, row.messageId); insert.setInt(2, row.type); insert.setInt(3, row.isSend)
                    insert.setString(4, row.content); insert.setString(5, row.talker); insert.setLong(6, row.createdAt)
                    insert.setString(7, row.imagePath); insert.setLong(8, row.serverId); insert.addBatch()
                }
                insert.executeBatch()
            }
            inspect(db)
            test(ReplyHistoryQuery { sql, args ->
                db.prepareStatement(sql).use { query ->
                    args.forEachIndexed { index, arg -> query.setString(index + 1, arg) }
                    query.executeQuery().use { cursor ->
                        buildList {
                            while (cursor.next()) add(MessageMetadata(cursor.getInt("type"), cursor.getInt("isSend"),
                                cursor.getString("content"), cursor.getString("talker"), cursor.getLong("msgId"),
                                cursor.getLong("createTime"), cursor.getString("imgPath"), cursor.getLong("msgSvrId")))
                        }
                    }
                }
            })
        }
    }

    @Test fun databasePagesSupply500EligibleOwnTextsAndSkipVerbatimUnsentAndOtherChats() {
        val rows = (1L..1_100L).map { message(it, (it % 2L).toInt()) } +
            listOf(message(1101, 1).copy(serverId = 0), message(1102, 1, "other"), message(1103, 1))
        val fills = FilledReplyEvidence().apply { filled("chat", "消息1103", 8_000) }
        withHistory(rows) { db ->
            val result = TidyHistoryReader.read("chat", LearningTrack.STYLE, 500, setOf(1099L), db, fills,
                voiceText = { error("text only") })
            assertTrue(result.available)
            val ids = result.rows.map { it.sent.id }
            assertEquals((1097L downTo 99L step 2).toList(), ids)
            assertTrue(result.rows.all { it.authored && it.sent.speaker == "我" })
        }
    }

    @Test fun profileUsesBothSidesAndAvailableVoiceTextWithoutCountingMissingMedia() {
        val talker = "room@chatroom"
        val rows = listOf(message(1, 0, talker).copy(content = "bob:\n你好"), message(2, 1, talker),
            message(3, 0, talker).copy(type = 3), message(4, 0, talker).copy(type = 34, imagePath = "voice4"),
            message(5, 0, talker).copy(type = 34), message(6, 0, talker).copy(content = "   "))
        withHistory(rows) { db ->
            val result = TidyHistoryReader.read(talker, LearningTrack.PROFILE, 10, emptySet(), db,
                FilledReplyEvidence(), { if (it.id == 4L) "明天见" else null })
            assertTrue(result.available)
            assertEquals(listOf(4L, 2L, 1L), result.rows.map { it.sent.id })
            assertTrue(result.rows.first().sent.voice)
            assertEquals("明天见", result.rows.first().sent.text)
            assertEquals("群成员 · bob", result.rows.last().sent.speaker)
            assertEquals("你好", result.rows.last().sent.text)
            assertTrue(result.rows.all { it.sent.previousId == 0L })
        }
    }

    @Test fun unavailableHistoryIsDistinguishableFromAnEmptyConversation() {
        fun read(db: ReplyHistoryQuery) = TidyHistoryReader.read("chat", LearningTrack.PROFILE, 200,
            emptySet(), db, FilledReplyEvidence(), { null })
        assertEquals(TidyHistoryReader.Result(emptyList(), true), read { _, _ -> emptyList() })
        assertEquals(TidyHistoryReader.Result(emptyList(), false), read { _, _ -> error("closed") })
        assertEquals(TidyHistoryReader.Result(emptyList(), false), read { _, _ -> listOf(message(8, 0, "other")) })
    }

    @Test fun loadedPageFallbackKeepsTrackAndAuthorshipRules() {
        val records = listOf(message(6, 1).copy(serverId = 0), message(5, 1, "other"),
            message(4, 1), message(3, 1), message(2, 1), message(1))
        val fills = FilledReplyEvidence().apply {
            filled("chat", "消息4", 9_000)
            filled("chat", "候选", 8_000)
            edited("chat", "候选", 8_000, "消息3")
        }
        val style = TidyHistoryReader.samples("chat", LearningTrack.STYLE, records, setOf(2L), fills, { null })
        assertEquals(listOf(3L), style.map { it.sent.id })
        assertEquals("候选", style.single().sent.candidateBeforeEdit)
        val profile = TidyHistoryReader.samples("chat", LearningTrack.PROFILE, records, setOf(2L), fills, { null })
        assertEquals(listOf(4L, 3L, 1L), profile.map { it.sent.id })
        assertFalse(profile.first().authored)
    }

    @Test fun customLimitsIncludeBothEndpoints() {
        assertEquals(listOf(10, 20, 50, 100, 300), ManualTidy.OPTIONS)
        for (n in listOf(1, 101, 499, 500, 501, 9999, 10000)) assertEquals(n, parseMessageCount(" $n ", ManualTidy.MAX_MESSAGES))
        for (s in listOf("", " ", "0", "10001", "1.5", "+1", "-1", "1e2", "十", "9".repeat(20)))
            assertThrows(IllegalArgumentException::class.java) { parseMessageCount(s, ManualTidy.MAX_MESSAGES) }
        assertEquals("请输入 1–10000 之间的整数", assertThrows(IllegalArgumentException::class.java) {
            parseMessageCount("10001", ManualTidy.MAX_MESSAGES)
        }.message)
    }

    @Test fun independentThresholdsMigrateOnceAndDriveOnlyTheirOwnQueues() {
        val style = LearningTrack.STYLE
        val profile = LearningTrack.PROFILE
        val prefs = mutableMapOf("style_learn_threshold" to 200, "profile_learning_threshold" to 100)
        fun read(track: LearningTrack) = ContactLearning.threshold(track, prefs::get)
        fun save(track: LearningTrack, value: Int) = ContactLearning.updateThreshold(track, value, prefs::get) { key, n ->
            if (n == null) prefs.remove(key) else prefs[key] = n
        }
        assertEquals(200, read(style))
        assertEquals(100, read(profile))
        prefs["shared_learn_threshold"] = 200
        assertEquals(200, read(profile))
        save(profile, 10)
        assertEquals(10, prefs["profile_learn_threshold"])
        assertEquals(200, read(style))
        val queue = ConversationQueue().append(10, (1L..10L).map { sample(it) })
        assertTrue(queue.ready(0, read(profile)))
        assertFalse(queue.ready(0, read(style)))
        save(style, 0)
        assertEquals(0, prefs["style_learn_threshold"])
        val reopened = prefs.toMap()
        assertEquals(0, ContactLearning.threshold(style, reopened::get))
        assertEquals(10, ContactLearning.threshold(profile, reopened::get))
        assertFalse(prefs.containsKey("shared_learn_threshold"))
    }

    @Test fun allThresholdRoundTripsAndDrainsTheWholeAvailableQueue() {
        val all = ContactLearning.threshold(LearningTrack.PROFILE, mapOf("shared_learn_threshold" to 0, "learning_threshold" to 50)::get)
        assertEquals(ConversationQueue.ALL_THRESHOLD, all)
        assertEquals("自动整理条数:全部", ConversationQueue.thresholdLabel(all))
        assertEquals(listOf(10, 20, 30, 50, all), ConversationQueue.THRESHOLD_OPTIONS)
        assertEquals(10, ContactLearning.threshold(LearningTrack.PROFILE, mapOf("learning_threshold" to 0)::get))
        assertFalse(ConversationQueue().ready(0, all))
        assertTrue(ConversationQueue(pending = listOf(sample(1))).ready(0, all))
        val backlog = (1L..350).map { sample(it) }
        val started = ConversationQueue().append(350, backlog).started(all)
        val arrived = started.append(351, listOf(sample(351)))
        assertEquals(backlog, arrived.batch(all).samples)
        val first = arrived.batch(all).copy(samples = backlog.take(25))
        val rest = ConversationQueue.read(arrived.finished(first).json()).started(all)
        assertEquals(backlog.drop(25), rest.batch(all).samples)
        val last = rest.finished(rest.batch(all)).started(all)
        assertEquals(listOf(sample(351)), last.batch(all).samples)
        assertFalse(last.finished(last.batch(all)).ready(0, all))
    }

    @Test fun allChatCountIncludesHistoryOutsidePendingAndMatchesTheSelection() {
        val queue = ConversationQueue().append(1250, listOf(sample(3, "队列原文"), sample(1250)))
        val pending = queue.flush(0)
        assertEquals(setOf(3L, 1250L), pending.manualIds)
        withHistory((1L..1240).map { message(it, 1) }) { db ->
            for (track in LearningTrack.entries) {
                val reserved = setOf(1239L)
                val history = TidyHistoryReader.read("chat", track, ManualTidy.MAX_MESSAGES, reserved, db, FilledReplyEvidence(), { null })
                val menuIds = TidyChoices(queue.pending.map { TidySize.of(it.sent, track) }, history.sizes(track).rows, track, reserved)
                    .recentIds(ManualTidy.MAX_MESSAGES)
                val work = ManualTidy.select(pending, history.rows, ManualTidy.MAX_MESSAGES, reserved)
                assertEquals(1240, work.count)
                val batch = work.batch(20)
                assertEquals(menuIds.toSet(), batch.messages().map { it.id }.toSet())
                assertEquals(work.count, batch.messages().size)
                assertEquals("消息3", batch.messages().single { it.id == 3L }.text)
                assertFalse(1239L in menuIds)
            }
        }
    }

    @Test fun customSelectionReadsExactlyTheNewest10000Ids() {
        val limit = ManualTidy.MAX_MESSAGES
        withHistory((1L..10_100).map { message(it).copy(createdAt = 20_000 - it) }) { db ->
            val history = TidyHistoryReader.read("chat", LearningTrack.PROFILE, limit, emptySet(), db, FilledReplyEvidence(), { null })
            assertEquals((10_100L downTo 101).toList(), history.rows.map { it.sent.id })
            val queue = ConversationQueue().append(10_101, listOf(sample(1), sample(2_500), sample(10_101))).flush(limit)
            val work = ManualTidy.select(queue, history.rows, limit, emptySet())
            assertEquals(limit, work.count)
            assertEquals(setOf(2_500L), work.queue.manualIds)
            assertEquals((101L..10_100).toSet(), work.batch(20).messages().map { it.id }.toSet())
        }
    }

    @Test fun databaseThenQueueThenPageUseTheSameIdsForPreviewAndSubmission() {
        val track = LearningTrack.PROFILE
        val queue = ConversationQueue().append(90, listOf(sample(11, "队列文字"), sample(90)))
        val rows = listOf(sample(11, "同条消息的原文"), sample(10))
        for (database in listOf(true, false)) {
            val choices = TidyChoices(queue.pending.map { TidySize.of(it.sent, track) }, rows.map { TidySize.of(it.sent, track) },
                track, databaseAvailable = database)
            for (limit in 1..3) {
                val expected = (if (database) listOf(11L, 10L, 90L) else listOf(90L, 11L, 10L)).take(limit)
                val work = ManualTidy.select(queue.flush(0), rows, limit, emptySet(), databaseAvailable = database)
                val batch = work.batch(20, track)
                assertEquals(expected, choices.recentIds(limit))
                assertEquals(expected.toSet(), batch.messages().map { it.id }.toSet())
                val expectedText = if (database) "同条消息的原文" else "队列文字"
                if (11L in expected) assertEquals(expectedText, batch.messages().single { it.id == 11L }.text)
                assertEquals(TidyEstimate.of(batch.samples.map { TidySize.of(it.sent, track) }, track), choices.estimate(limit))
                assertEquals(queue.pending.map { it.sent.id }.intersect(expected.toSet()), work.finished(batch).queue.receipts.keys)
            }
        }
    }

    @Test fun databaseWindowsFitWhenQueuedCopiesCarryObservedPredecessors() {
        val track = LearningTrack.PROFILE
        val originals = (1L..1600L).map { sample(it, "数据库正文".repeat(12)) }
        val captured = originals.map { it.copy(sent = it.sent.copy(previousId = it.sent.id - 1, text = "旧内容")) }
        val queue = ConversationQueue().append(1600, captured)
        val windows = TidyChoices(captured.map { TidySize.of(it.sent, track) }, originals.map { TidySize.of(it.sent, track) }, track).full().windows
        assertTrue(windows.size > 1)
        var after = 0L
        for (window in windows) {
            val work = requireNotNull(FullTidy(listOf(window), after, emptySet()).selection(queue, originals))
            val batch = work.batch(20, track)
            assertEquals(window.count, batch.samples.size)
            assertTrue(batch.messages().all { it.text == "数据库正文".repeat(12) })
            assertEquals(window, TidyWindow.membership(batch.messages().map { it.id }))
            after = window.upTo
        }
    }

    @Test fun fullHistoryPagesPast10000AndLoadsOnlyTheResumedIdRange() {
        val total = 18_342L
        val cutoff = 12_000L
        val records = (1L..total).map { message(it, 1).copy(createdAt = total + 1 - it) } +
            listOf(message(total + 1).copy(type = 3, createdAt = 1), message(total + 2, talker = "other").copy(createdAt = 2))
        withHistory(records, inspect = { database ->
            database.prepareStatement(TidyHistoryReader.CHAT_COUNT_SQL).use { statement ->
                statement.setString(1, "chat")
                statement.executeQuery().use { cursor ->
                    assertTrue(cursor.next())
                    assertEquals(total + 1, cursor.getLong(1)) // includes the image, excludes the other chat
                    assertEquals(total + 1, cursor.getLong(2))
                }
            }
        }) { db ->
            val track = LearningTrack.STYLE
            val sizes = mutableListOf<TidySize>()
            val fills = FilledReplyEvidence()
            var through = Long.MAX_VALUE
            do {
                val page = TidyHistoryReader.read("chat", track, TidySize.PAGE, emptySet(), db, fills, { null }, through = through)
                assertTrue(page.available)
                sizes += page.rows.map { TidySize.of(it.sent, track) }
                if (page.rows.isNotEmpty()) through = page.rows.minOf { it.sent.id } - 1
            } while (page.rows.size == TidySize.PAGE)
            val menu = TidyChoices(emptyList(), sizes, track)
            assertEquals(total.toInt(), menu.full().count)
            val seen = (cutoff - 2047..cutoff).toSet()
            val remaining = menu.full(seen)
            assertEquals(total.toInt() - seen.size, remaining.count)
            assertTrue(remaining.windows.first().upTo < cutoff)
            val firstAfterCutoff = remaining.windows.indexOfFirst { it.upTo > cutoff }
            val next = remaining.windows[firstAfterCutoff]
            val after = remaining.windows[firstAfterCutoff - 1].upTo
            val history = TidyHistoryReader.read("chat", track, ManualTidy.MAX_MESSAGES, seen,
                db, fills, { null }, after = after, through = next.upTo)
            val run = FullTidy(remaining.windows.drop(firstAfterCutoff), after, seen)
            val work = requireNotNull(run.selection(ConversationQueue(), history.rows))
            assertEquals((after + 1..next.upTo).filterNot { it in seen }, work.batch(20, track).samples.map { it.sent.id })
            assertNull(run.selection(ConversationQueue(), history.rows.drop(1)))
        }
    }

    @Test fun indexedHistoryTransferReadsLargeSelectionsAndLegacyJson() {
        val rows = (1L..1_240).map { sample(it, "第 $it 条\n带引号的原文“🙂”") }
        val json = rows.map { it.json().toString() }
        fun bytes(lines: List<String>) = ByteBuffer.wrap(lines.joinToString(",", "[", "]").toByteArray())
        val sizes = json.map { it.toByteArray().size }.toIntArray()
        assertEquals(rows, TidyHistoryTransfer.decode(bytes(json), sizes))
        assertEquals(rows.take(20), TidyHistoryTransfer.decode(bytes(json.take(20)), null))
        assertThrows(IllegalArgumentException::class.java) { TidyHistoryTransfer.decode(bytes(json), sizes.copyOf(20)) }
    }

    @Test fun longOriginalsShrinkTheWindowAndSurviveHistoryTransferAndQueueOverlap() {
        val profile = LearningTrack.PROFILE
        val body = "很长的一段原话".repeat(1200)
        withHistory((1L..32L).map { message(it).copy(content = body) }) { db ->
            val sizes = TidyHistoryReader.read("chat", profile, 100, emptySet(), db, FilledReplyEvidence(),
                { null }, sizesOnly = true)
            assertTrue(sizes.rows.isEmpty())
            val history = TidyHistoryReader.read("chat", profile, 100, emptySet(), db, FilledReplyEvidence(), { null })
            val original = history.rows.last()
            assertEquals(body, original.sent.text)
            val cut = original.copy(sent = original.sent.copy(text = body.take(2000), complete = false))
            val queue = ConversationQueue().append(1, listOf(cut))
            val estimate = TidyChoices(listOf(TidySize.of(cut.sent, profile)), sizes.sizes(profile).rows, profile).full()
            assertEquals(32, estimate.count)
            assertTrue(estimate.windows.size > 1)
            val rows = history.rows.map { it.json().toString() }
            val wire = ByteBuffer.wrap(rows.joinToString(",", "[", "]").toByteArray())
            val decoded = TidyHistoryTransfer.decode(wire, rows.map { it.toByteArray().size }.toIntArray())
            val row = JSONObject()
            val run = FullTidy.start(row, profile, estimate.windows, emptySet(), false, 0, 0, 1)
            val work = requireNotNull(run.selection(queue, decoded))
            work.saveHistory(row, profile)
            val loaded = ManualTidy.read(ConversationQueue.read(work.queue.json()), row, profile)
            val batch = loaded.batch(20, profile)
            assertEquals(estimate.windows.first().count, batch.samples.size)
            assertTrue(batch.messages().all { it.complete && it.text == body })
        }
    }
}
