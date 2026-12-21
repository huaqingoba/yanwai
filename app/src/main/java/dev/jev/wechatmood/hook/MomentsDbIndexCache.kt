package dev.jev.wechatmood.hook

import dev.jev.wechatmood.core.MoodLog
import java.util.concurrent.Executors

/** No clock/TTL: only explicit invalidation can discard a full-library snapshot. */
internal class MomentsDbIndexCacheState<T> {
    @Volatile private var cached: T? = null
    @Volatile var generation: Int = 0
        private set

    fun current(): T? = cached
    fun isFresh(): Boolean = cached != null
    fun isCurrent(token: Int): Boolean = token == generation

    @Synchronized
    fun invalidate() {
        generation++
        cached = null
    }

    @Synchronized
    fun publish(token: Int, value: T): Boolean {
        if (!isCurrent(token)) return false
        cached = value
        return true
    }
}

internal object MomentsDbIndexCache {
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "yanwai-moments-db-index").apply { isDaemon = true }
    }
    private val state = MomentsDbIndexCacheState<MomentsDbIndex>()
    private val callbacks = ArrayList<(MomentsDbIndex?) -> Unit>()
    private val recentSql = LinkedHashSet<MomentsDbIndexSqlRequest>()
    private var loadingGeneration: Int? = null

    fun current(): MomentsDbIndex? = state.current()
    fun isFresh(): Boolean = state.isFresh()

    fun invalidate() {
        synchronized(this) {
            state.invalidate()
            recentSql.clear()
        }
    }

    fun execute(task: () -> Unit) { executor.execute(task) }

    /** Callbacks always run on the index worker, including cache hits. */
    fun loadAsync(callback: ((MomentsDbIndex?) -> Unit)? = null) {
        var ready: MomentsDbIndex? = null
        var startGeneration: Int? = null
        synchronized(this) {
            val value = current()
            if (value != null) ready = value else {
                if (callback != null) callbacks += callback
                if (loadingGeneration != state.generation) {
                    loadingGeneration = state.generation
                    startGeneration = state.generation
                }
            }
        }
        ready?.let { value -> if (callback != null) execute { callback(value) } }
        startGeneration?.let(::scheduleLoad)
    }

    /** Remember queries seen during loading, so publication needs only one active-filter refresh. */
    fun prepareSqlAsync(request: MomentsDbIndexSqlRequest) {
        if (!MomentsFilterSql.needsIndexedPosts(request.criteria)) return
        val index = synchronized(this) {
            recentSql.remove(request)
            recentSql += request
            while (recentSql.size > MomentsDbIndexSqlCache.MAX_REWRITES) recentSql.remove(recentSql.first())
            current()
        } ?: return
        if (index.truncated || !index.sqlCache.begin(request)) return
        execute {
            try {
                if (current() !== index) return@execute
                val firstForCriteria = MomentsFilterSql.needsIndexedPosts(request.criteria) &&
                    index.sqlCache.predicate(MomentsDbPostConstraints.from(request.criteria)) == null
                MomentsFilterSql.prepare(request, index)
                if (firstForCriteria && current() === index) MomentsFilterHook.refreshActiveCriteriaQueries(index)
            } catch (error: Exception) {
                MoodLog.e("MOMENTS_FILTER_DB_SQL_PREPARE_FAILED", error)
            } finally {
                index.sqlCache.finish(request)
            }
        }
    }

    private fun scheduleLoad(token: Int) {
        execute {
            val loaded = runCatching {
                MomentsDatabaseHistory.loadFilterIndex { !state.isCurrent(token) }.also { index ->
                    if (!index.truncated && state.isCurrent(token)) {
                        val requests = synchronized(this) { recentSql.toList() }
                        requests.forEach { request ->
                            if (state.isCurrent(token)) MomentsFilterSql.prepare(request, index)
                        }
                    }
                }
            }.onFailure {
                if (state.isCurrent(token)) MoodLog.e("MOMENTS_FILTER_DB_INDEX_FAILED", it)
            }.getOrNull()
            val outcome = synchronized(this) {
                if (!state.isCurrent(token)) {
                    if (loadingGeneration == token) {
                        loadingGeneration = state.generation
                        emptyList<(MomentsDbIndex?) -> Unit>() to state.generation
                    } else emptyList<(MomentsDbIndex?) -> Unit>() to null
                } else {
                    if (loaded != null) state.publish(token, loaded)
                    loadingGeneration = null
                    callbacks.toList().also { callbacks.clear() } to null
                }
            }
            if (loaded != null && current() === loaded) {
                MomentsFilterHook.refreshActiveCriteriaQueries(loaded)
            }
            outcome.first.forEach { callback ->
                runCatching { callback(loaded) }.onFailure { MoodLog.e("MOMENTS_DB_INDEX_CALLBACK_FAILED", it) }
            }
            outcome.second?.let(::scheduleLoad)
        }
    }
}
