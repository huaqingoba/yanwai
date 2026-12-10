package dev.jev.wechatmood.reply

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.ZonedDateTime
import java.util.TimeZone

/**
 * 天气/地点（ambient）移植的回归锚点。
 *
 * [GOLDEN_REPLY] / [GOLDEN_TOPIC] 是移植前（commit 601d548 之后、加 ambient 之前）真实产出的证据块字符串，
 * 逐字节抄下来当作金标准：默认 ReplyAmbient（没有定位、没有天气）时输出必须完全相同，
 * 有权限时只允许在 relationship 与 messages 之间插入且插入之外一个字节都不变。
 */
class ReplyAmbientTest {
    private val zone = TimeZone.getTimeZone("Asia/Shanghai")
    private var original: TimeZone = TimeZone.getTimeZone("UTC")

    @Before fun pinZone() {
        original = TimeZone.getDefault()
        TimeZone.setDefault(zone)
    }

    @After fun restoreZone() {
        TimeZone.setDefault(original)
    }

    private val context = ReplyContext("wxid_golden",
        listOf(ReplyMessage(11, "对方", 1_700_000_000_000L, "周末想去哪？"),
            ReplyMessage(12, "我", 1_700_000_060_000L, "看电影")),
        requestedMessages = 30)

    private fun replyEvidence(ambient: ReplyAmbient = ReplyAmbient()): String =
        ReplyProtocol.orderedEvidence(context.copy(ambient = ambient), "想看电影", "自然一点",
            relationship = ReplyRelationship.FRIEND).toString()

    private fun topicEvidence(ambient: ReplyAmbient = ReplyAmbient()): String {
        val payload = TopicProtocol.payload(ReplySettings.fromInput("https://example.com", "key", "m"),
            context.copy(ambient = ambient), "喜欢摄影", "补充背景", "资料", ReplyRelationship.FRIEND,
            TopicTimeContext(ZonedDateTime.parse("2026-09-26T20:30:00+08:00[Asia/Shanghai]"), "八月十六",
                listOf(TopicOccasion("国庆节", "2026-10-01", 5))))
        return payload.getJSONArray("messages").getJSONObject(1).getString("content")
    }

    @Test fun `without location permission the reply request body is byte identical`() {
        val evidence = replyEvidence()
        assertEquals(GOLDEN_REPLY, evidence)
        assertFalse(evidence.contains("ambient"))
        assertFalse(evidence.contains("my_approximate_city"))
        assertFalse(evidence.contains("my_nearby_weather"))
    }

    @Test fun `without location permission the topic request body is byte identical`() {
        val evidence = topicEvidence()
        assertEquals(GOLDEN_TOPIC, evidence)
        assertFalse(evidence.contains("ambient"))
    }

    @Test fun `expired or untimed location never reaches the model`() {
        val now = System.currentTimeMillis()
        // locatedAt 超过 MAX_AGE、位于未来、或根本没有定位时间时，整段丢弃。
        listOf(now - ReplyAmbient.MAX_AGE, now - ReplyAmbient.MAX_AGE - 1, now + 60_000L, 0L).forEach { locatedAt ->
            val stale = ReplyAmbient(city = "杭州市", locatedAt = locatedAt,
                weather = NearbyWeather(now, 21.4, 3))
            assertEquals(GOLDEN_REPLY, replyEvidence(stale))
            assertEquals(GOLDEN_TOPIC, topicEvidence(stale))
        }
        val freshWeatherButNoFix = ReplyAmbient(city = "", locatedAt = 0, weather = NearbyWeather(now, 21.4, 3))
        assertEquals(GOLDEN_REPLY, replyEvidence(freshWeatherButNoFix))
    }

    @Test fun `stale weather is dropped while a fresh city still shows`() {
        val now = System.currentTimeMillis()
        val evidence = replyEvidence(ReplyAmbient(city = "杭州市", locatedAt = now,
            weather = NearbyWeather(now - ReplyAmbient.MAX_AGE, 21.4, 3)))
        val ambient = JSONObject(ambientFragment(evidence))
        assertEquals("杭州市", ambient.getString("my_approximate_city"))
        assertFalse(ambient.has("my_nearby_weather"))
    }

    @Test fun `ambient is inserted right after relationship and nothing else changes`() {
        val now = System.currentTimeMillis()
        val ambient = ReplyAmbient(city = "杭州市", locatedAt = now, weather = NearbyWeather(now, 21.4, 3))
        val withAmbient = replyEvidence(ambient)
        val anchor = GOLDEN_REPLY.indexOf(",\"messages\":[")
        assertTrue(anchor > 0)
        val prefix = GOLDEN_REPLY.substring(0, anchor + 1)
        val suffix = GOLDEN_REPLY.substring(anchor + 1)
        assertTrue(withAmbient.startsWith(prefix))
        assertTrue(withAmbient.endsWith(",$suffix"))
        val inserted = JSONObject(ambientFragment(withAmbient))
        assertEquals("杭州市", inserted.getString("my_approximate_city"))
        assertEquals(21.4, inserted.getJSONObject("my_nearby_weather").getDouble("temperature_c"), 0.0001)
        assertEquals("阴", inserted.getJSONObject("my_nearby_weather").getString("conditions"))
        assertEquals("Open-Meteo", inserted.getJSONObject("my_nearby_weather").getString("source"))
        // 有天气时必须晚于 relationship 早于 messages，前缀缓存才能只失效尾部。
        val ambientAt = withAmbient.indexOf("\"ambient\":")
        assertTrue(ambientAt > withAmbient.indexOf("\"relationship\":"))
        assertTrue(ambientAt < withAmbient.indexOf("\"messages\":"))
    }

    @Test fun `topic ambient lands at the very end after every existing field`() {
        val now = System.currentTimeMillis()
        val withAmbient = topicEvidence(ReplyAmbient(city = "杭州市", locatedAt = now))
        assertTrue(withAmbient.startsWith(GOLDEN_TOPIC.removeSuffix("}")))
        assertTrue(withAmbient.endsWith("}"))
        assertTrue(withAmbient.contains("\"ambient\":{"))
        assertTrue(withAmbient.indexOf("\"ambient\":") > withAmbient.indexOf("\"avoid_topics\":"))
    }

    @Test fun `weather codes render chinese conditions and survive encode decode`() {
        assertEquals("晴", NearbyWeather(1, 30.0, 0).condition)
        assertEquals("中雨", NearbyWeather(1, 18.6, 63).condition)
        assertEquals("雷暴伴冰雹", NearbyWeather(1, 26.0, 99).condition)
        assertNull(NearbyWeather(1, 26.0, 177).condition)
        val rainy = NearbyWeather(1, 18.6, 61)
        assertEquals("小雨 · 19°C", rainy.description)
        assertEquals(rainy, NearbyWeather.decode(rainy.encode()))
        assertNull(NearbyWeather.decode(JSONObject().put("time", 0).put("temperature", 20.0)))
        assertNull(NearbyWeather.decode(JSONObject().put("time", 1).put("temperature", 999.0)))
        val forecast = NearbyWeather.fromForecast(
            """{"current":{"time":1700000000,"temperature_2m":12.4,"weather_code":45}}""")
        assertNotNull(forecast)
        assertEquals(1_700_000_000_000L, forecast!!.time)
        assertEquals("雾 · 12°C", forecast.description)
        assertNull(NearbyWeather.fromForecast("""{"current":{"time":0,"temperature_2m":1.0}}"""))
    }

    /** Extracts the `{...}` value that follows `"ambient":`. */
    private fun ambientFragment(evidence: String): String {
        val start = evidence.indexOf("\"ambient\":")
        assertTrue("ambient 字段缺失", start >= 0)
        val open = evidence.indexOf('{', start)
        var depth = 0
        var index = open
        while (index < evidence.length) {
            when (evidence[index]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return evidence.substring(open, index + 1)
                }
            }
            index++
        }
        error("ambient 对象未闭合")
    }

    private companion object {
        const val GOLDEN_REPLY = """{"context_source":"LOADED_PAGE","page_only":true,"requested_message_count":30,"contact_background":{"text":"","revision":"0"},"relationship":{"id":"friend","label":"朋友"},"messages":[{"id":11,"speaker":"对方","time":"2023-11-15 06:13:20 +08:00","text":"周末想去哪？","message_source":"text","voice_state":"NONE"},{"id":12,"speaker":"我","time":"2023-11-15 06:14:20 +08:00","text":"看电影","message_source":"text","voice_state":"NONE"}],"actual_message_count":2,"omitted_media":0,"context_trimmed":false,"voice_transcripts":0,"unavailable_voice":0,"focus_message_id":null,"media_included":false,"previous_suggestion":"","draft":"想看电影","direction":"自然一点"}"""

        const val GOLDEN_TOPIC = """{"context_source":"LOADED_PAGE","page_only":true,"requested_message_count":30,"contact_background":{"text":"","revision":"0"},"relationship":{"id":"friend","label":"朋友"},"messages":[{"id":11,"speaker":"对方","time":"2023-11-15 06:13:20 +08:00","text":"周末想去哪？","message_source":"text","voice_state":"NONE"},{"id":12,"speaker":"我","time":"2023-11-15 06:14:20 +08:00","text":"看电影","message_source":"text","voice_state":"NONE"}],"actual_message_count":2,"omitted_media":0,"context_trimmed":false,"voice_transcripts":0,"unavailable_voice":0,"focus_message_id":null,"media_included":false,"previous_suggestion":"","draft":"喜欢摄影","direction":"补充背景","task":"find_topics","topic_count":5,"calendar":{"date":"2026-09-26","lunar_date":"八月十六","timezone":"Asia/Shanghai","weekend":true,"weekday":"星期六","time_of_day":"晚上","local_datetime":"2026-09-26T20:30:00+08:00","occasions":[{"date":"2026-10-01","days_away":5,"name":"国庆节"}],"source":"设备本地时钟与历法，仅作聊天背景，不代表所在地、放假安排或对方作息"},"avoid_topics":[]}"""
    }
}
