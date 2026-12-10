package dev.jev.wechatmood.ui

import dev.jev.wechatmood.reply.ReplyProvider
import dev.jev.wechatmood.reply.ReplySettings

internal data class ModelPreset(val provider: ReplyProvider, val endpoint: String, val model: String) {
    val label get() = when {
        model.isBlank() -> provider.label
        provider == ReplyProvider.CUSTOM -> "自定义 · $model"
        else -> "${provider.label} · $model"
    }

    companion object {
        val custom = ModelPreset(ReplyProvider.CUSTOM, "", "")
        val catalog = ReplyProvider.entries.flatMap { provider ->
            provider.referenceModels.map { ModelPreset(provider, provider.endpoint, it) }
        }
    }
}

/** Per-form drafts. A profile's key is never part of a dropdown item or a saved view state. */
internal class ModelConnectionDraft(initialProvider: ReplyProvider, savedAsPreset: Boolean,
    private val load: (ReplyProvider) -> ReplySettings) {
    private class Profile(val preset: ModelPreset, val key: String)
    private val profiles = mutableMapOf<ReplyProvider, Profile>()

    private fun profile(provider: ReplyProvider): Profile = profiles.getOrPut(provider) {
        val saved = load(provider)
        val endpoint = if (saved.endpoint == provider.chatEndpoint) provider.endpoint else saved.endpoint
        Profile(ModelPreset(provider, endpoint, saved.model), saved.apiKey)
    }

    private var origin = initialProvider
    var input = profile(origin).preset.let {
        it.copy(model = it.model.ifBlank { origin.referenceModels.firstOrNull().orEmpty() })
    }
        private set
    var apiKey = profile(origin).key
    // Older versions did not record how a saved model was entered. Protect it on the first switch.
    var editable = if (profile(origin).preset.model.isBlank()) origin == ReplyProvider.CUSTOM else !savedAsPreset
        private set
    private var automatic = if (editable) ModelPreset.custom else ModelPreset(origin, origin.endpoint, input.model)

    fun unlock() { editable = true }

    fun edit(endpoint: String, model: String) {
        val provider = if (endpoint == input.endpoint) input.provider else
            ReplyProvider.resolve(origin.id, endpoint).takeIf { it == origin } ?: ReplyProvider.CUSTOM
        if (provider != input.provider) {
            // An incomplete official URL can briefly look custom while typing its /chat/completions suffix.
            if (input.provider != ReplyProvider.CUSTOM) profiles[input.provider] = Profile(input, apiKey)
            apiKey = if (provider == ReplyProvider.CUSTOM) "" else profile(provider).key
        }
        input = ModelPreset(provider, endpoint, model)
    }

    fun options(accountModels: List<ModelPreset>): List<ModelPreset> {
        val saved = ReplyProvider.entries.filter { it != ReplyProvider.CUSTOM }.map { profile(it).preset }
        return (accountModels + ModelPreset.catalog + saved.filter { it.model.isNotBlank() } + ModelPreset.custom)
            .distinctBy { it.label }
    }

    fun target(option: ModelPreset): ModelPreset = when {
        option != ModelPreset.custom -> option
        input.provider == ReplyProvider.CUSTOM -> input
        else -> profile(ReplyProvider.CUSTOM).preset
    }

    fun needsConfirmation(target: ModelPreset): Boolean {
        fun replaced(value: String, automaticValue: String, next: String) =
            value.isNotBlank() && value != automaticValue && value != next
        return replaced(input.endpoint, automatic.endpoint, target.endpoint) ||
            replaced(input.model, automatic.model, target.model)
    }

    fun select(option: ModelPreset) {
        val next = target(option)
        profiles[input.provider] = Profile(input, apiKey)
        val account = profile(next.provider)
        apiKey = if (next.provider != ReplyProvider.CUSTOM || next.endpoint == account.preset.endpoint) account.key else ""
        origin = next.provider
        input = next
        editable = option == ModelPreset.custom
        // Picking an account model at a custom URL supplies a model, but the URL is still user input.
        automatic = ModelPreset(origin, origin.endpoint, if (editable) "" else next.model)
    }
}
