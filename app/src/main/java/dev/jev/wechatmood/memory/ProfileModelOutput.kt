package dev.jev.wechatmood.memory

import org.json.JSONArray
import org.json.JSONObject

/** Recovers only closed objects in the root memory_changes array; evidence validation still follows. */
internal data class ProfileModelOutput(val result: JSONObject, val incomplete: String? = null) {
    companion object {
        fun read(body: String): ProfileModelOutput {
            val choice = try {
                val root = JSONObject(body)
                check(!root.has("error"))
                root.getJSONArray("choices").getJSONObject(0)
            } catch (_: Exception) { throw MemoryRequestFailure("模型响应结构无法解析") }
            val finish = choice.optString("finish_reason")
            val message = choice.optJSONObject("message") ?: throw MemoryRequestFailure("模型响应缺少 message 字段")
            if ((!message.isNull("refusal") && message.optString("refusal").isNotBlank()) || finish == "content_filter")
                throw MemoryRequestFailure("模型拒绝返回档案或内容被过滤")
            if (finish !in setOf("stop", "length")) throw MemoryRequestFailure("模型响应缺少有效的 finish_reason")
            val raw = (message.opt("content") as? String)?.trim()?.removePrefix("```json")?.removePrefix("```")
                ?.removeSuffix("```")?.trim() ?: throw MemoryRequestFailure("模型响应缺少 content 字段")
            val reason = if (finish == "length") "模型输出被截断" else null
            val result = runCatching { JSONObject(raw) }.getOrNull()
            if (result != null) return ProfileModelOutput(result, reason)
            val recovered = completeOperations(raw)
            if (recovered.length() == 0 && reason == null) throw MemoryRequestFailure("模型 JSON 解析失败，未恢复到完整档案对象")
            return ProfileModelOutput(JSONObject().put("memory_changes", recovered),
                reason ?: "模型 JSON 末尾不完整，已恢复完整档案对象")
        }

        private fun skipSpace(raw: String, start: Int): Int {
            var i = start
            while (i < raw.length && raw[i].isWhitespace()) i++
            return i
        }

        private fun stringEnd(raw: String, start: Int): Int? {
            var i = start + 1
            while (i < raw.length) {
                when (raw[i]) {
                    '\\' -> i++
                    '"' -> return i + 1
                }
                i++
            }
            return null
        }

        /** Locate an actual root property, never a key mentioned inside a string or nested object. */
        private fun arrayStart(raw: String): Int? {
            var i = skipSpace(raw, 0)
            if (raw.getOrNull(i) != '{') return null
            var objects = 0
            var arrays = 0
            while (i < raw.length) {
                when (raw[i]) {
                    '{' -> objects++
                    '}' -> objects--
                    '[' -> arrays++
                    ']' -> arrays--
                    '"' -> {
                        val end = stringEnd(raw, i) ?: return null
                        if (objects == 1 && arrays == 0 && raw.substring(i, end) == "\"memory_changes\"") {
                            val colon = skipSpace(raw, end)
                            val open = skipSpace(raw, colon + 1)
                            if (raw.getOrNull(colon) == ':' && raw.getOrNull(open) == '[') return open + 1
                        }
                        i = end
                        continue
                    }
                }
                if (objects <= 0) return null
                i++
            }
            return null
        }

        internal fun completeOperations(raw: String): JSONArray {
            val out = JSONArray()
            var i = arrayStart(raw) ?: return out
            while (true) {
                i = skipSpace(raw, i)
                if (raw.getOrNull(i) != '{') return out
                val start = i
                val stack = mutableListOf<Char>()
                do {
                    if (i >= raw.length) return out
                    when (raw[i]) {
                        '"' -> { i = stringEnd(raw, i) ?: return out; continue }
                        '{', '[' -> stack.add(raw[i])
                        '}', ']' -> {
                            val expected = if (raw[i] == '}') '{' else '['
                            if (stack.lastOrNull() != expected) return out
                            stack.removeAt(stack.lastIndex)
                        }
                    }
                    i++
                } while (stack.isNotEmpty())
                val operation = runCatching { JSONObject(raw.substring(start, i)) }.getOrNull() ?: return out
                out.put(operation)
                i = skipSpace(raw, i)
                if (raw.getOrNull(i) != ',') return out
                i++
            }
        }
    }
}
