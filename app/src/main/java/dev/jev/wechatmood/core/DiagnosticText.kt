package dev.jev.wechatmood.core

object DiagnosticText {
    fun mask(secret: String): String = when {
        secret == "[REDACTED]" || '…' in secret -> secret
        secret.length <= 8 -> "[REDACTED]"
        else -> secret.take(4) + "…" + secret.takeLast(4)
    }

    fun sanitize(text: String, secrets: Collection<String> = emptyList()): String {
        var result = text
        secrets.filter { it.isNotBlank() }.sortedByDescending { it.length }.forEach {
            result = result.replace(it, mask(it))
        }
        result = result.replace(Regex("(?i)(Bearer\\s+)([^\\s\"',;]+)")) {
            it.groupValues[1] + mask(it.groupValues[2])
        }
        result = result.replace(Regex("(?i)([\"']?(?:api[_-]?key|x-api-key|access[_-]?token|token|authorization)[\"']?\\s*[:=]\\s*[\"']?(?:Bearer\\s+)?)([^\\s\"'&,\\}]+)")) {
            it.groupValues[1] + mask(it.groupValues[2])
        }
        return result
    }

    fun failure(code: String, error: Throwable): String = "[$code] ${error.stackTraceToString()}"
}
