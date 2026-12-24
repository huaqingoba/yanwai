package dev.jev.wechatmood.agent

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AgentSurfaceWiringTest {
    @Test fun drawerEntryConfirmationCardAndMcpFieldsArePresent() {
        val drawer = File("src/main/java/dev/jev/wechatmood/hook/ReplyDrawerView.kt").readText()
        val controller = File("src/main/java/dev/jev/wechatmood/hook/ReplyDrawerController.kt").readText()
        val view = File("src/main/java/dev/jev/wechatmood/hook/WeChatAgentView.kt").readText()

        assertTrue(drawer.contains("AI Agent（工具）"))
        assertTrue(controller.contains("pageHost.addPage(ReplyPage.AGENT"))
        assertTrue(view.contains("将要发送到"))
        assertTrue(view.contains("确认发送"))
        assertTrue(view.contains("Bearer Token"))
        assertTrue(view.contains("测试连接（tools/list）"))
        assertTrue(view.contains("MCP 服务"))
    }
}
