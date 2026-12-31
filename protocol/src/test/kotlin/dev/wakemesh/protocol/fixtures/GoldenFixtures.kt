package dev.wakemesh.protocol.fixtures

import com.google.protobuf.ByteString
import com.google.protobuf.CodedOutputStream
import dev.wakemesh.protocol.EncodeResult
import dev.wakemesh.protocol.EnvelopeHeader
import dev.wakemesh.protocol.Payload
import dev.wakemesh.protocol.WireCodec
import dev.wakemesh.protocol.WireErrorCode
import dev.wakemesh.protocol.v1.Ack
import dev.wakemesh.protocol.v1.AlarmArmed
import dev.wakemesh.protocol.v1.AlarmUpsert
import dev.wakemesh.protocol.v1.Envelope
import dev.wakemesh.protocol.v1.OccurrenceAction
import java.io.ByteArrayOutputStream

/** Field number that WM/1 does not use, it stands for a field of a future minor. */
const val FUTURE_FIELD = 1000

class Golden(
    val name: String,
    val description: String,
    val bytes: ByteArray,
    /** Null when the frame must be accepted. */
    val error: Pair<WireErrorCode, String?>?,
    private val expected: Map<String, Any?>,
) {
    val file get() = "$name.bin"

    fun manifestEntry(): Map<String, Any?> = buildMap {
        put("name", name)
        put("file", file)
        put("description", description)
        put("size", bytes.size)
        put("hex", bytes.joinToString("") { "%02x".format(it) })
        if (error == null) {
            put("accepted", true)
        } else {
            put("accepted", false)
            put("error", mapOf("code" to error.first.name, "field" to error.second))
        }
        putAll(expected)
    }
}

/** Source of the committed fixtures. [main] writes them, GoldenFixturesTest only compares. */
object GoldenFixtures {
    private val codec = WireCodec()

    val all: List<Golden> = scenario() + compatibility() + negative()

    fun manifest(): String = toJson(
        linkedMapOf(
            "protocol" to "WM/1",
            "note" to "Frames are unprotected Envelope messages. 64-bit numbers are strings.",
            "ids" to linkedMapOf(
                "group" to Scenario.GROUP,
                "P" to Scenario.P,
                "B" to Scenario.B,
                "O" to Scenario.O,
                "alarm" to Scenario.ALARM,
            ),
            "fixtures" to all.map { it.manifestEntry() },
        ),
    ) + "\n"

    private fun scenario(): List<Golden> = with(Scenario) {
        listOf(
            valid("01-upsert-p-to-b", "P sends revision 42 to B", planHeader(1, P, B, PLANNED_AT), Payload.AlarmUpsert(upsert())),
            valid("02-upsert-p-to-o", "P sends revision 42 to O", planHeader(2, P, O, PLANNED_AT), Payload.AlarmUpsert(upsert())),
            valid("03-armed-b-0700", "B armed 07:00", planHeader(3, B, P, PLANNED_AT + 1000), Payload.AlarmArmed(armed(0, T0700))),
            valid("04-armed-o-0705", "O armed 07:05", planHeader(4, O, P, PLANNED_AT + 1000), Payload.AlarmArmed(armed(0, T0705))),
            valid("05-snooze-b-to-o", "Snooze at 07:01 until 07:11", header(5, B, O, T0701), Payload.AlarmSnooze(action(1, T0711))),
            valid(
                "06-ack-snooze-o-to-b",
                "O applied the snooze and armed 07:16",
                header(6, O, B, T0701 + 500),
                Payload.Ack(applied(messageId(5), T0716)),
            ),
            valid("07-dismiss-b-to-o", "Stop on B at 07:11", header(7, B, O, T0711 + 2000), Payload.AlarmDismiss(action(1))),
            valid(
                "08-ack-dismiss-o-to-b",
                "O applied the stop",
                header(8, O, B, T0711 + 2500),
                Payload.Ack(applied(messageId(7))),
            ),
        )
    }

    private fun compatibility(): List<Golden> {
        val header = Scenario.header(20, Scenario.B, Scenario.O, Scenario.T0711)
        val payload = Payload.AlarmDismiss(Scenario.action(1))
        val extended = payload.message.toByteString().concat(futureField())
        val envelope = Scenario.rawEnvelope(header, "ALARM_DISMISS", extended).setMinor(7).build()
        return listOf(
            Golden(
                "20-unknown-minor-field",
                "Minor 7 with field $FUTURE_FIELD in the envelope and in the payload, both must be kept",
                envelope.toByteArray() + futureField().toByteArray(),
                null,
                describe(envelope, payload),
            ),
        )
    }

    private fun negative(): List<Golden> = with(Scenario) {
        val header = header(30, B, O, T0711)
        val dismiss = Payload.AlarmDismiss(action(1))
        val future = Payload.AlarmUpsert(
            upsert().toBuilder().setSpec(spec().addRequiredCapabilities("future.capability")).build(),
        )
        listOf(
            invalid("30-unknown-major", "Major 2", rawEnvelope(header, dismiss).setMajor(2), WireErrorCode.UNSUPPORTED_VERSION, "major"),
            invalid(
                "31-required-capability",
                "The alarm needs a capability this version does not know",
                rawEnvelope(planHeader(31, P, B, PLANNED_AT), future),
                WireErrorCode.UNSUPPORTED_VERSION,
                "spec.required_capabilities",
            ),
            invalid(
                "32-unknown-kind",
                "Kind that WM/1 does not define",
                rawEnvelope(header, "ALARM_EXPLODE", ByteString.EMPTY),
                WireErrorCode.UNSUPPORTED_VERSION,
                "kind",
            ),
            Golden(
                "33-truncated",
                "Frame 07 without its last 10 bytes",
                scenario().single { it.name.startsWith("07") }.bytes.let { it.copyOf(it.size - 10) },
                WireErrorCode.MALFORMED to null,
                emptyMap(),
            ),
            invalid(
                "34-bad-uuid",
                "sender_id is an alias, not a UUID",
                rawEnvelope(header, dismiss).setSenderId("B"),
                WireErrorCode.INVALID_FIELD,
                "sender_id",
            ),
            invalid(
                "35-dismiss-with-resume",
                "resume_utc_ms is forbidden in ALARM_DISMISS",
                rawEnvelope(header, Payload.AlarmDismiss(action(1, T0711))),
                WireErrorCode.INVALID_FIELD,
                "resume_utc_ms",
            ),
            invalid(
                "36-snooze-without-resume",
                "resume_utc_ms is required in ALARM_SNOOZE",
                rawEnvelope(header, Payload.AlarmSnooze(action(1))),
                WireErrorCode.INVALID_FIELD,
                "resume_utc_ms",
            ),
        )
    }

    private fun valid(name: String, description: String, header: EnvelopeHeader, payload: Payload): Golden {
        val bytes = when (val result = codec.encode(header, payload)) {
            is EncodeResult.Encoded -> result.bytes
            is EncodeResult.Rejected -> error("$name: ${result.error}")
        }
        return Golden(name, description, bytes, null, describe(Scenario.rawEnvelope(header, payload).build(), payload))
    }

    private fun invalid(name: String, description: String, envelope: Envelope.Builder, code: WireErrorCode, field: String) =
        Golden(name, description, envelope.build().toByteArray(), code to field, emptyMap())

    private fun futureField(): ByteString {
        val out = ByteArrayOutputStream()
        CodedOutputStream.newInstance(out).apply {
            writeString(FUTURE_FIELD, "future")
            flush()
        }
        return ByteString.copyFrom(out.toByteArray())
    }

    private fun describe(envelope: Envelope, payload: Payload): Map<String, Any?> = linkedMapOf(
        "envelope" to linkedMapOf(
            "major" to envelope.major,
            "minor" to envelope.minor,
            "groupId" to envelope.groupId,
            "senderId" to envelope.senderId,
            "recipientId" to envelope.recipientId,
            "messageId" to envelope.messageId,
            "membershipEpoch" to envelope.membershipEpoch,
            "sentUtcMs" to envelope.sentUtcMs,
            "expiresUtcMs" to envelope.expiresUtcMs,
            "kind" to envelope.kind,
        ),
        "payload" to when (payload) {
            is Payload.AlarmUpsert -> describe(payload.message)
            is Payload.AlarmArmed -> describe(payload.message)
            is Payload.AlarmSnooze -> describe(payload.message)
            is Payload.AlarmDismiss -> describe(payload.message)
            is Payload.Ack -> describe(payload.message)
            else -> error("no JSON form for ${payload.kind}")
        },
    )

    private fun describe(upsert: AlarmUpsert) = linkedMapOf(
        "spec" to linkedMapOf(
            "alarmId" to upsert.spec.alarmId,
            "revision" to upsert.spec.revision,
            "writerId" to upsert.spec.writerId,
            "enabled" to upsert.spec.enabled,
            "zoneId" to upsert.spec.zoneId,
            "localTime" to upsert.spec.localTime,
            "weekdays" to upsert.spec.weekdaysList.toList(),
            "unknownPolicy" to upsert.spec.unknownPolicy,
            "snoozeSec" to upsert.spec.snoozeSec,
            "targets" to upsert.spec.targetsList.map {
                linkedMapOf("deviceId" to it.deviceId, "offsetSec" to it.offsetSec, "presence" to it.presence)
            },
        ),
        "occurrences" to upsert.occurrencesList.map {
            linkedMapOf("occurrenceId" to it.occurrenceId, "baseUtcMs" to it.baseUtcMs, "skipped" to it.skipped)
        },
    )

    private fun describe(armed: AlarmArmed) = linkedMapOf(
        "alarmId" to armed.alarmId,
        "occurrenceId" to armed.occurrenceId,
        "revision" to armed.revision,
        "round" to armed.round,
        "triggerUtcMs" to armed.triggerUtcMs,
    )

    private fun describe(action: OccurrenceAction) = buildMap {
        put("occurrenceId", action.occurrenceId)
        put("planRevision", action.planRevision)
        put("round", action.round)
        if (action.hasResumeUtcMs()) put("resumeUtcMs", action.resumeUtcMs)
    }

    private fun describe(ack: Ack) = buildMap {
        put("inReplyTo", ack.inReplyTo)
        put("result", ack.result)
        if (ack.hasArmedUtcMs()) put("armedUtcMs", ack.armedUtcMs)
        put("revision", ack.revision)
    }
}
