package dev.jev.wechatmood.core

import org.junit.Assert.*
import org.junit.Test

class SettingsTransportRouteTest {
    private class Connection : AutoCloseable {
        var closed = false
        override fun close() { closed = true }
    }

    @Test fun `missing provider uses bound connection and releases it`() {
        val bound = Connection()
        val result = SettingsTransportRoute.call({ null as Connection? }, { bound }) { "settings" }
        assertEquals("settings", result)
        assertTrue(bound.closed)
    }

    @Test fun `available provider never starts service`() {
        val provider = Connection()
        val result = SettingsTransportRoute.call({ provider }, { error("unexpected bind") }) { "roles" }
        assertEquals("roles", result)
        assertTrue(provider.closed)
    }

    @Test fun `archive writes use the stable bound connection even when provider exists`() {
        val bound = Connection()
        var providerRequested = false
        val result = SettingsTransportRoute.call({ providerRequested = true; Connection() }, { bound }, preferBound = true) {
            "saved"
        }
        assertEquals("saved", result)
        assertFalse(providerRequested)
        assertTrue(bound.closed)
        assertTrue(SettingsTransportRoute.EDITOR_WRITES.containsAll(setOf(
            "memory_facts_save", "memory_fact_keep", "memory_fact_add", "memory_profile_review", "memory_profile_review_all",
            "analysis_setting_put", "moments_setting_put", "memory_learning_put", "analysis_cache_clear", "diag_export",
            "weather_refresh_put", "chat_anti_recall_put", "panel_style_put", "analysis_history_settings_put", "analysis_cache_settings_put",
            "analysis_cache_clear_conversation", "analysis_cache_clear_older", "analysis_cache_clear_keep_newest",
            "analysis_cache_clear_newest"
        )))
        assertFalse("memory_profile_evidence" in SettingsTransportRoute.EDITOR_WRITES)
        assertTrue("memory_flush" in SettingsTransportRoute.BOUND_WRITES)
    }

    @Test fun `bound setup failure falls back to provider before dispatch`() {
        val provider = Connection()
        var providerRequested = false
        var requests = 0
        val result = SettingsTransportRoute.call({
            providerRequested = true
            provider
        }, { throw ConnectionNotReadyException("service unavailable") }, preferBound = true) {
            requests++
            "saved"
        }
        assertEquals("saved", result)
        assertTrue(providerRequested)
        assertEquals(1, requests)
        assertTrue(provider.closed)
    }

    @Test fun `timeout while establishing bound connection falls back once`() {
        val provider = Connection()
        var requests = 0
        val result = SettingsTransportRoute.call({ provider },
            { throw java.util.concurrent.TimeoutException("service not ready") }, preferBound = true) {
            requests++
            "tidy"
        }
        assertEquals("tidy", result)
        assertEquals(1, requests)
        assertTrue(provider.closed)
    }

    @Test fun `bound request failure never retries through provider`() {
        val bound = Connection()
        var providerRequested = false
        var requests = 0
        val failure = IllegalStateException("response lost after dispatch")
        val caught = runCatching {
            SettingsTransportRoute.call({ providerRequested = true; Connection() }, { bound }, preferBound = true) {
                requests++
                throw failure
            }
        }.exceptionOrNull()
        assertSame(failure, caught)
        assertEquals(1, requests)
        assertFalse(providerRequested)
        assertTrue(bound.closed)
    }

    @Test fun `cache stats and epoch use read route while every cache mutation uses non replaying route`() {
        assertFalse("Stats need no bound write channel", "analysis_cache_stats" in SettingsTransportRoute.EDITOR_WRITES)
        assertFalse("Epoch reads need no bound write channel", "analysis_cache_epoch" in SettingsTransportRoute.EDITOR_WRITES)
        assertTrue(SettingsTransportRoute.EDITOR_WRITES.containsAll(setOf("analysis_cache_clear",
            "analysis_cache_settings_put", "analysis_history_settings_put", "analysis_cache_clear_conversation", "analysis_cache_clear_older",
            "analysis_cache_clear_keep_newest", "analysis_cache_clear_newest")))
    }

    @Test fun `failed write is not replayed over another connection`() {
        val provider = Connection()
        var writes = 0
        val failure = IllegalStateException("response lost after write")
        val caught = runCatching {
            SettingsTransportRoute.call({ provider }, { error("must not replay") }) {
                writes++
                throw failure
            }
        }.exceptionOrNull()
        assertSame(failure, caught)
        assertEquals(1, writes)
        assertTrue(provider.closed)
    }

    @Test fun `permission failure never falls back`() {
        val denied = SecurityException("denied")
        val caught = runCatching {
            SettingsTransportRoute.call<Connection, Unit>({ throw denied }, { error("must not bind") }) { }
        }.exceptionOrNull()
        assertSame(denied, caught)
    }

    @Test fun `bound call failure still releases connection`() {
        val bound = Connection()
        runCatching {
            SettingsTransportRoute.call({ null as Connection? }, { bound }) { error("failed") }
        }
        assertTrue(bound.closed)
    }
}
