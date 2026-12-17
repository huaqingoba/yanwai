package dev.jev.wechatmood.report

import dev.jev.wechatmood.ui.reportReaderHtml
import dev.jev.wechatmood.support.SettingsResources
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.w3c.dom.Element
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.xml.parsers.DocumentBuilderFactory

class ReportNavigationTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun sharedReportBarPutsBackFirstTitleInMiddleAndDownloadLast() {
        val nodes = elements()
        val heading = nodes.single { it.getAttribute("android:id") == "@+id/heading" }
        val controls = nodes.filter { it.parentNode === heading.parentNode }
        assertEquals(listOf("@+id/back", "@+id/heading", "@+id/skin", "@+id/save", "@+id/fullscreen"), controls.map { it.getAttribute("android:id") })
        assertEquals("‹ 返回", node("back").getAttribute("android:text"))
        assertEquals("关系报告", heading.getAttribute("android:text"))
        assertEquals("保存", node("save").getAttribute("android:text"))
        assertEquals("样式", node("skin").getAttribute("android:text"))
        assertEquals("gone", node("skin").getAttribute("android:visibility"))
        assertEquals("gone", node("save").getAttribute("android:visibility"))
        assertEquals("全屏", node("fullscreen").getAttribute("android:text"))
        assertEquals("gone", node("fullscreen").getAttribute("android:visibility"))
    }

    @Test fun narrowBarsAndLargeFontsKeepAllActionsOnOneLineWithFortyEightDpTargets() {
        val page = SettingsResources("report_page", includeHidden = true)
        for (id in listOf("back", "skin", "save", "fullscreen")) {
            val action = node(id)
            assertEquals("48dp", action.getAttribute("android:minWidth"))
            assertTrue("$id needs a usable touch target", page.node(id).minimumHeight >= 48)
            assertEquals("wrap_content", page.node(id).attributes["android:layout_height"])
            assertEquals("true", action.getAttribute("android:singleLine"))
            assertFalse(action.hasAttribute("android:ellipsize"))
            assertFalse(action.hasAttribute("android:maxWidth"))
            assertFalse(action.hasAttribute("android:layout_weight"))
        }
        val heading = node("heading")
        assertEquals("0dp", heading.getAttribute("android:layout_width"))
        assertEquals("1", heading.getAttribute("android:layout_weight"))
        assertEquals("true", heading.getAttribute("android:singleLine"))
        assertEquals("end", heading.getAttribute("android:ellipsize"))
        assertEquals("true", heading.getAttribute("android:accessibilityHeading"))
        val toolbar = heading.parentNode as Element
        assertEquals("LinearLayout", toolbar.tagName)
        assertEquals("match_parent", toolbar.getAttribute("android:layout_width"))
        assertFalse(elements().any { it.tagName == "HorizontalScrollView" })
    }

    @Test fun readerUsesTheContactTitleInTheWeightedVisibleHeading() {
        val reader = source("ReportViewActivity")
        assertTrue(reader.contains("title = contactTime"))
        assertTrue(reader.contains("binding.heading.text = contactTime"))
        for (activity in listOf("ReportViewActivity", "ReportListActivity")) {
            assertTrue(source(activity).contains("ReportPageBinding.inflate(layoutInflater)"))
            assertTrue(source(activity).contains("binding.back.setOnClickListener { finish() }"))
        }
    }

    @Test fun bodyRetainsContactAndExactGenerationTimeInBothThemes() {
        val stamp = Instant.parse("2026-12-01T08:09:37Z").toEpochMilli()
        val report = ReportResult("friend", "小林", stamp, ReportRange.fixed.first(), 1, 1, null,
            JSONObject().put("insufficient_reasons", JSONObject()), "可用消息不足")
        ReportStore.save(temp.root, report)
        val id = ReportStore.list(temp.root).single().id
        val formatted = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
            .format(Instant.ofEpochMilli(stamp).atZone(ZoneId.systemDefault()))
        for (dark in listOf(false, true)) {
            val (systemTitle, storedHtml) = ReportStore.forDisplay(temp.root, id, dark)
            val html = reportReaderHtml(storedHtml, id.stamp)
            assertEquals("小林 · $formatted", systemTitle)
            val bodyHeading = html.substringAfter("<header>").substringBefore("</header>")
            assertEquals(1, Regex("class=\"contact\">小林</p>").findAll(bodyHeading).count())
            assertTrue(bodyHeading.contains("生成于 $formatted</time>"))
        }
        assertTrue(source("ReportViewActivity").contains("showHtml(id, reportReaderHtml(html, id.stamp))"))
    }

    @Test fun readerTimeFormattingLeavesOtherBodyTimesAndEvidenceUntouched() {
        val instant = Instant.parse("2026-12-01T08:09:37Z")
        val generation = """<time datetime="$instant">生成于 2026-12-01 08:09</time>"""
        val evidence = """<time datetime="$instant">2026-12-01 08:09</time><p>证据原文</p>"""
        val html = reportReaderHtml(generation + evidence, instant.toEpochMilli())
        assertTrue(html.endsWith(evidence))
        assertEquals(html, reportReaderHtml(html, instant.toEpochMilli()))
        assertEquals(evidence, reportReaderHtml(evidence, instant.toEpochMilli()))
    }

    @Test fun readerAddsOneThemeAwareTranslucentGlassLayerOutsideReportContent() {
        val instant = Instant.parse("2026-12-01T08:09:37Z")
        val html = """<html><head><style>:root{--card:#19251F}</style></head><body><header><p>报告</p></header></body></html>"""
        val first = reportReaderHtml(html, instant.toEpochMilli())
        assertTrue(first.contains("data-yanwai-glass=\"true\""))
        assertTrue(first.contains("background-color:rgba(25,37,31,.84)"))
        assertTrue(first.indexOf("data-yanwai-glass") < first.indexOf("</head>"))
        assertEquals(1, Regex("data-yanwai-glass").findAll(first).count())
        assertEquals(first, reportReaderHtml(first, instant.toEpochMilli()))
        val wrapped = reportReaderHtml(
            """<html><head><style>:root{--surface: #111118;}</style></head><body></body></html>""",
            instant.toEpochMilli())
        assertTrue(wrapped.contains("background-color:rgba(17,17,24,.84)"))
        val light = reportReaderHtml(
            """<html><head><style>:root{--card:#FCFEFC;}</style></head><body></body></html>""",
            instant.toEpochMilli())
        assertTrue(light.contains("background-color:rgba(252,254,252,.84)"))
    }

    @Test fun readerRetainsOpeningFailureAndSaveInProgressStates() {
        val reader = source("ReportViewActivity")
        assertTrue(reader.contains("binding.save.isEnabled = false"))
        assertTrue(reader.contains("binding.status.text = \"正在打开报告…\""))
        assertTrue(reader.contains("binding.status.text = ReportReading.message(e)"))
        assertTrue(reader.contains("binding.save.text = \"重新生成\""))
        assertTrue(reader.contains("download.saving.observe(this) { updateSaveActions() }"))
        assertTrue(reader.contains("imageCapture?.isReady == true && !saving"))
    }

    @Test fun listRetainsNotificationActionWithoutOfferingReportDownloads() {
        val list = source("ReportListActivity")
        assertTrue(list.contains("binding.save.text = \"开启通知\""))
        assertTrue(list.contains("binding.save.visibility = if (ReportNotifications.progressEnabled(this)) View.GONE else View.VISIBLE"))
        assertFalse(list.contains("ReportDownloads"))
        assertFalse(list.contains("保存到下载"))
    }

    private fun source(name: String) = File("src/main/java/dev/jev/wechatmood/ui/$name.kt").readText()
    private fun node(id: String) = elements().single { it.getAttribute("android:id") == "@+id/$id" }
    private fun elements(): List<Element> {
        val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File("src/main/res/layout/report_page.xml")).getElementsByTagName("*")
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }
}
