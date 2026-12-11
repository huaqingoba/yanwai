package dev.jev.wechatmood.report

import android.app.Application
import dev.jev.wechatmood.core.MoodLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class ReportApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        CoroutineScope(Dispatchers.IO).launch {
            runCatching { ReportJobs.recover(this@ReportApplication) }
                .onFailure { MoodLog.e("REPORT_RECOVERY_FAILED", it) }
        }
    }
}
