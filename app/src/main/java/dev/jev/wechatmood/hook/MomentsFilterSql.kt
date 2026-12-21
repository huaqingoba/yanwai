package dev.jev.wechatmood.hook

internal object MomentsFilterSql {
    private const val MAX_INLINE_IDS = 800
    private const val EXPANDED_LIMIT = 1_000
    private val tablePattern = Regex("\\bSnsInfo\\b", RegexOption.IGNORE_CASE)
    private val normalPostGatePattern = Regex(
        "(?<![\\w.])(?:\\(\\s*(?:SnsInfo\\.)?sourceType\\s*&\\s*2\\s*\\)|(?:SnsInfo\\.)?sourceType\\s*&\\s*2)" +
            "\\s*(?:<>|!=)\\s*0(?![\\w.])",
        RegexOption.IGNORE_CASE,
    )

    internal data class RewriteResult(
        val sql: String,
        val args: Array<String>,
        val matched: Boolean,
        val conditions: List<String>,
        val indexFallback: Boolean,
    )

    fun rewrite(
        sql: String,
        criteria: MomentsFilterCriteria,
        contactLabels: MomentsContactLabelSnapshot = MomentsContactLabelSnapshot.EMPTY,
        index: MomentsDbIndex? = null,
        contactLabelsReady: Boolean = contactLabels.loaded,
        args: Array<String> = emptyArray(),
        contactWxids: Set<String> = emptySet(),
    ): RewriteResult {
        if (!isSnsInfoSelect(sql)) return RewriteResult(sql, args, false, emptyList(), false)
        val filter = criteria.normalized()
        if (!filter.isActive) return RewriteResult(sql, args, false, emptyList(), false)
        val baseSql = if (filter.interceptedOnly) removeNormalPostGate(sql) else sql

        val predicates = ArrayList<String>()
        val conditionNames = ArrayList<String>()
        var indexFallback = false
        if (filter.authors.isNotEmpty()) {
            predicates += textSetPredicate("SnsInfo.userName", filter.authors)
            conditionNames += "authors"
        }
        if (filter.labels.isNotEmpty()) {
            if (contactLabelsReady) {
                val wxids = MomentsContactLabelResolver.wxidsForLabels(contactLabels, filter.labels)
                predicates += textSetPredicate("SnsInfo.userName", wxids)
                conditionNames += "labels"
            } else {
                indexFallback = true
            }
        }
        filter.dateFrom?.let {
            predicates += "SnsInfo.createTime >= ${it / 1_000L}"
            conditionNames += "dateFrom"
        }
        filter.dateTo?.let {
            predicates += "SnsInfo.createTime <= ${it / 1_000L}"
            conditionNames += "dateTo"
        }

        if (filter.query.isNotBlank()) {
            predicates += keywordPredicate(filter.query, contactWxids)
            conditionNames += "query"
        }

        val needsIndexedPostConstraints = filter.interceptedOnly || filter.types.isNotEmpty() || filter.tags.isNotEmpty()
        if (needsIndexedPostConstraints) {
            if (index == null) {
                indexFallback = true
                appendUnindexedPostPredicates(filter, predicates, conditionNames)
            } else if (index.truncated) {
                indexFallback = true
                appendUnindexedPostPredicates(filter, predicates, conditionNames)
            } else {
                val allIds = index.posts.asSequence().map(MomentsDbPost::snsId)
                    .filter(String::isNotBlank).toCollection(LinkedHashSet())
                // Keywords have their own full-database predicate below. Keep index IDs limited
                // to other constraints so a complete index can still intersect those filters.
                val indexedCriteria = if (filter.query.isBlank()) filter else filter.copy(query = "")
                val matchingIds = index.matchingSnsIds(indexedCriteria)
                val idPredicate = when {
                    matchingIds.isEmpty() -> "0"
                    allIds.isEmpty() -> "0"
                    matchingIds.size == allIds.size -> null
                    matchingIds.size <= MAX_INLINE_IDS -> textSetPredicate("SnsInfo.snsId", matchingIds)
                    (allIds - matchingIds).size <= MAX_INLINE_IDS -> {
                        val excluded = allIds - matchingIds
                        if (excluded.isEmpty()) null else "SnsInfo.snsId NOT IN (${quotedValues(excluded)})"
                    }
                    else -> {
                        indexFallback = true
                        null
                    }
                }
                if (idPredicate != null) {
                    predicates += idPredicate
                    conditionNames += "postIds"
                }
            }
            if (index != null && !index.truncated) {
                if (filter.interceptedOnly && "intercepted" !in conditionNames) conditionNames += "intercepted"
                if (filter.types.isNotEmpty() && "types" !in conditionNames) conditionNames += "types"
                if (filter.tags.isNotEmpty() && "tags" !in conditionNames) conditionNames += "tags"
            }
        }
        if (predicates.isEmpty()) {
            val expanded = expandLimit(baseSql, args)
            val changed = expanded.first != sql || !expanded.second.contentEquals(args)
            return RewriteResult(expanded.first, expanded.second, changed, conditionNames, indexFallback)
        }

        val filteredSql = appendConditions(baseSql, predicates.joinToString(" AND ")) ?:
            return RewriteResult(sql, args, false, conditionNames, indexFallback)
        val expanded = expandLimit(filteredSql, args)
        val changed = expanded.first != sql || !expanded.second.contentEquals(args)
        return RewriteResult(expanded.first, expanded.second, changed, conditionNames, indexFallback)
    }

    private fun appendUnindexedPostPredicates(
        filter: MomentsFilterCriteria,
        predicates: MutableList<String>,
        conditionNames: MutableList<String>,
    ) {
        if (filter.tags.isNotEmpty()) {
            val anyTag = filter.tags.joinToString(" OR ") { tag ->
                "instr(lower(CAST(SnsInfo.content AS TEXT)), lower(${sqlLiteral(tag)})) > 0"
            }
            predicates += "($anyTag)"
            conditionNames += "tags"
        }
        if (filter.interceptedOnly) {
            predicates += "(SnsInfo.sourceType = 0 OR " +
                "instr(CAST(SnsInfo.content AS TEXT), ${sqlLiteral(MomentsContentDecoder.INTERCEPTED_MARKER)}) > 0)"
            conditionNames += "intercepted"
        }
        if (filter.types.isNotEmpty()) conditionNames += "typesAdapter"
    }

    private fun keywordPredicate(query: String, contactWxids: Set<String>): String {
        val predicates = arrayListOf(
            "instr(lower(CAST(SnsInfo.content AS TEXT)), lower(${sqlLiteral(query)})) > 0",
            "instr(lower(SnsInfo.userName), lower(${sqlLiteral(query)})) > 0",
            "instr(CAST(SnsInfo.snsId AS TEXT), ${sqlLiteral(query)}) > 0",
        )
        if (contactWxids.isNotEmpty()) predicates += textSetPredicate("SnsInfo.userName", contactWxids)
        return predicates.joinToString(" OR ", prefix = "(", postfix = ")")
    }

    fun isSnsInfoSelect(sql: String): Boolean =
        sql.trimStart().startsWith("select", ignoreCase = true) && tablePattern.containsMatchIn(sql)

    private fun textSetPredicate(column: String, values: Collection<String>): String =
        if (values.isEmpty()) "0" else "$column IN (${quotedValues(values)})"

    private fun removeNormalPostGate(sql: String): String {
        val output = StringBuilder(sql.length)
        var index = 0
        while (index < sql.length) {
            when {
                sql.startsWith("--", index) -> {
                    val end = sql.indexOf('\n', index + 2).let { if (it < 0) sql.length else it + 1 }
                    output.append(sql, index, end)
                    index = end
                }
                sql.startsWith("/*", index) -> {
                    val end = sql.indexOf("*/", index + 2).let { if (it < 0) sql.length else it + 2 }
                    output.append(sql, index, end)
                    index = end
                }
                sql[index] == '\'' || sql[index] == '"' || sql[index] == '`' -> {
                    val end = quotedEnd(sql, index, sql[index])
                    output.append(sql, index, end)
                    index = end
                }
                sql[index] == '[' -> {
                    val closing = sql.indexOf(']', index + 1)
                    val end = if (closing < 0) sql.length else closing + 1
                    output.append(sql, index, end)
                    index = end
                }
                else -> {
                    val match = normalPostGatePattern.matchAt(sql, index)
                    if (match == null) {
                        output.append(sql[index])
                        index++
                    } else {
                        output.append("(1=1)")
                        index = match.range.last + 1
                    }
                }
            }
        }
        return output.toString()
    }

    private fun quotedEnd(sql: String, start: Int, quote: Char): Int {
        var index = start + 1
        while (index < sql.length) {
            if (sql[index] == quote) {
                if (index + 1 < sql.length && sql[index + 1] == quote) {
                    index += 2
                    continue
                }
                return index + 1
            }
            if (sql[index] == '\\' && quote == '\'' && index + 1 < sql.length) index++
            index++
        }
        return sql.length
    }

    private fun quotedValues(values: Collection<String>): String = values.distinct()
        .joinToString(",", transform = ::sqlLiteral)

    private fun sqlLiteral(value: String): String = "'${value.replace("'", "''")}'"

    private fun appendConditions(sql: String, predicate: String): String? {
        val semicolonIndex = sql.lastIndexOf(';').takeIf { index -> sql.substring(index + 1).isBlank() }
        val statement = if (semicolonIndex == null) sql else sql.substring(0, semicolonIndex)
        val semicolon = if (semicolonIndex == null) "" else ";"
        val whereIndex = findTopLevelKeyword(statement, "where")
        val suffixIndex = if (whereIndex >= 0) {
            findFirstTopLevelClause(statement, whereIndex + "where".length)
        } else {
            findFirstTopLevelClause(statement, 0)
        }
        val splitIndex = suffixIndex ?: statement.length
        val prefix = statement.substring(0, if (whereIndex >= 0) whereIndex else splitIndex).trimEnd()
        val suffix = statement.substring(splitIndex).trimStart()
        val rewritten = if (whereIndex >= 0) {
            val whereBody = statement.substring(whereIndex + "where".length, splitIndex).trim()
            if (whereBody.isBlank()) "$prefix WHERE ($predicate)" else "$prefix WHERE ($whereBody) AND ($predicate)"
        } else {
            "$prefix WHERE ($predicate)"
        }
        return (rewritten + if (suffix.isBlank()) "" else " $suffix") + semicolon
    }

    private fun findFirstTopLevelClause(sql: String, start: Int): Int? = listOf(
        "group by", "having", "order by", "limit", "offset", "union", "intersect", "except",
    ).mapNotNull { keyword -> findTopLevelKeyword(sql, keyword, start).takeIf { it >= 0 } }.minOrNull()

    private fun findTopLevelKeyword(sql: String, keyword: String, start: Int = 0): Int {
        var depth = 0
        var quote: Char? = null
        var index = start.coerceAtLeast(0)
        while (index < sql.length) {
            val char = sql[index]
            if (quote != null) {
                if (char == quote) {
                    if (index + 1 < sql.length && sql[index + 1] == quote) index++ else quote = null
                } else if (char == '\\' && quote == '\'' && index + 1 < sql.length) {
                    index++
                }
                index++
                continue
            }
            if (char == '\'' || char == '"' || char == '`') {
                quote = char
                index++
                continue
            }
            if (char == '[') {
                val closing = sql.indexOf(']', index + 1)
                index = if (closing >= 0) closing + 1 else sql.length
                continue
            }
            if (char == '-' && index + 1 < sql.length && sql[index + 1] == '-') {
                val lineEnd = sql.indexOf('\n', index + 2)
                index = if (lineEnd >= 0) lineEnd + 1 else sql.length
                continue
            }
            if (char == '/' && index + 1 < sql.length && sql[index + 1] == '*') {
                val commentEnd = sql.indexOf("*/", index + 2)
                index = if (commentEnd >= 0) commentEnd + 2 else sql.length
                continue
            }
            if (char == '(') depth++
            if (char == ')') depth = (depth - 1).coerceAtLeast(0)
            if (depth == 0 && keywordAt(sql, index, keyword)) return index
            index++
        }
        return -1
    }

    private fun keywordAt(sql: String, start: Int, keyword: String): Boolean {
        if (start > 0 && isIdentifier(sql[start - 1])) return false
        var sourceIndex = start
        var keywordIndex = 0
        while (keywordIndex < keyword.length) {
            if (keyword[keywordIndex].isWhitespace()) {
                if (sourceIndex >= sql.length || !sql[sourceIndex].isWhitespace()) return false
                while (sourceIndex < sql.length && sql[sourceIndex].isWhitespace()) sourceIndex++
                while (keywordIndex < keyword.length && keyword[keywordIndex].isWhitespace()) keywordIndex++
                continue
            }
            if (sourceIndex >= sql.length || !sql[sourceIndex].equals(keyword[keywordIndex], ignoreCase = true)) return false
            sourceIndex++
            keywordIndex++
        }
        return sourceIndex >= sql.length || !isIdentifier(sql[sourceIndex])
    }

    private fun isIdentifier(char: Char): Boolean = char.isLetterOrDigit() || char == '_'

    private fun expandLimit(sql: String, args: Array<String>): Pair<String, Array<String>> {
        val limitIndex = findTopLevelKeyword(sql, "limit")
        if (limitIndex < 0) return sql to args
        val expressionStart = limitIndex + "limit".length
        val expression = sql.substring(expressionStart)
        val limitClause = Regex(
            "^\\s*(\\?|\\d+)(?:\\s*,\\s*(\\?|\\d+)|\\s+offset\\s+(\\?|\\d+))?" +
                "(?=\\s*(?:;|--|/\\*|$))",
            RegexOption.IGNORE_CASE,
        ).find(expression) ?: return sql to args
        val limitGroup = if (limitClause.groups[2] != null) 2 else 1
        val limitToken = limitClause.groups[limitGroup] ?: return sql to args
        val token = limitToken.value
        if (token.all(Char::isDigit)) {
            val oldLimit = token.toLongOrNull() ?: return sql to args
            if (oldLimit >= EXPANDED_LIMIT) return sql to args
            val start = expressionStart + limitToken.range.first
            val end = expressionStart + limitToken.range.last + 1
            return sql.substring(0, start) + EXPANDED_LIMIT + sql.substring(end) to args
        }
        if (token != "?") return sql to args
        val questionIndex = expressionStart + limitToken.range.last
        val argIndex = countBindArguments(sql, questionIndex) - 1
        if (argIndex !in args.indices) return sql to args
        val updatedArgs = args.copyOf()
        val oldLimit = updatedArgs[argIndex].toLongOrNull() ?: 0L
        updatedArgs[argIndex] = maxOf(oldLimit, EXPANDED_LIMIT.toLong()).toString()
        return sql to updatedArgs
    }

    private fun countBindArguments(sql: String, through: Int): Int {
        var count = 0
        var quote: Char? = null
        var index = 0
        while (index <= through && index < sql.length) {
            val char = sql[index]
            if (quote != null) {
                if (char == quote) {
                    if (index + 1 < sql.length && sql[index + 1] == quote) index++ else quote = null
                } else if (char == '\\' && quote == '\'' && index + 1 < sql.length) {
                    index++
                }
            } else if (char == '\'' || char == '"' || char == '`') {
                quote = char
            } else if (char == '[') {
                val closing = sql.indexOf(']', index + 1)
                index = if (closing >= 0) closing else through
            } else if (char == '-' && index + 1 < sql.length && sql[index + 1] == '-') {
                val lineEnd = sql.indexOf('\n', index + 2)
                index = if (lineEnd >= 0) lineEnd else through
            } else if (char == '/' && index + 1 < sql.length && sql[index + 1] == '*') {
                val commentEnd = sql.indexOf("*/", index + 2)
                index = if (commentEnd >= 0) commentEnd + 1 else through
            } else if (char == '?') {
                count++
            }
            index++
        }
        return count
    }
}
