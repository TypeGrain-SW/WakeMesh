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
import dev.wakemesh.protocol.v1.Membership
import dev.wakemesh.protocol.v1.MembershipDocument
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
            valid(
                "09-membership-p-to-b",
                "P sends composition 2 to B, the signature is synthetic",
                planHeader(9, P, B, PLANNED_AT).copy(membershipEpoch = 2),
                Payload.Membership(membership()),
            ),
            valid(
                "10-upsert-skip-revisions",
                "Repeated plan 42: skip 43 of the first date is cancelled by 44, the second date is skipped by 45",
                planHeader(10, P, B, PLANNED_AT),
                Payload.AlarmUpsert(upsertWithSkips()),
            ),
            valid(
                "11-upsert-moved-later",
                "Plan 44 at 09:00: revision 43 moved it from 07:00, so a Stop of revision 42 does not end the new ring",
                planHeader(11, P, B, T0711),
                Payload.AlarmUpsert(movedUpsert()),
            ),
            valid(
                "12-upsert-date-not-moved",
                "Plan 44: revision 43 moved all dates but the first one, so a Stop of revision 42 ends the ring of that date",
                planHeader(12, P, B, T0711),
                Payload.AlarmUpsert(movedByDateUpsert()),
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
            invalid(
                "37-skip-revision-zero",
                "An explicit zero is not the same as a missing skip_revision",
                rawEnvelope(
                    planHeader(37, P, B, PLANNED_AT),
                    Payload.AlarmUpsert(
                        upsert().toBuilder().apply { setOccurrences(0, getOccurrences(0).toBuilder().setSkipRevision(0)) }.build(),
                    ),
                ),
                WireErrorCode.INVALID_FIELD,
                "occurrences[0].skip_revision",
            ),
            invalid(
                "38-membership-without-signature",
                "A composition is never accepted without the signature of the owner",
                rawEnvelope(planHeader(38, P, B, PLANNED_AT), Payload.Membership(membership().toBuilder().clearSignature().build())),
                WireErrorCode.INVALID_FIELD,
                "signature",
            ),
            invalid(
                "39-moved-revision-newer-than-plan",
                "A plan cannot repeat a move that comes after it",
                rawEnvelope(planHeader(39, P, B, T0711), Payload.AlarmUpsert(movedUpsert(revision = 43, movedRevision = 44))),
                WireErrorCode.INVALID_FIELD,
                "spec.moved_revision",
            ),
            invalid(
                "40-date-moved-after-plan",
                "A date cannot be moved after the last move of the alarm",
                rawEnvelope(planHeader(40, P, B, T0711), Payload.AlarmUpsert(movedByDateUpsert(firstMoved = 44))),
                WireErrorCode.INVALID_FIELD,
                "occurrences[0].moved_revision",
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
            is Payload.Membership -> describe(payload.message)
            is Payload.Ack -> describe(payload.message)
            else -> error("no JSON form for ${payload.kind}")
        },
    )

    private fun describe(upsert: AlarmUpsert) = linkedMapOf(
        "spec" to listOfNotNull(
            "alarmId" to upsert.spec.alarmId,
            "revision" to upsert.spec.revision,
            if (upsert.spec.hasMovedRevision()) "movedRevision" to upsert.spec.movedRevision else null,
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
        ).toMap(),
        "occurrences" to upsert.occurrencesList.map {
            buildMap {
                put("occurrenceId", it.occurrenceId)
                put("baseUtcMs", it.baseUtcMs)
                put("skipped", it.skipped)
                if (it.hasSkipRevision()) put("skipRevision", it.skipRevision)
                if (it.hasMovedRevision()) put("movedRevision", it.movedRevision)
            }
        },
    )

    /** [Membership.getDocument] is what the owner signs; its parsed form is only for the reader. */
    private fun describe(membership: Membership): Map<String, Any?> {
        val document = MembershipDocument.parseFrom(membership.document)
        return linkedMapOf(
            "documentHex" to hex(membership.document),
            "signatureHex" to hex(membership.signature),
            "document" to linkedMapOf(
                "groupId" to document.groupId,
                "epoch" to document.epoch,
                "ownerId" to document.ownerId,
                "members" to document.membersList.map {
                    linkedMapOf(
                        "deviceId" to it.deviceId,
                        "role" to it.role,
                        "rights" to it.rightsList.toList(),
                        "tlsKeyHex" to hex(it.tlsKey),
                        "signKeyHex" to hex(it.signKey),
                        "hpkeKeyHex" to hex(it.hpkeKey),
                    )
                },
            ),
        )
    }

    private fun hex(bytes: ByteString) = bytes.joinToString("") { "%02x".format(it) }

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
