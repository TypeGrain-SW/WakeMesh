package dev.wakemesh.domain.publicapi

/**
 * Everything a locked station may show. Core builds this value from an allow list (RFC 13).
 *
 * Never add alarm names, alarm or occurrence IDs, room names, presence, network details or
 * diagnostics here: the type itself is the privacy boundary for locked screens and IPC.
 */
data class PublicStationState(
    val mode: PublicMode,
    val readiness: PublicReadiness,
    val batteryPercent: Int?,
    val externalPower: Boolean?,
    val ringing: PublicRinging? = null,
    val snoozedUntilUtcMs: Long? = null,
    /** Null unless the owner allowed showing the next alarm time on the locked screen. */
    val nextAlarmUtcMs: Long? = null,
) {
    init {
        require(batteryPercent == null || batteryPercent in 0..100) { "batteryPercent out of range" }
        require((mode == PublicMode.RINGING) == (ringing != null)) { "ringing is set only in RINGING" }
        require((mode == PublicMode.SNOOZED) == (snoozedUntilUtcMs != null)) {
            "snoozedUntilUtcMs is set only in SNOOZED"
        }
    }
}

enum class PublicMode { AMBIENT, RINGING, SNOOZED }

/** UNKNOWN is distinct from NOT_READY: missing information must not look like a failure or success. */
enum class PublicReadiness {
    READY,
    NOT_READY,

    /** The station can ring, and it has nothing to ring for. */
    NOTHING_PLANNED,
    UNKNOWN,
}

data class PublicRinging(
    /** Opaque and valid only for the current ring. It must not be derived from an occurrence ID. */
    val token: String,
    val allowedActions: Set<PublicAction>,
    val snoozeSec: Int,
) {
    init {
        require(token.isNotBlank()) { "token is blank" }
        require(snoozeSec > 0) { "snoozeSec must be positive" }
    }
}

enum class PublicAction { STOP, SNOOZE }

enum class PublicActionResult {
    APPLIED,

    /** Applied here, but another station has not confirmed and may still ring (R4). */
    APPLIED_PARTIAL_DELIVERY,
    STALE,
    AUTH_REQUIRED,
    FAILED,
}
