package dev.jev.wechatmood.report

import android.content.Context
import android.widget.Toast
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.hook.MessageSniffer
import dev.jev.wechatmood.hook.ReplyDatabaseHistory
import dev.jev.wechatmood.reply.ChatHistoryUnavailable
import dev.jev.wechatmood.usage.UsageScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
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

    /** Capture the chat identity before navigation. All database and handoff work runs off the UI thread. */
    fun start(context: Context, talker: String, account: String?, range: ReportRange, ticket: Int, history: ReportHistory?) {
        val app = context.applicationContext
        val owner = ReportJobBridge.owner(account, talker)
        if (!preparing.add(owner)) return
        scope.launch {
            try {
                val source = history ?: MessageSniffer.reportAnchor(talker).let { anchor ->
                    withContext(Dispatchers.IO) { ReplyDatabaseHistory.reportHistory(anchor) }
                }
                val result = withContext(Dispatchers.IO) {
                    if (source.talker != talker || source.account != account)
                        throw ChatHistoryUnavailable("聊天账号已变化，请重新打开面板")
                    val usage = UsageScope.host(source.account, talker, "关系分析报告")
                    val sample = source.read(range) { ensureActive() }
                    ReportJobBridge.submit(app, owner, ticket, ReportInput(sample, usage))
                }
                val message = when {
                    result.getString("phase") in setOf(ReportPhase.FAILED.name, ReportPhase.CANCELLED.name) -> result.getString("detail")
                    !result.getBoolean("notifications") -> "报告已受理。可在面板查看结果，在言外的关系报告列表开启通知。"
                    else -> "报告已受理，完成后通知"
                }
                Toast.makeText(app, message, Toast.LENGTH_LONG).show()
            } catch (e: CancellationException) { throw e }
            catch (e: ChatHistoryUnavailable) { Toast.makeText(app, e.message, Toast.LENGTH_LONG).show() }
            catch (e: Exception) {
                MoodLog.w("REPORT_HANDOFF_FAILED ${e.javaClass.simpleName}")
                Toast.makeText(app, "报告提交未确认，请在原聊天面板查看状态后重试", Toast.LENGTH_LONG).show()
            } finally { preparing.remove(owner) }
        }
    }
}
