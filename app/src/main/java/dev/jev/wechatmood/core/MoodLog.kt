package dev.jev.wechatmood.core

import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import androidx.core.content.ContextCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Each process keeps its own journal; exporting in WeChat never needs the module bridge. */
object MoodLog {
    private const val TAG = "WeChatMood"
    private const val LOG_LEVEL_ACTION = "dev.jev.wechatmood.LOG_LEVEL_CHANGED"
    private const val LOG_LEVEL_EXTRA = "level"
    internal const val LEVEL_PREFERENCES = "yanwai_debug_prefs"
    internal const val LEVEL_KEY = "log_level"
    private var journal: DiagnosticJournal? = null
    private var early = ""
    private val secrets = mutableSetOf<String>()
    private val format = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    @Volatile var level = LogLevelPolicy.Level.INFO
    var frameworkSink: ((String) -> Unit)? = null
    private var levelReceiverRegistered = false

    @Synchronized fun protect(secret: String) { if (secret.isNotBlank()) secrets.add(secret) }
    @Synchronized fun sanitize(text: String) = DiagnosticText.sanitize(text, secrets)

    @Synchronized fun init(context: Context) {
        val appContext = context.applicationContext
        when (context.packageName) {
            dev.jev.wechatmood.BuildConfig.APPLICATION_ID -> level = readStoredLevel(appContext)
            "com.tencent.mm" -> registerLevelReceiver(appContext)
        }
        if (journal != null) return
        journal = DiagnosticJournal(File(appContext.filesDir, "mood.log"))
        if (early.isNotBlank()) journal?.append(early)
        early = ""
        i("PROCESS_START package=${context.packageName} uid=${android.os.Process.myUid()} pid=${android.os.Process.myPid()} module=${dev.jev.wechatmood.BuildConfig.VERSION_NAME} android=${android.os.Build.VERSION.RELEASE} sdk=${android.os.Build.VERSION.SDK_INT}")
    }

    fun i(message: String) = write("I", message)
    fun d(message: String) {
        if (level != LogLevelPolicy.Level.DEBUG) return
        write("D", message)
    }
    fun w(message: String) = write("W", message)
    fun e(message: String, throwable: Throwable? = null) =
        write("E", if (throwable == null) message else DiagnosticText.failure(message, throwable))
    fun dump(title: String, body: String) = write("D", "===== $title =====\n$body\n===== /$title =====")

    fun setLevel(context: Context, selected: LogLevelPolicy.Level) {
        level = selected
        if (context.packageName != dev.jev.wechatmood.BuildConfig.APPLICATION_ID) return
        context.getSharedPreferences(LEVEL_PREFERENCES, Context.MODE_PRIVATE).edit()
            .putString(LEVEL_KEY, selected.name).apply()
        publishLevel(context, selected)
    }

    fun syncLevel(context: Context) {
        if (context.packageName != dev.jev.wechatmood.BuildConfig.APPLICATION_ID) return
        level = readStoredLevel(context.applicationContext)
        publishLevel(context, level)
    }

    @Synchronized private fun registerLevelReceiver(context: Context) {
        if (levelReceiverRegistered || context.packageName != "com.tencent.mm") return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == LOG_LEVEL_ACTION) {
                    level = LogLevelPolicy.Level.parse(intent.getStringExtra(LOG_LEVEL_EXTRA))
                }
            }
        }
        runCatching {
            ContextCompat.registerReceiver(context, receiver, IntentFilter(LOG_LEVEL_ACTION),
                SettingsSync.PERMISSION, null, ContextCompat.RECEIVER_EXPORTED)
        }.onSuccess { levelReceiverRegistered = true }
            .onFailure { e("LOG_LEVEL_RECEIVER_REGISTER_FAILED", it) }
    }

    private fun readStoredLevel(context: Context) = LogLevelPolicy.Level.parse(
        context.getSharedPreferences(LEVEL_PREFERENCES, Context.MODE_PRIVATE).getString(LEVEL_KEY, null))

    private fun publishLevel(context: Context, selected: LogLevelPolicy.Level) {
        context.sendBroadcast(Intent(LOG_LEVEL_ACTION).setPackage("com.tencent.mm")
            .addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY).putExtra(LOG_LEVEL_EXTRA, selected.name))
    }

    @Synchronized private fun write(level: String, message: String) {
        val kind = when (level) {
            "D" -> LogLevelPolicy.Kind.DEBUG
            "W" -> LogLevelPolicy.Kind.WARN
            "E" -> LogLevelPolicy.Kind.ERROR
            else -> LogLevelPolicy.Kind.INFO
        }
        val lifecycleEvent = LogLevelPolicy.isLifecycleMessage(message)
        if (!LogLevelPolicy.shouldWrite(this.level, kind, lifecycleEvent)) return
        val safe = sanitize(message).take(32 * 1024)
        val line = "${format.format(Date())} [$level] $safe\n"
        val priority = when (kind) {
            LogLevelPolicy.Kind.DEBUG -> Log.DEBUG
            LogLevelPolicy.Kind.WARN -> Log.WARN
            LogLevelPolicy.Kind.ERROR -> Log.ERROR
            LogLevelPolicy.Kind.INFO -> Log.INFO
        }
        runCatching { Log.println(priority, TAG, safe) }
        journal?.append(line) ?: run { early = (early + line).takeLast(128 * 1024) }
        if (level == "E" || level == "W" || lifecycleEvent) {
            runCatching { frameworkSink?.invoke("$TAG $line") }
        }
    }

    @Synchronized fun read(): String = sanitize(buildString {
        journal?.diskFailure?.let { appendLine("[LOG_DISK_FAILURE] $it；以下保留内存日志，请在关闭微信前导出。") }
        journal?.droppedLines?.takeIf { it > 0 }?.let { appendLine("[LOG_QUEUE_DROPPED] $it 条未落盘；以下包含内存尾部。") }
        append(journal?.read() ?: early)
    })
}
