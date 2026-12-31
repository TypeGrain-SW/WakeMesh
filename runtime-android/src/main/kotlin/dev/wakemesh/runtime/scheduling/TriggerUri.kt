package dev.wakemesh.runtime.scheduling

import dev.wakemesh.domain.model.AlarmId
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.OccurrenceId
import dev.wakemesh.domain.model.TriggerKey
import dev.wakemesh.domain.model.TriggerPurpose
import java.net.URLDecoder
import java.time.LocalDate
import java.time.format.DateTimeParseException

/** Reads the identity written by [TriggerKey.toUri]. */
object TriggerUri {
    private const val PREFIX = "wakemesh://trigger/"
    private const val PARTS = 6

    /** Null for anything that [TriggerKey.toUri] cannot produce. */
    fun parse(uri: String): TriggerKey? {
        if (!uri.startsWith(PREFIX)) return null
        val parts = uri.removePrefix(PREFIX).split('/')
        if (parts.size != PARTS) return null
        val key = try {
            TriggerKey(
                deviceId = DeviceId(decode(parts[0])),
                occurrenceId = OccurrenceId(AlarmId(decode(parts[1])), LocalDate.parse(parts[2])),
                planRevision = parts[3].toLong(),
                round = parts[4].toInt(),
                purpose = TriggerPurpose.valueOf(parts[5]),
            )
        } catch (_: IllegalArgumentException) {
            return null
        } catch (_: DateTimeParseException) {
            return null
        }
        return key.takeIf { it.toUri() == uri }
    }

    private fun decode(text: String) = URLDecoder.decode(text, "UTF-8")
}
