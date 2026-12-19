package dev.jev.wechatmood.core

import android.content.Context
import android.os.Bundle
import dev.jev.wechatmood.reply.*
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

object ReplyLimitBridge {
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "yanwai-reply-limit") }
    private fun queue(context: Context) = ReplyLimitQueue({ worker.execute(it) }, { account ->
        val result = requireNotNull(SettingsTransport.call(context, "reply_limit_get", account, null))
        result.getInt("limit", ReplyHistoryLimit.DEFAULT).also { require(ReplyHistoryLimit.valid(it)) }
    }, { account, value ->
        val result = SettingsTransport.call(context, "reply_limit_put", account,
            Bundle().apply { putInt("limit", value) })
        check(result?.getBoolean("saved") == true)
    })

    suspend fun load(context: Context, account: String?): Int = suspendCancellableCoroutine { continuation ->
        queue(context.applicationContext).load(account) { result ->
            if (continuation.isActive) result.fold({ continuation.resume(it) }, { continuation.resumeWithException(it) })
        }
    }
    fun save(context: Context, owner: ReplyIdentityOwner, value: Int, verify: () -> String?, complete: (Boolean) -> Unit) =
        queue(context.applicationContext).save(owner, value, verify, complete)

    suspend fun loadFocusRange(context: Context, account: String?): ReplyFocusRange =
        suspendCancellableCoroutine { continuation -> worker.execute {
            val result = runCatching {
                if (account == null) ReplyFocusRange.DEFAULT else {
                    val bundle = requireNotNull(SettingsTransport.call(context.applicationContext,
                        "reply_focus_range_get", account, null))
                    ReplyFocusRange(bundle.getInt("before", ReplyFocusRange.DEFAULT.beforeCount),
                        bundle.getInt("after", ReplyFocusRange.DEFAULT.afterCount))
                        .takeIf(ReplyFocusRange::valid) ?: ReplyFocusRange.DEFAULT
                }
            }
            if (continuation.isActive) result.fold({ continuation.resume(it) }, { continuation.resumeWithException(it) })
        } }

    fun saveFocusRange(context: Context, owner: ReplyIdentityOwner, range: ReplyFocusRange,
        verify: () -> String?, complete: (Boolean) -> Unit) {
        require(range.valid())
        val account = owner.account ?: run { complete(false); return }
        worker.execute {
            val saved = runCatching {
                check(owner.acceptsAccount(verify()))
                val result = SettingsTransport.call(context.applicationContext, "reply_focus_range_put", account,
                    Bundle().apply { putInt("before", range.beforeCount); putInt("after", range.afterCount) })
                check(result?.getBoolean("saved") == true)
            }.isSuccess
            complete(saved)
        }
    }
}
