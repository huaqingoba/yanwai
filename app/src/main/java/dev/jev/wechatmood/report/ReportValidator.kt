package dev.jev.wechatmood.report

import dev.jev.wechatmood.reply.ReplyFailureKind
import dev.jev.wechatmood.reply.ReplyRequestFailure
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** Normalize into the renderer's schema. A bad finding cannot discard its valid siblings. */
internal class ReportValidator(sample: ReportSample, private val relaxed: Boolean = false) {
    private val speakers = sample.messages.associate { it.id.toString() to it.speaker }
    private val reasons = JSONObject()
    private val problems = mutableListOf<FieldProblem>()
    private var suppliedReasons = JSONObject()
    private var accepted = 0
    private var explicitNulls = 0

    private class FieldProblem(val path: String, val detail: String,
        val kind: ReplyFailureKind = ReplyFailureKind.REPORT_VALIDATION) : Exception(detail)

    fun validate(input: JSONObject): JSONObject {
        val raw = if (relaxed && !input.has("summary") && !input.has("initiative"))
            input.optJSONObject("report") ?: input.optJSONObject("findings") ?: input else input
        suppliedReasons = raw.optJSONObject("insufficient_reasons") ?: JSONObject()
        val result = JSONObject()
        for (key in reportIndices.keys) result.put(key, metric(raw, key) { value, path -> score(value, path, 100) })
        result.put("symmetry", metric(raw, "symmetry") { value, path -> symmetry(value, path) })
        result.put("power", metric(raw, "power", validate = ::claim))
        result.put("attachment", metric(raw, "attachment") { value, path -> finding(value, path, "type", "basis") })
        result.put("sternberg", metric(raw, "sternberg", group = true) { value, path ->
            val obj = objectValue(value, path)
            JSONObject().apply {
                for (key in sternbergAxes.keys) put(key, metric(obj, key, "$path.$key") { v, p -> score(v, p, 10) })
                put("type", metric(obj, "type", "$path.type") { v, p ->
                    if (sternbergAxes.keys.any(::isNull)) throw FieldProblem(p,
                        "$p 需要三个有效的维度分数，实际收到含空缺维度的组合")
                    claim(v, p)
                })
            }
        })
        result.put("danger", metric(raw, "danger", group = true) { value, path -> danger(value, path) })
        result.put("advice", metric(raw, "advice", group = true) { value, path ->
            val obj = objectValue(value, path)
            JSONObject().apply {
                for (key in listOf("diagnosis") + adviceActions.keys) put(key, metric(obj, key, "$path.$key", validate = ::claim))
            }
        })
        result.put("summary", metric(raw, "summary", validate = ::claim))
        if (raw.has("relationship_type")) result.put("relationship_type", metric(raw, "relationship_type", validate = ::claim))
        else {
            // Existing checkpoints predate this optional finding; absence must not invalidate an all-null report.
            result.put("relationship_type", JSONObject.NULL)
            reasons.put("relationship_type", "这份报告未提供有证据支持的关系类型。")
        }
        // Explicit, evidence-insufficient nulls are a valid report. An empty object or a response
        // whose submitted findings all failed validation is not a successful batch.
        if (accepted == 0 && (problems.isNotEmpty() || explicitNulls == 0)) {
            val problem = problems.firstOrNull() ?: FieldProblem("$", "没有返回可解析的结论")
            throw ReplyRequestFailure(problem.kind, reportField = problem.path,
                reportDetail = "报告没有可用结论：${problem.detail}")
        }
        return result.put("insufficient_reasons", reasons)
    }

    private fun metric(parent: JSONObject, key: String, path: String = key, group: Boolean = false,
        validate: (Any, String) -> Any): Any {
        if (parent.has(key) && parent.get(key) === JSONObject.NULL) {
            explicitNulls++
            reasons.put(path, nullReason(path))
            return JSONObject.NULL
        }
        return try {
            val normalized = validate(required(parent, key, path), path)
            if (!group) accepted++
            normalized
        } catch (problem: FieldProblem) {
            problems += problem
            reasons.put(path, "本项未采纳：${problem.detail}")
            JSONObject.NULL
        }
    }

    private fun nullReason(path: String): String {
        val reason = (suppliedReasons.opt(path) as? String)?.trim().orEmpty()
        return reason.takeIf { it.trimEnd('。', '.', '！', ' ') !in
            setOf("", "数据不足", "信息不足", "证据不足", "样本不足", "无法判断", "未知") }
            ?: "模型将 $path 留空，未提供可核对的结论依据。"
    }

    private fun required(parent: JSONObject, key: String, path: String): Any {
        if (!parent.has(key)) throw FieldProblem(path, "$path 缺失，实际未返回该字段", ReplyFailureKind.REPORT_FIELDS)
        return parent.get(key)
    }

    private fun objectValue(value: Any, path: String) = value as? JSONObject
        ?: throw FieldProblem(path, "$path 应为对象，实际收到 ${describe(value)}")

    private fun text(parent: JSONObject, key: String, path: String): String {
        val value = required(parent, key, "$path.$key")
        return (value as? String)?.trim()?.takeIf(String::isNotEmpty)
            ?: throw FieldProblem("$path.$key", "$path.$key 应为非空文字，实际收到 ${describe(value)}")
    }

    private fun finding(value: Any, path: String, vararg keys: String): JSONObject {
        val obj = objectValue(value, path)
        val rawIds = required(obj, "evidence_ids", "$path.evidence_ids")
        val ids = rawIds as? JSONArray ?: if (relaxed && id(rawIds) != null) JSONArray().put(rawIds)
            else throw FieldProblem("$path.evidence_ids", "$path.evidence_ids 应为消息 ID 数组，实际收到 ${describe(rawIds)}")
        val valid = linkedSetOf<String>()
        for (i in 0 until ids.length()) id(ids.get(i))?.takeIf(speakers::containsKey)?.let(valid::add)
        if (valid.isEmpty()) throw FieldProblem("$path.evidence_ids",
            "$path.evidence_ids 剔除无效引用后没有有效消息 ID，实际收到 ${describe(ids)}，未匹配本次消息集合或类型无效")
        return JSONObject().apply {
            put("evidence_ids", JSONArray(valid.toList()))
            for (key in keys) put(key, text(obj, key, path))
        }
    }

    /** Numeric IDs are accepted only as exact integers, never via Double or a rounded conversion. */
    private fun id(value: Any): String? = when (value) {
        is String -> value.trim()
        is Int, is Long -> value.toString()
        else -> null
    }

    private fun integer(parent: JSONObject, key: String, path: String, range: IntRange): Int {
        val raw = required(parent, key, "$path.$key")
        val value = ReportJson.scalar(raw)
        val integer = if (value is Number) runCatching { value.toString().toBigDecimal().intValueExact() }.getOrNull() else null
        return integer?.takeIf { it in range } ?: throw FieldProblem("$path.$key",
            "$path.$key 应为 ${range.first}-${range.last} 的整数，实际收到 ${describe(raw)}")
    }

    private fun claim(value: Any, path: String) = finding(value, path, "text")

    private fun score(value: Any, path: String, maximum: Int): JSONObject {
        val obj = objectValue(value, path)
        val number = integer(obj, "score", path, 0..maximum)
        return finding(value, path, "basis").put("score", number)
    }

    private fun symmetry(value: Any, path: String): JSONObject {
        val obj = objectValue(value, path)
        val raw = required(obj, "score", "$path.score")
        val number = (ReportJson.scalar(raw) as? Number)?.toString()?.toBigDecimalOrNull()
        if (number == null || number < java.math.BigDecimal.ZERO || number > java.math.BigDecimal.TEN || number.stripTrailingZeros().scale() > 1)
            throw FieldProblem("$path.score", "$path.score 应为 0-10 的数字，最多一位小数，实际收到 ${describe(raw)}")
        val normalized = finding(value, path, "basis").put("score",
            if (number.stripTrailingZeros().scale() <= 0) number.intValueExact() else number)
        val ids = normalized.getJSONArray("evidence_ids")
        val cited = (0 until ids.length()).map { speakers.getValue(ids.getString(it)) }
        val self = cited.count { it == "我" }
        val others = cited.filterNot { it == "我" }
        if (self == 0 || others.isEmpty() || others.distinct().size != 1) throw FieldProblem("$path.evidence_ids",
            "$path.evidence_ids 应包含我方和同一对方的消息，实际有效引用为我方 $self 条、对方 ${others.size} 条、对方人数 ${others.distinct().size}")
        return normalized.put("effective_samples", integer(obj, "effective_samples", path, 1..minOf(self, others.size)))
    }

    private fun danger(value: Any, path: String): JSONArray {
        val list = value as? JSONArray ?: throw FieldProblem(path, "$path 应为数组，实际收到 ${describe(value)}")
        val kept = JSONArray()
        val dropped = mutableListOf<FieldProblem>()
        for (i in 0 until list.length()) {
            val itemPath = "$path[$i]"
            try {
                val item = finding(list.get(i), itemPath, "type", "basis", "severity")
                val raw = item.getString("severity")
                val level = when (raw.lowercase(Locale.ROOT)) {
                    "high", "高", "高风险", "高危" -> "high"
                    "medium", "中", "中风险", "中危" -> "medium"
                    "low", "低", "低风险", "低危" -> "low"
                    else -> throw FieldProblem("$itemPath.severity",
                        "$itemPath.severity 应为 high/medium/low 或高/中/低，实际收到 ${describe(raw)}")
                }
                kept.put(item.put("severity", level))
            } catch (problem: FieldProblem) { dropped += problem }
        }
        // All rejected signals must remain unknown; [] would incorrectly claim no danger.
        if (list.length() > 0 && kept.length() == 0) throw dropped.first()
        problems += dropped
        accepted += maxOf(1, kept.length())
        return kept
    }

    private fun describe(value: Any): String = when (value) {
        JSONObject.NULL -> "null"
        is JSONObject -> "对象"
        is JSONArray -> value.toString().replace(Regex("[\\p{Cc}\\p{Cf}]"), " ").take(120)
        is String -> JSONObject.quote(value.replace(Regex("[\\p{Cc}\\p{Cf}]"), " ").take(80))
        is Number, is Boolean -> value.toString()
        else -> "未知类型"
    }
}
