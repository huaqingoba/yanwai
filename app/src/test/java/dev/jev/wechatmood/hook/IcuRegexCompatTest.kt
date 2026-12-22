package dev.jev.wechatmood.hook

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Android's regex engine (ICU) rejects literal `{`/`}` that JVM's Pattern accepts unless escaped.
 * Scan single-line `Regex("...")` literals so a JVM-green test suite cannot hide another
 * ExceptionInInitializerError waiting for the device (2.28.11-2.28.14 SystemNoticeText regression).
 */
class IcuRegexCompatTest {
    private val literal = Regex("""Regex\(\s*("(?:[^"\\]|\\.)*")""")

    private fun decode(kotlinString: String): String {
        val body = kotlinString.substring(1, kotlinString.length - 1)
        val out = StringBuilder()
        var i = 0
        while (i < body.length) {
            val c = body[i]
            if (c == '\\' && i + 1 < body.length) {
                val n = body[i + 1]
                when (n) {
                    'n' -> out.append('\n'); 't' -> out.append('\t'); 'r' -> out.append('\r')
                    'u' -> {
                        if (i + 5 < body.length) {
                            val hex = body.substring(i + 2, i + 6)
                            val code = hex.toIntOrNull(16)
                            if (code != null) { out.append(code.toChar()); i += 6; continue }
                        }
                        out.append(n)
                    }
                    else -> out.append(n)
                }
                i += 2
            } else {
                out.append(c); i++
            }
        }
        return out.toString()
    }

    private fun unescapedBraces(pattern: String): List<Int> {
        val bad = mutableListOf<Int>()
        var i = 0
        while (i < pattern.length) {
            val c = pattern[i]
            if (c == '\\') {
                // \p{...} and \P{...} property classes own their braces.
                if (i + 2 < pattern.length && (pattern[i + 1] == 'p' || pattern[i + 1] == 'P') &&
                    pattern[i + 2] == '{') {
                    val end = pattern.indexOf('}', i + 3)
                    i = if (end >= 0) end + 1 else pattern.length
                } else {
                    i += 2
                }
                continue
            }
            if (c == '{') {
                val m = Regex("""\{\d+(?:,\d*)?}""").matchAt(pattern, i)
                if (m != null) { i = m.range.last + 1; continue }
                bad += i
            } else if (c == '}') {
                bad += i
            }
            i++
        }
        return bad
    }

    @Test fun regexLiteralsEscapeLiteralBraces() {
        val root = File("src/main/java/dev/jev/wechatmood")
        val problems = mutableListOf<String>()
        root.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            file.readLines().forEachIndexed { index, line ->
                literal.findAll(line).forEach { match ->
                    val literalText = match.groupValues[1]
                    if ("\${" in literalText) return@forEach
                    val decoded = decode(literalText)
                    val bad = unescapedBraces(decoded)
                    if (bad.isNotEmpty()) {
                        problems += "${file.name}:${index + 1} unescaped brace(s) in $decoded"
                    }
                }
            }
        }
        assertTrue("ICU rejects unescaped literal braces:\n" + problems.joinToString("\n"), problems.isEmpty())
    }
}
