package dev.jev.wechatmood.ui

import dev.jev.wechatmood.core.*
import dev.jev.wechatmood.support.PresentationContrast
import dev.jev.wechatmood.support.SettingsResources
import dev.jev.wechatmood.support.DisplaySettingsHarness
import org.junit.Assert.*
import org.junit.Test

/** Semantic resource contracts, independent of source wording and container nesting. */
class SettingsLayoutTest {
    @Test fun analysisChoicesExposeLabelledNonEditableControls() {
        val page = SettingsResources("intent_settings")
        listOf("emotionSource", "intentRoute").forEach {
            assertTrue(page.node(it).label.isNotBlank())
            assertTrue(page.node(it).enabled)
            assertFalse(page.node(it).editable)
        }
        assertEquals(setOf("jev", "llm"), EmotionSource.entries.map { it.id }.toSet())
        assertEquals(EmotionSource.entries.size, EmotionSource.entries.map { it.label }.distinct().size)
        EmotionSource.entries.forEach { assertTrue(it.label.isNotBlank()) }
    }

    @Test fun replyPageOffersVisibleRoleManagementAndModelConfiguration() {
        val page = SettingsResources("activity_main", "replyPanel")
        assertNotNull(page.node("roleManager"))
        assertTrue(page.node("openReplyModel").enabled)
        assertTrue(page.node("openReplyModel").label.isNotBlank())
    }

    @Test fun analysisPageKeepsCredentialsOnTheDedicatedModelPage() {
        val page = SettingsResources("intent_settings")
        assertFalse(page.nodes.any { it.attributes["android:inputType"] == "textPassword" })
        assertTrue(page.node("openModelSettings").enabled)
        assertTrue(page.node("openModelSettings").label.isNotBlank())
    }

    @Test fun manualReplyDoesNotRequireAnExtraPermissionSwitch() {
        assertFalse(SettingsResources("reply_settings").nodes.any { it.id == "replyConsent" })
    }

    @Test fun analysisChoicesRemainAccessibleWithoutPinningTheirExactHeight() {
        val page = SettingsResources("intent_settings")
        listOf("emotionSource", "configSource", "intentRoute").forEach {
            val field = page.node(it)
            assertFalse(field.editable)
            assertFalse(field.savesState)
            assertTrue("$it needs a usable touch target", field.minimumHeight >= 48)
            assertEquals("wrap_content", field.attributes["android:layout_height"])
            assertTrue(field.label.isNotBlank())
        }
    }

    @Test fun secretsNeverEnterAndroidSavedViewState() {
        listOf("activity_main", "intent_settings", "analysis_model_settings", "reply_settings").forEach { layout ->
            val page = SettingsResources(layout, if (layout == "activity_main") "modelsPanel" else null)
            page.nodes.filter { it.attributes["android:inputType"] == "textPassword" }.forEach {
                assertFalse("$layout must not persist keys in instance state", it.savesState)
                assertEquals("no", it.attributes["android:importantForAutofill"])
            }
        }
    }

    @Test fun fixedCardContentsHaveOneExplanationAndNoDisplaySwitches() {
        val controls = listOf("showIntent", "showConcern", "showTone")
        val main = elements("activity_main")
        val modelForms = elements("intent_settings") + elements("reply_settings")
        assertFalse(modelForms.any { it.getAttribute("android:id").removePrefix("@+id/") in controls })
        assertFalse((main + modelForms).any {
            it.getAttribute("android:id").removePrefix("@+id/") in controls && it.tagName.endsWith("Switch")
        })
        // Keep the existing home-entry scroll anchor as plain, non-interactive content.
        val explanation = main.single { it.getAttribute("android:id") == "@+id/showIntent" }
        assertEquals("TextView", explanation.tagName)
        assertEquals("意图解析、可能在意、情绪倾向三段固定显示。", explanation.getAttribute("android:text"))
        assertEquals("@+id/aboutPanel", (explanation.parentNode as Element).getAttribute("android:id"))
        assertFalse(explanation.hasAttribute("android:clickable"))
        assertFalse(explanation.hasAttribute("android:checkable"))
        assertFalse(main.any { it.getAttribute("android:id") in listOf("@+id/showConcern", "@+id/showTone", "@+id/cardDisplayStatus") })
    }

    @Test fun cardContentsHaveNoSettingsListenersOrWrites() {
        val activity = File("src/main/java/dev/jev/wechatmood/MainActivity.kt").readText()
        assertFalse(activity.contains("CardDisplaySettings"))
        assertFalse(activity.contains("binding.showConcern"))
        assertFalse(activity.contains("binding.showTone"))
        assertFalse(activity.contains("binding.cardDisplayStatus"))
        assertEquals(1, Regex("binding\\.showIntent\\b").findAll(activity).count())
        assertTrue(activity.contains("scrollTo(binding.showIntent)"))
    }

    @Test fun homeAndGuideDescribeFixedContentAndKeepAppearanceControlsDiscoverable() {
        val nodes = elements("activity_main")
        val home = nodes.single { it.getAttribute("android:id") == "@+id/entryDisplay" }
        assertEquals("卡片显示，固定三段解读 · 配色与不透明度", home.getAttribute("android:contentDescription"))
        assertTrue(nodes.any { it.getAttribute("android:text") == "固定三段解读 · 配色与不透明度" })
        val guide = nodes.single { it.getAttribute("android:text").contains("分析卡片固定显示") }
        assertTrue(guide.getAttribute("android:text").contains("意图解析、可能在意、情绪倾向"))
        assertTrue(guide.getAttribute("android:text").contains("配色与不透明度可在「更多」中调整"))
        assertFalse(nodes.any { it.getAttribute("android:text").contains("三个显示开关") ||
            it.getAttribute("android:text").contains("选择分析卡片上要显示的内容") })
    }

    @Test fun knowledgeModeIsOneLabelledMultilineChoiceOnTheDisplayPage() {
        val page = SettingsResources("activity_main", "aboutPanel")
        val field = page.node("knowledgeMode")
        assertTrue(field.label.isNotBlank())
        assertTrue(field.enabled)
        assertFalse(field.editable)
        assertFalse(field.savesState)
        assertEquals("false", field.attributes["android:singleLine"])
        assertEquals("wrap_content", field.attributes["android:layout_height"])
        assertTrue(page.explanationAfter("knowledgeMode").isNotBlank())
        assertFalse(SettingsResources("reply_settings").nodes.any { it.id.startsWith("knowledge") })
    }

    @Test fun opacityRetainsRangeDefaultAccessibleLabelAndOnePercentSaveCallbacks() {
        val page = SettingsResources("activity_main", "aboutPanel")
        val slider = page.node("cardOpacity")
        assertEquals("60", slider.attributes["android:min"])
        assertEquals("100", slider.attributes["android:max"])
        assertEquals("88", slider.attributes["android:progress"])
        assertEquals(60, CardOpacity.MIN); assertEquals(100, CardOpacity.MAX); assertEquals(88, CardOpacity.DEFAULT)
        assertFalse(slider.savesState)
        assertTrue(slider.label.isNotBlank())
        assertTrue(page.explanationAfter("cardOpacity").isNotBlank())
        assertTrue(page.nodes.any { it.attributes["android:labelFor"] == "@id/cardOpacity" && it.label.isNotBlank() })
        val live = DisplaySettingsHarness()
        assertEquals(1, live.binding.cardOpacity.keyProgressIncrement)
        assertEquals(88, live.binding.cardOpacity.progress)
        for (value in 89..100) live.binding.cardOpacity.keyStep(1)
        for (value in 99 downTo 60) live.binding.cardOpacity.keyStep(-1)
        val expected = (89..100).toList() + (99 downTo 60).toList()
        assertEquals(expected, live.writes.map { it.getValue(CardOpacity.KEY) })
        assertEquals("60%", live.binding.cardOpacity.stateDescription.toString())
        assertEquals(60, live.values[CardOpacity.KEY])
    }

    @Test fun paletteSelectionRoundTripsAndNotifiesTheVisiblePresentationImmediately() {
        val field = SettingsResources("activity_main", "aboutPanel").node("cardPalette")
        assertTrue(field.enabled); assertFalse(field.editable); assertFalse(field.savesState)
        assertTrue(field.label.isNotBlank()); assertTrue(field.minimumHeight >= 48)
        val live = DisplaySettingsHarness()
        val session = SettingsSession()
        var callbacks = 0
        session.onCardOpacityChanged = { callbacks++ }
        CardPalette.entries.forEachIndexed { index, palette ->
            live.binding.cardPalette.choose(index)
            assertEquals(palette.id, live.values[CardPalette.KEY])
            assertEquals(palette.label, live.binding.cardPalette.text.toString())
            val decoded = CardPalette.load(live.values::get)
            session.accept(RuntimeSettings(index.toLong(), false, ApiSettings.fromInput(ApiSettings.DEFAULT_ENDPOINT, ""), "installation", cardPalette = decoded))
            assertEquals(palette, session.current!!.cardPalette)
            assertEquals(index + 1, callbacks)
        }
    }

    @Test fun failedPaletteSelectionRestoresTheLastSavedChoice() {
        val live = DisplaySettingsHarness()
        live.binding.cardPalette.choose(CardPalette.LIGHT.ordinal)
        live.activity.writable = false
        live.binding.cardPalette.choose(CardPalette.DARK.ordinal)
        assertEquals(CardPalette.LIGHT.id, live.values[CardPalette.KEY])
        assertEquals(CardPalette.LIGHT.label, live.binding.cardPalette.text.toString())
        assertEquals(1, live.writes.size)
        assertTrue(live.binding.cardPaletteStatus.text.isNotBlank())
    }

    @Test fun toolbarTitleResolvesFromStringResources() {
        val toolbar = SettingsResources("activity_main").node("toolbar")
        assertTrue(toolbar.attributes.getValue("app:title").isNotBlank())
        assertFalse(toolbar.attributes.getValue("app:title").startsWith("@"))
    }

    @Test fun lightAndDarkSettingsTextMeetTheSameContrastContract() {
        val page = SettingsResources("activity_main")
        for (dark in listOf(false, true)) {
            val colors = page.colors(dark)
            for (ink in listOf("text_primary", "text_secondary")) for (surface in listOf("page_background", "panel_surface")) {
                assertTrue("$dark/$ink/$surface", PresentationContrast.ratio(colors.getValue(ink), colors.getValue(surface)) >= PresentationContrast.NORMAL_TEXT)
            }
        }
    }
}
