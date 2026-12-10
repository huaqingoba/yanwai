package dev.jev.wechatmood.core

import org.json.JSONException
import org.json.JSONTokener

/** Read complete JSON values without converting untouched numbers, strings or nested records. */
internal class JsonSource(private val source: String) {
    private var at = 0

    fun arrayValues(): List<String> = buildList {
        array(0) { start -> add(source.substring(start, at)) }
        finish()
    }

    fun objectFields(): MutableMap<String, String> = linkedMapOf<String, String>().apply {
        obj(0) { key, start -> put(key, source.substring(start, at)) }
        finish()
    }

    private fun invalid(): Nothing = throw JSONException("Invalid JSON at character $at")

    private fun whitespace() {
        while (at < source.length && source[at] in " \r\n\t") at++
    }

    private fun finish() {
        whitespace()
        if (at != source.length) invalid()
    }

    private fun take(char: Char): Boolean {
        whitespace()
        if (source.getOrNull(at) != char) return false
        at++
        return true
    }

    private inline fun entries(open: Char, close: Char, entry: () -> Unit) {
        if (!take(open)) invalid()
        if (take(close)) return
        do {
            whitespace()
            entry()
        } while (take(','))
        if (!take(close)) invalid()
    }

    private fun array(depth: Int, item: ((Int) -> Unit)? = null) = entries('[', ']') {
        val start = at
        value(depth + 1)
        item?.invoke(start)
    }

    private fun obj(depth: Int, field: ((String, Int) -> Unit)? = null) {
        val keys = mutableSetOf<String>()
        entries('{', '}') {
            val keyStart = at
            string()
            val key = JSONTokener(source.substring(keyStart, at)).nextValue() as String
            if (!keys.add(key) || !take(':')) invalid()
            whitespace()
            val start = at
            value(depth + 1)
            field?.invoke(key, start)
        }
    }

    private fun string() {
        if (source.getOrNull(at++) != '"') invalid()
        while (at < source.length) {
            when (val char = source[at++]) {
                '"' -> return
                '\\' -> when (source.getOrNull(at++)) {
                    '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> Unit
                    'u' -> repeat(4) { if (source.getOrNull(at++) !in HEX) invalid() }
                    else -> invalid()
                }
                else -> if (char < ' ') invalid()
            }
        }
        invalid()
    }

    private fun value(depth: Int) {
        if (depth > 128) invalid()
        when (source.getOrNull(at)) {
            '{' -> obj(depth)
            '[' -> array(depth)
            '"' -> string()
            else -> at = (LITERAL.matchAt(source, at) ?: invalid()).range.last + 1
        }
    }

    private companion object {
        val HEX = "0123456789abcdefABCDEF".toSet()
        val LITERAL = Regex("""true|false|null|-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?""")
    }
}
