package dev.jev.wechatmood.hook

import org.junit.Assert.assertEquals
import org.junit.Test

class MomentsActionOptionsTest {
    @Test fun inlineActionsKeepTheRequestedSingleRowOrder() {
        assertEquals(
            listOf(
                MomentsActionOption(MomentsAction.ANALYZE, "分析意图"),
                MomentsActionOption(MomentsAction.REPLY, "帮我回"),
                MomentsActionOption(MomentsAction.PARAMETERS, "参数设置"),
                MomentsActionOption(MomentsAction.CLOSE, "关闭卡片"),
            ),
            MOMENTS_ACTION_OPTIONS,
        )
    }
}
