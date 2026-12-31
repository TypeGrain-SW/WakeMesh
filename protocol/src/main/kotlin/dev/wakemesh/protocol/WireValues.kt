package dev.wakemesh.protocol

import dev.wakemesh.protocol.v1.Ack
import kotlin.enums.enumEntries

// Closed sets of strings in WM/1 payloads. The constant name is the wire value.

enum class AckResult { APPLIED, DUPLICATE, STALE, REJECTED, FAILED }

enum class AckReason {
    FORBIDDEN,
    EXPIRED,
    WRONG_EPOCH,
    INVALID_STATE,
    UNSUPPORTED_VERSION,
    CLOCK_SKEW,
    EXACT_ALARM_DENIED,
    STORAGE_ERROR,
}

enum class DeviceRole { PHONE, BEDROOM, OFFICE }

/** Rights in a composition. The owner needs none of them. */
enum class MemberRight { CONTROL_ACTIVE }

enum class PowerMode { EXTERNAL_POWER, BATTERY_BACKUP, LOW_POWER, EMERGENCY, THERMAL_PROTECTION, UNKNOWN }

enum class Readiness { READY, NOT_READY, UNKNOWN }

enum class TargetPresence { ALWAYS, HOME_ONLY, AWAY_ONLY }

enum class UnknownPolicy { RING, SILENT }

enum class AudioState { STARTING, PLAYING, FAILED }

enum class PresenceState {
    HOME_CONFIRMED,
    HOME_PROBABLE,
    OFFLINE_HOME,
    LEAVING,
    RETURNING,
    AWAY_CONFIRMED,
    UNKNOWN,
}

enum class OutcomeState { SNOOZED, DISMISSED, SKIPPED, MISSED, TIMED_OUT, SUPPRESSED }

/** Returns the constant for a wire string, or null when this version does not know it. */
inline fun <reified E : Enum<E>> wireValueOrNull(value: String): E? =
    enumEntries<E>().firstOrNull { it.name == value }

/**
 * True only when the original action was applied. A DUPLICATE with a reason repeats an earlier
 * failure and must not turn into a success.
 */
val Ack.confirmsApplied: Boolean
    get() = when (wireValueOrNull<AckResult>(result)) {
        AckResult.APPLIED -> true
        AckResult.DUPLICATE -> reason.isEmpty()
        else -> false
    }

/**
 * Result of the first copy when this is a DUPLICATE, otherwise null. A refusal always has a reason, so
 * an empty reason means APPLIED. A copy of a STALE message is answered with STALE.
 */
val Ack.duplicateOf: AckResult?
    get() = when {
        result != AckResult.DUPLICATE.name -> null
        confirmsApplied -> AckResult.APPLIED
        else -> AckResult.REJECTED
    }
