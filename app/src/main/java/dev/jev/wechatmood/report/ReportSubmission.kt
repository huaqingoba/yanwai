package dev.jev.wechatmood.report

import android.content.Context
import android.widget.Toast
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.hook.MessageSniffer
import dev.jev.wechatmood.hook.ReplyDatabaseHistory
import dev.jev.wechatmood.reply.ReplyContext
import dev.jev.wechatmood.usage.UsageScope
import dev.jev.wechatmood.voice.VoiceState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal object ReportSubmission {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val preparing = mutableSetOf<String>()

    fun command(app: Context, owner: String, method: String, ticket: Int) {
        scope.launch {
            val message = try {
                val result = withContext(Dispatchers.IO) { ReportJobBridge.call(app, owner, method, ticket) }
                result.getString("detail") ?: "报告状态已更新"
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { "操作未确认，请在面板查看任务状态" }
            Toast.makeText(app, message, Toast.LENGTH_SHORT).show()
        }
    }

    /** Runs synchronously up to freezing the adapter. No drawer, window or Activity is kept by the upload. */
    fun start(context: Context, talker: String, account: String?, range: ReportRange, ticket: Int, page: ReplyContext?) {
        val app = context.applicationContext
        val owner = ReportJobBridge.owner(account, talker)
        if (!preparing.add(owner)) return
        scope.launch {
            try {
                val source = page ?: MessageSniffer.reportPage(talker, freezeOnClick = true)
                val result = withContext(Dispatchers.IO) {
                    check(source.talker == talker)
                    // Pausing WeChat rotates the UI epoch. From here only the frozen anchor and original
                    // database may enrich the snapshot, even if a different account is now in front.
                    val verified = account?.let { ReplyDatabaseHistory.replyAccount(source) }
                    check(verified == null || verified == account)
                    val usage = UsageScope.host(verified, talker, "关系分析报告")
                    val sample = ReportSample.select(source, range)
                    val prepared = if (verified == null || sample.messages.size < ReportAnalyzer.MIN_MESSAGES) sample else {
                        sample.copy(messages = sample.messages.map { message ->
                            val text = message.voice?.let { ReplyDatabaseHistory.voiceRecord(it, null, verified) }?.let(ReplyDatabaseHistory::voiceText)
                            if (text == null) message else message.copy(text = text, voiceState = VoiceState.READY)
                        })
                    }
                    ReportJobBridge.submit(app, owner, ticket, ReportInput(prepared, usage))
                }
                val message = when {
                    result.getString("phase") in setOf(ReportPhase.FAILED.name, ReportPhase.CANCELLED.name) -> result.getString("detail")
                    !result.getBoolean("notifications") -> "报告已受理。可在面板查看结果，在言外的关系报告列表开启通知。"
                    else -> "报告已受理，完成后通知"
                }
                Toast.makeText(app, message, Toast.LENGTH_LONG).show()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                MoodLog.w("REPORT_HANDOFF_FAILED ${e.javaClass.simpleName}")
                Toast.makeText(app, "报告提交未确认，请在原聊天面板查看状态后重试", Toast.LENGTH_LONG).show()
            } finally { preparing.remove(owner) }
        }
    }
}
