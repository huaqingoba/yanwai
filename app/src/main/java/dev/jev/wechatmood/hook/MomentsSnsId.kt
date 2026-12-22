package dev.jev.wechatmood.hook

/** SnsInfo.getSnsId() adds this table prefix; the database stores the signed decimal ID. */
internal object MomentsSnsId {
    fun canonical(raw: String): String = raw.trim().removePrefix("sns_table_").trim()
}
