package dev.jev.wechatmood.ui

import dev.jev.wechatmood.core.JsonSource
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.memory.LearningTrack
import dev.jev.wechatmood.memory.MemoryFact
import dev.jev.wechatmood.memory.UnconfirmedProfileFact
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.json.JSONException
import org.json.JSONObject

internal data class ContactReadReply(val enabled: Boolean, val value: String?, val unconfirmed: String = "[]")

internal sealed interface ContactRead {
    data class Style(val text: String) : ContactRead
    data class Profile(val facts: List<MemoryFact>, val unconfirmed: List<UnconfirmedProfileFact> = emptyList()) : ContactRead
    enum class Problem : ContactRead { CONNECTION, FORMAT, DISABLED }
}

internal fun CoroutineScope.readContactEditor(
    track: LearningTrack,
    transport: suspend () -> ContactReadReply?,
    ownsDrawer: () -> Boolean,
    setEnabled: (Boolean) -> Unit,
    show: (ContactRead) -> Unit,
) = launch {
    // A host view can disappear even while painting the error or releasing the button.
    fun updateCurrent(update: () -> Unit) {
        try {
            if (ownsDrawer()) update()
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { MoodLog.w("CONTACT_EDITOR_VIEW_FAILED ${e.javaClass.simpleName}") }
    }
    try {
        if (!ownsDrawer()) return@launch
        setEnabled(false)
        val reply = transport()
        ensureActive()
        if (!ownsDrawer()) return@launch
        show(when {
            reply == null -> ContactRead.Problem.CONNECTION
            !reply.enabled -> ContactRead.Problem.DISABLED
            reply.value == null -> ContactRead.Problem.FORMAT
            track == LearningTrack.STYLE -> ContactRead.Style(reply.value)
            else -> ContactRead.Profile(JsonSource(reply.value).arrayValues().map { MemoryFact.read(JSONObject(it)) },
                JsonSource(reply.unconfirmed).arrayValues().map { UnconfirmedProfileFact.read(JSONObject(it)) })
        })
    } catch (e: CancellationException) { throw e }
    catch (_: JSONException) { updateCurrent { show(ContactRead.Problem.FORMAT) } }
    catch (_: Exception) { updateCurrent { show(ContactRead.Problem.CONNECTION) } }
    finally { updateCurrent { setEnabled(true) } }
}
