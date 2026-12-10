package dev.jev.wechatmood.memory

import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 面板「累计」的判定只认会话级 captureSince（2.7.7 不分口吻/档案轨道）：
 * 没有记录 = 这个聊天还没单独开启过积累；有记录按 captureSince 的符号判；总开关关闭一律算关。
 */
class CaptureStateTest {
    private fun row(captureSince: Long?) = JSONObject().apply {
        put("talker", "wxid_a")
        if (captureSince != null) put("captureSince", captureSince)
    }

    @Test fun missingRowIsNotAccumulating() {
        assertFalse(ContactLearning.captureState(1_000L, null))
    }

    @Test fun positiveMarkerOrInheritedDefaultIsOn() {
        assertTrue(ContactLearning.captureState(1_000L, row(2_000L)))
        // 有记录但没写 captureSince：继承全局开启时间，算已开启。
        assertTrue(ContactLearning.captureState(1_000L, row(null)))
    }

    @Test fun zeroNegativeOrGlobalOffAreOff() {
        assertFalse(ContactLearning.captureState(1_000L, row(0L)))
        assertFalse(ContactLearning.captureState(1_000L, row(-2_000L)))
        assertFalse(ContactLearning.captureState(0L, row(2_000L)))
    }
}
