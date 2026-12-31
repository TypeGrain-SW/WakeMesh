package dev.wakemesh.protocol.fixtures

/** Minimal deterministic JSON writer: two-space indent, insertion order, LF. */
internal fun toJson(value: Any?, indent: String = ""): String {
    val inner = "$indent  "
    return when (value) {
        null -> "null"
        is Boolean, is Int -> value.toString()
        // RFC section 8: 64-bit numbers are strings in JSON.
        is Long -> "\"$value\""
        is String -> quote(value)
        is List<*> ->
            if (value.all { it is Int }) {
                value.joinToString(", ", "[", "]")
            } else {
                value.joinToString(",\n", "[\n", "\n$indent]") { inner + toJson(it, inner) }
            }
        is Map<*, *> ->
            value.entries.joinToString(",\n", "{\n", "\n$indent}") { (key, item) ->
                "$inner${quote(key.toString())}: ${toJson(item, inner)}"
            }
        else -> error("unsupported JSON value ${value::class}")
    }
}

private fun quote(text: String): String {
    require(text.all { it in ' '..'~' && it != '"' && it != '\\' }) { "only plain ASCII is supported" }
    return "\"$text\""
}
