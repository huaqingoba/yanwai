package dev.jev.wechatmood.memory

import dev.jev.wechatmood.reply.ReplyFailureKind
import dev.jev.wechatmood.reply.ReplyRequestFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout

/** One initial request, then at most three explicit retries. Each HTTP POST is one-shot. */
internal object TidyModelRetry {
    val delays = listOf(5_000L, 15_000L, 45_000L)

    suspend fun <T> run(onRetry: (Int) -> Unit = {}, wait: suspend (Long) -> Unit = ::delay,
        action: suspend () -> T): T {
        var retries = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val failure = try {
                return withTimeout(120_000L) { action() }
            } catch (e: TimeoutCancellationException) {
                // A timeout owned by an outer scope is cancellation, not a new paid request.
                currentCoroutineContext().ensureActive()
                ReplyRequestFailure(ReplyFailureKind.NETWORK)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ReplyRequestFailure) {
                if (!e.retryable) throw e
                e
            }
            if (retries == delays.size) throw failure.afterRetries(retries)
            onRetry(retries + 1)
            wait(delays[retries++])
        }
    }
}
