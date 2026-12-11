package dev.jev.wechatmood.report

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import dev.jev.wechatmood.reply.ReplyFailureKind
import dev.jev.wechatmood.reply.ReplyRequestFailure

/** Android's JSONObject accepts comments, bare keys, duplicate keys and trailing text.
 * Keep strict JSON syntax separate from the report's field/type validation. */
internal class ReportJson(input: String, relaxed: Boolean = false) {
    private val input = if (relaxed) unwrap(input) else input
    private var at = 0

    fun read(): JSONObject = try {
        expect(input.isNotBlank(), "内容为空，应返回一个 JSON 对象")
        val result = value(0)
        whitespace()
        expect(at == input.length, "JSON 对象后有多余内容")
        result as? JSONObject ?: throw ReplyRequestFailure(ReplyFailureKind.REPORT_VALIDATION,
            reportField = "$", reportDetail = "报告根节点应为 JSON 对象，实际收到${when (result) {
                is JSONArray -> "数组"; is String -> "字符串"; is Boolean -> "布尔值"; is Number -> "数字"; else -> " null"
            }}")
    } catch (e: ReplyRequestFailure) { throw e }
    catch (_: Exception) { throw syntax("JSON 语法无效") }

    private fun location(): String {
        val prefix = input.substring(0, at.coerceAtMost(input.length))
        return "第 ${prefix.count { it == '\n' } + 1} 行第 ${prefix.length - prefix.lastIndexOf('\n')} 列"
    }

    private fun syntax(reason: String) = ReplyRequestFailure(ReplyFailureKind.REPORT_JSON,
        reportDetail = "报告 JSON ${location()}：$reason")

    private fun expect(condition: Boolean, reason: String) {
        if (!condition) throw syntax(reason)
    }

    private fun requireInput() {
        if (at >= input.length) throw ReplyRequestFailure(ReplyFailureKind.TRUNCATED,
            reportDetail = "报告 JSON ${location()} 提前结束，字符串、数组或对象尚未闭合")
    }

    private fun whitespace() {
        while (at < input.length && input[at] in " \r\n\t") at++
    }

    private fun take(char: Char): Boolean {
        whitespace()
        if (input.getOrNull(at) != char) return false
        at++
        return true
    }

    private inline fun entries(end: Char, entry: () -> Unit) {
        if (take(end)) return
        do { entry() } while (take(','))
        requireInput()
        expect(take(end), "缺少逗号或结束符 $end")
    }

    private fun value(depth: Int): Any {
        expect(depth <= 12, "嵌套层数超过 12 层")
        whitespace()
        requireInput()
        return when (input.getOrNull(at)) {
            '{' -> {
                at++
                JSONObject().apply {
                    entries('}') {
                        val key = string()
                        expect(!has(key), "对象中出现重复字段")
                        whitespace()
                        requireInput()
                        expect(take(':'), "字段名后缺少冒号")
                        put(key, value(depth + 1))
                    }
                }
            }
            '[' -> {
                at++
                JSONArray().apply { entries(']') { put(value(depth + 1)) } }
            }
            '"' -> string()
            'n' -> literal("null", JSONObject.NULL)
            't' -> literal("true", true)
            'f' -> literal("false", false)
            '-', in '0'..'9' -> number()
            else -> throw syntax("应为对象、数组、双引号字符串、数字、true、false 或 null")
        }
    }

    private fun literal(text: String, value: Any): Any {
        if (input.length - at < text.length && text.startsWith(input.substring(at))) {
            at = input.length
            requireInput()
        }
        expect(input.startsWith(text, at), "无效的 JSON 字面值，应为 $text")
        at += text.length
        return value
    }

    private fun number(): Number {
        val start = at
        if (input[at] == '-') { at++; requireInput() }
        expect(input[at] in '0'..'9', "数字缺少整数部分")
        if (input[at++] != '0') while (input.getOrNull(at) in '0'..'9') at++
        fun digits() {
            requireInput()
            expect(input[at] in '0'..'9', "小数点或指数后缺少数字")
            while (input.getOrNull(at) in '0'..'9') at++
        }
        if (input.getOrNull(at) == '.') { at++; digits() }
        if (input.getOrNull(at) in listOf('e', 'E')) {
            at++
            if (input.getOrNull(at) in listOf('+', '-')) at++
            digits()
        }
        val text = input.substring(start, at)
        return text.toIntOrNull() ?: text.toLongOrNull() ?: text.toBigDecimal().also {
            expect(it.toDouble().isFinite(), "数字超过可表示的范围")
        }
    }

    private fun string(): String {
        whitespace()
        requireInput()
        expect(take('"'), "字段名和字符串必须使用双引号")
        val start = at - 1
        while (at < input.length) {
            when (val char = input[at++]) {
                '"' -> return JSONTokener(input.substring(start, at)).nextValue() as String
                '\\' -> {
                    requireInput()
                    when (input[at++]) {
                        'u' -> repeat(4) { requireInput(); expect(input[at++] in "0123456789abcdefABCDEF", "Unicode 转义必须有四位十六进制数字") }
                        '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> Unit
                        else -> throw syntax("字符串含无效转义")
                    }
                }
                else -> expect(char >= ' ', "字符串中含未转义的控制字符")
            }
        }
        requireInput()
        error("Unreachable")
    }

    companion object {
        /** Call only where the schema expects a scalar; text and message IDs stay strings. */
        internal fun scalar(value: Any?): Any? {
            if (value !is String) return value
            val text = value.trim()
            return when {
                text.equals("true", ignoreCase = true) -> true
                text.equals("false", ignoreCase = true) -> false
                else -> text.toIntOrNull() ?: text.toLongOrNull() ?: text.toBigDecimalOrNull() ?: value
            }
        }

        /** Retry may remove presentation wrappers, but still runs the strict JSON grammar. */
        private fun unwrap(raw: String): String {
            val text = raw.trim().removePrefix("\uFEFF").trim()
            return Regex("\\A```(?:json)?\\s*\\n?([\\s\\S]*?)\\n?```\\z", RegexOption.IGNORE_CASE)
                .matchEntire(text)?.groupValues?.get(1)?.trim() ?: text
        }
    }
}
