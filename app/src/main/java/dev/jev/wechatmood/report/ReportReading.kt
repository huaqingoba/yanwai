package dev.jev.wechatmood.report

import dev.jev.wechatmood.core.AnalysisCacheKey
import dev.jev.wechatmood.core.SettingsConnectionUnavailableException
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.util.concurrent.CancellationException

internal enum class ReportReadProblem(val guidance: String) {
    MISSING("报告文件不存在或已删除"),
    PERMISSION("无权限读取报告文件"),
    EMPTY("报告内容为空"),
    INVALID("报告内容损坏或格式无效"),
    CONNECTION("报告服务连接失败，请重试"),
    TRANSFER("报告内容传输失败，请重试"),
    IO("报告文件读取失败，请重试"),
}

internal class ReportReadException(val problem: ReportReadProblem, cause: Throwable? = null) :
    IOException(problem.guidance, cause)

/** Shared by the module reader, the Provider and both viewers. Raw paths/errors stay in diagnostics. */
internal object ReportReading {
    fun problem(error: Throwable): ReportReadProblem = when (error) {
        is ReportReadException -> error.problem
        is SettingsConnectionUnavailableException -> ReportReadProblem.CONNECTION
        is AccessDeniedException, is SecurityException -> ReportReadProblem.PERMISSION
        is NoSuchFileException -> ReportReadProblem.MISSING
        is FileNotFoundException -> if (error.message.orEmpty().contains("Permission denied", true))
            ReportReadProblem.PERMISSION else ReportReadProblem.MISSING
        is org.json.JSONException, is IllegalArgumentException -> ReportReadProblem.INVALID
        else -> error.cause?.takeIf { it !== error }?.let(::problem) ?: ReportReadProblem.IO
    }

    fun message(error: Throwable) = "报告读取失败：${problem(error).guidance}。可重新生成。"

    fun read(file: File, reader: (File) -> String = { Files.newBufferedReader(it.toPath(), Charsets.UTF_8).use { input -> input.readText() } }): String =
        try {
            reader(file).also { if (it.isBlank()) throw ReportReadException(ReportReadProblem.EMPTY) }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { throw if (e is ReportReadException) e else ReportReadException(problem(e), e) }
}

internal data class ReportTextPage(val text: String, val next: Int, val total: Int, val digest: String)

/** Bounded strings avoid sharing private app-data descriptors with the injected host. */
internal object ReportTextTransfer {
    private const val PAGE_CHARS = 24_000

    fun page(value: String, offset: Int): ReportTextPage {
        require(offset in 0..value.length)
        var end = minOf(value.length, offset + PAGE_CHARS)
        if (end < value.length && value[end - 1].isHighSurrogate()) end--
        return ReportTextPage(value.substring(offset, end), if (end == value.length) -1 else end,
            value.length, AnalysisCacheKey.digest(value))
    }

    fun read(fetch: (Int) -> ReportTextPage): String {
        val result = StringBuilder()
        var digest: String? = null
        var total = -1
        while (true) {
            val part = fetch(result.length)
            if (digest == null) { digest = part.digest; total = part.total }
            if (part.digest != digest || part.total != total || part.text.length > PAGE_CHARS ||
                part.total < result.length + part.text.length ||
                (part.next != -1 && (part.text.isEmpty() || part.next != result.length + part.text.length)))
                throw ReportReadException(ReportReadProblem.TRANSFER)
            result.append(part.text)
            if (part.next == -1) break
        }
        if (result.length != total || AnalysisCacheKey.digest(result.toString()) != digest)
            throw ReportReadException(ReportReadProblem.TRANSFER)
        return result.toString().also { if (it.isBlank()) throw ReportReadException(ReportReadProblem.EMPTY) }
    }
}
