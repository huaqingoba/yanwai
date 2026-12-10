package dev.jev.wechatmood.ui

import dev.jev.wechatmood.memory.ContactSample
import dev.jev.wechatmood.memory.ConversationQueue
import dev.jev.wechatmood.memory.LearningTrack
import dev.jev.wechatmood.memory.ManualTidy
import dev.jev.wechatmood.memory.MemoryMessage
import dev.jev.wechatmood.memory.TidyChoices
import dev.jev.wechatmood.memory.TidySize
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
import java.util.concurrent.TimeoutException

class ManualTidyMenuTest {
    private val source = File("src/main/java/dev/jev/wechatmood/ui/ManualTidyMenu.kt").readText()
    private val track = LearningTrack.PROFILE
    private val messages = (1L..15).map { id ->
        ContactSample(MemoryMessage(id, id, "对方", "消息$id"), false, null, null, "text", 100)
    }

    @Test fun popupItemsDisplayPriceAndTokensAndResumeUsesAppDialog() {
        val limit = 10
        val estimate = TidyChoices(messages.map { TidySize.of(it.sent, track) }, emptyList(), track).estimate(limit, true)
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
        assertTrue(source.contains("AppDialog.builder(activity).setTitle(\"继续整理"))
        assertTrue(source.contains(".setPositiveButton(\"继续\")"))
        assertTrue(source.contains(".setNegativeButton(\"从头开始\")"))
        assertTrue(source.contains(".setPositiveButton(RETRY)"))
    }

    @Test fun localRangesExecuteWhileHistoryEstimateWaitsTimesOutOrFails() = runBlocking {
        val queue = ConversationQueue().append(15, messages)
        for (timeout in listOf(false, true)) {
            val gate = CompletableDeferred<Unit>()
            var local: TidyChoices? = null
            val load = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching {
                    TidyChoices.load(messages.map { TidySize.of(it.sent, track) }, track, readPage = {
                        gate.await()
                        if (timeout) throw TimeoutException()
                        TidySizePage(emptyList(), false)
                    }) { choices, hasHistory ->
                        assertFalse(hasHistory)
                        local = choices
                    }
                }.isFailure
            }
            fun selectLocal() {
                for (n in listOf(10, 20, 50, 100, 0)) {
                    assertTrue(ManualTidy.queueOnly(n))
                    val estimate = requireNotNull(local).estimate(n, queueOnly = true)
                    val work = ManualTidy(queue.flush(n), emptyList())
                    val submitted = work.batch(20, track)
                    assertEquals(if (n == 10) 10 else 15, submitted.samples.size)
                    assertEquals(submitted.samples.size, estimate.count)
                    assertEquals(0, work.finished(submitted).count)
                }
            }
            assertFalse(load.isCompleted)
            selectLocal()
            gate.complete(Unit)
            assertTrue(load.await())
            selectLocal()
        }
        assertTrue(source.contains("enabled = local) { select(limit, queueOnly = local)"))
        assertTrue(source.contains("putBoolean(\"recent\", limit > 0 && !queueOnly)"))
    }
}
