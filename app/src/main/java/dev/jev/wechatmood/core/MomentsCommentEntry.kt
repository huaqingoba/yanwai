package dev.jev.wechatmood.core

enum class MomentsCommentKind { TEXT, IMAGE }

data class MomentsCommentEntry(
    val id: String,
    val kind: MomentsCommentKind,
    val text: String,
    val sourceLabel: String = "",
    val commentIndex: Int? = null,
    val imageIndex: Int? = null,
)
