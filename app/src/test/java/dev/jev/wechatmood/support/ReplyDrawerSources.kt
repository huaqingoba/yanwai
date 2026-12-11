package dev.jev.wechatmood.support

import java.io.File

/** Follow widget/controller ownership across extraction while retaining the existing wiring contracts. */
fun replyDrawerSources(): String = listOf("ReplyHostUi", "ReplyDrawerController", "ReplyDrawerLearningController", "ReplyDrawerReportNavigation", "ReplyDrawerView")
    .joinToString("\n") { File("src/main/java/dev/jev/wechatmood/hook/$it.kt").readText() }
