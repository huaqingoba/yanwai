package dev.jev.wechatmood.report

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/** Android's JSONObject accepts comments, bare keys, duplicate keys and trailing text.
 * Read only the JSON types in the report contract, including exact decimal integers. */
internal class ReportJson(private val input: String) {
    private var at = 0

    fun read(): JSONObject {
        val result = value(0) as JSONObject
        whitespace()
        require(at == input.length)
        return result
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
        require(take(end))
    }

    private fun value(depth: Int): Any {
        require(depth <= 12)
        whitespace()
        return when (input.getOrNull(at)) {
            '{' -> {
                at++
                JSONObject().apply {
                    entries('}') {
                        val key = string()
                        require(!has(key) && take(':'))
                        put(key, value(depth + 1))
                    }
                }
            }
            '[' -> {
                at++
                JSONArray().apply { entries(']') { put(value(depth + 1)) } }
            }
            '"' -> string()
            'n' -> {
                require(input.startsWith("null", at))
                at += 4
                JSONObject.NULL
            }
            in '0'..'9' -> {
                val start = at++
                if (input[start] != '0') while (at < input.length && input[at] in '0'..'9') at++
                input.substring(start, at).toInt()
            }
            else -> error("Invalid report value")
        }
    }

    private fun string(): String {
        require(take('"'))
        val start = at - 1
        while (at < input.length) {
            when (val char = input[at++]) {
                '"' -> return JSONTokener(input.substring(start, at)).nextValue() as String
                '\\' -> when (input[at++]) {
                    'u' -> repeat(4) { require(input[at++] in "0123456789abcdefABCDEF") }
                    '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> Unit
                    else -> error("Invalid report string escape")
                }
                else -> require(char >= ' ')
            }
        }
        error("Unterminated report string")
    }
}
