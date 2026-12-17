package dev.jev.wechatmood.hook

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MomentsMenuPresentationTest {
    private val source = File("src/main/java/dev/jev/wechatmood/hook/MomentsMenu.kt").readText()

    @Test fun nativeActionsStayTogetherAboveTheTwoExtensionActions() {
        val show = source.substringAfter("fun show() {").substringBefore("fun dismiss() {")
        assertTrue(show.contains("originalChildren = (0 until menuRoot.childCount)"))
        assertTrue(show.contains("menuRoot.orientation = LinearLayout.VERTICAL"))
        assertTrue(show.contains("nativeRow.addView(child, params)"))
        assertTrue(show.contains("menuRoot.addView(nativeRow"))
        assertTrue(show.contains("extensionRow.addView(button, LinearLayout.LayoutParams(0, height, 1f))"))
        assertTrue(show.contains("menuRoot.addView(extensionRow"))
        assertTrue(show.contains("textSize = 13f"))
        assertTrue(MOMENTS_ACTION_OPTIONS.map { it.label } == listOf("分析意图", "帮我回"))
        assertTrue(source.contains("private fun hasNativeActions(root: ViewGroup)"))
        assertTrue(source.contains("LIKE_LABEL_ID) as? TextView") && source.contains("COMMENT_LABEL_ID) as? TextView"))
    }

    @Test fun analysisAttachesBelowTheBodyWithRowBottomFallbackAndReusesCards() {
        assertTrue(source.contains("findOrAttachInlineCard(activity, target)"))
        assertTrue(source.contains("bodyTextView(target.row, target.post.text)"))
        assertTrue(source.contains("parent.addView(state.root, index.coerceIn(0, parent.childCount), params)"))
        assertTrue(source.contains("placement=\${if (fallback) \"rowBottom\" else \"afterBody\"}"))
        assertTrue(source.contains("MOMENTS_INLINE_REUSED"))
        assertTrue(source.contains("result.render(AnalysisCardText.content(Mood("))
        assertTrue(source.contains("setTextIsSelectable(true)"))
        assertTrue(source.contains("MOMENTS_INLINE_RESULT_IGNORED"))
        assertTrue(source.contains("remove(\"longPress\")"))
    }

    @Test fun inlineResultUsesTheSharedFrostedCardAndScopeSelector() {
        assertTrue(source.contains("private val result = FrostedAnalysisView(activity)"))
        assertTrue(source.contains("AnalysisCardText.content(mood"))
        assertTrue(source.contains("result.updateOpacity(ModulePrefs.analysisSettings()?.cardOpacity"))
        assertTrue(source.contains("private fun chooseScope(activity: Activity)"))
        assertTrue(source.contains("setOnLongClickListener"))
        assertTrue(source.contains("card.scope"))
    }

    @Test fun imageDiagnosticsAndMultiImageCaptureAreConnected() {
        assertTrue(source.contains("MOMENTS_IMAGE_DETECT snsId="))
        assertTrue(source.contains("MOMENTS_IMAGE_CAPTURED snsId="))
        assertTrue(source.contains("MOMENTS_IMAGE_CAPTURE_FAILED snsId="))
        assertTrue(source.contains("target.images.take(9)"))
        assertTrue(source.contains("MediaImage.imageViewsIn(row, wholeRow = true)"))
    }

    @Test fun centeredAnalysisDialogAndWindowDimmingWereRemoved() {
        assertFalse(source.contains("analysisDialog"))
        assertFalse(source.contains("showAnalysisDialog"))
        assertFalse(source.contains("import android.app.Dialog"))
        assertFalse(source.contains("FLAG_DIM_BEHIND"))
        assertFalse(source.contains("FLAG_BLUR_BEHIND"))
        assertFalse(source.contains("WindowCompat"))
    }
}
