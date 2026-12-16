package dev.jev.wechatmood.core

import dev.jev.wechatmood.reply.ThinkingEffort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Drawer state is a view of adopted settings; a pending selection is never an effective value. */
class ThinkingEffortControl(
    private val current: () -> RuntimeSettings?,
    private val save: suspend (ThinkingEffort) -> Boolean,
    private val effortOf: (RuntimeSettings?) -> ThinkingEffort = { it?.reply?.effort ?: ThinkingEffort.MINIMAL },
    private val labelPrefix: String = "思考",
) {
    var saving = false
        private set
    val effort get() = effortOf(current())
    val label get() = if (saving) "$labelPrefix · 正在保存…" else "$labelPrefix ${effort.label}"

    suspend fun select(picked: ThinkingEffort, changed: () -> Unit = {}): Boolean {
        if (saving) return false
        saving = true
        return try { changed(); withContext(Dispatchers.IO) { save(picked) } }
        catch (error: CancellationException) { throw error }
        catch (_: Exception) { false }
        finally { saving = false; changed() }
    }
}
