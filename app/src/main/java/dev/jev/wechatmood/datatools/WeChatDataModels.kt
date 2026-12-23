package dev.jev.wechatmood.datatools

import java.time.LocalDate
import java.time.ZoneId

enum class ContactCategory(val label: String) {
    ALL("全部个人联系人"), MUTUAL("双向好友候选"), FOLLOWING("我关注 / 本地好友"),
    FOLLOWERS("关注我但我未关注"), BLACKLIST("黑名单"), ABNORMAL("已删除 / 异常候选"),
    NO_REMARK("无备注名的好友"), DUPLICATE_REMARK("重复备注名的好友"),
}

/** Remote relationship state is not available from a local address book. Null means unknown. */
data class ContactRecord(
    val username: String,
    val alias: String? = null,
    val nickname: String? = null,
    val remark: String? = null,
    val isFriend: Boolean? = null,
    val isFollowing: Boolean? = null,
    val followsMe: Boolean? = null,
    val isMutual: Boolean? = null,
    val isBlacklisted: Boolean? = null,
    val isAbnormal: Boolean? = null,
    val type: Long? = null,
    val verifyFlag: Long? = null,
    val source: String = "rcontact（本机）",
) {
    val hasRemark: Boolean get() = !remark.isNullOrBlank()
    val displayName: String get() = remark?.takeIf(String::isNotBlank)
        ?: nickname?.takeIf(String::isNotBlank) ?: alias?.takeIf(String::isNotBlank) ?: username
}

data class GroupRecord(
    val chatroomId: String,
    val displayName: String,
    val memberCount: Int? = null,
    val owner: String? = null,
    val source: String = "chatroom / rcontact（本机）",
)

data class GroupMember(
    val username: String,
    val displayName: String? = null,
    val isOwner: Boolean? = null,
    val source: String = "chatroom.memberlist",
)

data class GroupActivity(
    val chatroomId: String,
    val displayName: String,
    val messageCount: Long,
    val activeSenders: Long,
    val unknownSenderMessages: Long,
    val firstTimeSec: Long?,
    val lastTimeSec: Long?,
)

enum class MessageKind(val label: String) {
    ALL("全部"), TEXT("文本"), IMAGE("图片"), VOICE("语音"), FILE("文件"), QUOTE("引用"),
    VIDEO("视频"), EMOJI("表情"), SYSTEM("系统"), LINK("链接"), MINI_APP("小程序"),
    CARD("其他卡片"), LOCATION("位置"), CONTACT("名片"), CALL("音视频通话"), OTHER("其他"),
}

data class MessageHit(
    val msgId: Long,
    val talker: String,
    val isSend: Int?,
    val type: Int,
    val kind: MessageKind,
    val createTimeSec: Long,
    val text: String,
    val sender: String? = null,
    val quotedText: String? = null,
    val quotedSender: String? = null,
    val voiceTranscript: String? = null,
    val mediaPath: String? = null,
    val serverId: Long? = null,
    val rawContent: String? = null,
) {
    val typeLabel: String get() = kind.label
}

/** Keeps new arrivals outside a paginated query/export, including backdated messages. */
data class DataSnapshot(val accountScope: String, val throughMsgId: Long, val timeDivisor: Long = 1)

data class QueryPage<T>(
    val total: Long = 0,
    val items: List<T> = emptyList(),
    val hasMore: Boolean = false,
    val nextCursor: Int? = null,
    val offset: Int = 0,
    val error: String? = null,
    val warnings: List<String> = emptyList(),
    val snapshot: DataSnapshot? = null,
) {
    val available: Boolean get() = error == null
}

enum class MessageOrder { NEWEST_FIRST, OLDEST_FIRST }

/** Public time bounds are seconds, inclusive start and exclusive end. Empty talker searches all. */
data class DataQuery(
    val talker: String = "",
    val keyword: String = "",
    val kind: MessageKind = MessageKind.ALL,
    val startTimeSec: Long? = null,
    val endTimeSec: Long? = null,
    val order: MessageOrder = MessageOrder.NEWEST_FIRST,
    val limit: Int = 50,
    val offset: Int = 0,
    val snapshot: DataSnapshot? = null,
)

data class DataDates(val startSec: Long?, val endSec: Long?) {
    companion object {
        fun inclusive(first: LocalDate?, last: LocalDate?, zone: ZoneId = ZoneId.systemDefault()): DataDates {
            require(first == null || last == null || !last.isBefore(first)) { "结束日期不能早于起始日期" }
            return DataDates(first?.atStartOfDay(zone)?.toEpochSecond(), last?.plusDays(1)?.atStartOfDay(zone)?.toEpochSecond())
        }
    }
}

enum class ExportFormat(val extension: String, val mime: String, val label: String) {
    CSV("csv", "text/csv", "CSV"), MARKDOWN("md", "text/markdown", "Markdown"), TXT("txt", "text/plain", "TXT"),
}

data class ExportResult(
    val path: String? = null,
    val format: ExportFormat,
    val bytes: Long = 0,
    val rows: Long = 0,
    val error: String? = null,
    val usedFallback: Boolean = false,
)
