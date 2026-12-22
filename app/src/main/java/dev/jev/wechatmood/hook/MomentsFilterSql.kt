package dev.jev.wechatmood.hook

internal object MomentsFilterSql {
    internal const val EXPANDED_LIMIT = 1_000
    private const val WXID_LITERAL = "(?:'(wxid_[a-z0-9_-]+)'|\"(wxid_[a-z0-9_-]+)\")"
    private val tablePattern = Regex("\\bSnsInfo\\b", RegexOption.IGNORE_CASE)
    private val singleUserPattern = Regex(
        "(?:SnsInfo\\s*\\.\\s*)?userName\\b\\s*(?:=\\s*$WXID_LITERAL|IN\\s*\\(\\s*$WXID_LITERAL\\s*\\))",
        RegexOption.IGNORE_CASE,
    )
    private val normalPostGatePattern = Regex(
        "(?<![\\w.])(?:\\(\\s*(?:SnsInfo\\s*\\.\\s*)?sourceType\\s*&\\s*2\\s*\\)|(?:SnsInfo\\s*\\.\\s*)?sourceType\\s*&\\s*2)" +
            "\\s*(?:<>|!=)\\s*0(?![\\w.])",
        RegexOption.IGNORE_CASE,
    )
    private val cachedVisibilityGatePattern = Regex(
        "(?<![\\w.])(?:SnsInfo\\s*\\.\\s*)?(?:sourceType|localFlag)\\s+IN\\s*" +
            "\\(\\s*\\d+(?:\\s*,\\s*\\d+)*\\s*\\)",
        RegexOption.IGNORE_CASE,
    )
    private val cachedSnsIdLowerBoundPattern = Regex(
        "(?<![\\w.])(?:SnsInfo\\s*\\.\\s*)?snsId\\s*>=\\s*(?:[+-]?\\d+|\\?)",
        RegexOption.IGNORE_CASE,
    )
    private val restoreCachedSnsIdBypassPattern = Regex(
        "\\(\\s*1\\s*=\\s*1\\s+or\\s+((?:SnsInfo\\s*\\.\\s*)?snsId\\s*>=\\s*(?:[+-]?\\d+|\\?))\\s*\\)",
        RegexOption.IGNORE_CASE,
    )
    private val expandedSourceTypePattern = Regex(
        "(?<![\\w.])((?:SnsInfo\\s*\\.\\s*)?sourceType\\s+in\\s*\\()([^()]*)\\)",
        RegexOption.IGNORE_CASE,
    )
    private val numericSourceTypeListPattern = Regex("\\s*\\d+\\s*(?:,\\s*\\d+\\s*)*")
    private val standaloneTautologyPattern = Regex("\\(\\s*1\\s*=\\s*1\\s*\\)")
    private val nativeSourceTypeList =
        "8,264,10,266,12,268,14,270,24,280,26,282,28,284,30,286," +
            "72,328,74,330,76,332,78,334,88,344,90,346,92,348,94,350," +
            "136,392,138,394,140,396,142,398,152,408,154,410,156,412,158,414," +
            "200,456,202,458,204,460,206,462,216,472,218,474,220,476,222,478"
    private val nativeSourceTypes = nativeSourceTypeList.split(',').map(String::toInt).toSet()
    private val extraSourceTypes = setOf(0, 2)
    private val limitClausePattern = Regex(
        "^\\s*(\\?|\\d+)(?:\\s*,\\s*(\\?|\\d+)|\\s+offset\\s+(\\?|\\d+))?" +
            "(?=\\s*(?:;|--|/\\*|$))",
        RegexOption.IGNORE_CASE,
    )

    internal data class RewriteResult(
        val sql: String,
        val args: Array<String>,
        val matched: Boolean,
        val conditions: List<String>,
        val indexFallback: Boolean,
        val cachedUserName: String? = null,
    )

    private data class CachedAlbumSqlRewrite(val sql: String, val snsIdBypass: Boolean)

    fun rewrite(
        sql: String,
        criteria: MomentsFilterCriteria,
        contactLabels: MomentsContactLabelSnapshot = MomentsContactLabelSnapshot.EMPTY,
        index: MomentsDbIndex? = null,
        contactLabelsReady: Boolean = contactLabels.loaded,
        args: Array<String> = emptyArray(),
        contactWxids: Set<String> = emptySet(),
        showCached: Boolean = false,
        allowIndexScan: Boolean = true,
    ): RewriteResult {
        if (index != null && !index.truncated && needsIndexedPosts(criteria)) {
            val request = MomentsDbIndexSqlRequest(sql, criteria.normalized(), contactLabels, contactLabelsReady,
                args.toList(), contactWxids, showCached)
            index.sqlCache.get(request)?.let { return it }
            if (allowIndexScan) return prepare(request, index)
        }
        // A cold query keeps p77's full-database coarse predicates while its exact SQL is prepared.
        // Never walk posts or concatenate a full-library ID list on WeChat's query thread.
        return buildRewrite(sql, criteria, contactLabels, contactLabelsReady, args, contactWxids, showCached)
    }

    internal fun needsCachedSqlRestore(sql: String): Boolean =
        isSnsInfoSelect(sql) && singleUserName(sql) != null

    internal fun needsIndexedPosts(criteria: MomentsFilterCriteria): Boolean =
        criteria.interceptedOnly || criteria.types.isNotEmpty() || criteria.tags.isNotEmpty()

    /** Worker-thread compiler; the hot path returns the cached result, including its SQL string. */
    internal fun prepare(request: MomentsDbIndexSqlRequest, index: MomentsDbIndex): RewriteResult {
        index.sqlCache.get(request)?.let { return it }
        val predicate = if (!index.truncated && needsIndexedPosts(request.criteria)) {
            val key = MomentsDbPostConstraints.from(request.criteria)
            index.sqlCache.predicate(key) ?: run {
                val matchingIds = index.matchingSnsIds(key.criteria)
                val allIds = index.posts.asSequence().map(MomentsDbPost::snsId)
                    .filter(String::isNotBlank).toCollection(LinkedHashSet())
                val excluded = if (matchingIds.size > allIds.size / 2) allIds - matchingIds else emptySet()
                MomentsDbPostPredicate(when {
                    matchingIds.isEmpty() || allIds.isEmpty() -> "0"
                    matchingIds.size == allIds.size -> null
                    matchingIds.size <= allIds.size / 2 -> textSetPredicate("SnsInfo.snsId", matchingIds)
                    else -> "SnsInfo.snsId NOT IN (${quotedValues(excluded)})"
                }).also { index.sqlCache.putPredicate(key, it) }
            }
        } else null
        return buildRewrite(request.sql, request.criteria, request.contactLabels, request.contactLabelsReady,
            request.args.toTypedArray(), request.contactWxids, request.showCached, predicate)
            .also { index.sqlCache.put(request, it) }
    }

    private fun buildRewrite(
        sql: String,
        criteria: MomentsFilterCriteria,
        contactLabels: MomentsContactLabelSnapshot,
        contactLabelsReady: Boolean,
        args: Array<String>,
        contactWxids: Set<String>,
        showCached: Boolean,
        preparedPostPredicate: MomentsDbPostPredicate? = null,
    ): RewriteResult {
        if (!isSnsInfoSelect(sql)) return RewriteResult(sql, args, false, emptyList(), false)
        val filter = criteria.normalized()
        // Inspect the original WHERE, before authors/keyword predicates are appended.
        val singleUser = singleUserName(sql)
        val cachedUserName = if (showCached) singleUser else null
        val relaxCached = cachedUserName != null
        val restoredSql = if (!showCached && singleUser != null) restoreCachedSql(sql) else sql
        val restoredCached = restoredSql != sql
        if (!filter.isActive && !relaxCached) {
            if (!restoredCached) return RewriteResult(sql, args, false, emptyList(), false)
            return RewriteResult(restoredSql, args, true, listOf("restoreCached"), false)
        }
        val cachedAlbumRewrite = if (relaxCached) relaxCachedAlbumSql(restoredSql) else null
        val baseSql = cachedAlbumRewrite?.sql ?:
            if (filter.interceptedOnly) removeNormalPostGate(restoredSql) else restoredSql

        val predicates = ArrayList<String>()
        val conditionNames = ArrayList<String>()
        if (restoredCached) conditionNames += "restoreCached"
        if (relaxCached) conditionNames += "cached"
        if (cachedAlbumRewrite?.snsIdBypass == true) conditionNames += "snsIdBypass"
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
            if (preparedPostPredicate == null) {
                indexFallback = true
                appendUnindexedPostPredicates(filter, predicates, conditionNames)
            } else {
                val idPredicate = preparedPostPredicate.sql
                if (idPredicate != null) {
                    predicates += idPredicate
                    conditionNames += "postIds"
                }
            }
            if (preparedPostPredicate != null) {
                if (filter.interceptedOnly && "intercepted" !in conditionNames) conditionNames += "intercepted"
                if (filter.types.isNotEmpty() && "types" !in conditionNames) conditionNames += "types"
                if (filter.tags.isNotEmpty() && "tags" !in conditionNames) conditionNames += "tags"
            }
        }
        if (predicates.isEmpty()) {
            val expanded = expandLimit(baseSql, args, cap = relaxCached)
            val changed = expanded.first != sql || !expanded.second.contentEquals(args)
            return RewriteResult(expanded.first, expanded.second, changed, conditionNames, indexFallback, cachedUserName)
        }

        val filteredSql = appendConditions(baseSql, predicates.joinToString(" AND ")) ?:
            return RewriteResult(sql, args, false, conditionNames, indexFallback)
        val expanded = expandLimit(filteredSql, args, cap = relaxCached)
        val changed = expanded.first != sql || !expanded.second.contentEquals(args)
        return RewriteResult(expanded.first, expanded.second, changed, conditionNames, indexFallback, cachedUserName)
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

    private fun singleUserName(sql: String): String? {
        // A constraint in only one arm of a compound SELECT cannot scope the whole query.
        if (findTopLevelKeyword(sql, "union") >= 0 || findTopLevelKeyword(sql, "intersect") >= 0 ||
            findTopLevelKeyword(sql, "except") >= 0) return null
        val where = findTopLevelKeyword(sql, "where")
        if (where < 0) return null
        val start = where + "where".length
        val end = findFirstTopLevelClause(sql, start) ?: sql.length
        return conjunctiveUserName(sql.substring(start, end).trim().removeSuffix(";").trim())
    }

    private fun conjunctiveUserName(expression: String, depth: Int = 0): String? {
        if (depth > 16) return null
        val body = expression.trim()
        singleUserPattern.matchEntire(body)?.let { match ->
            return match.groupValues.drop(1).firstOrNull(String::isNotEmpty)
        }
        if (hasOuterParentheses(body)) return conjunctiveUserName(body.substring(1, body.lastIndex), depth + 1)
        if (findTopLevelKeyword(body, "or") >= 0 || findTopLevelKeyword(body, "select") >= 0) return null
        var separator = findTopLevelKeyword(body, "and")
        if (separator < 0) return null
        var start = 0
        var userName: String? = null
        while (true) {
            val end = if (separator >= 0) separator else body.length
            val user = conjunctiveUserName(body.substring(start, end), depth + 1)
            if (user != null) {
                if (userName != null && userName != user) return null
                userName = user
            }
            if (separator < 0) return userName
            start = separator + "and".length
            separator = findTopLevelKeyword(body, "and", start)
        }
    }

    private fun hasOuterParentheses(sql: String): Boolean {
        if (!sql.startsWith('(') || !sql.endsWith(')')) return false
        var depth = 0
        var index = 0
        while (index < sql.length) {
            val end = nonCodeEnd(sql, index)
            if (end > index) {
                index = end
                continue
            }
            when (sql[index]) {
                '(' -> depth++
                ')' -> if (--depth == 0) return index == sql.lastIndex
            }
            index++
        }
        return false
    }

    private fun removeNormalPostGate(sql: String, removeCachedGates: Boolean = false): String {
        val output = StringBuilder(sql.length)
        var index = 0
        while (index < sql.length) {
            val end = nonCodeEnd(sql, index)
            if (end > index) {
                output.append(sql, index, end)
                index = end
                continue
            }
            val match = normalPostGatePattern.matchAt(sql, index)
                ?: if (removeCachedGates) cachedVisibilityGatePattern.matchAt(sql, index) else null
            if (match == null) {
                output.append(sql[index])
                index++
            } else {
                output.append("(1=1)")
                index = match.range.last + 1
            }
        }
        return output.toString()
    }

    private fun relaxCachedAlbumSql(sql: String): CachedAlbumSqlRewrite {
        val withoutVisibilityGates = removeNormalPostGate(sql, removeCachedGates = true)
        val output = StringBuilder(withoutVisibilityGates.length)
        var index = 0
        var snsIdBypass = false
        while (index < withoutVisibilityGates.length) {
            val end = nonCodeEnd(withoutVisibilityGates, index)
            if (end > index) {
                output.append(withoutVisibilityGates, index, end)
                index = end
                continue
            }
            val match = cachedSnsIdLowerBoundPattern.matchAt(withoutVisibilityGates, index)
            if (match == null || alreadyBypassesSnsIdLowerBound(withoutVisibilityGates, match.range.first)) {
                output.append(withoutVisibilityGates[index])
                index++
            } else {
                var prefixEnd = output.length
                while (prefixEnd > 0 && output[prefixEnd - 1].isWhitespace()) prefixEnd--
                if (prefixEnd > 0 && output[prefixEnd - 1] == '(') {
                    output.setLength(prefixEnd)
                    output.append("1=1 or ")
                    output.append(withoutVisibilityGates, match.range.first, match.range.last + 1)
                } else {
                    output.append("(1=1 or ")
                    output.append(withoutVisibilityGates, match.range.first, match.range.last + 1)
                    output.append(')')
                }
                index = match.range.last + 1
                snsIdBypass = true
            }
        }
        return CachedAlbumSqlRewrite(output.toString(), snsIdBypass)
    }

    private fun restoreCachedSql(sql: String): String {
        val snsIdRestored = rewriteNonCodeFragments(sql, restoreCachedSnsIdBypassPattern) {
            "(${it.groupValues[1]})"
        }
        val sourceTypesRestored = rewriteNonCodeFragments(snsIdRestored, expandedSourceTypePattern) { match ->
            val entries = match.groupValues[2].split(',')
            val sourceTypes = entries.map { it.trim().toIntOrNull() }
            if (!numericSourceTypeListPattern.matches(match.groupValues[2]) || sourceTypes.any { it == null } ||
                !sourceTypes.contains(0) || !sourceTypes.contains(2) ||
                sourceTypes.filterNotNull().toSet() - extraSourceTypes != nativeSourceTypes) {
                match.value
            } else {
                "${match.groupValues[1]}$nativeSourceTypeList)"
            }
        }
        return rewriteNonCodeFragments(sourceTypesRestored, standaloneTautologyPattern) {
            "(sourceType & 2 != 0 )"
        }
    }

    private fun rewriteNonCodeFragments(
        sql: String,
        pattern: Regex,
        replacement: (MatchResult) -> String,
    ): String {
        val output = StringBuilder(sql.length)
        var index = 0
        while (index < sql.length) {
            val end = nonCodeEnd(sql, index)
            if (end > index) {
                output.append(sql, index, end)
                index = end
                continue
            }
            val match = pattern.matchAt(sql, index)
            if (match == null) {
                output.append(sql[index])
                index++
            } else {
                output.append(replacement(match))
                index = match.range.last + 1
            }
        }
        return output.toString()
    }

    private fun alreadyBypassesSnsIdLowerBound(sql: String, start: Int): Boolean {
        val prefix = sql.substring(0, start)
        return Regex("\\(\\s*1\\s*=\\s*1\\s+or\\s*$", RegexOption.IGNORE_CASE).containsMatchIn(prefix)
    }

    private fun nonCodeEnd(sql: String, index: Int): Int = when {
        sql.startsWith("--", index) -> sql.indexOf('\n', index + 2).let { if (it < 0) sql.length else it + 1 }
        sql.startsWith("/*", index) -> sql.indexOf("*/", index + 2).let { if (it < 0) sql.length else it + 2 }
        sql[index] == '\'' || sql[index] == '"' || sql[index] == '`' -> quotedEnd(sql, index, sql[index])
        sql[index] == '[' -> sql.indexOf(']', index + 1).let { if (it < 0) sql.length else it + 1 }
        else -> index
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

    private fun expandLimit(sql: String, args: Array<String>, cap: Boolean = false): Pair<String, Array<String>> {
        val limitIndex = findTopLevelKeyword(sql, "limit")
        if (limitIndex < 0) return sql to args
        val expressionStart = limitIndex + "limit".length
        val expression = sql.substring(expressionStart)
        val limitClause = limitClausePattern.find(expression) ?: return sql to args
        val limitGroup = if (limitClause.groups[2] != null) 2 else 1
        val limitToken = limitClause.groups[limitGroup] ?: return sql to args
        val token = limitToken.value
        if (token.all(Char::isDigit)) {
            val oldLimit = token.toLongOrNull() ?: return sql to args
            if (oldLimit == EXPANDED_LIMIT.toLong() || !cap && oldLimit > EXPANDED_LIMIT) return sql to args
            val start = expressionStart + limitToken.range.first
            val end = expressionStart + limitToken.range.last + 1
            return sql.substring(0, start) + EXPANDED_LIMIT + sql.substring(end) to args
        }
        if (token != "?") return sql to args
        val questionIndex = expressionStart + limitToken.range.last
        val argIndex = countBindArguments(sql, questionIndex) - 1
        if (argIndex !in args.indices) return sql to args
        val oldLimit = args[argIndex].toLongOrNull() ?: 0L
        val newLimit = if (cap) EXPANDED_LIMIT.toLong() else maxOf(oldLimit, EXPANDED_LIMIT.toLong())
        if (args[argIndex] == newLimit.toString()) return sql to args
        val updatedArgs = args.copyOf()
        updatedArgs[argIndex] = newLimit.toString()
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
