package dev.jev.wechatmood.hook

import android.view.View
import com.tencent.mm.plugin.sns.ui.MomentsMenuLocatorFixture
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MomentsMenuLocatorTest {
    @Test fun locatorMarkersAreMethodStringsAndKeepAWeakFallback() {
        val methodStrings = setOf(
            "com.tencent.mm.plugin.sns.ui.TimeLineCommentHelper",
            "addCommentView",
            "snsCommentFix addView(commentView, apar).",
        )

        assertEquals(methodStrings, MomentsMenu.LOCATE_STRING_CANDIDATES.first().toSet())
        assertEquals(
            listOf("com.tencent.mm.plugin.sns.ui.TimeLineCommentHelper", "addCommentView"),
            MomentsMenu.LOCATE_STRING_CANDIDATES.last(),
        )
        assertTrue(MomentsMenu.LOCATE_STRING_CANDIDATES.flatten().all { it in methodStrings })
        assertFalse(MomentsMenu.LOCATE_STRING_CANDIDATES.flatten()
            .contains("com.tencent.mm.plugin.sns.ui.SnsCommentShowAbLayout"))
    }

    @Test fun targetFilterRequiresTheViewToBooleanSnsUiMethod() {
        val fixture = MomentsMenuLocatorFixture::class.java
        assertTrue(MomentsMenu.isTargetMethod(fixture.getDeclaredMethod("a", View::class.java)))
        assertFalse(MomentsMenu.isTargetMethod(fixture.getDeclaredMethod("b", View::class.java)))
        assertFalse(MomentsMenu.isTargetMethod(fixture.getDeclaredMethod("a", String::class.java)))
        assertFalse(MomentsMenu.isTargetMethod(
            MomentsMenuLocatorTest::class.java.getDeclaredMethod("a", View::class.java),
        ))
    }

    @Suppress("unused")
    private fun a(view: View): Boolean = view.isShown
}
