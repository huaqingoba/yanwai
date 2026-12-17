package dev.jev.wechatmood.support

import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/** Resource semantics only: expands includes/styles, resolves labels, and selects a visible page. */
class SettingsResources(layout: String, panel: String? = null, private val includeHidden: Boolean = false) {
    data class Node(val id: String, val type: String, val attributes: Map<String, String>, val groupLabel: String) {
        val enabled get() = attributes["android:enabled"] != "false"
        val editable get() = attributes["android:inputType"] != "none"
        val savesState get() = attributes["android:saveEnabled"] != "false"
        val minimumHeight get() = attributes["android:minHeight"]?.removeSuffix("dp")?.toFloatOrNull() ?: 0f
        val label get() = listOf("android:contentDescription", "android:text", "android:hint")
            .firstNotNullOfOrNull { attributes[it]?.takeIf(String::isNotBlank) } ?: groupLabel
    }
    private fun xml(file: File) = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
    private fun children(element: Element) = (0 until element.childNodes.length).mapNotNull { element.childNodes.item(it) as? Element }
    private val styles = xml(File("src/main/res/values/styles.xml")).getElementsByTagName("style").let { rows ->
        (0 until rows.length).map { rows.item(it) as Element }.associateBy { it.getAttribute("name") }
    }
    private val strings = values("values/strings.xml", "string")
    private fun values(file: String, type: String): Map<String, String> {
        val rows = xml(File("src/main/res/$file")).getElementsByTagName(type)
        return (0 until rows.length).map { rows.item(it) as Element }.associate { it.getAttribute("name") to it.textContent }
    }
    private fun style(name: String): Map<String, String> {
        val element = styles[name] ?: return emptyMap()
        return style(element.getAttribute("parent")) + children(element).associate { it.getAttribute("name") to it.textContent }
    }
    private fun attributes(element: Element): Map<String, String> = style(element.getAttribute("style").removePrefix("@style/")) +
        (0 until element.attributes.length).associate {
            val attr = element.attributes.item(it)
            attr.nodeName to (if (attr.nodeValue.startsWith("@string/")) strings.getValue(attr.nodeValue.removePrefix("@string/")) else attr.nodeValue)
        }

    val nodes: List<Node> = buildList {
        val pages = setOf("homePanel", "emotionPanel", "replyPanel", "archivePanel", "modelsPanel", "aboutPanel")
        fun visit(element: Element, group: String = "", overrides: Map<String, String> = emptyMap()) {
            val attrs = attributes(element) + overrides
            val id = attrs["android:id"].orEmpty().substringAfterLast('/')
            if (panel != null && id in pages && id != panel) return
            if (!includeHidden && attrs["android:visibility"] in setOf("gone", "invisible") && id != panel) return
            if (element.tagName == "include") {
                val included = xml(File("src/main/res/layout/${attrs.getValue("layout").removePrefix("@layout/")}.xml"))
                visit(included.documentElement, group, attrs.filterKeys { it != "layout" })
                return
            }
            add(Node(id, element.tagName, attrs, group))
            val label = attrs["android:hint"] ?: group
            children(element).forEach { visit(it, label) }
        }
        visit(xml(File("src/main/res/layout/$layout.xml")).documentElement)
    }
    fun node(id: String) = nodes.single { it.id == id }
    /** Explanatory text in reading order; its surrounding containers may change freely. */
    fun explanationAfter(id: String): String = nodes.dropWhile { it.id != id }.drop(1)
        .first { it.type == "TextView" }.attributes["android:text"].orEmpty()
    fun colors(dark: Boolean) = values("values/colors.xml", "color").let { base ->
        if (dark) base + values("values-night/colors.xml", "color") else base
    }.mapValues { (_, value) -> (0xFF000000L or value.removePrefix("#").toLong(16)).toInt() }
}

object PresentationContrast {
    const val NORMAL_TEXT = 4.5
    fun ratio(first: Int, second: Int): Double {
        fun luminance(color: Int): Double {
            fun component(shift: Int): Double {
                val value = ((color ushr shift) and 255) / 255.0
                return if (value <= 0.04045) value / 12.92 else ((value + 0.055) / 1.055).pow(2.4)
            }
            return 0.2126 * component(16) + 0.7152 * component(8) + 0.0722 * component(0)
        }
        val a = luminance(first); val b = luminance(second)
        return (max(a, b) + 0.05) / (min(a, b) + 0.05)
    }
}
