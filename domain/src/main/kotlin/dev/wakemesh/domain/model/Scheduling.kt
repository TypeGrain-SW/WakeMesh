package dev.wakemesh.domain.model

import java.net.URLEncoder

enum class TriggerPurpose { RING, DAWN, CHECK }

/** Identity of one system timer. Arming an equal key replaces the previous timer. */
data class TriggerKey(
    val deviceId: DeviceId,
    val occurrenceId: OccurrenceId,
    val planRevision: Long,
    val round: Int,
    val purpose: TriggerPurpose = TriggerPurpose.RING,
) {
    /** Unique data URI for the PendingIntent; extras do not make an intent unique. */
    fun toUri(): String = "wakemesh://trigger/${encode(deviceId.value)}/${encode(occurrenceId.alarmId.value)}/" +
        "${occurrenceId.date}/$planRevision/$round/${purpose.name}"

    private fun encode(text: String) = URLEncoder.encode(text, "UTF-8")
}

/** Everything the platform needs to arm a timer, without private content. */
data class LocalPlan(val key: TriggerKey, val triggerUtcMs: Long, val soundProfile: String)

enum class ArmFailure { EXACT_ALARM_DENIED, STORAGE_ERROR, SCHEDULER_ERROR }

/** Result of a platform arm call. Only [Armed] with the expected time makes a plan ready. */
sealed interface ArmResult {
    data class Armed(val triggerUtcMs: Long) : ArmResult
    data class Failed(val failure: ArmFailure) : ArmResult
}
