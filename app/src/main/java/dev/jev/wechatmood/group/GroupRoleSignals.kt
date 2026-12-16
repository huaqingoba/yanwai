package dev.jev.wechatmood.group

import dev.jev.wechatmood.hook.MessageMetadata
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.SAXParseException
import org.xml.sax.helpers.DefaultHandler
import java.io.StringReader
import javax.xml.parsers.SAXParserFactory

/** Format/keyword clues only; this deliberately makes no claim about semantic influence or personality. */
internal object GroupRoleSignals {
    private val url = Regex("\\bhttps?://[^\\s]+", RegexOption.IGNORE_CASE)
    private val keywords = linkedMapOf(
        "工作协作" to listOf("工作", "项目", "开会", "需求", "任务", "代码", "上线", "会议"),
        "约饭出行" to listOf("吃饭", "聚餐", "餐厅", "周末", "旅行", "出发", "地铁", "酒店"),
        "日常关心" to listOf("早安", "晚安", "休息", "生病", "身体", "辛苦", "谢谢", "开心"),
        "消费事务" to listOf("付款", "账单", "快递", "发票", "报销", "转账", "购物"),
    )

    fun isRelay(row: MessageMetadata): Boolean = when (row.type) {
        1 -> row.plainText()?.let(url::containsMatchIn) == true
        49, 822083633 -> appType(row.content.substringAfter(":\n")) in setOf(5, 6, 19, 33, 36)
        else -> false
    }

    fun topics(row: MessageMetadata, voiceText: String?, relay: Boolean): List<String> {
        val text = (if (row.type == 34) voiceText else row.plainText()).orEmpty()
        val result = keywords.filterValues { words -> words.any { text.contains(it, ignoreCase = true) } }.keys.toMutableList()
        if (relay) result.add("资源分享")
        if (result.isEmpty()) result.add(if (text.isBlank()) "无可分类正文" else "未分类")
        return result
    }

    /** Read only the direct appmsg/type. Nested appmsg types and malformed XML are not shares. */
    private fun appType(xml: String): Int? {
        if (xml.isBlank() || xml.length > 65_700 ||
            Regex("<!\\s*(DOCTYPE|ENTITY)", RegexOption.IGNORE_CASE).containsMatchIn(xml)) return null
        return runCatching {
            val path = mutableListOf<String>()
            val type = StringBuilder()
            var found = false
            var elements = 0
            val handler = object : DefaultHandler() {
                fun typePath() = path == listOf("msg", "appmsg", "type") || path == listOf("appmsg", "type")
                override fun startElement(uri: String?, localName: String?, qName: String, attributes: Attributes?) {
                    if (path.size >= 24 || ++elements > 512 || typePath()) throw SAXException("Invalid structure")
                    path.add(qName)
                    if (path.size == 1 && qName !in setOf("msg", "appmsg")) throw SAXException("Unknown root")
                    if (typePath()) { if (found) throw SAXException("Duplicate type"); found = true }
                }
                override fun characters(ch: CharArray, start: Int, length: Int) { if (typePath()) type.append(ch, start, length) }
                override fun endElement(uri: String?, localName: String?, qName: String?) { path.removeAt(path.lastIndex) }
                override fun resolveEntity(publicId: String?, systemId: String?): InputSource = throw SAXException("External entity rejected")
                override fun error(e: SAXParseException) { throw e }
                override fun fatalError(e: SAXParseException) { throw e }
            }
            SAXParserFactory.newInstance().newSAXParser().parse(InputSource(StringReader(xml)), handler)
            type.toString().trim().toIntOrNull()
        }.getOrNull()
    }
}
