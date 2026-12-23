package dev.jev.wechatmood.datatools

internal fun parseGroupUsernames(raw: String?): List<String> = raw?.split(';', '\u0007')
    ?.map(String::trim)?.filter { it.isNotEmpty() }?.distinct().orEmpty()

/** Display-name delimiters are only used when positions match exactly; otherwise names stay unknown. */
internal fun alignedGroupNames(raw: String?, count: Int): List<String>? {
    if (raw.isNullOrEmpty()) return null
    val delimiter = when {
        '\u0007' in raw -> '\u0007'
        ';' in raw -> ';'
        '、' in raw -> '、'
        count == 1 -> return listOf(raw)
        else -> return null
    }
    return raw.split(delimiter).let { entries ->
        val names = if (entries.size == count + 1 && entries.last().isEmpty()) entries.dropLast(1) else entries
        names.takeIf { it.size == count }
    }
}

private data class GroupJoin(val from: String, val args: List<String>, val label: String,
    val members: String, val count: String, val owner: String)

private fun WeChatDataReader.groupJoin(): GroupJoin {
    val rooms = schema("chatroom")
    val contacts = schema("rcontact")
    val roomId = rooms.find("chatroomname", "chatroomId", "username")
    val contactId = contacts.find("username")
    val queries = mutableListOf<String>()
    val args = mutableListOf<String>()
    if (roomId != null) {
        queries += "SELECT ${identifier(roomId)} AS roomId FROM chatroom WHERE substr(${identifier(roomId)}, -9) = ?"
        args += "@chatroom"
    }
    if (contactId != null) {
        queries += "SELECT ${identifier(contactId)} AS roomId FROM rcontact WHERE substr(${identifier(contactId)}, -9) = ?"
        args += "@chatroom"
    }
    if (queries.isEmpty()) throw DataSourceUnavailable("chatroom / rcontact 中没有可识别的群 ID 列，暂不能列出群聊")
    var from = "FROM (${queries.joinToString(" UNION ")}) rooms"
    if (roomId != null) from += " LEFT JOIN chatroom cr ON cr.${identifier(roomId)} = rooms.roomId"
    if (contactId != null) from += " LEFT JOIN rcontact rc ON rc.${identifier(contactId)} = rooms.roomId"
    val labelColumns = if (contactId == null) emptyList() else listOfNotNull(contacts.find("conRemark", "remark"), contacts.find("nickname"))
        .map { "NULLIF(rc.${identifier(it)}, '')" }
    val roomLabel = if (roomId == null) null else rooms.find("subject", "roomname")?.let { "NULLIF(cr.${identifier(it)}, '')" }
    fun roomField(vararg candidates: String): String = if (roomId == null) "NULL" else
        rooms.find(*candidates)?.let { "cr.${identifier(it)}" } ?: "NULL"
    val labels = labelColumns + listOfNotNull(roomLabel) + "rooms.roomId"
    return GroupJoin(from, args, if (labels.size == 1) labels.single() else "COALESCE(${labels.joinToString(", ")})",
        roomField("memberlist", "memberList"), roomField("memberCount", "roomMemberCount"), roomField("roomowner", "owner"))
}

internal fun WeChatDataReader.groups(search: String, offset: Int, requestedLimit: Int): QueryPage<GroupRecord> {
    val limit = pageSize(requestedLimit, offset)
    keyword(search)
    val join = groupJoin()
    val args = join.args.toMutableList()
    val from = join.from + if (search.isEmpty()) "" else {
        args += List(2) { "%${escapeDataLike(search)}%" }
        " WHERE (rooms.roomId LIKE ? ESCAPE '\\' OR ${join.label} LIKE ? ESCAPE '\\')"
    }
    val total = count(from, args)
    val records = mutableListOf<GroupRecord>()
    read("SELECT rooms.roomId, ${join.label} AS label, ${join.members} AS memberlist, ${join.count} AS memberCount, " +
        "${join.owner} AS owner $from ORDER BY label COLLATE NOCASE, rooms.roomId COLLATE BINARY LIMIT ? OFFSET ?",
        args + listOf(limit.toString(), offset.toString())) { row ->
        val members = row.text("memberlist")
        records += GroupRecord(row.text("roomId").orEmpty(), row.text("label").orEmpty(),
            row.number("memberCount")?.takeIf { it in 0..Int.MAX_VALUE }?.toInt()
                ?: members?.let { parseGroupUsernames(it).size }, row.nonblank("owner"))
    }
    warnings += "群字段与成员分隔格式未在 8.0.78 真机核对；未取得的成员数、群主保持未知。"
    return page(total, records, offset, limit)
}

internal fun WeChatDataReader.members(chatroomId: String, offset: Int, requestedLimit: Int): QueryPage<GroupMember> {
    talker(chatroomId, group = true)
    val limit = pageSize(requestedLimit, offset)
    val table = schema("chatroom")
    val roomId = table.find("chatroomname", "chatroomId", "username")
    val memberColumn = table.find("memberlist")
    var raw: String? = null
    var displayNames: String? = null
    var owner: String? = null
    if (roomId != null) {
        val fields = listOf(
            (memberColumn?.let(::identifier) ?: "NULL") + " AS memberlist",
            (table.find("displayname", "displaynames")?.let(::identifier) ?: "NULL") + " AS displayname",
            (table.find("roomowner", "owner")?.let(::identifier) ?: "NULL") + " AS owner")
        read("SELECT ${fields.joinToString(", ")} FROM chatroom WHERE ${identifier(roomId)} = ? LIMIT ?", listOf(chatroomId, "1")) {
            raw = it.text("memberlist"); displayNames = it.text("displayname"); owner = it.nonblank("owner")
        }
    }
    if (raw != null) {
        val ids = parseGroupUsernames(raw)
        require(ids.all { it.length <= 256 && it.none(Char::isWhitespace) && '<' !in it && '>' !in it }) {
            "群成员列表格式暂不支持，未将无法识别的内容当成成员"
        }
        require(ids.none { ',' in it || '|' in it }) {
            "群成员列表分隔格式暂不支持，未将无法识别的内容当成成员"
        }
        val names = alignedGroupNames(displayNames, ids.size)
        if (displayNames != null && names == null) warnings += "群内显示名数量或分隔格式不匹配，已回退联系人名称；无法取得的名称保持未知。"
        val selected = ids.drop(offset).take(limit)
        val contacts = contactLabels(selected)
        val records = selected.mapIndexed { index, id ->
            GroupMember(id, names?.getOrNull(offset + index)?.takeIf(String::isNotBlank) ?: contacts[id],
                owner?.let { id == it })
        }
        warnings += "群成员来自本地缓存，成员列 / 显示名分隔规则未在 8.0.78 真机核对。"
        return page(ids.size.toLong(), records, offset, limit)
    }
    for (candidate in listOf("chatroom_member", "chatroommember")) {
        val split = schema(candidate)
        val room = split.find("chatroomname", "chatroomId", "roomid") ?: continue
        val member = split.find("username", "membername", "memberid") ?: continue
        val label = split.find("displayname", "nickname")
        val from = "FROM ${identifier(candidate)} WHERE ${identifier(room)} = ? AND ${identifier(member)} IS NOT NULL"
        val total = count(from, listOf(chatroomId))
        val records = mutableListOf<GroupMember>()
        read("SELECT ${identifier(member)} AS username, ${label?.let(::identifier) ?: "NULL"} AS label $from " +
            "ORDER BY ${identifier(member)} COLLATE BINARY LIMIT ? OFFSET ?", listOf(chatroomId, limit.toString(), offset.toString())) { row ->
            val id = row.text("username").orEmpty()
            records += GroupMember(id, row.nonblank("label"), owner?.let { it == id }, candidate)
        }
        val labels = contactLabels(records.map { it.username })
        warnings += "群成员使用探测到的 $candidate 分表；未在 8.0.78 真机核对。"
        return page(total, records.map { it.copy(displayName = it.displayName ?: labels[it.username]) }, offset, limit)
    }
    throw DataSourceUnavailable("未取得该群的 memberlist 或可识别成员分表；请在微信中打开该群资料页后重试")
}

internal fun WeChatDataReader.activity(days: Int, nowSec: Long, chatroomId: String?, offset: Int, requestedLimit: Int): QueryPage<GroupActivity> {
    require(days in 1..3650 && nowSec >= 0) { "活跃度时间窗口需为 1–3650 天" }
    if (chatroomId != null) talker(chatroomId, group = true)
    val limit = pageSize(requestedLimit, offset)
    val table = schema("message", true)
    val snapshot = snapshot()
    val talker = "m." + identifier(table.need("talker"))
    val time = "m." + identifier(table.need("createTime"))
    val id = "m." + identifier(table.need("msgId"))
    val content = table.find("content")?.let { "m.${identifier(it)}" } ?: "NULL"
    val sent = table.find("isSend")?.let { "m.${identifier(it)}" } ?: "NULL"
    val type = table.find("type")?.let { "m.${identifier(it)}" } ?: "NULL"
    val separator = "CASE WHEN $type = 34 THEN ':' ELSE char(58) || char(10) END"
    val prefix = "substr($content, 1, instr($content, $separator) - 1)"
    val valid = "length($prefix) BETWEEN 1 AND 128 AND instr($prefix, ' ') = 0 AND instr($prefix, '<') = 0 " +
        "AND instr($prefix, '>') = 0 AND instr($prefix, char(10)) = 0 AND instr($prefix, char(13)) = 0 AND instr($prefix, char(9)) = 0"
    val sender = "CASE WHEN $sent = 1 THEN char(1) WHEN $sent = 0 AND $valid THEN $prefix ELSE NULL END"
    val where = "substr($talker, -9) = ? AND $id <= ? AND $time >= ? AND $time <= ?" +
        if (chatroomId != null) " AND $talker = ?" else ""
    val start = (nowSec - days * 86_400L).coerceAtLeast(0)
    val args = listOf("@chatroom", snapshot.throughMsgId.toString(), storedTime(start, snapshot).toString(),
        // Include every millisecond of the final second when the host stores milliseconds.
        Math.addExact(storedTime(nowSec, snapshot), snapshot.timeDivisor - 1).toString()) + listOfNotNull(chatroomId)
    val from = "FROM message m WHERE $where GROUP BY $talker"
    val total = count("FROM (SELECT $talker $from) activityRooms", args)
    val records = mutableListOf<GroupActivity>()
    read("SELECT $talker AS roomId, COUNT(*) AS messages, COUNT(DISTINCT $sender) AS senders, " +
        "SUM(CASE WHEN ($sender) IS NULL THEN 1 ELSE 0 END) AS unknownSenders, MIN($time) AS firstTime, MAX($time) AS lastTime " +
        "$from ORDER BY messages DESC, roomId COLLATE BINARY LIMIT ? OFFSET ?", args + listOf(limit.toString(), offset.toString())) {
        val room = it.text("roomId").orEmpty()
        records += GroupActivity(room, room, it.number("messages") ?: 0, it.number("senders") ?: 0,
            it.number("unknownSenders") ?: 0, it.number("firstTime")?.div(snapshot.timeDivisor), it.number("lastTime")?.div(snapshot.timeDivisor))
    }
    val labels = contactLabels(records.map { it.chatroomId })
    warnings += "活跃度按本机消息条数排序；去重发送者仅统计我与可识别群成员，无发送者的消息另计，不能推断真实群人数。"
    return page(total, records.map { it.copy(displayName = labels[it.chatroomId] ?: it.chatroomId) }, offset, limit, snapshot)
}
