package dev.jev.wechatmood.core

import android.content.Context
import android.os.Bundle
import android.os.Parcel
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * 微信进程冷启动时的设置回落。
 *
 * 微信进程和言外进程 UID 不同，Android 10+ 沙箱下唯一可行的落盘位置是微信自己的
 * 私有目录。密钥用本进程 UID 在 Android Keystore 里的 alias，言外主进程读不到，
 * 也不会随备份导出（allowBackup=false）。
 *
 * 任何一步失败都只是「没有快照」，读取会退回原来的 Provider 通道，不影响功能。
 */
object SettingsSnapshotCache {
    private const val PREFS = "yanwai_settings_snapshot"
    private const val KEY_PAYLOAD = "payload"
    private const val KEY_SAVED_AT = "saved_at"
    private const val ALIAS = "yanwai_settings_snapshot_key"
    private val cipher = AesGcmCipher(::key)

    /** Synchronous backend; only SettingsSnapshotWriter invokes this in the host. */
    fun save(context: Context, snapshot: Bundle): Boolean =
        runCatching {
            val plain = toBytes(snapshot)
            val sealed = checkNotNull(seal(plain)) { "Snapshot encryption unavailable" }
            check(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_PAYLOAD, sealed)
                .putLong(KEY_SAVED_AT, System.currentTimeMillis())
                .commit()) { "Snapshot commit returned false" }
            true
        }.onFailure { MoodLog.e("SNAPSHOT_SAVE_FAILED", it) }.getOrDefault(false)

    fun load(context: Context): Bundle? = runCatching {
        val sealed = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_PAYLOAD, null) ?: return null
        val plain = unseal(sealed) ?: return null
        fromBytes(plain)
    }.onFailure { MoodLog.w("SNAPSHOT_LOAD_FAILED ${it.javaClass.simpleName}") }.getOrNull()

    fun clear(context: Context): Boolean =
        runCatching {
            check(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().commit()) {
                "Snapshot clear commit returned false"
            }
            true
        }.onFailure { MoodLog.e("SNAPSHOT_CLEAR_FAILED", it) }.getOrDefault(false)

    private fun toBytes(snapshot: Bundle): ByteArray {
        val parcel = Parcel.obtain()
        return try {
            snapshot.writeToParcel(parcel, 0)
            parcel.marshall()
        } finally {
            parcel.recycle()
        }
    }

    private fun fromBytes(plain: ByteArray): Bundle? {
        val parcel = Parcel.obtain()
        return try {
            parcel.unmarshall(plain, 0, plain.size)
            parcel.setDataPosition(0)
            Bundle.CREATOR.createFromParcel(parcel)
        } finally {
            parcel.recycle()
        }
    }

    internal fun seal(plain: ByteArray): String? = runCatching {
        cipher.seal(plain)
    }.onFailure { MoodLog.w("SNAPSHOT_SEAL_FAILED ${it.javaClass.simpleName}") }.getOrNull()

    internal fun unseal(sealed: String): ByteArray? = runCatching {
        cipher.unseal(sealed)
    }.onFailure { MoodLog.w("SNAPSHOT_UNSEAL_FAILED ${it.javaClass.simpleName}") }.getOrNull()

    internal fun sealText(value: String): String? = seal(value.toByteArray(Charsets.UTF_8))

    internal fun unsealText(sealed: String): String? = unseal(sealed)?.toString(Charsets.UTF_8)

    @Synchronized private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build())
        return generator.generateKey()
    }
}

/** Versions are session-validated; sequence also orders revocations and equal-version deliveries. */
data class SettingsSnapshotOrder(val generation: String, val revision: Long, val rolesRevision: Long, val sequence: Long)

enum class SettingsSnapshotWriteStatus { SAVED, CLEARED, UNCHANGED, FAILED }
data class SettingsSnapshotWriteResult(val order: SettingsSnapshotOrder, val status: SettingsSnapshotWriteStatus,
    val error: Throwable? = null)

/** One drain owns all serialization, encryption and commits, including cache revocation. */
class SettingsSnapshotWriter<T>(
    private val execute: (() -> Unit) -> Unit,
    private val sameContent: (T, T) -> Boolean,
    private val saveNow: (T) -> Boolean,
    private val clearNow: () -> Boolean,
    private val observe: (SettingsSnapshotWriteResult) -> Unit = {},
) {
    private data class Entry<T>(val order: SettingsSnapshotOrder, val raw: T?, val restored: Boolean = false)
    private val lock = Any()
    private val pending = ArrayDeque<Entry<T>>()
    private var lastSequence = 0L
    private var scheduled = false
    private var persisted: T? = null
    private var knownEmpty = false
    private var revocationPending = false
    @Volatile var lastResult: SettingsSnapshotWriteResult? = null
        private set

    fun save(order: SettingsSnapshotOrder, raw: T) = enqueue(Entry(order, raw))
    fun clear(order: SettingsSnapshotOrder) = enqueue(Entry<T>(order, null))
    fun restored(order: SettingsSnapshotOrder, raw: T) = enqueue(Entry(order, raw, restored = true))

    private fun enqueue(entry: Entry<T>): Boolean {
        val schedule = synchronized(lock) {
            if (entry.order.sequence <= lastSequence) return false
            lastSequence = entry.order.sequence
            pending.addLast(entry)
            if (scheduled) false else { scheduled = true; true }
        }
        if (schedule) try { execute(::drain) } catch (error: Exception) {
            synchronized(lock) { scheduled = false }
            result(SettingsSnapshotWriteResult(entry.order, SettingsSnapshotWriteStatus.FAILED, error))
        }
        return true
    }

    private fun result(value: SettingsSnapshotWriteResult) {
        lastResult = value
        // Diagnostics must not strand the remaining revocations if a sink fails.
        runCatching { observe(value) }
    }

    private fun drain() {
        while (true) {
            val entry = synchronized(lock) {
                if (pending.isEmpty()) { scheduled = false; return }
                pending.removeFirst()
            }
            val status = try {
                val raw = entry.raw
                if (raw == null && !knownEmpty) revocationPending = true
                val clearing = revocationPending
                if (clearing) {
                    check(clearNow()) { "Snapshot revocation failed" }
                    persisted = null
                    knownEmpty = true
                    revocationPending = false
                }
                when {
                    entry.restored -> {
                        persisted = raw
                        knownEmpty = false
                        SettingsSnapshotWriteStatus.UNCHANGED
                    }
                    raw == null -> if (clearing) SettingsSnapshotWriteStatus.CLEARED else SettingsSnapshotWriteStatus.UNCHANGED
                    persisted?.let { sameContent(it, raw) } == true -> SettingsSnapshotWriteStatus.UNCHANGED
                    else -> {
                        check(saveNow(raw)) { "Snapshot save failed" }
                        persisted = raw
                        knownEmpty = false
                        SettingsSnapshotWriteStatus.SAVED
                    }
                }
            } catch (error: Exception) {
                // A failed commit may have changed SharedPreferences' in-memory map.
                persisted = null
                knownEmpty = false
                result(SettingsSnapshotWriteResult(entry.order, SettingsSnapshotWriteStatus.FAILED, error))
                continue
            }
            result(SettingsSnapshotWriteResult(entry.order, status))
        }
    }
}
