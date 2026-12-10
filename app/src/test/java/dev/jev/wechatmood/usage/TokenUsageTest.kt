package dev.jev.wechatmood.usage

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TokenUsageTest {
    @Test fun `OpenAI usage maps prompt details and reported total`() {
        val usage = TokenUsage().update(JSONObject("""
            {"prompt_tokens":1200,"completion_tokens":300,"total_tokens":1500,
             "prompt_tokens_details":{"cached_tokens":800}}
        """.trimIndent()))
        assertEquals(1200L, usage.input)
        assertEquals(300L, usage.output)
        assertEquals(800L, usage.cached)
        assertEquals(1500L, usage.total)
    }

    @Test fun `DeepSeek cache hit fields fill input and cached when prompt tokens are absent`() {
        val usage = TokenUsage().update(JSONObject("""{"prompt_cache_hit_tokens":640,"prompt_cache_miss_tokens":160,"completion_tokens":40}"""))
        assertEquals(800L, usage.input)
        assertEquals(640L, usage.cached)
        assertEquals(40L, usage.output)
        assertEquals(840L, usage.total)
    }

    @Test fun `missing fields stay null and partial snapshots never erase earlier values`() {
        val partial = TokenUsage().update(JSONObject("""{"completion_tokens":40}"""))
        assertEquals(null, partial.input)
        assertNull(partial.total)
        val merged = partial.update(JSONObject("""{"prompt_tokens":100}"""))
        assertEquals(100L, merged.input)
        assertEquals(40L, merged.output)
        assertEquals(140L, merged.total)
    }

    @Test fun `negative counters are ignored instead of polluting totals`() {
        val usage = TokenUsage().update(JSONObject("""{"prompt_tokens":-5,"completion_tokens":7}"""))
        assertNull(usage.input)
        assertEquals(7L, usage.output)
        assertNull(usage.total)
    }

    @Test fun `null usage keeps the previous snapshot`() {
        val kept = TokenUsage(1, 2, 3, 4).update(null)
        assertEquals(TokenUsage(1, 2, 3, 4), kept)
    }
}
