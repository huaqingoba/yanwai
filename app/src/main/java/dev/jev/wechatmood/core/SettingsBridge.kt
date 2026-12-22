package dev.jev.wechatmood.core

/** Preserve the transport payload separately from host-only overlays such as reply variants. */
data class SettingsCandidate<T>(val settings: RuntimeSettings, val raw: T)

internal enum class SettingsReloadSkipReason { THROTTLE, BACKOFF }

internal data class SettingsReloadSkip(val reason: SettingsReloadSkipReason, val waitMs: Long)

internal object SettingsReloadPolicy {
    const val SUCCESS_THROTTLE_MS = 30_000L
    private val failureBackoffMs = longArrayOf(5_000L, 10_000L, 30_000L, 60_000L)

    fun skip(nowMs: Long, lastReadMs: Long?, consecutiveFailures: Int): SettingsReloadSkip? {
        val lastRead = lastReadMs ?: return null
        val requiredDelay = if (consecutiveFailures <= 0) SUCCESS_THROTTLE_MS else
            failureBackoffMs[(consecutiveFailures - 1).coerceIn(0, failureBackoffMs.lastIndex)]
        val elapsed = nowMs - lastRead
        if (elapsed < 0L || elapsed >= requiredDelay) return null
        return SettingsReloadSkip(
            if (consecutiveFailures <= 0) SettingsReloadSkipReason.THROTTLE else SettingsReloadSkipReason.BACKOFF,
            requiredDelay - elapsed,
        )
    }

    fun nextFailureCount(current: Int): Int = (current + 1).coerceAtMost(failureBackoffMs.size)
}

/** Coordinates bridge work without doing transport work under the snapshot lock. */
class SettingsBridge<T>(
    private val session: SettingsSession,
    private val execute: (() -> Unit) -> Unit,
    private val now: () -> Long,
    private val read: () -> SettingsCandidate<T>?,
    private val sendReport: (String) -> Unit,
    private val writer: SettingsSnapshotWriter<T>? = null,
    private val onAdopted: (RuntimeSettings, Boolean) -> Unit = { _, _ -> },
) {
    private val stateLock = Any()
    private val readLock = Any()
    private var lastRead: Long? = null
    private var consecutiveReadFailures = 0
    private var broadcastEpoch = 0L
    private var receiveOrder = 0L
    private var reloadQueued = false
    private var reloadForced = false
    private var reportQueued = false
    private var pendingReport: String? = null

    /** A late disk load cannot invalidate a broadcast or a Provider value already seen. */
    fun restore(candidate: SettingsCandidate<T>): SettingsAcceptance = synchronized(stateLock) {
        if (broadcastEpoch != 0L || session.current != null) return SettingsAcceptance.IGNORED
        val decision = session.accept(candidate.settings, fromProvider = false)
        if (decision == SettingsAcceptance.ADOPTED) {
            val snapshot = candidate.settings
            writer?.restored(SettingsSnapshotOrder(snapshot.generation, snapshot.revision, snapshot.rolesRevision, ++receiveOrder), candidate.raw)
            onAdopted(snapshot, false)
        }
        decision
    }

    /** Called by UI scans: coalesce work without waiting for an in-flight Provider call. */
    fun requestReload(force: Boolean = false) {
        val schedule = synchronized(stateLock) {
            reloadForced = reloadForced || force
            if (reloadQueued) false else { reloadQueued = true; true }
        }
        if (schedule) execute(::drainReloads)
    }

    private fun drainReloads() {
        try {
            while (true) {
                val force = synchronized(stateLock) { reloadForced.also { reloadForced = false } }
                reload(force)
                val again = synchronized(stateLock) {
                    if (reloadForced) true else { reloadQueued = false; false }
                }
                if (!again) return
            }
        } catch (error: Throwable) {
            synchronized(stateLock) { reloadQueued = false }
            throw error
        }
    }

    /** Synchronous entry for local app initialization/saves, never host scans or analysis. */
    fun reload(force: Boolean = false) {
        synchronized(readLock) {
            val epoch = synchronized(stateLock) {
                val time = now()
                if (!force && SettingsReloadPolicy.skip(time, lastRead, consecutiveReadFailures) != null) return
                broadcastEpoch
            }
            val candidate = try {
                read()
            } catch (error: Throwable) {
                synchronized(stateLock) {
                    lastRead = now()
                    consecutiveReadFailures = SettingsReloadPolicy.nextFailureCount(consecutiveReadFailures)
                }
                throw error
            }
            synchronized(stateLock) {
                lastRead = now()
                consecutiveReadFailures = if (candidate == null) {
                    SettingsReloadPolicy.nextFailureCount(consecutiveReadFailures)
                } else 0
            }
            val stale = !adoptAtEpoch(candidate, epoch)
            // Even a same-generation broadcast makes an overlapping read untrustworthy:
            // a reset can otherwise return an old installation after its invalidation.
            if (stale) requestReload(force = true)
        }
    }

    /** A mutation's response is subject to the same ordering checks as an ordinary read. */
    fun update(write: () -> SettingsCandidate<T>?) {
        synchronized(readLock) {
            val epoch = synchronized(stateLock) { broadcastEpoch }
            if (!adoptAtEpoch(write(), epoch)) reload(force = true)
        }
    }

    private fun adoptAtEpoch(candidate: SettingsCandidate<T>?, epoch: Long): Boolean = synchronized(stateLock) {
        if (epoch != broadcastEpoch) false
        else { adopt(candidate, fromProvider = true); true }
    }

    fun receive(candidate: SettingsCandidate<T>): SettingsAcceptance {
        val decision = synchronized(stateLock) {
            broadcastEpoch++
            adopt(candidate, fromProvider = false)
        }
        if (decision == SettingsAcceptance.NEEDS_VERIFICATION) requestReload(force = true)
        return decision
    }

    /** Called under stateLock, so adoption, invalidation and cache submissions share one order. */
    private fun adopt(candidate: SettingsCandidate<T>?, fromProvider: Boolean): SettingsAcceptance {
        if (candidate == null) return session.accept(null, fromProvider)
        val previous = session.current
        val snapshot = candidate.settings
        val decision = session.accept(snapshot, fromProvider)
        fun order() = SettingsSnapshotOrder(snapshot.generation, snapshot.revision, snapshot.rolesRevision, ++receiveOrder)
        when (decision) {
            SettingsAcceptance.ADOPTED -> {
                // Revoke the old fallback even if encrypting its replacement subsequently fails.
                if (previous != null && (!previous.sameAnalysis(snapshot) ||
                        previous.reply.apiKey != snapshot.reply.apiKey ||
                        previous.intent.llm.apiKey != snapshot.intent.llm.apiKey ||
                        previous.exploreMode != snapshot.exploreMode ||
                        previous.momentsAntiDelete != snapshot.momentsAntiDelete ||
                        previous.chatAntiRecall != snapshot.chatAntiRecall ||
                        previous.chatAntiRecallOutgoing != snapshot.chatAntiRecallOutgoing ||
                        previous.chatAntiRecallBadge != snapshot.chatAntiRecallBadge ||
                        previous.conversationLearning != snapshot.conversationLearning ||
                        previous.weatherRefreshMinutes != snapshot.weatherRefreshMinutes ||
                        previous.panelOpacity != snapshot.panelOpacity)) writer?.clear(order())
                writer?.save(order(), candidate.raw)
                onAdopted(snapshot, fromProvider)
            }
            SettingsAcceptance.NEEDS_VERIFICATION -> writer?.clear(order())
            SettingsAcceptance.IGNORED -> Unit
        }
        return decision
    }

    /** Keep only the latest waiting status; transport and log collection run on the worker. */
    fun report(status: String) {
        val schedule = synchronized(stateLock) {
            pendingReport = status
            if (reportQueued) false else { reportQueued = true; true }
        }
        if (schedule) execute(::drainReports)
    }

    private fun drainReports() {
        try {
            while (true) {
                val status = synchronized(stateLock) {
                    pendingReport?.also { pendingReport = null }
                        ?: run { reportQueued = false; return }
                }
                sendReport(status)
            }
        } catch (error: Throwable) {
            synchronized(stateLock) { reportQueued = false }
            throw error
        }
    }
}
