package dev.jev.wechatmood.hook

import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.SAXParseException
import org.xml.sax.helpers.DefaultHandler
import java.io.StringReader
import java.util.Locale
import javax.xml.parsers.SAXParserFactory

internal object MessageLocation {
    private data class Fields(val label: String?, val poiName: String?, val x: String?, val y: String?)

    fun parse(content: String): String? {
        if (content.isBlank() || content.length > 65_536 || content.contains("<!DOCTYPE", ignoreCase = true)) return null
        val fields = parseFields(content) ?: return null
        val labels = listOf(fields.label, fields.poiName).mapNotNull { it?.trim()?.takeIf(String::isNotBlank) }.distinct()
        val coordinate = coordinate(fields.x, fields.y)
        if (labels.isEmpty() && coordinate == null) return null
        return buildString {
            append('[').append(0x4F4D.toChar()).append(0x7F6E.toChar()).append(']')
            if (labels.isNotEmpty()) append(' ').append(labels[0])
            if (labels.size > 1) append(0xFF08.toChar()).append(labels[1]).append(0xFF09.toChar())
            if (coordinate != null) append(' ').append(0x5750.toChar()).append(0x6807.toChar()).append(' ').append(coordinate)
        }
    }

    private fun parseFields(content: String): Fields? = runCatching {
        var depth = 0
        var found = false
        var fields: Fields? = null
        val handler = object : DefaultHandler() {
            override fun startElement(uri: String?, localName: String?, qName: String, attributes: Attributes?) {
                depth++
                if (depth > 12 || depth == 1 && qName != "msg") throw SAXException("Unsupported location XML")
                if (depth == 2 && qName == "location" && !found) {
                    found = true
                    fields = Fields(attributes?.getValue("label"), attributes?.getValue("poiname"),
                        attributes?.getValue("x"), attributes?.getValue("y"))
                }
            }
            override fun endElement(uri: String?, localName: String?, qName: String?) { depth-- }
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
        fields
    }.getOrNull()

    private fun coordinate(x: String?, y: String?): String? {
        val longitude = x?.trim()?.toDoubleOrNull()?.takeIf(Double::isFinite) ?: return null
        val latitude = y?.trim()?.toDoubleOrNull()?.takeIf(Double::isFinite) ?: return null
        return "${format(longitude)},${format(latitude)}"
    }

    private fun format(value: Double): String = String.format(Locale.US, "%.3f", value)
}
