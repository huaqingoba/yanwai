package dev.jev.wechatmood.xposed

/** Retry failed steps without registering successful hooks a second time. Caller serializes attempts. */
internal class HookInitializationSteps(private val onFailure: (String, Throwable) -> Unit) {
    private val completed = mutableSetOf<String>()

    fun run(name: String, install: () -> Unit): Boolean {
        if (name in completed) return true
        return runCatching(install).onFailure { error ->
            // A broken diagnostic sink must not prevent the next installation either.
            runCatching { onFailure(name, error) }
        }.isSuccess.also { if (it) completed.add(name) }
    }
}
