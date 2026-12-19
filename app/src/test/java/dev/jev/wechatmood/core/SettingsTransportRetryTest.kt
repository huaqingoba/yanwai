package dev.jev.wechatmood.core

import java.util.concurrent.TimeoutException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsTransportRetryTest {
    private class FakeConnection : AutoCloseable {
        var closed = false
        override fun close() { closed = true }
    }

    private class FakeAttempt(
        private val await: (Long) -> FakeConnection,
        private val onClose: () -> Unit = {},
    ) : BindAttempt<FakeConnection> {
        override fun awaitReady(timeoutMs: Long) = await(timeoutMs)
        override fun close() = onClose()
    }

    @Test fun `first attempt success does not retry`() {
        var created = 0
        var closedAttempts = 0
        val waits = mutableListOf<Long>()
        val result = bindWithRetry(
            createAttempt = {
                created++
                FakeAttempt({ timeout -> waits += timeout; FakeConnection() }) { closedAttempts++ }
            },
            pause = { error("successful bind must not back off") },
        )

        assertEquals(1, created)
        assertEquals(1, result.attempts)
        assertEquals(listOf(1_250L), waits)
        assertEquals(0, closedAttempts)
        result.connection.close()
    }

    @Test fun `timeout closes failed attempt then retries with planned backoff`() {
        var created = 0
        var closedAttempts = 0
        val waits = mutableListOf<Long>()
        val backoffs = mutableListOf<Long>()
        val secondConnection = FakeConnection()
        val result = bindWithRetry(
            createAttempt = {
                created++
                if (created == 1) {
                    FakeAttempt({ timeout ->
                        waits += timeout
                        throw TimeoutException("not ready")
                    }) { closedAttempts++ }
                } else {
                    FakeAttempt({ timeout -> waits += timeout; secondConnection }) { closedAttempts++ }
                }
            },
            pause = { backoffs += it },
        )

        assertEquals(2, result.attempts)
        assertEquals(2, created)
        assertEquals(1, closedAttempts)
        assertEquals(listOf(1_250L, 1_500L), waits)
        assertEquals(listOf(100L), backoffs)
        result.connection.close()
        assertTrue(secondConnection.closed)
    }

    @Test fun `all timeouts release every attempt before unavailable exception`() {
        var created = 0
        var unbound = 0
        val waits = mutableListOf<Long>()
        val backoffs = mutableListOf<Long>()
        val failure = runCatching {
            bindWithRetry(
                createAttempt = {
                    created++
                    FakeAttempt({ timeout ->
                        waits += timeout
                        throw TimeoutException("not ready")
                    }) { unbound++ }
                },
                pause = { backoffs += it },
            )
        }.exceptionOrNull()

        assertTrue(failure is SettingsConnectionUnavailableException)
        assertEquals(3, (failure as SettingsConnectionUnavailableException).attempts)
        assertTrue(failure.cause is TimeoutException)
        assertEquals(3, created)
        assertEquals(3, unbound)
        assertEquals(listOf(1_250L, 1_500L, 1_500L), waits)
        assertEquals(listOf(100L, 200L), backoffs)
    }

    @Test fun `non connection failures are not retried`() {
        var created = 0
        var closed = 0
        val failure = runCatching {
            bindWithRetry<FakeConnection>(
                createAttempt = {
                    created++
                    FakeAttempt({ throw SecurityException("denied") }) { closed++ }
                },
                pause = { error("non-retryable failure must not back off") },
            )
        }.exceptionOrNull()

        assertTrue(failure is SettingsConnectionUnavailableException)
        assertEquals(1, (failure as SettingsConnectionUnavailableException).attempts)
        assertTrue(failure.cause is SecurityException)
        assertEquals(1, created)
        assertEquals(1, closed)
    }

    @Test fun `retry plan is bounded and retries only connection readiness failures`() {
        assertEquals(4_550L, BindRetryPlan.maximumWaitMs)
        assertTrue(BindRetryPlan.maximumWaitMs <= 5_000L)
        assertEquals(1_250L, BindRetryPlan.timeoutForAttempt(1))
        assertEquals(1_500L, BindRetryPlan.timeoutForAttempt(2))
        assertTrue(BindRetryPlan.backoffAfter(1, TimeoutException()) != null)
        assertTrue(BindRetryPlan.backoffAfter(1, ConnectionNotReadyException("not ready")) != null)
        assertFalse(BindRetryPlan.isRetryable(SecurityException("denied")))
        assertEquals(null, BindRetryPlan.backoffAfter(3, TimeoutException()))
    }
}
