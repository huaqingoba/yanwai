package dev.jev.wechatmood.report

import android.content.Context
import android.widget.Toast
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.hook.MessageSniffer
import dev.jev.wechatmood.hook.ReplyDatabaseHistory
import dev.jev.wechatmood.memory.HostMemory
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
            catch (e: Exception) {
                MoodLog.e("REPORT_FAILED stage=command method=$method", e)
                "操作失败，请重试"
            }
            Toast.makeText(app, message, Toast.LENGTH_SHORT).show()
        }
    }

    /** Capture the chat identity before navigation. All database and handoff work runs off the UI thread. */
    fun start(context: Context, talker: String, account: String?, range: ReportRange, ticket: Int, history: ReportHistory?,
        onFinished: (Boolean) -> Unit = {}) {
        val app = context.applicationContext
        val owner = ReportJobBridge.owner(account, talker)
        if (!preparing.add(owner)) {
            MoodLog.w("REPORT_FAILED stage=handoff reason=already_preparing")
            Toast.makeText(app, "报告正在准备中，请稍候", Toast.LENGTH_SHORT).show()
            onFinished(false)
            return
        }
        MoodLog.i("REPORT_START stage=confirmed talker=$talker range=${range.key}:${range.requested ?: range.title} ticket=$ticket")
        scope.launch {
            try {
                val source = history ?: MessageSniffer.reportAnchor(talker).let { anchor ->
                    MoodLog.i("REPORT_PICK_RANGE talker=$talker range=${range.key} source=database")
                    withContext(Dispatchers.IO) { ReplyDatabaseHistory.reportHistory(anchor) }
                }
                MoodLog.i("REPORT_PICK_RANGE talker=$talker range=${range.key} total=${source.total}")
                val result = withContext(Dispatchers.IO) {
                    if (source.talker != talker || source.account != account)
                        throw ChatHistoryUnavailable("聊天账号已变化，请重新打开面板")
                    val usage = UsageScope.host(source.account, talker, "关系分析报告")
                    val sample = source.read(range) { ensureActive() }
                    val profileContext = HostMemory.report(app, source.account, talker, sample.messages)
                        ?.turn?.known.orEmpty()
                    MoodLog.i("REPORT_PICK_RANGE talker=$talker range=${range.key} selected=${sample.messages.size}")
                    ReportJobBridge.submit(app, owner, ticket, ReportInput(sample, usage, profileContext))
                }
                val message = when {
                    result.getString("phase") in setOf(ReportPhase.FAILED.name, ReportPhase.CANCELLED.name) -> result.getString("detail")
                    result.getBoolean("fallback") -> "无法显示状态栏进度，任务已在后台继续"
                    !result.getBoolean("notifications") -> "报告已受理。可在面板查看结果，在言外的关系报告列表开启进度通知。"
                    else -> "报告已受理，开始执行后显示进度，完成后可在面板查看结果"
                }
                Toast.makeText(app, message, Toast.LENGTH_LONG).show()
                onFinished(true)
            } catch (e: CancellationException) { throw e }
            catch (e: ChatHistoryUnavailable) {
                MoodLog.e("REPORT_FAILED stage=pick_range", e)
                Toast.makeText(app, e.message, Toast.LENGTH_LONG).show()
                onFinished(false)
            }
            catch (e: Exception) {
                MoodLog.w("REPORT_HANDOFF_FAILED ${e.javaClass.simpleName}")
                MoodLog.e("REPORT_FAILED stage=handoff", e)
                Toast.makeText(app, "报告提交失败，请确认状态后重试", Toast.LENGTH_LONG).show()
                onFinished(false)
            } finally { preparing.remove(owner) }
        }
    }
}
