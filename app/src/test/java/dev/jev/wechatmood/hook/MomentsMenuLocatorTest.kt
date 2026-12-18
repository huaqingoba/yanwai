package dev.jev.wechatmood.hook

import android.view.View
import com.tencent.mm.plugin.sns.ui.MomentsMenuLocatorFixture
import com.tencent.mm.plugin.sns.ui.improve.item.click.ImproveInteractionClickFixture
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        assertEquals(listOf(0x7f0a02e9, 0x7f0a031f, 0x7f0a02f9), MomentsMenu.IMPROVE_PANEL_MARKER_IDS)
        assertTrue(MomentsMenu.isNativeActionLabels("Like", "Comment"))
        assertFalse(MomentsMenu.isNativeActionLabels("Like", null))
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
        assertEquals(listOf("activityField", "activityViewTree", "windowManagerGlobal"),
            MomentsMenu.DETAIL_PANEL_RESOLUTION_SOURCES)
    }

    @Suppress("unused")
    private fun a(view: View): Boolean = view.isShown
}
