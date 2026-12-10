package dev.jev.wechatmood.ui

import dev.jev.wechatmood.core.IntentProfiles
import dev.jev.wechatmood.reply.ReplyProfiles
import dev.jev.wechatmood.reply.ReplyProvider
import dev.jev.wechatmood.reply.ReplySettings
import org.junit.Assert.*
import org.junit.Test

class ModelConnectionDraftTest {
    private val deepseek = ReplyProvider.DEEPSEEK
    private val chat = ModelPreset(deepseek, deepseek.endpoint, "deepseek-chat")
    private fun fresh() = ModelConnectionDraft(deepseek, false) { ReplyProfiles.load(it) { null } }

    @Test fun `offline menu covers every vendor and fills a usable endpoint and bare model`() {
        val draft = fresh()
        val options = draft.options(emptyList())
        assertEquals(setOf("deepseek-chat", "deepseek-reasoner", "deepseek-v4-pro", "deepseek-v4-flash", "deepseek-flash"),
            options.filter { it.provider == deepseek }.map { it.model }.toSet())
        assertEquals(ReplyProvider.entries.toSet(), options.map { it.provider }.toSet())
        assertEquals(options.size, options.distinctBy { it.label }.size)
        assertTrue(draft.input in options)
        assertFalse(draft.editable)
        for (option in options.filter { it != ModelPreset.custom }) {
            assertFalse(draft.needsConfirmation(option))
            draft.select(option)
            val settings = ReplySettings.fromInput(draft.input.endpoint, "test-key", draft.input.model)
            assertTrue(settings.isConfigured)
            assertTrue(settings.endpoint.endsWith("/chat/completions"))
            assertEquals(option.provider, ReplyProvider.resolve(null, settings.endpoint))
            assertEquals("${option.provider.label} · ${settings.model}", option.label)
        }
        draft.select(chat)
        assertEquals("https://api.deepseek.com/v1", draft.input.endpoint)
        assertEquals("deepseek-chat", draft.input.model)
    }

    @Test fun `manual input survives proposing a switch and one accepted choice clears the guard`() {
        val draft = fresh()
        draft.unlock()
        draft.apiKey = "provider-key"
        draft.edit(deepseek.endpoint, "my-deployment")
        val before = draft.input
        assertTrue(draft.needsConfirmation(draft.target(chat)))
        assertEquals(before, draft.input)
        assertEquals("provider-key", draft.apiKey)
        assertTrue(draft.editable)
        draft.select(chat)
        assertFalse(draft.editable)
        assertEquals(chat, draft.input)
        assertEquals("provider-key", draft.apiKey)
        assertFalse(draft.needsConfirmation(chat.copy(model = "deepseek-reasoner")))
    }

    @Test fun `legacy hand entered model is protected even when a new preset has the same name`() {
        val prefs = mapOf(ReplySettings.KEY_ENDPOINT to deepseek.chatEndpoint,
            ReplySettings.KEY_MODEL to "deepseek-chat", ReplySettings.KEY_API_KEY to "legacy")
        fun open(savedAsPreset: Boolean) = ModelConnectionDraft(deepseek, savedAsPreset) {
            ReplyProfiles.load(it, prefs::get)
        }
        val next = chat.copy(model = "deepseek-reasoner")
        val legacy = open(false)
        assertEquals(chat, legacy.input)
        assertTrue(legacy.needsConfirmation(next))
        assertFalse(legacy.needsConfirmation(chat))
        assertFalse(open(true).needsConfirmation(next))
    }

    @Test fun `account model at manual URL keeps its URL key and overwrite protection in both profiles`() {
        val draft = fresh()
        draft.apiKey = "deepseek-key"
        draft.unlock()
        val url = "https://my-gateway.example/llm/v2"
        draft.edit(url, chat.model)
        assertEquals("", draft.apiKey)
        draft.apiKey = "gateway-key"
        val found = draft.input.copy(model = "my-account-model")
        assertTrue(found in draft.options(listOf(found)))
        draft.select(found)
        assertEquals(ReplyProvider.CUSTOM, draft.input.provider)
        assertEquals(url, draft.input.endpoint)
        assertEquals("gateway-key", draft.apiKey)
        assertTrue(draft.needsConfirmation(chat))
        val settings = ReplySettings.fromInput(draft.input.endpoint, draft.apiKey, draft.input.model)
        val reply = ReplyProfiles.valuesToSave(draft.input.provider, settings) { null }
        val analysis = IntentProfiles.valuesToSave(draft.input.provider, settings) { null }
        assertEquals(settings.endpoint, ReplyProfiles.load(ReplyProvider.CUSTOM, reply::get).endpoint)
        assertEquals(found.model, IntentProfiles.load(ReplyProvider.CUSTOM, analysis::get).model)
        assertFalse(analysis.containsKey(ReplySettings.KEY_API_KEY))
        draft.select(chat)
        assertEquals("deepseek-key", draft.apiKey)
        draft.select(ModelPreset.custom)
        assertEquals(found, draft.input)
        assertEquals("gateway-key", draft.apiKey)
    }

    @Test fun `typing the full official URL preserves the separate saved custom profile`() {
        val custom = ReplySettings.fromInput("https://gateway.example/v1", "custom-key", "custom-model")
        val draft = ModelConnectionDraft(deepseek, true) { provider ->
            if (provider == ReplyProvider.CUSTOM) custom else ReplyProfiles.load(provider) { null }
        }
        draft.apiKey = "official-key"
        draft.unlock()
        draft.edit(deepseek.endpoint + "/chat/compl", draft.input.model)
        draft.edit(deepseek.chatEndpoint, draft.input.model)
        assertEquals("official-key", draft.apiKey)
        draft.select(ModelPreset.custom)
        assertEquals(custom.endpoint, draft.input.endpoint)
        assertEquals(custom.apiKey, draft.apiKey)
    }
}
