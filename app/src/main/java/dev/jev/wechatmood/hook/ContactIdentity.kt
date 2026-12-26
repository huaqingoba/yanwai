package dev.jev.wechatmood.hook

/** Display/export identity only; analysis roles and prompt inputs keep their original labels. */
internal data class ContactIdentity(val nickname: String = "", val remark: String = "", val alias: String = "") {
    val speakerName: String get() = nickname.ifBlank { remark }
    val groupDisplayName: String get() = remark.ifBlank { nickname }

    /** Earlier observed/account-preferred nonblank columns win; later handles only fill gaps. */
    fun fillMissing(other: ContactIdentity): ContactIdentity = ContactIdentity(
        nickname.ifBlank { other.nickname }, remark.ifBlank { other.remark }, alias.ifBlank { other.alias })

    companion object {
        fun fromColumns(nickname: String?, remark: String?, alias: String?): ContactIdentity? =
            ContactIdentity(nickname.orEmpty().trim(), remark.orEmpty().trim(), alias.orEmpty().trim())
                .takeIf { it.nickname.isNotEmpty() || it.remark.isNotEmpty() || it.alias.isNotEmpty() }
    }
}
