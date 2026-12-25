package dev.jev.wechatmood.core

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Both transports use the same UID-scoped operations. Never replay a possibly completed write. */
object SettingsTransport {
    private interface Connection : AutoCloseable {
        fun call(method: String, arg: String?, extras: Bundle?): Bundle?
    }
    private var lastFallbackLog = -60_000L
    private var lastCallFailureLog = -60_000L

    fun call(context: Context, method: String, arg: String?, extras: Bundle?): Bundle? {
        val app = context.applicationContext ?: context
        if (method == ReplyWeatherBridge.REFRESH) {
            // Keep the visible drawer's binding for the entire while-in-use location request.
            val capabilities = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Context.BIND_INCLUDE_CAPABILITIES else 0
            return bind(app, Context.BIND_AUTO_CREATE or capabilities).use { it.call(method, arg, extras) }
        }
        val response = try {
            SettingsTransportRoute.call({
                // Editor writes use Binder below: a null Provider reply is ambiguous after dispatch,
                // so retrying it could repeat a completed write. If binding itself fails before
                // dispatch, SettingsTransportRoute safely falls back to this Provider connection.
                app.contentResolver.acquireUnstableContentProviderClient(SettingsProvider.URI)?.let { client ->
                    object : Connection {
                        override fun call(method: String, arg: String?, extras: Bundle?) = client.call(method, arg, extras)
                        override fun close() = client.close()
                    }
                }
            }, { bind(app) }, preferBound = method in SettingsTransportRoute.BOUND_WRITES) { it.call(method, arg, extras) }
        } catch (error: Exception) {
            logCallFailure(method, error)
            throw error
        }
        if (response == null) logCallFailure(method, null)
        return response
    }

    private fun logCallFailure(method: String, error: Throwable?) {
        synchronized(this) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastCallFailureLog < 60_000L) return
            val reason = error?.let { "${it.javaClass.simpleName}:${it.message.orEmpty().take(120)}" } ?: "null_reply"
            MoodLog.w("SETTINGS_CALL_FAILED method=$method reason=$reason")
            lastCallFailureLog = now
        }
    }

    private fun bind(context: Context, flags: Int = Context.BIND_AUTO_CREATE): Connection {
        check(Looper.myLooper() != Looper.getMainLooper()) { "设置备用连接必须在后台读取" }
        try {
            val intent = Intent().setComponent(ComponentName("dev.jev.wechatmood",
                "dev.jev.wechatmood.core.SettingsConnectionService"))
            val result = bindWithRetry(createAttempt = {
                val ready = CompletableFuture<IBinder>()
                val connection = object : ServiceConnection {
                    override fun onServiceConnected(name: ComponentName, service: IBinder) {
                        ready.complete(service)
                    }
                    override fun onServiceDisconnected(name: ComponentName) {
                        ready.completeExceptionally(ConnectionNotReadyException("设置连接已断开"))
                    }
                    override fun onNullBinding(name: ComponentName) {
                        ready.completeExceptionally(ConnectionNotReadyException("设置服务未提供连接"))
                    }
                    override fun onBindingDied(name: ComponentName) {
                        ready.completeExceptionally(ConnectionNotReadyException("设置服务已更新，请重试"))
                    }
                }
                val mayNeedUnbind = AtomicBoolean(false)
                object : BindAttempt<Connection> {
                    override fun awaitReady(timeoutMs: Long): Connection {
                        // If bindService throws after registering the connection, close() still
                        // attempts to unbind. A normal false result clears this before cleanup.
                        mayNeedUnbind.set(true)
                        val bound = context.bindService(intent, connection, flags)
                        if (!bound) {
                            mayNeedUnbind.set(false)
                            ready.cancel(true)
                            throw ConnectionNotReadyException("设置服务无法连接")
                        }
                        val binder = try {
                            ready.get(timeoutMs, TimeUnit.MILLISECONDS)
                        } catch (error: ExecutionException) {
                            val cause = error.cause
                            if (cause is Exception) throw cause
                            throw error
                        }
                        val remote = ISettingsConnection.Stub.asInterface(binder)
                            ?: throw ConnectionNotReadyException("设置服务未提供有效连接")
                        return object : Connection {
                            override fun call(method: String, arg: String?, extras: Bundle?) =
                                remote.call(method, arg, extras)
                            override fun close() = closeAttempt()
                        }
                    }

                    override fun close() = closeAttempt()

                    private fun closeAttempt() {
                        // Cancel first so any late or duplicate callback is harmless.
                        ready.cancel(true)
                        if (mayNeedUnbind.compareAndSet(true, false)) {
                            runCatching { context.unbindService(connection) }
                        }
                    }
                }
            })
            logBindResult(result.attempts, succeeded = true)
            return result.connection
        } catch (error: SettingsConnectionUnavailableException) {
            logBindResult(error.attempts, succeeded = false, cause = error.cause)
            throw error
        } catch (error: Exception) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            val unavailable = SettingsConnectionUnavailableException(error)
            logBindResult(unavailable.attempts, succeeded = false, cause = unavailable.cause)
            throw unavailable
        }
    }

    private fun logBindResult(attempts: Int, succeeded: Boolean, cause: Throwable? = null) {
        synchronized(this) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastFallbackLog >= 60_000L) {
                val status = when {
                    !succeeded -> "BRIDGE_BOUND_FAILED attempts=$attempts cause=${cause?.javaClass?.simpleName ?: "Unknown"}"
                    attempts > 1 -> "BRIDGE_BOUND_RETRY attempts=$attempts final=connected"
                    else -> "BRIDGE_BOUND_CONNECTED attempts=1"
                }
                MoodLog.i("$status 设置服务备用通道结果")
                lastFallbackLog = now
            }
        }
    }
}

internal class ConnectionNotReadyException(message: String) : IllegalStateException(message)

class SettingsConnectionUnavailableException(cause: Throwable, val attempts: Int) : IllegalStateException(
    "无法连接言外设置服务；请允许言外后台运行，并检查应用隐藏或分身空间设置。无需测试模型。", cause) {
    constructor(cause: Throwable) : this(cause, 1)
}
