package dev.jev.wechatmood.core

import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * 共享连接池与线程池，各接口只在自己那份 builder 上改超时。
 *
 * retryOnConnectionFailure 关掉：/chat/completions 按次计费，OkHttp 默认的
 * 连接层静默重发可能让一次点击扣两次钱。重试只在上层确认没产生响应时做。
 *
 * 本机 2.7.7 原来有 5 处各自 new 一个 OkHttpClient（回复、找话题、模型列表、
 * 天气、更新检查），每个都自带独立连接池与线程池。这里统一到一份实例，
 * 各调用点用 [shared.newBuilder] 只覆盖超时，其余行为不变。
 */
object HttpClients {
    val shared: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .retryOnConnectionFailure(false)
            .connectTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }
}
