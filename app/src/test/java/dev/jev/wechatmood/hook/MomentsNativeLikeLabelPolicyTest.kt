package dev.jev.wechatmood.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MomentsNativeLikeLabelPolicyTest {
    @Test fun replacesOnlyTheNeutralNotYetLikedLabel() {
        assertEquals("点赞", MomentsNativeLikeLabelPolicy.displayTextFor("赞"))
        assertEquals("点赞", MomentsNativeLikeLabelPolicy.displayTextFor("Like"))
        assertNull(MomentsNativeLikeLabelPolicy.displayTextFor("取消"))
        assertNull(MomentsNativeLikeLabelPolicy.displayTextFor("Unlike"))
        assertNull(MomentsNativeLikeLabelPolicy.displayTextFor("点赞"))
    }

    @Test fun restoresOnlyWhenTheInstalledLabelIsStillPresent() {
        assertEquals("赞", MomentsNativeLikeLabelPolicy.restoreValue("点赞", "点赞", "赞"))
        assertEquals("Like", MomentsNativeLikeLabelPolicy.restoreValue("点赞", "点赞", "Like"))
        assertEquals("取消", MomentsNativeLikeLabelPolicy.restoreValue("取消", "点赞", "赞"))
        assertEquals("宿主更新", MomentsNativeLikeLabelPolicy.restoreValue("宿主更新", "点赞", "赞"))
    }
}
