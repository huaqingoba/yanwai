package dev.jev.wechatmood.hook

/** Snapshot identities avoid hashing every contact/label on the SQL hook's hot path. */
internal class MomentsDbIndexSqlRequest(
    val sql: String,
    val criteria: MomentsFilterCriteria,
    val contactLabels: MomentsContactLabelSnapshot = MomentsContactLabelSnapshot.EMPTY,
    val contactLabelsReady: Boolean = contactLabels.loaded,
    val args: List<String> = emptyList(),
    val contactWxids: Set<String> = emptySet(),
    val showCached: Boolean = false,
) {
    override fun equals(other: Any?): Boolean = other is MomentsDbIndexSqlRequest &&
        sql == other.sql && criteria == other.criteria && args == other.args &&
        contactLabels === other.contactLabels && contactLabelsReady == other.contactLabelsReady &&
        contactWxids === other.contactWxids && showCached == other.showCached

    override fun hashCode(): Int {
        var hash = sql.hashCode()
        hash = 31 * hash + criteria.hashCode()
        hash = 31 * hash + args.hashCode()
        hash = 31 * hash + System.identityHashCode(contactLabels)
        hash = 31 * hash + System.identityHashCode(contactWxids)
        hash = 31 * hash + contactLabelsReady.hashCode()
        return 31 * hash + showCached.hashCode()
    }
}

internal data class MomentsDbPostConstraints(
    val interceptedOnly: Boolean,
    val types: Set<MomentsPostType>,
    val tags: Set<String>,
) {
    val criteria: MomentsFilterCriteria
        get() = MomentsFilterCriteria(interceptedOnly = interceptedOnly, types = types, tags = tags)

    companion object {
        fun from(criteria: MomentsFilterCriteria) = MomentsDbPostConstraints(
            criteria.interceptedOnly, criteria.types.toSet(), criteria.tags.toSet(),
        )
    }
}

internal data class MomentsDbPostPredicate(val sql: String?)

/** Owned by one immutable index. Large IN clauses and complete SQL are built only on its worker. */
internal class MomentsDbIndexSqlCache {
    private val rewrites = LinkedHashMap<MomentsDbIndexSqlRequest, MomentsFilterSql.RewriteResult>(16, .75f, true)
    private val predicates = LinkedHashMap<MomentsDbPostConstraints, MomentsDbPostPredicate>(8, .75f, true)
    private val pending = HashSet<MomentsDbIndexSqlRequest>()

    @Synchronized
    fun get(request: MomentsDbIndexSqlRequest): MomentsFilterSql.RewriteResult? = rewrites[request]

    @Synchronized
    fun put(request: MomentsDbIndexSqlRequest, result: MomentsFilterSql.RewriteResult) {
        rewrites[request] = result
        while (rewrites.size > MAX_REWRITES) rewrites.remove(rewrites.keys.first())
        pending.remove(request)
    }

    @Synchronized
    fun predicate(key: MomentsDbPostConstraints): MomentsDbPostPredicate? = predicates[key]

    @Synchronized
    fun putPredicate(key: MomentsDbPostConstraints, value: MomentsDbPostPredicate) {
        predicates[key] = value
        while (predicates.size > 8) predicates.remove(predicates.keys.first())
    }

    @Synchronized
    fun begin(request: MomentsDbIndexSqlRequest): Boolean =
        request !in rewrites && pending.size < MAX_REWRITES && pending.add(request)

    @Synchronized
    fun finish(request: MomentsDbIndexSqlRequest) { pending.remove(request) }

    companion object {
        const val MAX_REWRITES = 16
    }
}
