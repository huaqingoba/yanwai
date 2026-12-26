package dev.jev.wechatmood.hook

/** Display/export identity only; analysis roles and prompt inputs keep their original labels. */
internal data class ContactIdentity(val nickname: String = "", val remark: String = "", val alias: String = "") {
    val speakerName: String get() = nickname.ifBlank { remark }

    companion object {
        fun fromColumns(nickname: String?, remark: String?, alias: String?): ContactIdentity? =
            ContactIdentity(nickname.orEmpty().trim(), remark.orEmpty().trim(), alias.orEmpty().trim())
                .takeIf { it.nickname.isNotEmpty() || it.remark.isNotEmpty() || it.alias.isNotEmpty() }
    }
}
