package dev.jev.wechatmood.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** 有序 JSON 构建器：字段顺序稳定、可在指定字段后插入、非对象输入原样返回。 */
class OrderedJsonTest {
    @Test fun `fields keep insertion order including nested objects and lists`() {
        val json = OrderedJson().put("z", 1).put("a", "x")
            .put("nested", OrderedJson().put("deep", true))
            .put("list", listOf("one", "two"))
            .put("null_value", null)
            .toString()
        assertEquals("""{"z":1,"a":"x","nested":{"deep":true},"list":["one","two"],"null_value":null}""", json)
        assertEquals(true, JSONObject(json).getJSONObject("nested").getBoolean("deep"))
        assertEquals("two", JSONObject(json).getJSONArray("list").getString(1))
        assertEquals(true, JSONObject(json).isNull("null_value"))
    }

    @Test fun `put after key inserts without disturbing the rest`() {
        val json = OrderedJson().put("a", 1).put("c", 3)
        json.insertAfter("a", OrderedJson().put("b", 2))
        assertEquals("""{"a":1,"b":2,"c":3}""", json.toString())
        json.insertAfter("missing", OrderedJson().put("front", 0))
        assertEquals("""{"front":0,"a":1,"b":2,"c":3}""", json.toString())
    }

    @Test fun `splice inserts a serialized field right after the anchor`() {
        val raw = """{"message":"hi","speaker":"me","tail":true}"""
        assertEquals("""{"message":"hi","speaker":"me","extra":1,"tail":true}""",
            OrderedJson.spliceIntoJsonObject(raw, "speaker", OrderedJson().put("extra", 1)))
        assertEquals("""{"extra":1,"message":"hi","speaker":"me","tail":true}""",
            OrderedJson.spliceIntoJsonObject(raw, "absent", OrderedJson().put("extra", 1)))
        // 非对象、空对象与空附加内容都保持可解析或原样返回。
        assertEquals("[]", OrderedJson.spliceIntoJsonObject("[]", "a", OrderedJson().put("b", 1)))
        assertEquals("""{"extra":1}""", OrderedJson.spliceIntoJsonObject("{}", null, OrderedJson().put("extra", 1)))
        assertEquals(raw, OrderedJson.spliceIntoJsonObject(raw, "speaker", OrderedJson()))
    }
}
