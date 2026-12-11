package dev.jev.wechatmood.report

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import dev.jev.wechatmood.reply.ReplyFailureKind
import dev.jev.wechatmood.reply.ReplyRequestFailure

/** Android's JSONObject accepts comments, bare keys, duplicate keys and trailing text.
 * Keep strict JSON syntax separate from the report's field/type validation. */
internal class ReportJson(private val input: String) {
    private var at = 0

    fun read(): JSONObject = try {
        if (input.isBlank()) throw ReplyRequestFailure(ReplyFailureKind.REPORT_JSON)
        val result = value(0)
        whitespace()
        require(at == input.length)
        result as? JSONObject ?: throw ReplyRequestFailure(ReplyFailureKind.REPORT_VALIDATION)
    } catch (e: ReplyRequestFailure) { throw e }
    catch (_: Exception) { throw ReplyRequestFailure(ReplyFailureKind.REPORT_JSON) }

    private fun requireInput() {
        if (at >= input.length) throw ReplyRequestFailure(ReplyFailureKind.TRUNCATED)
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
        require(take(end))
    }

    private fun value(depth: Int): Any {
        require(depth <= 12)
        whitespace()
        requireInput()
        return when (input.getOrNull(at)) {
            '{' -> {
                at++
                JSONObject().apply {
                    entries('}') {
                        val key = string()
                        require(!has(key))
                        whitespace()
                        requireInput()
                        require(take(':'))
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
            else -> error("Invalid report value")
        }
    }

    private fun literal(text: String, value: Any): Any {
        if (input.length - at < text.length && text.startsWith(input.substring(at)))
            throw ReplyRequestFailure(ReplyFailureKind.TRUNCATED)
        require(input.startsWith(text, at))
        at += text.length
        return value
    }

    private fun number(): Number {
        val start = at
        if (input[at] == '-') { at++; requireInput() }
        require(input[at] in '0'..'9')
        if (input[at++] != '0') while (input.getOrNull(at) in '0'..'9') at++
        fun digits() {
            requireInput()
            require(input[at] in '0'..'9')
            while (input.getOrNull(at) in '0'..'9') at++
        }
        if (input.getOrNull(at) == '.') { at++; digits() }
        if (input.getOrNull(at) in listOf('e', 'E')) {
            at++
            if (input.getOrNull(at) in listOf('+', '-')) at++
            digits()
        }
        val text = input.substring(start, at)
        return text.toIntOrNull() ?: text.toDouble()
    }

    private fun string(): String {
        whitespace()
        requireInput()
        require(take('"'))
        val start = at - 1
        while (at < input.length) {
            when (val char = input[at++]) {
                '"' -> return JSONTokener(input.substring(start, at)).nextValue() as String
                '\\' -> {
                    requireInput()
                    when (input[at++]) {
                        'u' -> repeat(4) { requireInput(); require(input[at++] in "0123456789abcdefABCDEF") }
                        '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> Unit
                        else -> error("Invalid report string escape")
                    }
                }
                else -> require(char >= ' ')
            }
        }
        throw ReplyRequestFailure(ReplyFailureKind.TRUNCATED)
    }
}
