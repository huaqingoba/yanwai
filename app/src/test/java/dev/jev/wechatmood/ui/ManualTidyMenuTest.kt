package dev.jev.wechatmood.ui

import dev.jev.wechatmood.memory.FullTidy
import dev.jev.wechatmood.memory.ContactSample
import dev.jev.wechatmood.memory.ConversationQueue
import dev.jev.wechatmood.memory.LearningTrack
import dev.jev.wechatmood.memory.ManualTidy
import dev.jev.wechatmood.memory.MemoryMessage
import dev.jev.wechatmood.memory.TidyChoices
import dev.jev.wechatmood.memory.TidySize
import dev.jev.wechatmood.memory.TidyEstimate
import dev.jev.wechatmood.memory.TidyWindow
import dev.jev.wechatmood.memory.TidySizePage
import dev.jev.wechatmood.usage.ModelPrice
import dev.jev.wechatmood.usage.PriceCurrency
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class ManualTidyMenuTest {
    private val source = File("src/main/java/dev/jev/wechatmood/ui/ManualTidyMenu.kt").readText()
    private val track = LearningTrack.PROFILE
    private val messages = (1L..15).map { id ->
        ContactSample(MemoryMessage(id, id, "对方", "消息$id"), false, null, null, "text", 100)
    }

    @Test fun popupItemsDisplayPriceAndTokensAndSeparateResumeFromAll() {
        val limit = 10
        val estimate = TidyChoices(messages.map { TidySize.of(it.sent, track) }, emptyList(), track).estimate(limit)
        val price = ModelPrice("chat", PriceCurrency.USD, 4.0, outputPerMillion = 80.0)
        val title = tidyRangeTitle(limit, estimate.label(price, costFirst = true))
        assertTrue(title.startsWith("最近 10 条 · $"))
        assertTrue(title.contains("token"))
        assertEquals("全部待整理 · 估算中…", tidyRangeTitle(0, "估算中…"))
        assertEquals("最近 100 条 · 无法估算", tidyRangeTitle(100, "无法估算"))
        // Platform wiring in the JVM suite; the popup and the confirmation keep their native callbacks.
        assertTrue(source.contains("val menu = PopupMenu(activity, button)"))
        assertTrue(source.contains("item.title = tidyRangeTitle(limit, choices.estimate("))
        assertFalse(source.contains("ListPopupWindow"))
        assertTrue(source.contains("add(\"继续上次整理"))
        assertTrue(source.contains(".setPositiveButton(\"继续\")"))
        assertTrue(source.contains("select(ManualTidy.ALL_HISTORY, full)"))
        assertTrue(source.contains(".setPositiveButton(RETRY)"))
    }

    @Test fun recentRangesTryHistoryAndTheExplicitQueueActionWorksWhileItLoads() = runBlocking {
        val queue = ConversationQueue().append(15, messages)
        for (available in listOf(false, true)) {
            val gate = CompletableDeferred<Unit>()
            var published: TidyChoices? = null
            val load = async(start = CoroutineStart.UNDISPATCHED) {
                TidyChoices.load(messages.map { TidySize.of(it.sent, track) }, track, readPage = {
                    gate.await()
                    TidySizePage(listOf(TidySize.of(messages.first().sent, track)), available)
                }) { choices, _ -> published = choices }
            }
            assertFalse(load.isCompleted)
            val queued = ManualTidy(queue.flush(0), emptyList()).batch(20, track)
            assertEquals(15, queued.samples.size)
            assertEquals(queued.samples.size, requireNotNull(published).estimate(0).count)
            gate.complete(Unit)
            assertEquals(listOf(if (available) 1L else 15L), load.await().recentIds(1))
        }
        assertTrue(source.contains("putBoolean(\"recent\", limit != 0)"))
    }

    @Test fun allRangeUsesDatabaseTotalAndOnlyAsksForMultiplePricedWindows() {
        val windows = (1L..18_342L).chunked(2000).map(TidyWindow::of)
        val full = TidyEstimate(windows, 50_000)
        assertTrue(FullTidy.needsConfirmation(windows, confirmed = false))
        assertFalse(FullTidy.needsConfirmation(windows, confirmed = true))
        assertEquals("全部聊天记录（18342 条 · 已整理 17980 条） · 分批处理", tidyAllTitle(18_342, 17_980, false, full))
        assertEquals("共 18342 条，将分 10 批整理，预计 3–5 分钟、调用 10 次模型，确定继续？", tidyBatchConfirmation(18_342, full))
        assertTrue(tidyRerunNotice(17_980, false, 10).startsWith("已整理过 17980 条，全部重跑会再调用 10 次模型"))
        val short = TidyEstimate(listOf(TidyWindow.of((1L..1_240L).toList())), 600)
        assertEquals("全部聊天记录（1240 条）", tidyAllTitle(1240, 0, false, short))
        assertNull(tidyBatchConfirmation(1240, short))
        assertFalse(FullTidy.needsConfirmation(short.windows, confirmed = false))
        assertEquals("全部聊天记录（18342 条） · 可整理 1240 条", tidyAllTitle(18_342, 0, false, short))
        assertEquals("这批已整理过，重跑不会改动档案，仍会调用一次模型（约 600 token）。确定继续？",
            tidyRepeatConfirmation(1, 600, "档案"))
    }
}
