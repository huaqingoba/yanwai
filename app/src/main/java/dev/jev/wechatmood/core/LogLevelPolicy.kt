package dev.jev.wechatmood.core

object LogLevelPolicy {
    enum class Level(val label: String) {
        DEBUG("详细（debug）"), INFO("标准（info）"), OFF("关闭（off）");

        companion object {
            fun parse(value: String?) = entries.firstOrNull { it.name.equals(value, ignoreCase = true) } ?: INFO
        }
    }

    enum class Kind { DEBUG, INFO, WARN, ERROR }

    private val lifecyclePrefixes = setOf(
        "PROCESS_START", "ENVIRONMENT", "BRIDGE_RECOVERED", "SYNC_RECEIVED", "SWITCH_SAVED",
    )

    fun isLifecycleMessage(message: String) = lifecyclePrefixes.any(message::startsWith)

    fun shouldWrite(level: Level, kind: Kind, lifecycleEvent: Boolean = false): Boolean = when (kind) {
        Kind.DEBUG -> level == Level.DEBUG
        Kind.INFO -> level != Level.OFF || lifecycleEvent
        Kind.WARN, Kind.ERROR -> true
    }
}
