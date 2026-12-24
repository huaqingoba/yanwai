package dev.jev.wechatmood.hook

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

class ReplyDrawerSendTest {
    @Test fun dataToolsRequiresConfirmationBeforeCallingWriteAction() {
        val source = File("src/main/java/dev/jev/wechatmood/hook/WeChatDataToolsView.kt").readText()
        val confirmation = source.indexOf("确认发送")
        val sendCall = source.indexOf("writeActions.sendText")
        assertTrue(confirmation >= 0)
        assertTrue(sendCall > confirmation)
        assertTrue(source.contains("确认修改"))
        assertTrue(source.contains("writeActions.updateRemark"))
    }

    @Test fun replyDrawerKeepsCopyAndAddsOneClickSend() {
        val source = File("src/main/java/dev/jev/wechatmood/hook/ReplyDrawerView.kt").readText()
        val controller = File("src/main/java/dev/jev/wechatmood/hook/ReplyDrawerController.kt").readText()
        assertTrue(source.contains("复制这条"))
        assertTrue(source.contains("一键发送"))
        assertTrue(source.contains("setSendState"))
        assertTrue(controller.contains("composition.selectedText"))
        assertTrue(controller.contains("writeActions.sendText"))
        assertTrue(controller.contains("当前会话已变化"))
    }

    @Test fun writeSourcesNeverUseDirectRcontactSqlOrForbiddenProcessCommands() {
        val sourceRoot = File("src/main/java/dev/jev/wechatmood")
        val writeSources = sourceRoot.resolve("datatools").walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .joinToString("\n") { it.readText() }
        assertTrue(!Regex("(?i)\\b(?:INSERT|UPDATE|DELETE)\\b[^\\n]*rcontact").containsMatchIn(writeSources))
        val changedSources = listOf(
            sourceRoot.resolve("datatools/WeChatWriteActions.kt"),
            sourceRoot.resolve("hook/WeChatDataToolsView.kt"),
            sourceRoot.resolve("hook/ReplyDrawerView.kt"),
            sourceRoot.resolve("hook/ReplyDrawerController.kt")
        ).joinToString("\n") { it.readText() }
        assertTrue(!changedSources.contains("force-stop"))
        assertTrue(!changedSources.contains("monkey"))
    }
}
