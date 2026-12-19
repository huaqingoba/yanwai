package dev.jev.wechatmood.hook

import android.view.View
import com.tencent.mm.plugin.sns.ui.MomentsMenuLocatorFixture
import com.tencent.mm.plugin.sns.ui.improve.item.click.ImproveInteractionClickFixture
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MomentsMenuLocatorTest {
    @Test fun legacyLocatorKeepsCompatibilityMarkers() {
        val methodStrings = setOf(
            "com.tencent.mm.plugin.sns.ui.TimeLineCommentHelper",
            "addCommentView",
            "snsCommentFix addView(commentView, apar).",
        )

        assertEquals(methodStrings, MomentsMenu.LEGACY_LOCATE_STRING_CANDIDATES.first().toSet())
        assertEquals(
            listOf("com.tencent.mm.plugin.sns.ui.TimeLineCommentHelper", "addCommentView"),
            MomentsMenu.LEGACY_LOCATE_STRING_CANDIDATES.last(),
        )
        assertTrue(MomentsMenu.LEGACY_LOCATE_STRING_CANDIDATES.flatten().all { it in methodStrings })
        assertFalse(MomentsMenu.LEGACY_LOCATE_STRING_CANDIDATES.flatten()
            .contains("com.tencent.mm.plugin.sns.ui.SnsCommentShowAbLayout"))
    }

    @Test fun improveLocatorUsesClickOwnerLoggerAndPopupMarker() {
        val combined = MomentsMenu.IMPROVE_LOCATE_STRING_CANDIDATES.first()
        assertEquals(3, combined.size)
        assertTrue(combined.contains("com.tencent.mm.plugin.sns.ui.improve.item.click.ImproveInteractionClick"))
        assertTrue(combined.contains("MicroMsg.Improve.CommentClick"))
        assertTrue(combined.contains("start popLikeCommentMenuWindow view:"))
        assertEquals(listOf(combined[0], combined[1]), MomentsMenu.IMPROVE_LOCATE_STRING_CANDIDATES.last())
    }

    @Test fun popupUtilityLocatorUsesStringsOwnedByTheUtilityClass() {
        assertEquals(
            listOf("com.tencent.mm.plugin.sns.ui.improve.util.ImproveInteractionUtil", "doWhileSendLiked"),
            MomentsMenu.IMPROVE_POPUP_UTILITY_LOCATE_STRINGS,
        )
    }

    @Test fun popupResolverKeepsObfuscatedFieldAndWindowManagerFallback() {
        assertEquals(
            listOf(
                "com.tencent.mm.plugin.sns.ui.improve.util.ImproveInteractionUtil",
                "mk4.w",
            ),
            MomentsMenu.IMPROVE_POPUP_CLASS_CANDIDATES,
        )
        assertEquals("d", MomentsMenu.IMPROVE_POPUP_FIELD_NAME)
        assertEquals("android.view.WindowManagerGlobal", MomentsMenu.WINDOW_MANAGER_GLOBAL_CLASS)
        assertEquals("mViews", MomentsMenu.WINDOW_MANAGER_GLOBAL_VIEWS_FIELD)
        assertEquals(listOf("utilityField", "windowManagerGlobal"), MomentsMenu.IMPROVE_PANEL_RESOLUTION_SOURCES)
    }

    @Test fun popupResolverRequiresAllNativeMarkersBeforeAppendingActions() {
        assertEquals(listOf(0x7f0a02e9, 0x7f0a031f, 0x7f0a02f9, 0x7f0a02f8),
            MomentsMenu.IMPROVE_PANEL_MARKER_IDS)
        assertTrue(MomentsMenu.isNativeActionLabels("Like", "Comment"))
        assertFalse(MomentsMenu.isNativeActionLabels("Like", null))
    }

    @Test fun nativeMenuResolverAcceptsOnlyTheTwoObservedWeChatActionTrees() {
        val root = 0x7f0a02e9
        val likeCell = 0x7f0a031e
        val likeIcon = 0x7f0a031d
        val likeLabel = 0x7f0a031f
        val commentIcon = 0x7f0a02ee
        val divider = 0x7f0a1a47

        assertEquals(MomentsNativeMenuLayouts.timeline, MomentsNativeMenuLayouts.resolve(root,
            likeCell, likeIcon, likeLabel, 0x7f0a02f8, commentIcon, 0x7f0a02f9, divider))
        assertEquals(MomentsNativeMenuLayouts.detail, MomentsNativeMenuLayouts.resolve(root,
            likeCell, likeIcon, likeLabel, 0x7f0a02ef, commentIcon, 0x7f0a02f8, divider))
        assertEquals("p5 is the comment WeImageView and d0v is the shared split", 0x7f0a02ee,
            MomentsNativeMenuLayouts.detail.commentIcon)
        assertEquals(0x7f0a1a47, MomentsNativeMenuLayouts.detail.divider)
        assertNull(MomentsNativeMenuLayouts.resolve(0x7f0a02f8,
            likeCell, likeIcon, likeLabel, 0x7f0a02ef, commentIcon, 0x7f0a02f8, divider))
        assertNull(MomentsNativeMenuLayouts.resolve(root,
            likeCell, likeIcon, likeLabel, 0x7f0a02ef, commentIcon, 0x7f0a02f9, divider))

        val source = java.io.File("src/main/java/dev/jev/wechatmood/hook/MomentsMenu.kt").readText()
        val resolver = source.substringAfter("internal fun nativeMenuViews(").substringBefore("internal fun isNativeActionLabels")
        assertTrue(resolver.contains("MomentsNativeMenuLayouts.all"))
        assertTrue(resolver.contains("isDescendant(commentCell, commentIcon)"))
        assertTrue(resolver.contains("isDescendant(commentCell, commentLabel)"))
        assertTrue(source.contains("wrapper?.id == MENU_ROOT_ID"))
        assertTrue(source.contains("wrapper.tag == DETAIL_OVERLAY_TAG"))
        assertFalse(source.substringAfter("private fun nativeMenuRoot(").substringBefore("private fun hasNativeMenuIdentity")
            .contains("fun visit(view"))
    }

    @Test fun replacementLikeTextKeepsBothNativeMenuLayoutsRecognizable() {
        assertTrue(MomentsMenu.isNativeActionLabels("点赞", "评论"))
        MomentsNativeMenuLayouts.all.forEach { layout ->
            assertEquals(layout, MomentsNativeMenuLayouts.resolve(
                layout.root, layout.likeCell, layout.likeIcon, layout.likeLabel,
                layout.commentCell, layout.commentIcon, layout.commentLabel, layout.divider,
            ))
        }

        val source = java.io.File("src/main/java/dev/jev/wechatmood/hook/MomentsMenu.kt").readText()
        val resolver = source.substringAfter("internal fun nativeMenuViews(")
            .substringBefore("internal fun isNativeActionLabels")
        assertTrue(resolver.contains("isNativeActionLabels(likeLabel.text?.toString(), commentLabel.text?.toString())"))
        assertTrue(resolver.contains("MomentsNativeMenuLayouts.all"))
    }

    @Test fun targetFilterRequiresTheViewToBooleanSnsUiMethod() {
        val fixture = MomentsMenuLocatorFixture::class.java
        assertTrue(MomentsMenu.isTargetMethod(fixture.getDeclaredMethod("a", View::class.java), MomentsMenu.HookKind.LEGACY))
        assertFalse(MomentsMenu.isTargetMethod(fixture.getDeclaredMethod("b", View::class.java), MomentsMenu.HookKind.LEGACY))
        assertFalse(MomentsMenu.isTargetMethod(fixture.getDeclaredMethod("a", String::class.java), MomentsMenu.HookKind.LEGACY))
        assertFalse(MomentsMenu.isTargetMethod(
            MomentsMenuLocatorTest::class.java.getDeclaredMethod("a", View::class.java),
            MomentsMenu.HookKind.LEGACY,
        ))
    }

    @Test fun improveTargetFilterRequiresTheViewToVoidMethod() {
        val fixture = ImproveInteractionClickFixture::class.java
        assertTrue(MomentsMenu.isTargetMethod(fixture.getDeclaredMethod("a", View::class.java), MomentsMenu.HookKind.IMPROVE))
        assertFalse(MomentsMenu.isTargetMethod(fixture.getDeclaredMethod("b", View::class.java), MomentsMenu.HookKind.IMPROVE))
        assertFalse(MomentsMenu.isTargetMethod(fixture.getDeclaredMethod("a", String::class.java), MomentsMenu.HookKind.IMPROVE))
        assertFalse(MomentsMenu.isTargetMethod(
            MomentsMenuLocatorFixture::class.java.getDeclaredMethod("a", View::class.java),
            MomentsMenu.HookKind.IMPROVE,
        ))
    }

    @Test fun improveClickTreatsAnyVisiblePopupAsDismissal() {
        assertTrue(MomentsMenu.improvePopupClosesCurrent(true))
        assertFalse(MomentsMenu.improvePopupClosesCurrent(false))
    }

    @Test fun detailLocatorMatchesOnlySnsCommentDetailUIOnClickView() {
        val fixture = Class.forName(MomentsMenu.DETAIL_CLICK_CLASS_NAME)
        assertTrue(MomentsMenu.isDetailTargetMethod(fixture.getDeclaredMethod("onClick", View::class.java)))
        assertFalse(MomentsMenu.isDetailTargetMethod(fixture.getDeclaredMethod("onClick", String::class.java)))
        assertEquals("com.tencent.mm.plugin.sns.ui.SnsCommentDetailUI\$64", MomentsMenu.DETAIL_CLICK_CLASS_NAME)
        assertEquals("t", MomentsMenu.DETAIL_MENU_FIELD_NAME)
        assertEquals(listOf("anchorViewTree", "anchorParentTree", "activityField", "activityViewTree", "windowManagerGlobal"),
            MomentsMenu.DETAIL_PANEL_RESOLUTION_SOURCES)
    }

    @Test fun detailResolverPrefersTheAttachedMenuInTheAnchorWindowOverAStaleActivityField() {
        val source = java.io.File("src/main/java/dev/jev/wechatmood/hook/MomentsMenu.kt").readText()
        val resolver = source.substringAfter("private fun detailMenuRoot(activity: Activity")
            .substringBefore("private fun detailMenuRoot(listener: Any)")
        assertTrue(resolver.indexOf("collectFromTree(anchorRoot") < resolver.indexOf("val activityField ="))
        assertTrue(resolver.indexOf("candidateSharesAnchorWindow(it)") <
            resolver.indexOf("it.menu.isAttachedToWindow"))
        assertTrue(resolver.contains("thenByDescending { it.menu.isAttachedToWindow }"))
        assertTrue(resolver.contains("sameAnchorWindow=${'$'}{candidateSharesAnchorWindow(candidate)}"))
        assertTrue(source.contains("internal fun detailOverlayHostIsVisible(menu: LinearLayout)"))
    }

    @Test fun detailCloseCleanupUsesTheSameClickTimeAnchorAsTheNativeToggle() {
        val source = java.io.File("src/main/java/dev/jev/wechatmood/hook/MomentsMenu.kt").readText()
        val before = source.substringAfter("override fun beforeHookedMethod")
            .substringBefore("override fun afterHookedMethod")
        val after = source.substringAfter("override fun afterHookedMethod")
            .substringBefore("}.onFailure { MoodLog.w(\"MOMENTS_HOOK_SKIPPED")

        assertTrue(before.contains("DETAIL_MENU_FIELD_NAME = \"t\"") ||
            source.contains("DETAIL_MENU_FIELD_NAME = \"t\""))
        assertTrue(before.contains("param.setObjectExtra(CLOSE_ANCHOR_EXTRA, anchor)"))
        assertTrue(after.contains("clearCurrentCard(param.thisObject, point.kind, closeAnchor)"))
        assertTrue(source.contains("private val detailVisibilityListener"))
        assertTrue(source.contains("scheduleDetailDetachCheck()"))
        assertTrue(source.contains("if (!nativeVisible) \"nativeVisibility\""))
        assertTrue(source.contains("finishDismiss(source)"))
    }

    @Suppress("unused")
    private fun a(view: View): Boolean = view.isShown
}
