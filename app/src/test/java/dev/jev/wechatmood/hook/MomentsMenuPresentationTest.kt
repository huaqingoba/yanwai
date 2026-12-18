package dev.jev.wechatmood.hook

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MomentsMenuPresentationTest {
    private val source = File("src/main/java/dev/jev/wechatmood/hook/MomentsMenu.kt").readText()

    @Test fun nativePopupTreeStaysUntouchedAndTheExtensionIsAnIndependentGlassRow() {
        val show = source.substringAfter("fun show() {").substringBefore("fun dismiss() {")
        assertTrue(show.contains("MomentsGlassBar(activity, activity.window.decorView, textColor, ::popupGeometryState)"))
        assertTrue(show.contains("attachExtension(bar)"))
        assertTrue(source.contains("nativeDividerCenter(menuRoot.width)"))
        assertTrue(show.contains("MOMENTS_ACTION_OPTIONS.forEachIndexed"))
        assertTrue(show.contains("LinearLayout.LayoutParams(0, height, 1f)"))
        assertTrue(show.contains("setOnClickListener { dispatch(option.action) }"))
        assertTrue(show.contains("setHorizontallyScrolling(false)"))
        assertTrue(show.contains("setAutoSizeTextTypeUniformWithConfiguration(9, 13"))
        assertFalse(show.contains("buttons[0]") || show.contains("buttons[1]"))
        assertTrue(source.contains("MOMENTS_ACTIONS_ATTACHED kind=") && source.contains("reused=true"))
        assertTrue(source.contains("existing.isAttached()"))
        assertTrue(source.contains("existing.show() // Recheck/reposition on every host show"))
        assertTrue(source.contains("popupRoot.addOnAttachStateChangeListener(detachListener)"))
        assertFalse(show.contains("menuRoot.removeAllViews()"))
        assertFalse(show.contains("menuRoot.orientation ="))
        assertFalse(show.contains("nativeRow.addView"))
        assertFalse(show.contains("cloneBackground"))
        val sharedMenu = File("src/main/java/dev/jev/wechatmood/hook/MessageMenu.kt").readText()
        val chatCardMenu = sharedMenu.substringAfter("fun showCardMenu(view: View, input: AnalysisInput)")
            .substringBefore("/** Same compact two-action menu")
        assertTrue(chatCardMenu.contains("val target = Target(WeakReference(view), input, force = true)"))
        assertTrue(chatCardMenu.contains("select(item.itemId, target)"))
        assertTrue(MOMENTS_ACTION_OPTIONS.map { it.label } == listOf("分析意图", "帮我评论"))
        assertTrue(source.contains("private fun hasNativeActions(root: ViewGroup)"))
    }

    @Test fun inlineCardIsPlacedAfterThePostTimeOrAtItsItemBottom() {
        assertTrue(source.contains("val timeView = timeTextView(target.row)"))
        assertTrue(source.contains("val placement = timeView?.let { time -> verticalPlacement(target.row, time) }"))
        assertTrue(source.contains("private fun timeTextView(row: View)"))
        assertTrue(source.contains("placement=\${if (fallback) \"itemBottom\" else \"afterTime\"}"))
        assertTrue(source.contains("MOMENTS_INLINE_REUSED"))
        assertTrue(source.contains("parent.addView(state.root, index.coerceIn(0, parent.childCount), params)"))
        assertFalse(source.contains("afterBody"))
    }

    @Test fun inlineCardUsesTheSharedEmotionRendererAndChatStyleLongPressMenu() {
        assertTrue(source.contains("private val result = FrostedAnalysisView(activity, momentsSurface = true)"))
        assertTrue(source.contains("MomentsAnalysisPresentation.content(mood"))
        assertTrue(source.contains("result.updateOpacity(ModulePrefs.analysisSettings()?.cardOpacity"))
        assertTrue(source.contains("MessageMenu.showCardMenu(this,"))
        assertTrue(source.contains("close = { remove(\"closeMenu\") }"))
        assertTrue(source.contains("if (failureVisible) requestAnalysis?.invoke() else toggleExpanded()"))
        assertTrue(source.contains("fun analyze(activity: Activity)"))
        assertTrue(source.contains("card.requestAnalysis = { card.analyze(activity) }"))
        assertTrue(source.contains("renderMood(failed, AnalysisCardMotion.Change.CONTENT)"))
    }

    @Test fun imageRangePickerUsesARealNineCellGridAndCapturesOnlyTheSelectedSubset() {
        assertTrue(source.contains("images.indices.chunked(3)"))
        assertTrue(source.contains("MediaImage.thumbnail(source"))
        assertTrue(source.contains("chip(\"全部\""))
        assertTrue(source.contains("chip(\"仅文字\""))
        assertTrue(source.contains("chip(\"仅图片\""))
        assertTrue(source.contains("setPositiveButton(\"开始分析\", null)"))
        assertTrue(source.contains("val selected = scope.selectedIndices(target.images.size)"))
        assertTrue(source.contains("if (mediaEnabled) selected.forEach"))
        assertTrue(source.contains("imageDataUris = captures, imageUnavailable = unavailable, scope = scope"))
        assertTrue(source.contains("MOMENTS_IMAGE_DETECT snsId="))
        assertTrue(source.contains("MOMENTS_IMAGE_CAPTURED snsId="))
        assertTrue(source.contains("MOMENTS_IMAGE_CAPTURE_FAILED snsId="))
        assertFalse(source.contains("imageIndex ="))
        assertFalse(source.contains("allImages ="))
    }

    @Test fun glassBarReservesItsSecondRowAndRecoversWhenAReuseOrAttachCallbackIsMissed() {
        val glass = File("src/main/java/dev/jev/wechatmood/hook/MomentsGlassBar.kt").readText()
        val entrance = glass.substringAfter("fun animateEntrance(targetHeight: Int)")
            .substringBefore("fun ensureVisible")
        assertTrue(entrance.contains("applyFinalEntranceState(targetHeight)"))
        assertTrue(entrance.contains("postOnAnimation"))
        assertTrue(entrance.contains("postDelayed"))
        assertTrue(entrance.contains("ENTRANCE_WATCHDOG_GRACE_MS"))
        assertTrue(entrance.contains("logPresentation(\"entranceComplete\")"))
        assertFalse(entrance.contains("height = 0"))
        assertTrue(source.contains("existing.ensureVisible(height)"))
        assertTrue(glass.contains("LiquidGlass.surface(this"))
        assertTrue(glass.contains("GlassBackdrop.capture(backdropRoot, this)"))
        assertTrue(glass.contains("MOMENTS_GLASS_PRESENTATION phase=\$phase"))
        assertTrue(glass.contains("measured=\${measuredWidth}x\$measuredHeight bounds=\$left,\$top,\$right,\$bottom"))
        assertTrue(glass.contains("children=[\$children]"))
        assertTrue(glass.contains("visibility=\${child.visibility},measured=\${child.measuredWidth}x\${child.measuredHeight}"))
        assertTrue(glass.contains("bounds=\${child.left},\${child.top},\${child.right},\${child.bottom}"))
        assertTrue(glass.substringAfter("private fun captureBackdrop(").substringBefore("override fun draw(")
            .contains("removeCallbacks(capture)"))
        assertTrue(glass.contains("sameWindow=") && glass.contains("clipToOutline=\$clipToOutline"))
        assertTrue(glass.contains("bringToFront()"))
        assertFalse(glass.contains("clip.addRoundRect"))
        assertTrue(source.contains("visual={\${card.presentationState()}}"))
    }

    @Test fun improvePopupPlacesTheGlassRowInItsWindowAndResizesBothFreshAndReusedCards() {
        val show = source.substringAfter("fun show() {").substringBefore("fun dismiss() {")
        assertTrue(source.contains("popupRoot.rootView as? ViewGroup"))
        assertTrue(show.contains("extensionHost.addOnLayoutChangeListener(geometryListener)"))
        assertTrue(show.contains("extensionHost.clipChildren = false"))
        assertTrue(show.contains("attachExtension(bar)"))
        assertTrue(source.contains("check(bar.parent === popupDecor)"))
        assertTrue(source.contains("bar.windowToken === menuRoot.windowToken"))
        assertTrue(source.contains("existing.show() // Recheck/reposition on every host show"))
        assertTrue(source.contains("resizeImprovePanel(requireNotNull(panel), bound.anchor, menu, existing)"))
        assertTrue(source.contains("resizeImprovePanel(requireNotNull(panel), bound.anchor, menu, card)"))
        assertTrue(source.contains("val size = card.measurePopupLayout()"))
        val measure = source.substringAfter("internal fun measurePopupLayout()").substringBefore("internal fun isGlassBarInPopup")
        assertTrue(measure.contains("MomentsPopupLayout.measure("))
        assertFalse("resized popup screen position cannot inflate the next requested height",
            measure.contains("getLocationOnScreen") || measure.contains("nativeTop =") || measure.contains("contentTop ="))
        assertTrue(source.contains("popup.update(anchor, xOffset, yOffset, size.width, size.totalHeight)"))
        assertTrue(source.contains("barInPopup=\$barInPopup") && source.contains("host=\${decor.javaClass.name}"))
        assertTrue(source.contains("nativeHeight=\${size.nativeHeight} barHeight=\${size.barHeight}"))
        assertTrue(source.contains("popupDecor.offsetDescendantRectToMyCoords(menuRoot, bounds)"))
        assertTrue(source.contains("val preserveNativeTop = requireNotNull(originalNativeMenuTop) - card.nativeMenuTopInPopup()"))
        assertTrue(source.contains("card.nativeMenuScreenTop()"))
        assertTrue(source.contains("decor.postOnAnimation {"))
        assertTrue(source.contains("MomentsPopupLayout.placeBar(menuBounds.top, menuBounds.bottom, extensionHost.height"))
        assertTrue(source.contains("params.topMargin = placement.top"))
        assertFalse("screen-space offsets cannot be fed back as host margins",
            source.substringAfter("private fun positionExtension()").substringBefore("private fun nativeDividerCenter")
                .contains("menuLocation[1] - hostLocation[1]"))
        assertTrue(source.contains("bar.getGlobalVisibleRect(visibleRect) && !visibleRect.isEmpty"))
        assertTrue(source.contains("barTop=\${bar?.top ?: -1} barBottom=\${bar?.bottom ?: -1} hostHeight=\${popupDecor.height}"))
        assertTrue(source.contains("visibleRect=\$visible:\${visibleRect.toShortString()}"))
        assertTrue(source.contains("menuPath=\$menuPath"))
        assertTrue(source.contains("MomentsPopupLayout.containsBar("))
        assertTrue(source.contains("visibleRectNonEmpty = visible"))
        val reposition = source.substringAfter("private fun positionExtension()").substringBefore("private fun nativeDividerCenter")
        assertTrue(reposition.contains("if (changed)"))
        assertTrue(reposition.contains("extensionHost.requestLayout()"))
        assertFalse("unchanged geometry must not recursively request full layout", reposition.substringAfter("if (changed)").contains("bringToFront()"))
    }

    @Test fun theRangeDialogScrollsAndDoesNotOwnOrDimThePopupWindow() {
        assertTrue(source.contains("maxDialogHeight = (activity.resources.displayMetrics.heightPixels * 0.58f).toInt()"))
        assertTrue(source.contains("View.MeasureSpec.AT_MOST"))
        assertFalse(source.contains("analysisDialog"))
        assertFalse(source.contains("import android.app.Dialog"))
        assertFalse(source.contains("FLAG_DIM_BEHIND"))
        assertFalse(source.contains("FLAG_BLUR_BEHIND"))
        assertFalse(source.contains("WindowCompat"))
    }
}
