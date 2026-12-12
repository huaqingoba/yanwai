package dev.jev.wechatmood.reply

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Interceptors return in-memory responses; these regression tests never open a socket. */
class ReplyHttpTimeoutTest {
    private val settings = ReplySettings.fromInput("https://example.invalid/v1", "fake-key", "model")

    @Test fun asyncCallTimeoutStillWorksThroughSuspendAdapterOnceDispatched() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val client = OkHttpClient.Builder().callTimeout(80, TimeUnit.MILLISECONDS).addInterceptor { chain ->
            entered.complete(Unit)
            assertTrue(release.await(5, TimeUnit.SECONDS))
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200)
                .message("test").body("{}".toResponseBody()).build()
        }.build()
        try {
            val result = async {
                try {
                    ReplyHttpClient(client, recordUsage = { _, _ -> }).request(settings, JSONObject(), singleAttempt = true) { it }
                    null
                } catch (e: ReplyRequestFailure) { e }
            }
            withTimeout(5000) { entered.await() }
            // The interceptor is intentionally non-cooperative. Cancellation is visible even
            // before its callback can run, proving the suspend adapter did not disable timeout.
            withTimeout(5000) {
                while (client.dispatcher.runningCalls().singleOrNull()?.isCanceled() != true) kotlinx.coroutines.delay(5)
            }
            release.countDown()
            val error = withTimeout(5000) { result.await() }!!
            assertEquals(ReplyFailureKind.NETWORK, error.kind)
            assertTrue(error.cause is java.io.InterruptedIOException)
        } finally {
            release.countDown()
            client.dispatcher.executorService.shutdown()
            assertTrue(client.dispatcher.executorService.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test fun timeWaitingInSharedDispatcherIsNotIncludedInAsyncCallTimeout() = runBlocking {
        val dispatcher = Dispatcher().apply { maxRequests = 1; maxRequestsPerHost = 1 }
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val client = OkHttpClient.Builder().dispatcher(dispatcher).callTimeout(80, TimeUnit.MILLISECONDS)
            .addInterceptor { chain ->
                if (chain.request().header("Authorization") == "Bearer blocker") {
                    entered.complete(Unit)
                    assertTrue(release.await(5, TimeUnit.SECONDS))
                }
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200)
                    .message("test").body("{}".toResponseBody()).build()
            }.build()
        val http = ReplyHttpClient(client, recordUsage = { _, _ -> })
        try {
            val blocker = async {
                runCatching { http.request(ReplySettings.fromInput(settings.endpoint, "blocker", settings.model),
                    JSONObject(), singleAttempt = true) { it } }
            }
            withTimeout(5000) { entered.await() }
            val queued = async(start = CoroutineStart.UNDISPATCHED) {
                http.request(settings, JSONObject(), singleAttempt = true) { it }
            }
            assertEquals(1, dispatcher.queuedCallsCount())
            assertNull(withTimeoutOrNull(200) { queued.await() })
            assertEquals(1, dispatcher.queuedCallsCount())
            assertFalse(queued.isCompleted)
            release.countDown()
            assertEquals("{}", withTimeout(5000) { queued.await() })
            assertTrue(withTimeout(5000) { blocker.await() }.isFailure)
        } finally {
            release.countDown()
            dispatcher.executorService.shutdown()
            assertTrue(dispatcher.executorService.awaitTermination(5, TimeUnit.SECONDS))
        }
    }
}
