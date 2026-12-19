package dev.jev.wechatmood.core

import java.util.concurrent.CompletionException
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeoutException

/** Pure retry timing and failure classification for the settings service bind path. */
internal object BindRetryPlan {
    val waitTimeoutsMs = listOf(1_250L, 1_500L, 1_500L)
    val backoffDelaysMs = listOf(100L, 200L)
    val maximumWaitMs: Long = waitTimeoutsMs.sum() + backoffDelaysMs.sum()

    fun timeoutForAttempt(attempt: Int): Long = waitTimeoutsMs[attempt - 1]

    /** Returns a backoff only when this failure is retryable and another attempt remains. */
    fun backoffAfter(attempt: Int, error: Throwable): Long? {
        if (attempt !in 1 until waitTimeoutsMs.size || !isRetryable(error)) return null
        return backoffDelaysMs[attempt - 1]
    }

    fun isRetryable(error: Throwable): Boolean {
        var cause = error
        while ((cause is ExecutionException || cause is CompletionException) && cause.cause != null) {
            cause = cause.cause!!
        }
        return cause is TimeoutException || cause is ConnectionNotReadyException
    }
}

/** An allocated Android ServiceConnection whose resources can be released on every failed try. */
internal interface BindAttempt<T : AutoCloseable> : AutoCloseable {
    fun awaitReady(timeoutMs: Long): T
}

internal data class BindResult<T : AutoCloseable>(val connection: T, val attempts: Int)

/**
 * Runs bounded bind attempts. The Android-specific attempt owns the actual ServiceConnection;
 * this coordinator guarantees failed attempts are closed before retrying or reporting failure.
 */
internal fun <T : AutoCloseable> bindWithRetry(
    createAttempt: () -> BindAttempt<T>,
    pause: (Long) -> Unit = { Thread.sleep(it) },
): BindResult<T> {
    var lastFailure: Exception? = null
    var attempts = 0

    for (timeoutMs in BindRetryPlan.waitTimeoutsMs) {
        attempts++
        var pending: BindAttempt<T>? = null
        try {
            pending = createAttempt()
            return BindResult(pending.awaitReady(timeoutMs), attempts)
        } catch (failure: Throwable) {
            runCatching { pending?.close() }
            if (failure !is Exception) throw failure
            lastFailure = failure
            if (failure is InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }

            val delayMs = BindRetryPlan.backoffAfter(attempts, failure) ?: break
            try {
                pause(delayMs)
            } catch (pauseFailure: Throwable) {
                if (pauseFailure !is Exception) throw pauseFailure
                if (pauseFailure is InterruptedException) Thread.currentThread().interrupt()
                lastFailure = pauseFailure
                break
            }
        }
    }

    throw SettingsConnectionUnavailableException(
        lastFailure ?: ConnectionNotReadyException("设置服务未就绪"),
        attempts = attempts,
    )
}
