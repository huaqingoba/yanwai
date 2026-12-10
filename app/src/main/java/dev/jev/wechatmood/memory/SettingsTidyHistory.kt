package dev.jev.wechatmood.memory

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.ResultReceiver
import android.os.SharedMemory
import androidx.core.content.ContextCompat
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.core.SettingsSync
import dev.jev.wechatmood.hook.ReplyDatabaseHistory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** The settings app can ask the running host for one contact's history. No chat data is broadcast. */
internal object SettingsTidyHistory {
    private const val ACTION = "dev.jev.wechatmood.READ_TIDY_HISTORY"
    private val unavailable = TidyHistoryReader.Result(emptyList(), false)

    fun registerHost(ctx: Context) {
        val receiver = object : BroadcastReceiver() {
            @Suppress("DEPRECATION")
            override fun onReceive(context: Context, intent: Intent) {
                val reply = intent.getParcelableExtra<ResultReceiver>("reply") ?: return
                val key = intent.getStringExtra("key") ?: return
                val talker = intent.getStringExtra("talker") ?: return
                val track = LearningTrack.entries.find { it.name == intent.getStringExtra("track") } ?: return
                val limit = intent.getIntExtra("limit", 0)
                if (limit !in 1..ManualTidy.ALL_HISTORY_LIMIT || !ModulePrefs.conversationLearning) return
                val reserved = intent.getLongArrayExtra("reserved")?.toSet().orEmpty()
                val idsOnly = intent.getBooleanExtra("idsOnly", false)
                resultCode = Activity.RESULT_OK
                // Acknowledge the broadcast immediately. Deliver the read-only FD directly to this request.
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        val history = ReplyDatabaseHistory.loadForContact(ctx, key, talker, track, limit, reserved)
                        val data = Bundle().apply { putBoolean("available", history.available) }
                        when {
                            !ModulePrefs.conversationLearning -> reply.send(Activity.RESULT_CANCELED, null)
                            idsOnly -> {
                                data.putLongArray("ids", history.rows.map { it.sent.id }.toLongArray())
                                reply.send(Activity.RESULT_OK, data)
                            }
                            else -> TidyHistoryTransfer.send(history.rows, data) { reply.send(Activity.RESULT_OK, it) }
                        }
                    } catch (_: Exception) {
                        reply.send(Activity.RESULT_CANCELED, null)
                    }
                }
            }
        }
        ContextCompat.registerReceiver(ctx, receiver, IntentFilter(ACTION), SettingsSync.PERMISSION, null,
            ContextCompat.RECEIVER_EXPORTED)
    }

    suspend fun read(ctx: Context, contact: MemoryStorage.Contact, track: LearningTrack, limit: Int,
        reserved: Set<Long>) = request(ctx, contact, track, limit, reserved, idsOnly = false, unavailable) { data, region ->
        TidyHistoryReader.Result(TidyHistoryTransfer.read(region, data), data.getBoolean("available"))
    }

    suspend fun ids(ctx: Context, contact: MemoryStorage.Contact, track: LearningTrack, reserved: Set<Long>): List<Long>? =
        request(ctx, contact, track, ManualTidy.ALL_HISTORY_LIMIT, reserved, idsOnly = true, null) { data, _ ->
            data.getLongArray("ids")?.toList()?.takeIf { data.getBoolean("available") }
        }

    private suspend fun <T> request(ctx: Context, contact: MemoryStorage.Contact, track: LearningTrack, limit: Int,
        reserved: Set<Long>, idsOnly: Boolean, fallback: T, decode: (Bundle, SharedMemory?) -> T): T {
        val result = CompletableDeferred<T>()
        val reply = object : ResultReceiver(null) {
            override fun onReceiveResult(code: Int, data: Bundle?) {
                if (data == null || code != Activity.RESULT_OK) { result.complete(fallback); return }
                try {
                    TidyHistoryTransfer.open(data).use {
                        if (result.isActive) result.complete(decode(data, it))
                    }
                } catch (_: Exception) { result.complete(fallback) }
            }
        }
        val intent = Intent(ACTION).setPackage("com.tencent.mm")
            .addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY or Intent.FLAG_RECEIVER_FOREGROUND)
            .putExtra("key", contact.key).putExtra("talker", contact.talker).putExtra("track", track.name)
            .putExtra("limit", limit).putExtra("reserved", reserved.toLongArray()).putExtra("reply", reply)
            .putExtra("idsOnly", idsOnly)
        try {
            ctx.sendOrderedBroadcast(intent, null, object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (resultCode != Activity.RESULT_OK) result.complete(fallback)
                }
            }, null, Activity.RESULT_CANCELED, null, null)
            return withTimeoutOrNull(60_000) { result.await() } ?: fallback
        } finally { result.cancel() }
    }
}
