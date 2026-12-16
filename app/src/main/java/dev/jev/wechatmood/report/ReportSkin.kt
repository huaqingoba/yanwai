package dev.jev.wechatmood.report

import android.content.Context
import dev.jev.wechatmood.core.ModulePrefs
import org.json.JSONObject

internal enum class ReportSkin(val id: String, val label: String) {
    CLASSIC("classic", "经典"), WRAPPED("wrapped", "图文卡");

    companion object {
        const val KEY = "report_skin"
        fun resolve(value: String?) = entries.firstOrNull { it.id == value } ?: CLASSIC
    }
}

/** A viewer preference only: never updates analysis settings, report JSON, or the job queue. */
internal object ReportSkinSettings {
    fun load(context: Context): ReportSkin = load { key ->
        context.getSharedPreferences(ModulePrefs.FILE_NAME, 0).all[key] as? String
    }

    fun save(context: Context, skin: ReportSkin) = save(skin) { key, value ->
        check(context.getSharedPreferences(ModulePrefs.FILE_NAME, 0).edit().putString(key, value).commit()) {
            "报告样式未能保存，请重试"
        }
    }

    internal fun load(read: (String) -> String?) = ReportSkin.resolve(read(ReportSkin.KEY))
    internal fun save(skin: ReportSkin, write: (String, String) -> Unit) = write(ReportSkin.KEY, skin.id)
}

/** The only template dispatch. All inputs are already-saved report data. */
internal object ReportRenderer {
    fun render(data: JSONObject, dark: Boolean? = null, skin: ReportSkin = ReportSkin.CLASSIC): String =
        when {
            TemperatureReport.isTemperature(data) -> TemperatureReportHtml.render(data, dark, skin)
            WrappedReportData.isWrapped(data) -> ReportHtmlWrapped.renderWrapped(data)
            else -> when (skin) {
                ReportSkin.CLASSIC -> ReportHtml.render(data, dark)
                ReportSkin.WRAPPED -> ReportHtmlWrapped.render(data)
            }
        }
}
