package dev.jev.wechatmood.report

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class ReportWebSafeAreaTest {
    private fun data() = JSONObject(javaClass.getResource("/report/report-fixture.json")!!.readText())

    @Test fun embeddedSafetyChangesOnlyTheHeadAndLeavesBothSkinsAndExportedBackgroundsIntact() {
        for (skin in ReportSkin.entries) {
            val original = ReportRenderer.render(data(), dark = false, skin = skin)
            val safe = ReportWebSafeArea { null }
            safe.applyInsets(130, 72)
            val html = safe.prepare(original)
            assertTrue(html.startsWith(original.substringBefore("</head>")))
            assertEquals(original.substringAfter("</head>"), html.substringAfter("</head>"))
            assertTrue(html.substringBefore("</head>").contains(safe.script()))
            assertTrue(safe.script().contains("'${skin.id}'"))
            assertFalse(original.contains("data-report-safe-area"))
            assertFalse(html.substringAfter("</head>").contains("--report-safe-"))
        }
    }

    @Test fun wrappedSafeSpaceExtendsTheExistingHeroGradientWithoutMovingTheFullWidthShell() {
        val original = ReportHtmlWrapped.render(data())
        val safe = ReportWebSafeArea { null }
        safe.applyInsets(140, 96)
        val html = safe.prepare(original)
        val gradient = Regex("""\.hero::before \{([^}]+)}""").find(html)!!.groupValues[1]
        assertTrue(gradient.contains("position: absolute"))
        assertTrue(gradient.contains("inset: 0"))
        assertEquals(2, Regex("radial-gradient").findAll(gradient).count())
        assertTrue(html.contains("html, body, main.container { width: 100%; max-width: none; margin: 0; padding: 0; background: var(--bg); }"))
        assertTrue(html.contains("html[data-report-safe-area=\"wrapped\"] .hero { padding-top: calc(80px + var(--report-safe-top)); }"))
        assertTrue(html.contains("html[data-report-safe-area=\"wrapped\"] .footer { padding-bottom: calc(32px + var(--report-safe-bottom)); }"))
        assertFalse(html.contains("html[data-report-safe-area=\"wrapped\"] body"))
    }

    @Test fun initialLoadingExitAndNegativeInsetsAlwaysPrepareZeroAdditionalSafety() {
        val safe = ReportWebSafeArea { null }
        val original = ReportHtmlWrapped.render(data())
        safe.prepare(original)
        val initial = safe.script()
        assertTrue(initial.contains("if (0 || 0)"))
        safe.applyInsets(130, 72)
        assertTrue(safe.script().contains("if (130 || 72)"))
        safe.applyInsets(0, 0)
        assertEquals(initial, safe.script())
        safe.applyInsets(-130, -72)
        assertEquals(initial, safe.script())
        val reloaded = safe.prepare(original)
        assertTrue(reloaded.contains(initial))
        assertEquals("legacy report", safe.prepare("legacy report"))
    }

    @Test fun temperatureClassicHeroKeepsClassicInsetsWhileWrappedHeroUsesWrappedInsets() {
        val safe = ReportWebSafeArea { null }
        val classic = safe.prepare("<html><head></head><body data-report-skin=\"classic\"><header class=\"hero\"></header></body></html>")
        assertTrue(classic.contains("'classic'"))
        val wrapped = safe.prepare("<html><head></head><body data-report-skin=\"wrapped\"><header class=\"hero\"></header></body></html>")
        assertTrue(wrapped.contains("'wrapped'"))
    }

    @Test fun bothReadersUseTheSharedHeadInjectionAndReapplyCurrentInsetsBeforeMarkingRenderReady() {
        for ((path, load, ready) in listOf(
            Triple("ui/ReportViewActivity.kt", "ReportWebContent.load(viewer, html, htmlSafeArea)", "imageCapture?.onPageFinished()"),
            Triple("report/ReportHistoryDialog.kt", "ReportWebContent.load(currentWeb, html, htmlSafeArea)", "capture.onPageFinished()"),
        )) {
            val source = File("src/main/java/dev/jev/wechatmood/$path").readText()
            assertTrue(path, source.contains("ReportWebSafeArea { web }"))
            assertTrue(path, source.contains(load))
            val finished = source.substringAfter("onFinished =").substringBefore("onFailure =")
            assertTrue(path, finished.indexOf("htmlSafeArea.onPageFinished()") in 0 until finished.indexOf(ready))
        }
    }

    /** Execute these exact production-generated documents/scripts in the offline Node DOM tests. */
    @Test fun exportSafeAreaFixtures() {
        val directory = File("build/safe-area-fixtures").apply { mkdirs() }
        for (skin in ReportSkin.entries) {
            val safe = ReportWebSafeArea { null }
            val original = ReportRenderer.render(data(), false, skin)
            File(directory, "${skin.id}-normal.html").writeText(safe.prepare(original))
            safe.applyInsets(130, 72)
            File(directory, "${skin.id}-fullscreen.html").writeText(safe.prepare(original))
            safe.applyInsets(48, 96)
            File(directory, "${skin.id}-rotation.js").writeText(safe.script())
            safe.applyInsets(0, 0)
            File(directory, "${skin.id}-exit.js").writeText(safe.script())
        }
    }
}
