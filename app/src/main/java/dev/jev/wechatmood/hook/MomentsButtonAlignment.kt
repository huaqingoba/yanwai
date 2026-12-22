package dev.jev.wechatmood.hook

import kotlin.math.roundToInt

internal fun momentsButtonTopForGroup(
    hostHeight: Int,
    groupTop: Int,
    groupHeight: Int,
    overlayHeight: Int,
    groupTranslationY: Float = 0f,
): Int {
    if (hostHeight <= 0 || groupHeight <= 0 || overlayHeight <= 0) return 0

    val maximumTop = (hostHeight - overlayHeight).coerceAtLeast(0)
    val groupCenter = groupTop + groupTranslationY + groupHeight / 2f
    val targetTop = groupCenter - overlayHeight / 2f
    return targetTop.roundToInt().coerceIn(0, maximumTop)
}
