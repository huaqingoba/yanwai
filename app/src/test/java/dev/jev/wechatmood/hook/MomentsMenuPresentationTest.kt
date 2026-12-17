package dev.jev.wechatmood.hook

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MomentsMenuPresentationTest {
    private val source = File("src/main/java/dev/jev/wechatmood/hook/MomentsMenu.kt").readText()

    @Test fun nativeActionsStayTogetherAboveTheFourReadableExtensionActions() {
        val show = source.substringAfter("fun show() {").substringBefore("fun dismiss() {")
        assertTrue(show.contains("originalChildren = (0 until menuRoot.childCount)"))
        assertTrue(show.contains("menuRoot.orientation = LinearLayout.VERTICAL"))
        assertTrue(show.contains("nativeRow.addView(child, params)"))
        assertTrue(show.contains("menuRoot.addView(nativeRow"))
        assertTrue(show.contains("extensionRow.addView(button, LinearLayout.LayoutParams(0, height, 1f))"))
        assertTrue(show.contains("menuRoot.addView(extensionRow"))
        assertTrue(show.contains("textSize = 11f"))
        assertTrue(source.contains("private fun hasNativeActions(root: ViewGroup)"))
        assertTrue(source.contains("LIKE_LABEL_ID) as? TextView") && source.contains("COMMENT_LABEL_ID) as? TextView"))
    }

    @Test fun analysisAttachesBelowTheBodyWithRowBottomFallbackAndReusesCards() {
        assertTrue(source.contains("findOrAttachInlineCard(activity, target)"))
        assertTrue(source.contains("bodyTextView(target.row, target.post.text)"))
        assertTrue(source.contains("parent.addView(state.root, index.coerceIn(0, parent.childCount), params)"))
        assertTrue(source.contains("placement=\${if (fallback) \"rowBottom\" else \"afterBody\"}"))
        assertTrue(source.contains("MOMENTS_INLINE_REUSED"))
        assertTrue(source.contains("正在读取朋友圈文字与配图…"))
        assertTrue(source.contains("setTextIsSelectable(true)"))
        assertTrue(source.contains("MOMENTS_INLINE_RESULT_IGNORED"))
        assertTrue(source.contains("removeInlineAnalysisCard(target)"))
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
