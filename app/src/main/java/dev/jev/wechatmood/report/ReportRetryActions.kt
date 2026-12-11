package dev.jev.wechatmood.report

internal object ReportRetryActions {
    const val explanation = "继续生成：保留原聊天快照和成功批次，只重试未完成部分。\n重新生成：按当前范围重新读取聊天，从第一批开始。"
}
