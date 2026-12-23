package dev.jev.wechatmood.datatools

private val builtInContacts = listOf("weixin", "filehelper", "fmessage", "medianote", "floatbottle", "newsapp", "helper_entry",
    "notification_messages", "brandsessionholder", "masssendapp", "qqmail", "tmessage", "qmessage", "weibo")

/** type bit 1 is used only as a local address-book flag; no remote relationship is invented. */
internal fun WeChatDataReader.contacts(category: ContactCategory, search: String, offset: Int, requestedLimit: Int): QueryPage<ContactRecord> {
    val limit = pageSize(requestedLimit, offset)
    keyword(search)
    val table = schema("rcontact", true)
    val username = identifier(table.need("username"))
    val type = table.find("type")?.let(::identifier)
    val remark = table.find("conRemark", "remark")?.let(::identifier)
    val verify = table.find("verifyFlag")?.let(::identifier)
    warnings += WeChatDataReader.RELATION_NOTE
    if (type == null) warnings += "rcontact 缺少 type 列，关系状态未知。"
    if (verify == null) warnings += "rcontact 缺少 verifyFlag 列，仅按用户名排除公众号，可能含其他非个人账号。"
    if (category == ContactCategory.FOLLOWERS) return QueryPage(warnings = listOf(
        "微信本地 rcontact 无法可靠判断「关注我但我未关注」；本轮返回空结果，不推断远端关系。"))
    if (category != ContactCategory.ALL && type == null) return QueryPage(warnings = listOf(
        "rcontact 缺少 type 列，无法判断「${category.label}」；本轮返回空结果，可查询全部个人联系人。"))
    if (category in setOf(ContactCategory.NO_REMARK, ContactCategory.DUPLICATE_REMARK) && remark == null)
        return QueryPage(warnings = listOf("rcontact 缺少备注列，无法判断「${category.label}」；本轮返回空结果。"))

    val args = mutableListOf<String>()
    val base = mutableListOf("$username IS NOT NULL", "$username != ?", "substr($username, -9) != ?",
        "substr($username, 1, 3) != ?", "$username NOT IN (${builtInContacts.joinToString(",") { "?" }})")
    args += listOf("", "@chatroom", "gh_") + builtInContacts
    // WCDB rawQuery binds strings. Comparing the affinity-free COALESCE expression with "0"
    // would compare INTEGER to TEXT in SQLite and silently discard every contact.
    if (verify != null) base += "COALESCE($verify, 0) = 0"
    val personal = base.joinToString(" AND ")
    val personalArgs = args.toList()
    fun friend(): String = "(COALESCE($type, 0) & 1) != 0 AND (COALESCE($type, 0) & 8) = 0"
    val cleanedRemark = remark?.let { "trim(COALESCE($it, ''), char(9) || char(10) || char(13) || ' ' || char(12288))" }
    when (category) {
        ContactCategory.MUTUAL -> base += "(COALESCE($type, 0) & 3) = 3 AND (COALESCE($type, 0) & 8) = 0"
        ContactCategory.FOLLOWING -> base += friend()
        ContactCategory.BLACKLIST -> base += "(COALESCE($type, 0) & 8) != 0"
        ContactCategory.ABNORMAL -> {
            val deleted = table.find("deleteFlag", "delFlag")?.let(::identifier)
            base += if (deleted == null) "COALESCE($type, 0) = 0" else "(COALESCE($type, 0) = 0 OR COALESCE($deleted, 0) != 0)"
            warnings += "异常候选仅指本地 type=0 或明确的删除标记，不能据此认定对方删除了你。"
        }
        ContactCategory.NO_REMARK -> base += "(${friend()}) AND $cleanedRemark = ''"
        ContactCategory.DUPLICATE_REMARK -> {
            base += "(${friend()}) AND $cleanedRemark != '' AND $cleanedRemark IN (" +
                "SELECT $cleanedRemark FROM rcontact WHERE $personal AND (${friend()}) AND $cleanedRemark != '' " +
                "GROUP BY $cleanedRemark HAVING COUNT(*) > 1)"
            args += personalArgs
        }
        else -> Unit
    }
    if (search.isNotEmpty()) {
        val columns = listOfNotNull(table.find("username"), table.find("alias"), table.find("nickname"),
            table.find("conRemark", "remark")).distinct()
        base += "(" + columns.joinToString(" OR ") { "COALESCE(${identifier(it)}, '') LIKE ? ESCAPE '\\'" } + ")"
        args += List(columns.size) { "%${escapeDataLike(search)}%" }
    }
    val from = "FROM rcontact WHERE " + base.joinToString(" AND ")
    val total = count(from, args)
    val fields = listOf(table.field("username"), table.field("alias"), table.field("nickname"),
        (remark ?: "NULL") + " AS conRemark", table.field("type"), table.field("verifyFlag"),
        (table.find("deleteFlag", "delFlag")?.let(::identifier) ?: "NULL") + " AS deletedFlag").joinToString(", ")
    val name = "COALESCE(NULLIF(${remark ?: "NULL"}, ''), NULLIF(${table.find("nickname")?.let(::identifier) ?: "NULL"}, ''), $username)"
    val records = mutableListOf<ContactRecord>()
    read("SELECT $fields $from ORDER BY $name COLLATE NOCASE, $username COLLATE BINARY LIMIT ? OFFSET ?",
        args + listOf(limit.toString(), offset.toString())) { row ->
        val bits = row.number("type")
        val blocked = bits?.let { it and 8L != 0L }
        val friend = bits?.let { it and 1L != 0L && blocked != true }
        records += ContactRecord(row.text("username").orEmpty(), row.nonblank("alias"), row.nonblank("nickname"),
            row.nonblank("conRemark"), isFriend = friend, isFollowing = null, followsMe = null,
            isMutual = null, isBlacklisted = blocked,
            isAbnormal = bits?.let { it == 0L || (row.number("deletedFlag") ?: 0L) != 0L },
            type = bits, verifyFlag = row.number("verifyFlag"))
    }
    return page(total, records, offset, limit)
}

internal fun WeChatDataReader.contactLabels(usernames: Collection<String>): Map<String, String> {
    val table = schema("rcontact")
    val username = table.find("username") ?: return emptyMap()
    val result = linkedMapOf<String, String>()
    usernames.distinct().chunked(WeChatDataReader.MAX_PAGE).forEach { chunk ->
        if (chunk.isEmpty()) return@forEach
        val names = listOfNotNull(table.find("conRemark", "remark"), table.find("nickname"))
            .map { "NULLIF(${identifier(it)}, '')" } + identifier(username)
        val label = if (names.size == 1) names.single() else "COALESCE(${names.joinToString(", ")})"
        read("SELECT ${identifier(username)} AS username, $label AS label FROM rcontact WHERE ${identifier(username)} " +
            "IN (${chunk.joinToString(",") { "?" }})", chunk) {
            val id = it.nonblank("username")
            if (id != null) it.nonblank("label")?.let { name -> result[id] = name }
        }
    }
    return result
}
