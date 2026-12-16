package dev.jev.wechatmood.report

import android.app.Activity
import android.widget.Toast
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.hook.MessageSniffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Owns the host-side action and opens the saved module report only after the scan completes. */
internal class TemperatureReportAction(private val activity: Activity, private val talker: String,
    private val account: String?, parent: CoroutineScope, private val visible: () -> Boolean) {
    private val scope = CoroutineScope(parent.coroutineContext + Job(parent.coroutineContext[Job]))
    private var generating = false

    fun run(onBusy: (Boolean) -> Unit) {
        if (generating || !visible()) return
        if (talker.endsWith("@chatroom")) { toast("关系温度计目前只支持单聊"); return }
        val verifiedAccount = account?.takeIf { it.matches(Regex("[0-9a-f]{64}")) }
        if (verifiedAccount == null) { toast("当前微信账号尚未核对，请稍后再试"); return }
        val anchor = runCatching { MessageSniffer.reportAnchor(talker) }.getOrElse {
            toast("请回到当前单聊后重试")
            return
        }
        generating = true
        onBusy(true)
        scope.launch {
            try {
                val pending = withContext(Dispatchers.IO) {
                    TemperatureGeneration.create(activity.applicationContext, anchor, verifiedAccount, talker)
                }
                if (visible()) ReportBridge.open(activity, pending)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                MoodLog.e("TEMPERATURE_FAILED", e)
                if (visible()) toast(e.message ?: "关系温度计生成失败，请重试")
            } finally {
                generating = false
                onBusy(false)
            }
        }
    }

    private fun toast(message: String) = Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
    fun close() = scope.cancel()
}
