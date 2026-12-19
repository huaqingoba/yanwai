package dev.jev.wechatmood.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MomentsPopupLayoutTest {
    @Test fun `658 by 137 extension gives both actions full weighted cells around the aligned divider`() {
        val children = MomentsGlassBarLayout.measure(658, 137, MOMENTS_ACTION_OPTIONS.size,
            dividerWidth = 3, dividerHeight = 65, nativeDividerCenter = 329)
        val actions = children.filter { it.actionIndex != null }
        val divider = children.single { it.actionIndex == null }

        assertEquals(listOf(0, 1), actions.map { it.actionIndex })
        assertEquals(listOf(328, 327), actions.map { it.width })
        assertEquals(137, actions.first().height)
        assertEquals(137, actions.last().height)
        assertEquals(328, divider.left)
        assertEquals(331, divider.right)
        assertTrue(kotlin.math.abs((divider.left + divider.right) / 2.0 - 329.0) <= 1.0)
        assertTrue(kotlin.math.abs((divider.top + divider.bottom) / 2.0 - 68.5) <= 0.5)
        assertTrue(MomentsGlassBarLayout.fits(658, 137, children))

        for (width in listOf(320, 658, 1080)) {
            val measured = MomentsGlassBarLayout.measure(width, 137, MOMENTS_ACTION_OPTIONS.size,
                dividerWidth = 3, dividerHeight = 65, nativeDividerCenter = width / 2)
            val cells = measured.filter { it.actionIndex != null }
            assertTrue("width=$width", cells.all { it.width > 0 })
            assertTrue("width=$width", kotlin.math.abs(cells[0].width - cells[1].width) <= 1)
            val divider = measured.single { it.actionIndex == null }
            assertTrue("width=$width divider=$divider", kotlin.math.abs(
                (divider.left + divider.right) / 2.0 - width / 2.0) <= 0.5)
            assertTrue("width=$width", MomentsGlassBarLayout.fits(width, 137, measured))
        }
    }

    @Test fun `popup height joins the native row directly to the same height extension`() {
        val size = MomentsPopupLayout.measure(
            nativeWidth = 658,
            nativeHeight = 137,
            barHeight = 68,
            gap = 0,
        )

        assertEquals(658, size.width)
        assertEquals(137, size.nativeHeight)
        assertEquals(68, size.barHeight)
        assertEquals(137, size.barTop)
        assertEquals(205, size.totalHeight)
    }

    @Test fun `native MATCH_PARENT row stays at its measured height through popup expansion and restores`() {
        val rowHeight = MomentsPopupNativeRowHeight()

        assertEquals(137, rowHeight.pin(currentHeight = -1, measuredHeight = 137))
        // A later decor relayout still cannot stretch the first row to the popup's 274px height.
        assertEquals(137, rowHeight.pin(currentHeight = 274, measuredHeight = 137))
        val popup = MomentsPopupLayout.measure(658, nativeHeight = 137, barHeight = 137, gap = 0)
        assertEquals(274, popup.totalHeight)
        assertEquals(-1, rowHeight.restore(currentHeight = 137))
    }

    @Test fun `wrapped native content and row offsets are included before adding the extension`() {
        val size = MomentsPopupLayout.measure(
            nativeWidth = 640,
            nativeHeight = 130,
            barHeight = 68,
            gap = 0,
            nativeLeft = 12,
            nativeTop = 8,
            contentTop = 0,
            contentHeight = 150,
            contentWidth = 658,
            bottomInset = 6,
        )

        assertEquals(658, size.width)
        assertEquals(12, size.barLeft)
        assertEquals(150, size.barTop)
        assertEquals(224, size.totalHeight)
    }

    @Test fun `popup prefers below and flips above before clamping to the visible frame`() {
        assertEquals(1068, MomentsPopupLayout.popupTop(1000, 68, 209, 160, 3168))
        assertEquals(2826, MomentsPopupLayout.popupTop(3100, 68, 274, 160, 3168))
        assertEquals(168, MomentsPopupLayout.popupTop(100, 68, 274, 160, 3168))
    }

    @Test fun `popup uses click-time anchor and clamps both axes near top bottom and left edges`() {
        val nearLeft = MomentsPopupLayout.placePopup(
            anchorLeft = 8, anchorTop = 100, anchorWidth = 48, anchorHeight = 48,
            popupWidth = 300, popupHeight = 274,
            visibleLeft = 0, visibleTop = 80, visibleRight = 1440, visibleBottom = 3168,
            horizontalGap = 4, verticalGap = 4,
        )
        assertEquals(0, nearLeft.left)
        assertEquals(152, nearLeft.top)
        assertEquals(MomentsPopupLayout.Side.BELOW, nearLeft.side)
        assertTrue(nearLeft.fullyVisible)

        val nearBottom = MomentsPopupLayout.placePopup(
            anchorLeft = 1100, anchorTop = 3060, anchorWidth = 48, anchorHeight = 68,
            popupWidth = 300, popupHeight = 274,
            visibleLeft = 0, visibleTop = 80, visibleRight = 1440, visibleBottom = 3168,
            horizontalGap = 4, verticalGap = 4,
        )
        assertEquals(796, nearBottom.left)
        assertEquals(2782, nearBottom.top)
        assertEquals(MomentsPopupLayout.Side.ABOVE, nearBottom.side)
        assertTrue(nearBottom.fullyVisible)
    }

    @Test fun `off-screen recycled anchors fall back inside the captured visible frame`() {
        for (staleTop in listOf(3335, 3707, 4201, 4557)) {
            val placement = MomentsPopupLayout.placePopup(
                anchorLeft = 782, anchorTop = staleTop, anchorWidth = 52, anchorHeight = 68,
                popupWidth = 658, popupHeight = 274,
                visibleLeft = 0, visibleTop = 0, visibleRight = 1440, visibleBottom = 3168,
                horizontalGap = 4,
            )
            assertFalse("staleTop=$staleTop", placement.anchorTrusted)
            assertTrue("staleTop=$staleTop $placement", placement.fullyVisible)
            assertTrue("staleTop=$staleTop $placement", placement.left >= 0 && placement.left + 658 <= 1440)
            assertTrue("staleTop=$staleTop $placement", placement.top >= 0 && placement.top + 274 <= 3168)
        }
    }

    @Test fun `fallback window offsets preserve start center and end alignment`() {
        assertEquals(120, MomentsPopupLayout.windowOffset(10, 100, 140, 110, MomentsPopupLayout.Alignment.START))
        assertEquals(130, MomentsPopupLayout.windowOffset(10, 100, 140, 100, MomentsPopupLayout.Alignment.CENTER))
        assertEquals(-130, MomentsPopupLayout.windowOffset(10, 100, 140, 100, MomentsPopupLayout.Alignment.END))
    }

    @Test fun `bar stays seam free when native menu is at top or bottom of resized decor`() {
        val atTop = MomentsPopupLayout.placeBar(menuTop = 0, menuBottom = 137, hostHeight = 274,
            barHeight = 137, gap = 0)
        assertEquals(MomentsPopupLayout.Side.BELOW, atTop.side)
        assertEquals(137, atTop.top)
        assertTrue(atTop.fits)
        assertEquals(atTop.top, 137)
        assertEquals(274, atTop.top + 137)

        val atBottom = MomentsPopupLayout.placeBar(menuTop = 137, menuBottom = 274, hostHeight = 274,
            barHeight = 137, gap = 0)
        assertEquals(MomentsPopupLayout.Side.ABOVE, atBottom.side)
        assertEquals(0, atBottom.top)
        assertTrue(atBottom.fits)
        assertEquals(atBottom.top + 137, 137)

        val measuredSecondOpen = MomentsPopupLayout.measure(658, 137, 143, 0)
        assertEquals(280, measuredSecondOpen.totalHeight)
        val reusedBottom = MomentsPopupLayout.placeBar(143, 280, 280, 143, 0)
        assertEquals(MomentsPopupLayout.Side.ABOVE, reusedBottom.side)
        assertEquals(0, reusedBottom.top)
        assertTrue(reusedBottom.fits)

        // Reuse and repeated measurement are absolute placements, never accumulated margins.
        repeat(8) {
            assertEquals(atBottom, MomentsPopupLayout.placeBar(137, 274, 274, 137, 0))
            assertEquals(reusedBottom, MomentsPopupLayout.placeBar(143, 280, 280, 143, 0))
        }
    }

    @Test fun `popup containment rejects off-window and globally invisible rows`() {
        assertTrue(MomentsPopupLayout.containsBar(287, 0, 137, visibleRectNonEmpty = true))
        assertFalse(MomentsPopupLayout.containsBar(287, 300, 437, visibleRectNonEmpty = true))
        assertFalse(MomentsPopupLayout.containsBar(287, 0, 137, visibleRectNonEmpty = false))
        assertFalse(MomentsPopupLayout.containsBar(287, 150, 287, visibleRectNonEmpty = true,
            sameParent = false))
        assertFalse(MomentsPopupLayout.containsBar(287, 150, 287, visibleRectNonEmpty = true,
            sameWindow = false))
        assertFalse(MomentsPopupLayout.containsBar(287, 150, 288, visibleRectNonEmpty = true))
    }

    @Test fun detailNativeSlotKeepsBothRowsInsideEveryAncestorTouchBound() {
        // p23-detail-open-tree.txt: afc is (212,372)-(1399,1576), its parent
        // AdLinearLayout is (41,317)-(1399,1624). The two rows occupy the
        // original menu's bottom-aligned 604x274 header slot at screen y=1302..1576.
        val wrapper = MomentsPopupLayout.TouchBounds(639, 1302, 1243, 1576)
        val menu = MomentsPopupLayout.TouchBounds(639, 1302, 1243, 1439)
        val extension = MomentsPopupLayout.TouchBounds(639, 1439, 1243, 1576)
        val relativeLayout = MomentsPopupLayout.TouchBounds(212, 372, 1399, 1576)
        val adLinearLayout = MomentsPopupLayout.TouchBounds(41, 317, 1399, 1624)

        assertTrue(MomentsPopupLayout.ancestorsCover(wrapper, listOf(relativeLayout, adLinearLayout)))
        assertTrue(MomentsPopupLayout.ancestorsCover(menu, listOf(wrapper, relativeLayout, adLinearLayout)))
        assertTrue(MomentsPopupLayout.ancestorsCover(extension, listOf(wrapper, relativeLayout, adLinearLayout)))

        // The previous translation could draw below the RelativeLayout's bottom but could not
        // make that region hit-testable by the parent ViewGroup.
        val translatedPastHeader = MomentsPopupLayout.TouchBounds(639, 1576, 1243, 1850)
        assertFalse(MomentsPopupLayout.ancestorsCover(translatedPastHeader,
            listOf(relativeLayout, adLinearLayout)))
    }

    @Test fun detailWrapperPreservesNativeRelativeSlotAndNeverTranslatesTheHitTarget() {
        val menu = java.io.File("src/main/java/dev/jev/wechatmood/hook/MomentsMenu.kt").readText()
        val overlay = menu.substringAfter("private fun attachDetailOverlay(menu: LinearLayout)")
            .substringBefore("private fun dpForMenu")
        val params = menu.substringAfter("private fun copyLayoutParams(")
            .substringBefore("private fun removeDetailOverlay")
        val position = menu.substringAfter("private fun positionDetailPopup(): Boolean")
            .substringBefore("private fun detailTouchDiagnostic")
        assertTrue(params.contains("android.widget.RelativeLayout.LayoutParams(relative)"))
        assertTrue(overlay.contains("id = originalMenuId"))
        assertTrue(overlay.contains("parent.addView(wrapper, index, overlayParams)"))
        assertTrue(params.contains("drops RelativeLayout rules"))
        assertTrue(position.contains("layout=NATIVE_SLOT"))
        assertTrue(position.contains("popupDecor.left"))
        assertTrue(position.contains("popupDecor.translationX != 0f"))
        assertTrue(position.contains("popupDecor.translationY != 0f"))
        assertFalse(position.contains("translationTo"))
        assertFalse(position.contains("popupDecor.translationX +="))
        assertFalse(position.contains("popupDecor.translationY +="))
        assertTrue(menu.contains("MOMENTS_DETAIL_TOUCH_REACHABILITY"))
        assertTrue(menu.contains("MomentsPopupLayout.ancestorsCover(wrapperBounds, ancestorBounds)"))
        assertTrue(menu.contains("getGlobalVisibleRect(visible)"))
    }

    @Test fun `native and extension action hit regions stay inside the visible 274px popup`() {
        val width = 658
        val nativeHeight = 137
        val barHeight = 137
        val popup = MomentsPopupLayout.measure(width, nativeHeight, barHeight, gap = 0)
        val placement = MomentsPopupLayout.placeBar(menuTop = 0, menuBottom = nativeHeight,
            hostHeight = popup.totalHeight, barHeight = barHeight, gap = 0)

        assertEquals(274, popup.totalHeight)
        assertEquals(137, placement.top)
        assertTrue(placement.fits)
        assertTrue(MomentsPopupLayout.containsBar(popup.totalHeight, placement.top,
            placement.top + barHeight, visibleRectNonEmpty = true))
        val expansion = MomentsPopupExpansion()
        val request = expansion.begin(popup.totalHeight)
        assertFalse(expansion.needsRetry(request, attempt = 0, hostHeight = popup.totalHeight,
            barVisible = placement.fits))

        val nativeActions = MomentsGlassBarLayout.measure(width, nativeHeight, actionCount = 2,
            dividerWidth = 3).filter { it.actionIndex != null }
        val extensionActions = MomentsGlassBarLayout.measure(width, barHeight, actionCount = 2,
            dividerWidth = 3).filter { it.actionIndex != null }
        val hitPoints = nativeActions.map { (it.left + it.right) / 2 to (it.top + it.bottom) / 2 } +
            extensionActions.map { (it.left + it.right) / 2 to placement.top + (it.top + it.bottom) / 2 }

        assertEquals("native 赞/评论 plus extension 分析意图/帮我评论", 4, hitPoints.size)
        assertTrue(hitPoints.all { (x, y) -> x in 0 until width && y in 0 until popup.totalHeight })
        assertEquals(listOf(68, 68, 205, 205), hitPoints.map { it.second })
    }

    @Test fun `restoring the native row does not overwrite a later host height change`() {
        val rowHeight = MomentsPopupNativeRowHeight()
        assertEquals(137, rowHeight.pin(currentHeight = -1, measuredHeight = 137))
        assertEquals(151, rowHeight.restore(currentHeight = 151))
    }

    @Test fun `fresh popup expansions cover first open dismiss reopen and cross-post reuse`() {
        val expansion = MomentsPopupExpansion()
        val firstOpen = expansion.begin(274)
        assertTrue(expansion.needsRetry(firstOpen, attempt = 0, hostHeight = 137, barVisible = false))
        assertTrue(expansion.needsRetry(firstOpen, attempt = 5, hostHeight = 137, barVisible = false))
        assertFalse(expansion.needsRetry(firstOpen, attempt = 6, hostHeight = 274, barVisible = true))

        val reopened = expansion.begin(274)
        assertFalse(expansion.isCurrent(firstOpen))
        assertTrue(expansion.isCurrent(reopened))
        assertTrue(expansion.needsRetry(reopened, attempt = 0, hostHeight = 137, barVisible = false))
        val differentPost = expansion.begin(286)
        assertFalse(expansion.isCurrent(reopened))
        assertTrue(expansion.needsRetry(differentPost, attempt = 1, hostHeight = 137, barVisible = true))
        assertFalse(expansion.needsRetry(differentPost, attempt = MomentsPopupExpansion.MAX_RETRY_FRAMES,
            hostHeight = 137, barVisible = false))
    }

    @Test fun `narrow action cells keep an icon and four visible label characters`() {
        for (width in listOf(658, 320)) {
            val cells = MomentsGlassBarLayout.measure(width, 137, actionCount = 2, dividerWidth = 2,
                nativeDividerCenter = 0).filter { it.actionIndex != null }
            cells.forEach { cell ->
                val content = MomentsGlassBarLayout.actionContent(cell.width, 137, 4, density = 1f)
                assertTrue(content.iconWidth > 0)
                assertTrue(content.iconHeight > 0)
                assertTrue(content.labelWidth > 0)
                assertTrue(content.textSizePx * 4 <= content.labelWidth + .01f)
            }
        }
    }

    @Test fun firstExactMeasurePreparesEveryLabelInsideItsButtonAtObservedWidths() {
        for (width in listOf(658, 320)) {
            val firstRows = MomentsGlassBarLayout.prepareActions(width, 137, dividerWidth = 3,
                labels = listOf("分析意图", "帮我评论"), density = 3.375f)
            firstRows.forEach { prepared ->
                val cellWidth = prepared.cellWidth
                val first = prepared.content
                val firstBounds = MomentsGlassBarLayout.actionLabelBounds(cellWidth, first)
                assertTrue("first width=$width cell=$cellWidth bounds=$firstBounds", firstBounds.left >= 0)
                assertTrue("first width=$width cell=$cellWidth bounds=$firstBounds", firstBounds.right <= cellWidth)
                assertTrue("first text width=$width cell=$cellWidth", MomentsGlassBarLayout.labelVisible(
                    cellWidth, first, first.textSizePx * 4))
                assertEquals(width == 320, first.vertical)

                // A reused bar receives the same exact cell geometry before it is shown again.
                val reused = MomentsGlassBarLayout.actionContent(cellWidth, 137, 4, density = 3.375f)
                val reusedBounds = MomentsGlassBarLayout.actionLabelBounds(cellWidth, reused)
                assertEquals(firstBounds, reusedBounds)
                assertTrue("reused width=$width cell=$cellWidth bounds=$reusedBounds",
                    MomentsGlassBarLayout.labelVisible(cellWidth, reused, reused.textSizePx * 4))
            }
        }

        val bar = java.io.File("src/main/java/dev/jev/wechatmood/hook/MomentsGlassBar.kt").readText()
        val measure = bar.substringAfter("override fun onMeasure(").substringBefore("private fun configureAction(")
        assertTrue(measure.contains("widthMode == MeasureSpec.EXACTLY"))
        assertTrue(measure.indexOf("applyActionGeometry") < measure.indexOf("super.onMeasure"))
        assertTrue(measure.contains("requestLayout = false"))
        assertFalse(measure.contains("requestLayout()"))
        val applyGeometry = bar.substringAfter("private fun applyActionGeometry(")
            .substringBefore("override fun onMeasure(")
        assertTrue(applyGeometry.contains("MomentsGlassBarLayout.prepareActions("))
        assertTrue(bar.contains("val nextLabelWidth = content.labelWidth"))
        assertTrue(bar.contains("val nextLabelWeight = 0f"))
        assertTrue(bar.contains("labelInsideButton=${'$'}labelInsideButton"))
    }

    @Test fun detailOverlayReservesTwoRowsBeforeItsFirstLayoutAndDefersDetachRecovery() {
        assertEquals(274, MomentsPopupLayout.twoRowHeight(137, 137, 0))
        assertEquals(282, MomentsPopupLayout.twoRowHeight(137, 137, 8))
        assertTrue(MomentsPopupLayout.twoRowHeight(0, 137, 0) == null)

        val source = java.io.File("src/main/java/dev/jev/wechatmood/hook/MomentsMenu.kt").readText()
        val overlay = source.substringAfter("private fun attachDetailOverlay(menu: LinearLayout)")
            .substringBefore("private fun dpForMenu")
        assertTrue(overlay.contains("MomentsPopupLayout.twoRowHeight(nativeHeight, extensionHeight ?: 0"))
        assertTrue(overlay.contains("height = initialOverlayHeight"))

        val show = source.substringAfter("fun show() {").substringBefore("private fun applyNativeMenuBackground")
        val freshOpen = show.substringAfter("extensionRow = bar")
        assertTrue(freshOpen.indexOf("attachExtension(bar, height)") < freshOpen.indexOf("positionExtension()"))
        assertTrue(show.contains("commentCell?.measuredHeight?.takeIf { it > 0 }"))
        val attach = source.substringAfter("private fun attachExtension(bar: LinearLayout, rowHeight: Int)")
            .substringBefore("private fun positionExtension()")
        assertTrue(attach.contains("val reservedHeight = if (detailPopup) rowHeight"))

        val detach = source.substringAfter("private val detachListener")
            .substringBefore("private val geometryListener")
        assertTrue(detach.contains("detachDiagnostic(view)"))
        assertTrue(detach.contains("if (detailPopup) {"))
        assertTrue(detach.contains("scheduleDetailDetachCheck()"))
        assertTrue(detach.contains("else finishDismiss(\"detached\")"))
        val check = source.substringAfter("private fun scheduleDetailDetachCheck()")
            .substringBefore("private fun glassDiagnostic()")
        assertTrue(check.contains("hasVisibleDetailNativeMenu()"))
        assertTrue(check.contains("reattachDetailOverlay(menuRoot, popupRoot)"))
        assertTrue(check.contains("dismissRequested"))
        assertTrue(check.contains("nativeVisibility"))
        assertTrue(source.contains("MOMENTS_ACTION_DETACH kind="))
        assertTrue(source.contains("parentParentAttached="))

        assertEquals(MomentsPopupLayout.DetailDetachAction.KEEP,
            MomentsPopupLayout.detailDetachAction(true, wrapperHasParent = true,
                wrapperAttached = true, nativeHostAttached = true))
        assertEquals(MomentsPopupLayout.DetailDetachAction.REATTACH,
            MomentsPopupLayout.detailDetachAction(true, wrapperHasParent = false,
                wrapperAttached = false, nativeHostAttached = true))
        assertEquals(MomentsPopupLayout.DetailDetachAction.WAIT_FOR_HOST,
            MomentsPopupLayout.detailDetachAction(true, wrapperHasParent = false,
                wrapperAttached = false, nativeHostAttached = false))
        assertEquals(MomentsPopupLayout.DetailDetachAction.RESTORE_NATIVE,
            MomentsPopupLayout.detailDetachAction(false, wrapperHasParent = true,
                wrapperAttached = false, nativeHostAttached = true))
    }

    @Test fun detachedDetailMenuStaysOpenUntilNativeCloseAndRepairsItsChildAttachment() {
        val visibleWhileDetached = MomentsPopupLayout.detailMenuIsVisible(
            nativeMenuVisible = true,
            menuInOverlay = true,
            wrapperVisible = true,
            wrapperInHostTree = true,
            wrapperAttached = true,
        )
        assertTrue("the wrapper remains the visible surface while its child is detached", visibleWhileDetached)
        assertEquals(MomentsPopupLayout.DetailDetachAction.REATTACH_MENU,
            MomentsPopupLayout.detailDetachAction(
                nativeMenuVisible = visibleWhileDetached,
                wrapperHasParent = true,
                wrapperAttached = true,
                nativeHostAttached = true,
                nativeMenuAttached = false,
            ))

        val afterWeChatCloseAnimation = MomentsPopupLayout.detailMenuIsVisible(
            nativeMenuVisible = false,
            menuInOverlay = true,
            wrapperVisible = true,
            wrapperInHostTree = true,
            wrapperAttached = true,
        )
        assertFalse(afterWeChatCloseAnimation)
        assertEquals(MomentsPopupLayout.DetailDetachAction.RESTORE_NATIVE,
            MomentsPopupLayout.detailDetachAction(
                nativeMenuVisible = afterWeChatCloseAnimation,
                wrapperHasParent = true,
                wrapperAttached = true,
                nativeHostAttached = true,
                nativeMenuAttached = false,
            ))

        val source = java.io.File("src/main/java/dev/jev/wechatmood/hook/MomentsMenu.kt").readText()
        val before = source.substringAfter("override fun beforeHookedMethod")
            .substringBefore("override fun afterHookedMethod")
        val dismiss = source.substringAfter("fun dismiss() {")
            .substringBefore("fun dismissAfterNativeClose()")
        val repair = source.substringAfter("fun reattachNativeMenu(menu: View)")
            .substringBefore("private val detailOverlays")
        assertTrue(before.contains("currentDetailMenu?.let(::detailMenuIsShowing)"))
        assertTrue(dismiss.contains("if (hasVisibleNativeSurface())"))
        assertTrue(dismiss.contains("dismissRequested = true"))
        val nativeSurface = source.substringAfter("private fun hasVisibleNativeSurface()")
            .substringBefore("private fun finishDismiss")
        assertTrue(nativeSurface.contains("if (detailPopup)"))
        assertTrue(nativeSurface.contains("hasVisibleDetailNativeMenu()"))
        assertTrue(repair.contains("indexOfChild(menu)"))
        assertTrue(repair.contains("attachViewToParent(menu, 0, params)"))
        assertTrue(source.contains("MOMENTS_DETAIL_NATIVE_MENU_REATTACH attached="))
    }

    @Test fun detailOverlayAndNativeRowAreReusedRatherThanDrawingDuplicateMenus() {
        val source = java.io.File("src/main/java/dev/jev/wechatmood/hook/MomentsMenu.kt").readText()
        val overlay = source.substringAfter("private fun attachDetailOverlay(menu: LinearLayout)")
            .substringBefore("private fun dpForMenu")
        val show = source.substringAfter("fun show() {")
            .substringBefore("private fun applyNativeMenuBackground")
        val repair = source.substringAfter("fun reattachNativeMenu(menu: View)")
            .substringBefore("private val detailOverlays")
        assertTrue(overlay.contains("detailOverlays[menu]?.let { existing ->"))
        assertTrue(overlay.contains("if (existing.wrapper.parent === existing.parent) return existing"))
        assertTrue(overlay.contains("val parentLayoutTransition = parent.layoutTransition"))
        assertTrue(overlay.contains("if (parentLayoutTransition != null) parent.layoutTransition = null"))
        assertTrue(overlay.contains("parent.layoutTransition = parentLayoutTransition"))
        val animationCapture = overlay.indexOf("val nativeOpeningAnimation = menu.animation as? ScaleAnimation")
        val animationClear = overlay.indexOf("menu.clearAnimation()")
        val nativeRemoval = overlay.indexOf("parent.removeViewAt(index)")
        assertTrue(animationCapture >= 0 && animationCapture < animationClear && animationClear < nativeRemoval)
        assertTrue(overlay.contains("nativeAnimationClearedBeforeReparent=true"))
        assertTrue(overlay.contains("layoutTransitionSuppressed=${'$'}{parentLayoutTransition != null}"))
        assertTrue(repair.contains("if (menu.isAttachedToWindow) return true"))
        assertFalse(repair.contains("addView(menu, index + 1"))
        assertTrue(show.contains("if (existing.parent === extensionHost)"))
        assertTrue(show.contains("existing.ensureVisible(height)"))
        assertTrue(show.contains("return"))
    }

    @Test fun detailExtensionMatchesNativeScaleMotionAndIsPositionedBeforeTheFirstDraw() {
        assertEquals(100L, MomentsDetailPopupEntrance.START_OFFSET_MS)
        assertEquals(200L, MomentsDetailPopupEntrance.DURATION_MS)
        assertEquals(0f, MomentsDetailPopupEntrance.FROM_X)
        assertEquals(1f, MomentsDetailPopupEntrance.TO_X)
        assertEquals(1f, MomentsDetailPopupEntrance.FROM_Y)
        assertEquals(1f, MomentsDetailPopupEntrance.TO_Y)
        assertEquals(1, MomentsDetailPopupEntrance.PIVOT_TYPE_RELATIVE_TO_SELF)
        assertEquals(1f, MomentsDetailPopupEntrance.PIVOT_X)
        assertEquals(0f, MomentsDetailPopupEntrance.PIVOT_Y)
        assertEquals("AccelerateDecelerateInterpolator", MomentsDetailPopupEntrance.INTERPOLATOR)

        val menu = java.io.File("src/main/java/dev/jev/wechatmood/hook/MomentsMenu.kt").readText()
        val overlay = menu.substringAfter("private fun attachDetailOverlay(menu: LinearLayout)")
            .substringBefore("private fun dpForMenu")
        val show = menu.substringAfter("fun show() {")
            .substringBefore("private fun applyNativeMenuBackground")
        val firstDraw = menu.substringAfter("private fun installDetailFirstDrawPositioning()")
            .substringBefore("private fun removeDetailFirstDrawPositioning()")
        val position = menu.substringAfter("private fun positionDetailPopup(): Boolean")
            .substringBefore("private fun detailTouchDiagnostic")
        assertTrue(overlay.contains("nativeAnimationCaptured=${'$'}{nativeOpeningAnimation != null}"))
        assertTrue(overlay.indexOf("val nativeOpeningAnimation = menu.animation") <
            overlay.indexOf("menu.clearAnimation()"))
        assertTrue(overlay.indexOf("menu.clearAnimation()") < overlay.indexOf("parent.removeViewAt(index)"))
        assertTrue(overlay.indexOf("parent.addView(wrapper") < overlay.indexOf("wrapper.addView(menu"))
        assertTrue(show.contains("installDetailFirstDrawPositioning()"))
        assertTrue(show.contains("detailPopup -> bar.animateDetailPopupEntrance(height, menuRoot,"))
        assertTrue(show.contains("MomentsMenu.detailPopupNativeAnimationCaptured(menuRoot)"))
        assertTrue(firstDraw.contains("ViewTreeObserver.OnPreDrawListener"))
        assertTrue(firstDraw.indexOf("if (!positionDetailPopup())") <
            firstDraw.indexOf("detailInitiallyPositioned = true"))
        assertTrue(firstDraw.indexOf("detailInitiallyPositioned = true") < firstDraw.lastIndexOf("return true"))
        assertTrue(firstDraw.contains("return false"))
        assertTrue(position.contains("layout=NATIVE_SLOT"))
        assertFalse(position.contains("translationTo"))
        assertFalse(position.contains("popupDecor.translationX +="))
        assertFalse(position.contains("popupDecor.translationY +="))
        assertTrue(position.contains("bar.top != bounds.bottom + gap"))
        assertTrue(position.contains("!bar.isLaidOut || bar.isLayoutRequested"))
        assertTrue(position.contains("return true"))

        val bar = java.io.File("src/main/java/dev/jev/wechatmood/hook/MomentsGlassBar.kt").readText()
        val entrance = bar.substringAfter("fun animateDetailPopupEntrance(")
            .substringBefore("private fun newDetailPopupAnimation()")
        assertTrue(entrance.contains("val nativeAnimation = newDetailPopupAnimation()"))
        assertTrue(entrance.contains("val extensionAnimation = newDetailPopupAnimation()"))
        assertTrue(entrance.contains("nativeMenu.startAnimation(nativeAnimation)"))
        assertTrue(entrance.contains("startAnimation(extensionAnimation)"))
        assertTrue(entrance.indexOf("nativeMenu.startAnimation(nativeAnimation)") <
            entrance.indexOf("startAnimation(extensionAnimation)"))
        assertTrue(entrance.contains("sameAsNativeDetailMenu=true synchronizedViews=2"))
        assertFalse(entrance.contains("alpha = 0f"))
        val fallbackAnimation = bar.substringAfter("private fun newDetailPopupAnimation()")
            .substringBefore("Match the native Improve contentView")
        assertTrue(fallbackAnimation.contains("ScaleAnimation("))
        assertTrue(fallbackAnimation.contains("MomentsDetailPopupEntrance.START_OFFSET_MS"))
        assertTrue(fallbackAnimation.contains("MomentsDetailPopupEntrance.DURATION_MS"))
        assertTrue(fallbackAnimation.contains("MomentsDetailPopupEntrance.PIVOT_X"))
        assertTrue(fallbackAnimation.contains("MomentsDetailPopupEntrance.PIVOT_Y"))
        assertTrue(fallbackAnimation.contains("AccelerateDecelerateInterpolator()"))
    }

    @Test fun improveExtensionUsesTheSameRightToLeftMotionAsTheNativePopupContent() {
        assertEquals(100L, MomentsImprovePopupEntrance.START_OFFSET_MS)
        assertEquals(200L, MomentsImprovePopupEntrance.DURATION_MS)
        assertEquals(1f, MomentsImprovePopupEntrance.FROM_X)
        assertEquals(0f, MomentsImprovePopupEntrance.TO_X)

        val menu = java.io.File("src/main/java/dev/jev/wechatmood/hook/MomentsMenu.kt").readText()
        val show = menu.substringAfter("fun show() {").substringBefore("private fun applyNativeMenuBackground")
        assertTrue(show.contains("improvePopup -> bar.animateImprovePopupEntrance(height)"))

        val bar = java.io.File("src/main/java/dev/jev/wechatmood/hook/MomentsGlassBar.kt").readText()
        val animation = bar.substringAfter("fun animateImprovePopupEntrance(targetHeight: Int)")
            .substringBefore("fun ensureVisible")
        assertTrue(animation.contains("TranslateAnimation("))
        assertTrue(animation.contains("Animation.RELATIVE_TO_SELF, MomentsImprovePopupEntrance.FROM_X"))
        assertTrue(animation.contains("startOffset = MomentsImprovePopupEntrance.START_OFFSET_MS"))
        assertTrue(animation.contains("duration = MomentsImprovePopupEntrance.DURATION_MS"))
        assertTrue(animation.contains("startAnimation(animation)"))
        assertTrue(animation.contains("sameAsNativeImproveContent=true"))
    }
}
