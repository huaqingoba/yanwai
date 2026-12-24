package dev.jev.wechatmood.datatools

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WeChatWriteActionsTest {
    @Test fun confirmationPreviewContainsTargetAndFullContent() {
        assertEquals("接收人：wxid-alice\n\n内容：\n第一行\n第二行",
            sendConfirmationText(" wxid-alice ", "第一行\n第二行"))
        assertEquals("把 wxid-alice 的备注改为 新备注",
            remarkConfirmationText(" wxid-alice ", "新备注"))
    }

    @Test fun unconfirmedActionNeverCallsGateway() {
        var calls = 0
        val gateway = recordingGateway { calls++ }
        val coordinator = WriteActionCoordinator(gateway)

        assertNull(coordinator.sendAfterConfirmation("wxid-alice", "hello", confirmed = false))
        assertEquals(0, calls)
    }

    @Test fun gatewayFailureReturnsStructuredFailureMessage() {
        val gateway = recordingGateway { throw IllegalStateException("internal failure") }
        val result = WriteActionCoordinator(gateway).sendAfterConfirmation("wxid-alice", "hello", confirmed = true)

        assertFalse(result?.ok ?: true)
        assertEquals("internal failure", result?.message)
    }

    @Test fun secondClickIsIgnoredWhileFirstSendIsInFlight() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val gateway = object : WeChatWriteGateway {
            override fun sendText(talker: String, text: String): WriteResult {
                calls.incrementAndGet()
                started.countDown()
                release.await(2, TimeUnit.SECONDS)
                return WriteResult(true, "ok")
            }

            override fun updateRemark(username: String, newRemark: String) = WriteResult(true, "ok")
        }
        val coordinator = WriteActionCoordinator(gateway)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val first = executor.submit<WriteResult?> {
                coordinator.sendAfterConfirmation("wxid-alice", "hello", confirmed = true)
            }
            assertTrue(started.await(2, TimeUnit.SECONDS))
            assertNull(coordinator.sendAfterConfirmation("wxid-alice", "again", confirmed = true))
            assertEquals(1, calls.get())
            release.countDown()
            assertTrue(first.get(2, TimeUnit.SECONDS)?.ok == true)
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test fun replySendButtonRequiresAllSafeStates() {
        assertFalse(canSendReply(generating = true, reading = false, canUse = true, text = "hello", sending = false))
        assertFalse(canSendReply(generating = false, reading = true, canUse = true, text = "hello", sending = false))
        assertFalse(canSendReply(generating = false, reading = false, canUse = false, text = "hello", sending = false))
        assertFalse(canSendReply(generating = false, reading = false, canUse = true, text = "", sending = false))
        assertFalse(canSendReply(generating = false, reading = false, canUse = true, text = "hello", sending = true))
        assertTrue(canSendReply(generating = false, reading = false, canUse = true, text = "hello", sending = false))
    }

    private fun recordingGateway(send: () -> Unit) = object : WeChatWriteGateway {
        override fun sendText(talker: String, text: String): WriteResult {
            send()
            return WriteResult(true, "ok")
        }

        override fun updateRemark(username: String, newRemark: String) = WriteResult(true, "ok")
    }
}
