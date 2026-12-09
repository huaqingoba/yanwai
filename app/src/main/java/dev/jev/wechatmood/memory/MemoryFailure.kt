package dev.jev.wechatmood.memory

/**
 * 2.7.7 没有定义 2.33 的 reply.ReplyRequestFailure / ReplyFailureKind，
 * 这里用一个本地异常承接「可以变成用户可见提示的整理失败」，
 * 与普通程序的意外异常区分开：前者写进队列状态，后者只记日志。
 */
internal class MemoryRequestFailure(message: String) : IllegalStateException(message)
