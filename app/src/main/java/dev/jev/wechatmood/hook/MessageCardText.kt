package dev.jev.wechatmood.hook

import java.io.StringReader
import java.net.URI
import java.util.Locale
import javax.xml.parsers.SAXParserFactory
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.SAXParseException
import org.xml.sax.helpers.DefaultHandler

/** Extract only small descriptive fields from non-text WeChat messages. */
internal object MessageCardText {
    const val MAX_LENGTH = 120
    private const val MAX_INPUT_LENGTH = 65_536
    private const val MAX_FIELD_LENGTH = 2_048
    private val fieldPaths = setOf(
        "msg/appmsg/type", "msg/appmsg/title", "msg/appmsg/des", "msg/appmsg/url",
        "msg/appmsg/appattach/totallen",
    )

    private data class Fields(
        val nickname: String?,
        val playLength: String?,
        val appCount: Int,
        val appFields: Map<String, String?>,
    )

    fun descriptiveText(type: Int, rawContent: String): String? = runCatching {
        when (type) {
            42 -> {
                val nickname = runCatching { parse(rawContent)?.nickname.cleanPart() }.getOrNull()
                bounded("[\u540d\u7247]", nickname)
            }
            43 -> bounded("[\u89c6\u9891]", runCatching { parse(rawContent)?.playLength?.let(::duration) }.getOrNull())
            47 -> "[\u8868\u60c5]"
            49 -> appMessage(rawContent)
            50 -> "[\u97f3\u89c6\u9891\u901a\u8bdd]"
            62 -> bounded("[\u77ed\u89c6\u9891]", runCatching { parse(rawContent)?.playLength?.let(::duration) }.getOrNull())
            else -> null
        }
    }.getOrNull()

    private fun appMessage(content: String): String? {
        val fields = runCatching { parse(content) }.getOrNull() ?: return "[\u5361\u7247\u6d88\u606f]"
        if (fields.appCount != 1) return "[\u5361\u7247\u6d88\u606f]"
        val subtype = fields.appFields["msg/appmsg/type"]?.toIntOrNull()
            ?: return bounded("[\u5361\u7247\u6d88\u606f]", fields.appFields["msg/appmsg/title"].cleanPart())
        val title = fields.appFields["msg/appmsg/title"].cleanPart()
        return when (subtype) {
            57 -> return null
            5 -> bounded("[\u94fe\u63a5]", listOfNotNull(title, fields.appFields["msg/appmsg/des"].cleanPart(),
                domain(fields.appFields["msg/appmsg/url"])).joinToString(" \u00b7 "))
            6 -> bounded("[\u6587\u4ef6]", listOfNotNull(title,
                fields.appFields["msg/appmsg/appattach/totallen"]?.let(::fileSize)).joinToString(" \u00b7 "))
            33, 36 -> bounded("[\u5c0f\u7a0b\u5e8f]", title)
            else -> bounded("[\u5361\u7247\u6d88\u606f]", title)
        }
    }

    private fun parse(content: String): Fields? {
        if (content.isBlank() || content.length > MAX_INPUT_LENGTH) return null
        var depth = 0
        var elementCount = 0
        var appCount = 0
        var nickname: String? = null
        var playLength: String? = null
        val values = mutableMapOf<String, MutableList<StringBuilder>>()
        val paths = mutableListOf<String>()
        val handler = object : DefaultHandler() {
            override fun startElement(uri: String?, localName: String?, qName: String, attributes: Attributes?) {
                if (++depth > 24 || paths.size >= 24 || ++elementCount > 512) throw SAXException("XML structure limit")
                if (depth == 1 && qName != "msg") throw SAXException("Unexpected message root")
                paths += qName
                val path = paths.joinToString("/")
                if (path == "msg") nickname = attributes?.getValue("nickname")
                if (path == "msg/videomsg") playLength = attributes?.getValue("playlength")
                if (path == "msg/appmsg" && ++appCount > 1) throw SAXException("Ambiguous app message")
                if (path in fieldPaths) {
                    val entries = values.getOrPut(path) { mutableListOf() }
                    if (entries.isNotEmpty()) throw SAXException("Ambiguous app field")
                    entries += StringBuilder()
                }
            }

            override fun endElement(uri: String?, localName: String?, qName: String?) {
                paths.removeAt(paths.lastIndex)
                depth--
            }

            override fun characters(ch: CharArray, start: Int, length: Int) {
                val buffer = values[paths.joinToString("/")]?.lastOrNull() ?: return
                val remaining = MAX_FIELD_LENGTH - buffer.length
                if (remaining > 0) buffer.append(ch, start, minOf(length, remaining))
            }

            override fun resolveEntity(publicId: String?, systemId: String?): InputSource =
                throw SAXException("External entity rejected")

            override fun error(error: SAXParseException) { throw error }
            override fun fatalError(error: SAXParseException) { throw error }
        }
        val factory = SAXParserFactory.newInstance().apply {
            isNamespaceAware = false
            isValidating = false
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
        }
        factory.newSAXParser().parse(InputSource(StringReader(content)), handler)
        return Fields(nickname, playLength, appCount, values.mapValues { (_, entries) ->
            entries.singleOrNull()?.toString()
        })
    }

    private fun String?.cleanPart(): String? = this
        ?.map { if (it == '<' || it == '>' || it.isISOControl()) ' ' else it }
        ?.joinToString("")
        ?.replace(Regex("\\s+"), " ")
        ?.trim()
        ?.takeIf(String::isNotEmpty)

    private fun domain(raw: String?): String? = runCatching {
        val uri = URI(raw?.trim())
        uri.takeIf { it.scheme in setOf("http", "https") && it.userInfo == null }
            ?.host?.cleanPart()?.lowercase(Locale.ROOT)
    }.getOrNull()

    private fun duration(raw: String): String? = raw.toLongOrNull()
        ?.takeIf { it in 1..36_000 }
        ?.let { "${it}\u79d2" }

    private fun fileSize(raw: String): String? {
        val bytes = raw.toLongOrNull()?.takeIf { it >= 0 } ?: return null
        if (bytes < 1_024) return "$bytes B"
        val units = listOf("KB", "MB", "GB", "TB")
        var size = bytes.toDouble()
        var unit = -1
        while (size >= 1_024 && unit < units.lastIndex) {
            size /= 1_024
            unit++
        }
        return String.format(Locale.ROOT, "%.1f %s", size, units[unit])
    }

    private fun bounded(prefix: String, detail: String?): String {
        val text = if (detail.isNullOrBlank()) prefix else "$prefix ${detail.trim()}"
        if (text.length <= MAX_LENGTH) return text
        val safeEnd = text.offsetByCodePoints(0, MAX_LENGTH)
        return text.substring(0, safeEnd)
    }
}
