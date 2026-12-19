package dev.jev.wechatmood.hook

import java.io.File

internal object MomentsMenuTestSource {
    private const val SOURCE_ROOT = "src/main/java/dev/jev/wechatmood/hook/"
    private val files = listOf(
        "MomentsMenu.kt",
        "MomentsDetailOverlay.kt",
        "MomentsMenuPopup.kt",
        "MomentsMenuTargetResolver.kt",
        "MomentsScopeDialog.kt",
        "MomentsInlineAnalysisHost.kt",
        "MomentsInlineAnalysisCard.kt",
        "MomentsActionCard.kt",
    )

    fun read(fileName: String): String = File(SOURCE_ROOT + fileName).readText()

    fun readAll(): String = files.joinToString("\n") { read(it) }
}
