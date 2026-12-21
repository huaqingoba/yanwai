package dev.jev.wechatmood.hook

internal object MomentsContactLabelSql {
    const val TARGET_QUERY =
        "SELECT rowid, * FROM SnsInfo WHERE (SnsInfo.sourceType & 2) <> 0 ORDER BY SnsInfo.createTime DESC LIMIT 10 OFFSET 0"

    fun rewrite(query: String, selectedLabels: Set<String>, wxids: Set<String>): String {
        if (query != TARGET_QUERY || selectedLabels.none(String::isNotBlank)) return query

        val users = wxids.map(String::trim).filter(String::isNotBlank).distinct().sorted()
        val userPredicate = if (users.isEmpty()) "0" else {
            "SnsInfo.userName IN (${users.joinToString(",") { "'${it.replace("'", "''")}'" }})"
        }
        return query
            .replace(
                "WHERE (SnsInfo.sourceType & 2) <> 0",
                "WHERE ((SnsInfo.sourceType & 2) <> 0) AND ($userPredicate)",
            )
            .replace("LIMIT 10 OFFSET 0", "LIMIT 1000")
    }
}
