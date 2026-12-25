package dev.jev.wechatmood.ui

import dev.jev.wechatmood.core.*
import dev.jev.wechatmood.support.PresentationContrast
import dev.jev.wechatmood.support.SettingsResources
import dev.jev.wechatmood.support.DisplaySettingsHarness
import org.junit.Assert.*
import org.junit.Test

/** Semantic resource contracts, independent of source wording and container nesting. */
class SettingsLayoutTest {
    @Test fun morePageUsesEightConsistentCardsInReadingOrderWithEveryExistingBinding() {
        val document = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(java.io.File("src/main/res/layout/activity_main.xml"))
        fun org.w3c.dom.Element.elements() = (0 until childNodes.length)
            .mapNotNull { childNodes.item(it) as? org.w3c.dom.Element }
        fun org.w3c.dom.Element.descendants() = getElementsByTagName("*").let { nodes ->
            (0 until nodes.length).map { nodes.item(it) as org.w3c.dom.Element }
        }
        val panel = document.documentElement.descendants().single { it.getAttribute("android:id") == "@+id/aboutPanel" }
        val cards = panel.elements().drop(1)
        val expected = linkedMapOf(
            "chatReplySettingsCard" to ("聊天与回复" to listOf("switchChatAntiRecall", "switchChatAntiRecallOutgoing",
                "chatAntiRecallBadgeGroup", "chatAntiRecallBadgeIcon", "chatAntiRecallBadgeText", "switchLocalFts")),
            "cardPanelSettingsCard" to ("卡片与面板" to listOf("showIntent", "cardPalette", "cardPaletteStatus", "panelPreview",
                "panelTransparencyValue", "panelTransparency", "panelBlurValue", "panelBlur", "panelAppearanceStatus")),
            "analysisCacheCard" to ("分析缓存与历史" to listOf("analysisCacheStats", "analysisCacheCapacity", "analysisHistoryCapacity", "analysisCacheClearOlder",
                "analysisCacheKeepNewest", "analysisCacheClearNewest", "analysisCacheActionStatus")),
            "momentsSettingsCard" to ("朋友圈" to listOf("switchMomentsAntiDelete")),
            "knowledgeModelSettingsCard" to ("知识与模型" to listOf("knowledgeMode", "openAllModels", "openReports", "openAgreements")),
            "privacySettingsCard" to ("备份与隐私" to listOf("buttonExportPrivacy", "buttonExportPrivacyEncrypted",
                "buttonExportPrivacyKeys", "buttonImportPrivacy", "privacyBackupStatus")),
            "troubleshootingSettingsCard" to ("遇到问题" to listOf("buttonExportLog", "buttonDebug", "debugPanel", "logLevelGroup",
                "logLevelDebug", "logLevelInfo", "logLevelOff", "switchExplore", "buttonRefreshLog", "buttonCopyLog", "textLog")),
            "aboutSettingsCard" to ("关于" to listOf("toggleSource", "sourcePanel", "sourceDetails", "buttonOpenSource", "knowledgeLicense")),
        )
        assertEquals("更多", panel.elements().first().getAttribute("android:text"))
        assertEquals(expected.keys.toList(), cards.map { it.getAttribute("android:id").substringAfterLast('/') })
        for (card in cards) {
            val id = card.getAttribute("android:id").substringAfterLast('/')
            assertEquals(id, "com.google.android.material.card.MaterialCardView", card.tagName)
            assertEquals(id, "@style/Yanwai.SettingsCard", card.getAttribute("style"))
            val body = card.elements().single()
            assertEquals(id, "LinearLayout", body.tagName)
            assertEquals(id, "vertical", body.getAttribute("android:orientation"))
            assertEquals(id, "20dp", body.getAttribute("android:padding"))
            val title = body.elements().first()
            assertEquals(id, "@style/Yanwai.Section", title.getAttribute("style"))
            assertEquals(id, "0dp", title.getAttribute("android:layout_marginTop"))
            assertEquals(id, expected.getValue(id).first, title.getAttribute("android:text"))
            assertEquals(id, expected.getValue(id).second, body.descendants()
                .map { it.getAttribute("android:id").substringAfterLast('/') }.filter(String::isNotBlank))
            assertFalse(id, body.descendants().any { it.tagName == "com.google.android.material.card.MaterialCardView" })
        }
        val allIds = panel.descendants().map { it.getAttribute("android:id").substringAfterLast('/') }.filter(String::isNotBlank)
        assertEquals(allIds.size, allIds.distinct().size)
        assertEquals(expected.keys + expected.values.flatMap { it.second }, allIds.toSet())
        for (id in listOf("debugPanel", "sourcePanel")) {
            assertEquals(id, "gone", panel.descendants().single { it.getAttribute("android:id") == "@+id/$id" }
                .getAttribute("android:visibility"))
        }
    }

    @Test fun panelAppearancePreviewShowsTheSimulatedBackdropAndBothGlobalControls() {
        val page = SettingsResources("activity_main", "aboutPanel")
        val preview = page.node("panelPreview")
        assertEquals("180dp", preview.attributes["android:layout_height"])
        assertEquals("100", page.node("panelTransparency").attributes["android:max"])
        assertEquals("100", page.node("panelBlur").attributes["android:max"])
        assertEquals("透明度：20", page.node("panelTransparencyValue").label)
        assertEquals("模糊：30", page.node("panelBlurValue").label)
        assertTrue(page.node("panelAppearanceStatus").label.contains("实时预览"))
        val source = java.io.File("src/main/java/dev/jev/wechatmood/ui/PanelAppearancePreviewView.kt").readText()
        assertTrue(source.contains("if (style.surfaceAlpha > 0f)"))
        assertTrue(source.contains("paint.alpha = (style.surfaceAlpha * 255f + .5f).toInt()"))
        assertTrue(source.contains("paint.alpha = 255"))
        assertFalse(source.substringAfter("override fun onDraw(canvas: Canvas)").contains("coerceAtLeast"))
    }

    @Test fun panelAppearanceDescriptionExplainsGlobalLivePreviewAndSaveBehavior() {
        val page = SettingsResources("activity_main", "aboutPanel", includeHidden = true)
        val description = page.node("panelPreview").let { preview -> page.nodes[page.nodes.indexOf(preview) - 1] }
        assertTrue(description.label.contains("全局应用于回复面板和分析卡片"))
        assertTrue(description.label.contains("透明度越高"))
        assertTrue(description.label.contains("100 时只留背景图"))
        assertTrue(description.label.contains("自绘模糊仅作用于面板区域"))
        assertTrue(description.label.contains("模糊为 0 时背景清晰"))
        assertFalse(description.label.contains("最低保留"))
        assertFalse(description.label.contains("50%"))
        assertTrue(description.label.contains("下方实时预览"))
        assertTrue(description.label.contains("松手保存"))
    }

    @Test fun analysisChoicesExposeLabelledNonEditableControls() {
        val page = SettingsResources("intent_settings")
        assertNotNull(page.node("thinkingEffort"))
        assertFalse(page.nodes.any { it.id in setOf("emotionSource", "intentRoute", "reuseReply") })
    }

    @Test fun analysisPageExposesIndependentVisualAndContextControls() {
        val page = SettingsResources("activity_main", "emotionPanel")
        assertEquals("分析图片", page.node("analysisImageEnabled").label)
        assertEquals("分析表情", page.node("analysisEmojiEnabled").label)
        assertEquals("聊天使用位置", page.node("analysisLocationEnabled").label)
        assertEquals("true", page.node("analysisLocationEnabled").attributes["android:checked"])
        assertTrue(page.explanationAfter("analysisLocationEnabled").contains("位置"))
        assertEquals("朋友圈使用位置", page.node("analysisMomentsLocationEnabled").label)
        assertEquals("true", page.node("analysisMomentsLocationEnabled").attributes["android:checked"])
        assertTrue(page.explanationAfter("analysisMomentsLocationEnabled").contains("朋友圈"))
        assertEquals("结合聊天上下文", page.node("analysisContextEnabled").label)
        assertEquals("往上 24 条", page.node("analysisContextBefore").label)
        assertEquals("往下 0 条", page.node("analysisContextAfter").label)
        listOf("analysisImageEnabled", "analysisEmojiEnabled", "analysisLocationEnabled", "analysisMomentsLocationEnabled", "analysisContextEnabled").forEach {
            assertTrue("$it has a usable touch target", page.node(it).minimumHeight >= 48)
            assertFalse(page.node(it).savesState)
        }
        listOf("analysisContextBefore", "analysisContextAfter").forEach {
            assertTrue("$it has a usable touch target", page.node(it).minimumHeight >= 48)
            assertFalse(page.node(it).savesState)
        }
    }

    @Test fun momentsAntiDeleteSwitchLivesOnTheMorePageInsteadOfHome() {
        val more = SettingsResources("activity_main", "aboutPanel")
        val control = more.node("switchMomentsAntiDelete")
        assertEquals("朋友圈防撤回", control.label)
        assertTrue("moments anti-delete needs a usable touch target", control.minimumHeight >= 48)
        assertFalse(control.savesState)
        assertTrue(more.explanationAfter("switchMomentsAntiDelete").contains("拦截删除"))
        assertTrue(more.nodes.indexOf(control) < more.nodes.indexOf(more.node("openAllModels")))
        val home = SettingsResources("activity_main", "homePanel")
        assertTrue(home.nodes.none { it.id == "switchMomentsAntiDelete" })
        assertTrue(home.nodes.none { it.attributes["android:text"].orEmpty().contains("好友删除的朋友圈会留在本机") })
    }

    @Test fun analysisCacheManagementCardLivesOnMorePageWithStatsCapacityAndAllPurgeControls() {
        val more = SettingsResources("activity_main", "aboutPanel")
        val card = more.node("analysisCacheCard")
        assertTrue(more.nodes.indexOf(card) > more.nodes.indexOf(more.node("switchLocalFts")))
        assertEquals("当前缓存：读取中…", more.node("analysisCacheStats").label)
        assertEquals("容量上限：5,000 条 / 32 MB", more.node("analysisCacheCapacity").label)
        assertEquals("历史保留上限：32 MB · 3,200 条", more.node("analysisHistoryCapacity").label)
        assertEquals("清除早于…", more.node("analysisCacheClearOlder").label)
        assertEquals("只保留最近…", more.node("analysisCacheKeepNewest").label)
        assertEquals("清除最近…", more.node("analysisCacheClearNewest").label)
        assertTrue(more.nodes.indexOf(more.node("analysisCacheClearNewest")) >
            more.nodes.indexOf(more.node("analysisCacheKeepNewest")))
        listOf("analysisCacheCapacity", "analysisHistoryCapacity", "analysisCacheClearOlder", "analysisCacheKeepNewest", "analysisCacheClearNewest").forEach {
            assertTrue("$it has a usable touch target", more.node(it).minimumHeight >= 48)
            assertFalse(more.node(it).savesState)
        }
        val explanation = more.nodes.single { it.attributes["android:text"].orEmpty().contains("失败结果只保留 5 分钟") }
        assertTrue(explanation.attributes.getValue("android:text").contains("同一消息+同一模型设置不会重复调用模型"))
        assertTrue(explanation.attributes.getValue("android:text").contains("不影响聊天记忆、口吻、档案或话术库"))
        val controls = java.io.File("src/main/java/dev/jev/wechatmood/ui/AnalysisCacheSettingsUi.kt").readText()
        for (route in listOf("analysis_cache_stats", "analysis_cache_settings_put", "analysis_history_settings_get", "analysis_history_settings_put", "analysis_cache_clear_older",
            "analysis_cache_clear_keep_newest", "analysis_cache_clear_newest"))
            assertTrue("Missing cache route $route", controls.contains(route))
        assertTrue(controls.contains("5 days") || controls.contains("listOf(1, 7, 30, 90, 0)"))
        assertTrue(controls.contains("listOf(500, 1000, 2000, 5000)"))
        assertTrue(controls.contains("listOf(100, 500, 1000, 5000)"))
        assertTrue(controls.contains("清除最近多少条"))
        assertTrue(controls.contains("自定义…"))
        assertTrue(controls.contains("要清除的条数"))
        assertTrue(controls.contains("InputType.TYPE_CLASS_NUMBER"))
        assertTrue(controls.contains("binding.analysisCacheClearNewest.setOnClickListener"))
        assertTrue(controls.contains("binding.analysisCacheClearNewest.isEnabled = enabled"))
        assertTrue(controls.contains("binding.analysisHistoryCapacity.isEnabled = enabled"))
        assertTrue(controls.contains("RetentionSizes.parseGb(input.text.toString())"))
    }

    @Test fun chatAntiRecallControlsLiveOnTheMorePage() {
        val more = SettingsResources("activity_main", "aboutPanel")
        listOf("switchChatAntiRecall", "switchChatAntiRecallOutgoing").forEach { id ->
            assertTrue(more.node(id).minimumHeight >= 48)
            assertFalse(more.node(id).savesState)
        }
        assertEquals("聊天防撤回", more.node("switchChatAntiRecall").label)
        assertEquals("防撤回自己的消息", more.node("switchChatAntiRecallOutgoing").label)
        assertEquals("图标", more.node("chatAntiRecallBadgeIcon").label)
        assertEquals("文本", more.node("chatAntiRecallBadgeText").label)
        assertTrue(more.nodes.any { it.attributes["android:text"].orEmpty().contains("已撤回") })
        val home = SettingsResources("activity_main", "homePanel")
        assertTrue(home.nodes.none { it.id.startsWith("switchChatAntiRecall") || it.id.startsWith("chatAntiRecallBadge") })
    }

    @Test fun replyPageOffersVisibleRoleManagementAndModelConfiguration() {
        val page = SettingsResources("activity_main", "replyPanel")
        assertNotNull(page.node("roleManager"))
        assertFalse(page.nodes.any { it.id == "voiceProfile" })
        assertTrue(page.node("openReplyModel").enabled)
        assertTrue(page.node("openReplyModel").label.isNotBlank())
    }

    @Test fun archivePageHasItsOwnSearchAndContainsTheExistingVoiceProfileControls() {
        val page = SettingsResources("activity_main", "archivePanel")
        assertEquals("档案", page.nodes.first { it.type == "TextView" }.label)
        assertNotNull(page.node("archiveSearch"))
        assertNotNull(page.node("archiveSortButton"))
        assertNotNull(page.node("archiveRefreshButton"))
        assertNotNull(page.node("archiveCategoryChips"))
        assertNotNull(page.node("archiveContactsList"))
        assertNotNull(page.node("voiceProfile"))
        listOf("voiceLearningSwitch", "voiceStyleEntry", "voiceProfileEntry", "voiceThreshold",
            "voicePreviewSwitch", "voiceGeneralStyle", "voiceList", "voiceRefresh", "voiceClearAll").forEach {
            assertNotNull("existing voice/profile control $it remains on the archive page", page.node(it))
        }
        val menu = java.io.File("src/main/res/menu/settings_navigation.xml").readText()
        assertTrue(menu.contains("@+id/tabArchive"))
        assertTrue(menu.contains("android:title=\"档案\""))
        val home = SettingsResources("activity_main", "homePanel")
        assertNotNull(home.node("entryArchive"))
        assertTrue(home.node("entryArchive").label.contains("档案"))
    }

    @Test fun archiveSearchRetainsOneTapClearAndTheFiveTabNavigationLabelsStayPresent() {
        val archive = java.io.File("src/main/res/layout/archive_contacts.xml").readText()
        assertTrue(archive.contains("app:endIconMode=\"clear_text\""))
        assertTrue(archive.contains("android:id=\"@+id/archiveSortButton\""))
        assertTrue(archive.contains("android:id=\"@+id/archiveCategoryChips\""))
        val menu = java.io.File("src/main/res/menu/settings_navigation.xml").readText()
        assertEquals(listOf("首页", "分析", "回复", "档案", "更多"),
            Regex("android:title=\"([^\"]+)\"").findAll(menu).map { it.groupValues[1] }.toList())
    }

    @Test fun fiveBottomTabsKeepShortLabelsAndExistingResponsiveNavigationStyle() {
        val menu = java.io.File("src/main/res/menu/settings_navigation.xml").readText()
        val titles = Regex("android:title=\"([^\"]+)\"").findAll(menu).map { it.groupValues[1] }.toList()
        assertEquals(listOf("首页", "分析", "回复", "档案", "更多"), titles)
        assertTrue(titles.all { it.length <= 2 })
        val main = java.io.File("src/main/res/layout/activity_main.xml").readText()
        val navigation = main.substringAfter("@+id/navigation").substringBefore(" />")
        assertTrue(navigation.contains("app:labelVisibilityMode=\"labeled\""))
        assertTrue(navigation.contains("app:itemHorizontalTranslationEnabled=\"false\""))
        assertTrue(navigation.contains("@style/Yanwai.NavigationLabel"))
        assertTrue(navigation.contains("app:itemIconSize=\"22dp\""))
        assertTrue(navigation.contains("app:itemPaddingTop=\"8dp\""))
        assertTrue(navigation.contains("app:itemPaddingBottom=\"8dp\""))
        assertTrue(navigation.contains("android:layout_height=\"72dp\""))
        assertTrue(navigation.contains("android:layout_marginStart=\"16dp\""))
        assertTrue(navigation.contains("android:layout_marginEnd=\"16dp\""))
        assertTrue(navigation.contains("android:layout_marginBottom=\"16dp\""))
        assertTrue(navigation.contains("android:minHeight=\"72dp\""))
        val styles = java.io.File("src/main/res/values/styles.xml").readText()
        assertTrue(styles.contains("<style name=\"Yanwai.NavigationLabel\""))
        val labelStyle = styles.substringAfter("<style name=\"Yanwai.NavigationLabel\"")
            .substringBefore("</style>")
        assertTrue(labelStyle.contains("<item name=\"android:textSize\">11sp</item>"))
        assertTrue(labelStyle.contains("<item name=\"android:includeFontPadding\">false</item>"))
    }

    @Test fun bottomNavigationUsesARoundedThemeSurfaceAndKeepsTheSelectionPill() {
        val navigation = SettingsResources("activity_main").node("navigation").attributes
        assertEquals("@drawable/bottom_nav_background", navigation["android:background"])
        assertEquals("background", navigation["android:outlineProvider"])
        assertEquals("true", navigation["android:clipToOutline"])
        assertEquals("8dp", navigation["app:elevation"])
        assertEquals("@null", navigation["app:backgroundTint"])
        assertEquals("@style/Yanwai.NavigationIndicator", navigation["app:itemActiveIndicatorStyle"])

        val drawable = java.io.File("src/main/res/drawable/bottom_nav_background.xml")
        assertTrue(drawable.isFile)
        val shape = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(drawable).documentElement
        assertEquals("shape", shape.tagName)
        assertEquals("rectangle", shape.getAttribute("android:shape"))
        fun part(name: String) = shape.getElementsByTagName(name).item(0) as org.w3c.dom.Element
        assertEquals("28dp", part("corners").getAttribute("android:radius"))
        assertEquals("@color/panel_surface", part("solid").getAttribute("android:color"))
        assertEquals("1dp", part("stroke").getAttribute("android:width"))
        assertEquals("@color/outline_subtle", part("stroke").getAttribute("android:color"))

        val styles = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(java.io.File("src/main/res/values/styles.xml")).getElementsByTagName("style")
        val indicator = (0 until styles.length).map { styles.item(it) as org.w3c.dom.Element }
            .single { it.getAttribute("name") == "Yanwai.NavigationIndicator" }
        assertEquals("Widget.Material3.BottomNavigationView.ActiveIndicator", indicator.getAttribute("parent"))
    }

    @Test fun memoryModelHasAnOptOutSwitchEncryptedKeyFieldAndSyntheticTestAction() {
        val page = SettingsResources("memory_model_settings", includeHidden = true)
        val reuse = page.node("reuseReply")
        assertEquals("沿用回复模型", reuse.label)
        assertEquals("true", reuse.attributes["android:checked"])
        listOf("endpoint", "apiKey", "model", "effort", "testMemory", "saveMemory").forEach {
            assertNotNull(page.node(it))
        }
        assertFalse(page.node("apiKey").savesState)
        assertEquals("no", page.node("apiKey").attributes["android:importantForAutofill"])
        assertTrue(page.node("testMemory").label.contains("保存并检测"))
        assertTrue(page.node("sharingHint").label.contains("自动复核、关系报告"))
        assertTrue(page.nodes.any { it.attributes["android:text"].orEmpty().contains("始终使用回复模型") })
        val reply = SettingsResources("reply_settings").nodes
        assertTrue(reply.any { it.attributes["android:text"].orEmpty().contains("未单独设置时沿用回复模型") })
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
        val field = page.node("thinkingEffort")
        assertFalse(field.editable)
        assertFalse(field.savesState)
        assertTrue("analysis effort needs a usable touch target", field.minimumHeight >= 48)
        assertTrue(field.label.isNotBlank())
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
        val main = SettingsResources("activity_main").nodes
        val models = SettingsResources("intent_settings").nodes + SettingsResources("reply_settings").nodes
        assertFalse(models.any { it.id in controls })
        assertFalse((main + models).any { it.id in controls && it.type.endsWith("Switch") })
        // 首页入口仍保留可滚动锚点，但内容是固定说明文本，不是开关。
        val explanation = SettingsResources("activity_main", "aboutPanel").node("showIntent")
        assertEquals("TextView", explanation.type)
        assertEquals("意图解析、可能在意、情绪倾向三段固定显示。", explanation.attributes["android:text"])
        assertFalse(explanation.attributes.containsKey("android:clickable"))
        assertFalse(explanation.attributes.containsKey("android:checkable"))
        assertFalse(main.any { it.id in listOf("showConcern", "showTone", "cardDisplayStatus") })
    }

    @Test fun cardContentsHaveNoSettingsListenersOrWrites() {
        // 能力级契约：三开关的存储与绑定代码不再存在于设置页。
        val activity = java.io.File("src/main/java/dev/jev/wechatmood/MainActivity.kt").readText()
        assertFalse(activity.contains("CardDisplaySettings"))
        assertFalse(activity.contains("binding.showConcern"))
        assertFalse(activity.contains("binding.showTone"))
        assertFalse(activity.contains("binding.cardDisplayStatus"))
        assertEquals(1, Regex("binding\\.showIntent\\b").findAll(activity).count())
        assertTrue(activity.contains("scrollTo(binding.showIntent)"))
    }

    @Test fun homeAndGuideDescribeFixedContentAndKeepAppearanceControlsDiscoverable() {
        // 使用指南默认是 gone 折叠的，语义契约仍要能读到（展开态才可见）。
        val nodes = SettingsResources("activity_main", includeHidden = true).nodes
        val home = nodes.single { it.id == "entryDisplay" }
        assertEquals("卡片显示，固定三段解读 · 配色与材质", home.attributes["android:contentDescription"])
        assertTrue(nodes.any { it.attributes["android:text"] == "固定三段解读 · 配色与材质" })
        val guide = nodes.first { it.attributes["android:text"].orEmpty().contains("分析卡片固定显示") }
        val text = guide.attributes["android:text"].orEmpty()
        assertTrue(text.contains("意图解析、可能在意、情绪倾向"))
        assertTrue(text.contains("配色与玻璃材质可在「更多」中调整"))
        assertFalse(nodes.any { it.attributes["android:text"].orEmpty().contains("三个显示开关") ||
            it.attributes["android:text"].orEmpty().contains("选择分析卡片上要显示的内容") })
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

    @Test fun legacyCardAndPanelOpacityControlsAndSettingsChannelsAreRemoved() {
        val page = SettingsResources("activity_main", "aboutPanel")
        assertFalse(page.nodes.any { it.id in setOf("cardOpacity", "cardOpacityValue", "cardOpacityStatus") })
        assertFalse(page.nodes.any { it.attributes.values.any { value -> value.contains("面板透明度") } })
        val code = java.io.File("src/main/java/dev/jev/wechatmood").walkTopDown()
            .filter { it.isFile && it.extension == "kt" }.joinToString("\n") { it.readText() }
        for (obsolete in listOf("card_opacity", "reply_panel_opacity", "panel_opacity_put"))
            assertFalse(code.contains(obsolete))
    }

    @Test fun paletteSelectionRoundTripsAndNotifiesTheVisiblePresentationImmediately() {
        val field = SettingsResources("activity_main", "aboutPanel").node("cardPalette")
        assertTrue(field.enabled); assertFalse(field.editable); assertFalse(field.savesState)
        assertTrue(field.label.isNotBlank()); assertTrue(field.minimumHeight >= 48)
        val live = DisplaySettingsHarness()
        val session = SettingsSession()
        var callbacks = 0
        session.onCardPaletteChanged = { callbacks++ }
        CardPalette.entries.forEachIndexed { index, palette ->
            live.binding.cardPalette.choose(index)
            assertEquals(palette.id, live.values[CardPalette.KEY])
            assertEquals(palette.label, live.binding.cardPalette.text.toString())
            val decoded = CardPalette.load(live.values::get)
            session.accept(RuntimeSettings(index.toLong(), false, "installation", cardPalette = decoded))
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
