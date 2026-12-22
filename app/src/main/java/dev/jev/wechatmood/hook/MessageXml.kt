package dev.jev.wechatmood.hook

import java.io.StringReader
import javax.xml.parsers.SAXParserFactory
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.SAXParseException
import org.xml.sax.helpers.DefaultHandler

/** Bounded, inert XML for descriptive fields only. Never serialize a node into model evidence. */
internal object MessageXml {
    class Node(val name: String, val attributes: Map<String, String>) {
        val children = mutableListOf<Node>()
        val characters = StringBuilder()
        fun child(name: String): Node? = children.filter { it.name == name }.singleOrNull()
        fun at(vararg path: String): Node? = path.fold(this as Node?) { node, part -> node?.child(part) }
        fun value(): String? = characters.toString().takeIf { children.isEmpty() }
    }

    fun parse(content: String): Node? = runCatching {
        if (content.isBlank() || content.length > 65_536 ||
            Regex("<!\\s*(DOCTYPE|ENTITY)", RegexOption.IGNORE_CASE).containsMatchIn(content)) return null
        val stack = mutableListOf<Node>()
        var root: Node? = null
        var count = 0
        val handler = object : DefaultHandler() {
            override fun startElement(uri: String?, localName: String?, qName: String, attributes: Attributes) {
                if (stack.size >= 24 || ++count > 512) throw SAXException("XML structure limit")
                val node = Node(qName, (0 until attributes.length).associate {
                    attributes.getQName(it) to attributes.getValue(it)
                })
                if (stack.isEmpty()) root = node else stack.last().children += node
                stack += node
            }
            override fun endElement(uri: String?, localName: String?, qName: String?) { stack.removeAt(stack.lastIndex) }
            override fun characters(ch: CharArray, start: Int, length: Int) { stack.lastOrNull()?.characters?.append(ch, start, length) }
            override fun resolveEntity(publicId: String?, systemId: String?): InputSource = throw SAXException("External entity rejected")
            override fun error(e: SAXParseException) { throw e }
            override fun fatalError(e: SAXParseException) { throw e }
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
        root
    }.getOrNull()
}

internal object DescriptiveText {
    fun clean(raw: String?): String? = raw
        ?.replace(Regex("<[^>]*>"), "")
        ?.takeUnless { '<' in it || '>' in it }
        ?.replace(Regex("[\\p{Cc}\\s\\u200B\\uFEFF]+"), " ")?.trim()?.takeIf(String::isNotEmpty)

    fun bound(text: String, limit: Int = 120): String =
        if (text.codePointCount(0, text.length) <= limit) text else text.substring(0, text.offsetByCodePoints(0, limit))

    fun label(label: String, detail: String?): String {
        val part = clean(detail)?.takeUnless { it == label || it == label.removeSurrounding("[", "]") }
            ?.removePrefix("$label ")
        return bound(if (part == null) label else "$label $part")
    }
}
