package dev.jev.wechatmood.hook

internal object ReplyAnalysisCacheOptions {
    val days = listOf(1, 7, 30, 90, 0)
    val keepCounts = listOf(500, 1000, 2000, 5000)
    val clearCounts = listOf(100, 500, 1000, 5000)

    fun clearCount(value: String): Int? = value.trim().toIntOrNull()?.takeIf { it in 1..1_000_000 }
}
