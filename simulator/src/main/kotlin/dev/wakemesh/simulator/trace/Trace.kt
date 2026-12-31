package dev.wakemesh.simulator.trace

import java.time.Instant

/**
 * JSON Lines trace. Values are aliases, numbers and synthetic message IDs: alarm names, payloads
 * and keys must never be passed here.
 */
class Trace(val enabled: Boolean) {
    private val written = ArrayList<String>()

    val lines: List<String> get() = written

    /** [corr] is the message or timer that started the chain of events. */
    inline fun event(time: Long, node: String, event: String, cause: String, corr: String, data: () -> List<Pair<String, Any?>>) {
        if (enabled) write(time, node, event, cause, corr, data())
    }

    fun header(vararg fields: Pair<String, Any?>) {
        if (enabled) written += json(listOf("trace" to FORMAT) + fields)
    }

    fun write(time: Long, node: String, event: String, cause: String, corr: String, data: List<Pair<String, Any?>>) {
        written += json(
            listOf(
                "seq" to written.size,
                "t" to time,
                "utc" to Instant.ofEpochMilli(time).toString(),
                "node" to node,
                "event" to event,
                "cause" to cause,
                "corr" to corr,
            ) + data,
        )
    }

    companion object {
        const val FORMAT = "wakemesh-sim/1"

        /** Value of a top-level field in a line written by this class. */
        fun field(line: String, name: String): String? =
            Regex("\"${Regex.escape(name)}\":(?:\"([^\"]*)\"|([^,}\\]]+))").find(line)
                ?.let { match -> match.groupValues[1].ifEmpty { match.groupValues[2] } }
    }
}

internal fun json(fields: List<Pair<String, Any?>>): String =
    fields.filter { it.second != null }.joinToString(",", "{", "}") { (name, value) -> "\"$name\":${jsonValue(value)}" }

private fun jsonValue(value: Any?): String = when (value) {
    null -> "null"
    is Number, is Boolean -> value.toString()
    is Iterable<*> -> value.joinToString(",", "[", "]", transform = ::jsonValue)
    else -> buildString {
        append('"')
        for (char in value.toString()) {
            when {
                char == '"' || char == '\\' -> append('\\').append(char)
                char < ' ' -> append("\\u%04x".format(char.code))
                else -> append(char)
            }
        }
        append('"')
    }
}
