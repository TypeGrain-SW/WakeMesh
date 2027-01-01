package dev.wakemesh.protocol

import dev.wakemesh.protocol.fixtures.Scenario
import dev.wakemesh.protocol.v1.AlarmSpec
import dev.wakemesh.protocol.v1.AlarmUpsert
import dev.wakemesh.protocol.v1.Envelope
import dev.wakemesh.protocol.v1.Occurrence
import dev.wakemesh.protocol.v1.ProtocolVersion
import dev.wakemesh.protocol.v1.SnapshotRecord
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory

class ValidatorTest {
    private val codec = WireCodec()

    private fun decode(payload: Payload) =
        codec.decode(Scenario.rawEnvelope(Samples.header, payload).build().toByteArray())

    private fun refuses(name: String, field: String, payload: Payload): DynamicTest = dynamicTest("$field: $name") {
        val error = (decode(payload) as? DecodeResult.Rejected)?.error ?: error("accepted")
        assertError(WireErrorCode.INVALID_FIELD, field, error)
    }

    private fun accepts(name: String, payload: Payload): DynamicTest = dynamicTest("accepts $name") {
        assertEquals(payload, (decode(payload) as? DecodeResult.Decoded)?.payload, decode(payload).toString())
    }

    private fun envelope(name: String, field: String, change: Envelope.Builder.() -> Unit) = dynamicTest("$field: $name") {
        val builder = Scenario.rawEnvelope(Samples.header, Payload.AlarmDismiss(Scenario.action(0))).apply(change)
        assertError(WireErrorCode.INVALID_FIELD, field, codec.rejected(builder.build().toByteArray()))
    }

    private fun spec(change: AlarmSpec.Builder.() -> Unit) =
        Payload.AlarmUpsert(Scenario.upsert().toBuilder().setSpec(Scenario.spec().apply(change)).build())

    private fun oneShot(date: String) = Payload.AlarmUpsert(
        Scenario.upsert().toBuilder()
            .setSpec(Scenario.spec().clearWeekdays().setOneShotDate(date))
            .clearOccurrences()
            .addOccurrences(Scenario.occurrence("2026-12-31", Scenario.T0700))
            .build(),
    )

    private fun occurrences(vararg items: Pair<String, Long>) = Payload.AlarmUpsert(
        Scenario.upsert().toBuilder()
            .clearOccurrences()
            .addAllOccurrences(items.map { (date, base) -> Scenario.occurrence(date, base) })
            .build(),
    )

    @TestFactory
    fun `envelope fields`() = listOf(
        envelope("missing", "group_id") { clearGroupId() },
        envelope("upper case", "group_id") { setGroupId("ABCDEF00-0000-4000-8000-000000000001") },
        envelope("without dashes", "sender_id") { setSenderId("20000000000040008000000000000002") },
        envelope("trailing newline", "sender_id") { setSenderId("${Scenario.B}\n") },
        envelope("non-ASCII digits", "sender_id") { setSenderId(Scenario.B.replace('2', '\u0662')) },
        envelope("missing", "recipient_id") { clearRecipientId() },
        envelope("equal to the sender", "recipient_id") { setRecipientId(senderId) },
        envelope("missing", "message_id") { clearMessageId() },
        envelope("missing", "membership_epoch") { clearMembershipEpoch() },
        envelope("over 2^63", "membership_epoch") { setMembershipEpoch(-1) },
        envelope("missing", "sent_utc_ms") { clearSentUtcMs() },
        envelope("overflow", "expires_utc_ms") { setExpiresUtcMs(Long.MAX_VALUE) },
        envelope("not after sent", "expires_utc_ms") { setExpiresUtcMs(sentUtcMs) },
        envelope("too long", "expires_utc_ms") { setExpiresUtcMs(sentUtcMs + Wm1.MAX_LIFETIME_MS + 1) },
        envelope("missing", "kind") { clearKind() },
    )

    @TestFactory
    fun `alarm spec`() = listOf(
        refuses("missing", "spec", Payload.AlarmUpsert(Scenario.upsert().toBuilder().clearSpec().build())),
        refuses("alias", "spec.alarm_id", spec { setAlarmId("morning-work") }),
        refuses("zero", "spec.revision", spec { setRevision(0) }),
        refuses("missing", "spec.writer_id", spec { clearWriterId() }),
        refuses("missing", "spec.enabled", spec { clearEnabled() }),
        refuses("offset", "spec.zone_id", spec { setZoneId("+02:00") }),
        refuses("prefixed offset", "spec.zone_id", spec { setZoneId("UTC+2") }),
        refuses("unknown", "spec.zone_id", spec { setZoneId("Asia/Atlantis") }),
        refuses("24:00", "spec.local_time", spec { setLocalTime("24:00") }),
        refuses("seconds", "spec.local_time", spec { setLocalTime("07:00:00") }),
        refuses("no schedule", "spec.one_shot_date", spec { clearWeekdays() }),
        refuses("both schedules", "spec.one_shot_date", spec { setOneShotDate("2026-12-31") }),
        refuses("30 February", "spec.one_shot_date", oneShot("2026-02-30")),
        refuses("basic format", "spec.one_shot_date", oneShot("20261231")),
        refuses("zero", "spec.weekdays", spec { addWeekdays(0) }),
        refuses("eight", "spec.weekdays", spec { addWeekdays(8) }),
        refuses("repeated", "spec.weekdays", spec { addWeekdays(7) }),
        refuses("unknown", "spec.unknown_policy", spec { setUnknownPolicy("ring") }),
        refuses("zero", "spec.snooze_sec", spec { setSnoozeSec(0) }),
        refuses("over 15 minutes", "spec.snooze_sec", spec { setSnoozeSec(901) }),
        refuses("none", "spec.targets", spec { clearTargets() }),
        refuses("repeated", "spec.targets", spec { addTargets(Scenario.target(Scenario.O, 0, "ALWAYS")) }),
        refuses("alias", "spec.targets[0].device_id", spec { setTargets(0, Scenario.target("P", 0, "ALWAYS")) }),
        refuses("over 2 h", "spec.targets[1].offset_sec", spec { setTargets(1, Scenario.target(Scenario.B, 7201, "ALWAYS")) }),
        refuses("negative", "spec.targets[1].offset_sec", spec { setTargets(1, Scenario.target(Scenario.B, -1, "ALWAYS")) }),
        refuses("unknown", "spec.targets[2].presence", spec { setTargets(2, Scenario.target(Scenario.O, 0, "MAYBE")) }),
        refuses("badly formed", "spec.required_capabilities", spec { addRequiredCapabilities("") }),
        accepts("one-shot alarm", oneShot("2026-12-31")),
        accepts("limits", spec { setSnoozeSec(900).setTargets(2, Scenario.target(Scenario.O, 7200, "AWAY_ONLY")) }),
        accepts("disabled alarm", spec { setEnabled(false) }),
    )

    @TestFactory
    fun `occurrence list`() = listOf(
        refuses("bad date", "occurrences[0].occurrence_id", occurrences("2026-13-01" to Scenario.T0700)),
        refuses("Friday", "occurrences[0].occurrence_id", occurrences("2027-01-01" to Scenario.T0700)),
        refuses("other one-shot date", "occurrences[0].occurrence_id", oneShot("2027-01-01")),
        refuses("another alarm", "occurrences[0].occurrence_id", spec { setAlarmId(Samples.OTHER_ALARM) }),
        refuses("another day", "occurrences[0].base_utc_ms", occurrences("2026-12-31" to Scenario.T0700 + 172_800_000)),
        refuses("missing", "occurrences[0].base_utc_ms", occurrences("2026-12-31" to 0L)),
        refuses(
            "repeated",
            "occurrences",
            occurrences("2026-12-31" to Scenario.T0700, "2026-12-31" to Scenario.T0705),
        ),
        refuses(
            "too many",
            "occurrences",
            occurrences(*Array(Wm1.MAX_OCCURRENCES + 1) { "2026-12-31" to Scenario.T0700 }),
        ),
        accepts("empty horizon", occurrences()),
    )

    @TestFactory
    fun `skip revision of a label`(): List<DynamicTest> {
        fun first(change: Occurrence.Builder.() -> Unit) = Scenario.upsert().toBuilder()
            .apply { setOccurrences(0, getOccurrences(0).toBuilder().apply(change)) }.build()
        fun snapshot(upsert: AlarmUpsert) = Payload.Snapshot(
            Samples.snapshot().clearRecords().addRecords(SnapshotRecord.newBuilder().setAlarm(upsert)).build(),
        )
        val zero = first { setSkipRevision(0) }
        return listOf(
            refuses("explicit zero", "occurrences[0].skip_revision", Payload.AlarmUpsert(zero)),
            refuses("over 2^63", "occurrences[0].skip_revision", Payload.AlarmUpsert(first { setSkipRevision(-1) })),
            refuses("in a snapshot", "records[0].alarm.occurrences[0].skip_revision", snapshot(zero)),
            accepts("skip without a revision", Payload.AlarmUpsert(first { setSkipped(true) })),
            accepts("set and cancelled skips", Payload.AlarmUpsert(Scenario.upsertWithSkips())),
            accepts("set and cancelled skips in a snapshot", snapshot(Scenario.upsertWithSkips())),
        )
    }

    @TestFactory
    fun `revision of the last move`() = listOf(
        refuses("explicit zero", "spec.moved_revision", spec { setMovedRevision(0) }),
        refuses("over 2^63", "spec.moved_revision", spec { setMovedRevision(-1) }),
        refuses("newer than the plan", "spec.moved_revision", spec { setMovedRevision(Scenario.REVISION + 1) }),
        accepts("this revision", spec { setMovedRevision(Scenario.REVISION) }),
        accepts("an earlier revision", Payload.AlarmUpsert(Scenario.movedUpsert())),
        accepts("no move", Payload.AlarmUpsert(Scenario.upsert())),
        refuses("date over 2^63", "occurrences[0].moved_revision", Payload.AlarmUpsert(Scenario.movedByDateUpsert(-1))),
        refuses("date newer than the last move", "occurrences[0].moved_revision", Payload.AlarmUpsert(Scenario.movedByDateUpsert(44))),
        accepts("date moved by the last move", Payload.AlarmUpsert(Scenario.movedByDateUpsert(43))),
        accepts("date moved earlier", Payload.AlarmUpsert(Scenario.movedByDateUpsert(1))),
        accepts("date never moved", Payload.AlarmUpsert(Scenario.movedByDateUpsert())),
    )

    @Test
    fun `a missing skip revision stays missing`() {
        val decoded = decode(Payload.AlarmUpsert(Scenario.upsertWithSkips())) as DecodeResult.Decoded
        val labels = (decoded.payload as Payload.AlarmUpsert).message.occurrencesList
        assertEquals(listOf(true, true, false), labels.take(3).map { it.hasSkipRevision() })
        assertEquals(listOf(false to 44L, true to 45L), labels.take(2).map { it.skipped to it.skipRevision })
    }

    @TestFactory
    fun `membership message`() = listOf(
        refuses("missing", "document", Payload.Membership(Scenario.membership().toBuilder().clearDocument().build())),
        refuses("missing", "signature", Payload.Membership(Scenario.membership().toBuilder().clearSignature().build())),
        refuses("over the limit", "document", Payload.Membership(Scenario.membership(Scenario.key(0, Wm1.MAX_MEMBERSHIP_BYTES + 1)))),
        refuses(
            "over the limit",
            "signature",
            Payload.Membership(Scenario.membership().toBuilder().setSignature(Scenario.key(0, Wm1.MAX_SIGNATURE_BYTES + 1)).build()),
        ),
        // The content is checked only after the signature, see MembershipTest.
        accepts("opaque document", Payload.Membership(Scenario.membership(Scenario.key(0, 5)))),
    )

    @TestFactory
    fun `actions and receipts of a target`() = listOf(
        refuses("alias", "occurrence_id", Payload.AlarmDismiss(Scenario.action(0).toBuilder().setOccurrenceId("morning-work/2026-12-31").build())),
        refuses("missing", "plan_revision", Payload.AlarmDismiss(Scenario.action(0).toBuilder().clearPlanRevision().build())),
        refuses("over the limit", "round", Payload.AlarmDismiss(Scenario.action(4))),
        refuses("present", "resume_utc_ms", Payload.AlarmDismiss(Scenario.action(1, Scenario.T0711))),
        refuses("explicit zero", "resume_utc_ms", Payload.AlarmDismiss(Scenario.action(1, 0))),
        refuses("zero", "round", Payload.AlarmSnooze(Scenario.action(0, Scenario.T0711))),
        refuses("over the limit", "round", Payload.AlarmSnooze(Scenario.action(4, Scenario.T0711))),
        refuses("missing", "resume_utc_ms", Payload.AlarmSnooze(Scenario.action(1))),
        refuses("zero", "resume_utc_ms", Payload.AlarmSnooze(Scenario.action(1, 0))),
        refuses("present", "from_offset_sec", Payload.AlarmDismiss(Scenario.action(1).toBuilder().setFromOffsetSec(300).build())),
        refuses("over the limit", "from_offset_sec", Payload.AlarmSnooze(Scenario.action(1, Scenario.T0711).toBuilder().setFromOffsetSec(7_201).build())),
        accepts("largest delay", Payload.AlarmSnooze(Scenario.action(1, Scenario.T0711).toBuilder().setFromOffsetSec(7_200).build())),
        refuses("another alarm", "occurrence_id", Payload.AlarmArmed(Scenario.armed(0, 1).toBuilder().setAlarmId(Samples.OTHER_ALARM).build())),
        refuses("missing", "trigger_utc_ms", Payload.AlarmArmed(Scenario.armed(0, 0))),
        refuses("unknown", "audio_state", Payload.AlarmTriggered(Samples.triggered().setAudioState("LOUD").build())),
        refuses("missing", "skip", Payload.AlarmSkip(Samples.skip().clearSkip().build())),
        refuses("missing", "revision", Payload.AlarmDelete(Samples.delete().clearRevision().build())),
        accepts("last round", Payload.AlarmSnooze(Scenario.action(3, Scenario.T0711))),
    )

    @TestFactory
    fun `acknowledgements`() = listOf(
        refuses("unknown", "result", Payload.Ack(Samples.ack("OK").build())),
        refuses("unknown", "reason", Payload.Ack(Samples.ack("REJECTED", "BORED").build())),
        refuses("missing", "reason", Payload.Ack(Samples.ack("REJECTED").build())),
        refuses("missing", "reason", Payload.Error(Samples.ack("FAILED").build())),
        refuses("with APPLIED", "reason", Payload.Ack(Samples.ack("APPLIED", "EXPIRED").build())),
        refuses("success in ERROR", "result", Payload.Error(Samples.ack("APPLIED").build())),
        refuses("own id", "in_reply_to", Payload.Ack(Samples.ack("APPLIED").setInReplyTo(Samples.header.messageId).build())),
        refuses(
            "with a failure",
            "armed_utc_ms",
            Payload.Ack(Samples.ack("FAILED", "EXACT_ALARM_DENIED").setArmedUtcMs(Scenario.T0700).build()),
        ),
        accepts("duplicate of a failure", Payload.Ack(Samples.ack("DUPLICATE", "STORAGE_ERROR").build())),
        accepts("stale", Payload.Ack(Samples.ack("STALE").build())),
    )

    @Test
    fun `duplicate of a failure is not a success`() {
        val outcomes = listOf("APPLIED" to "", "DUPLICATE" to "", "DUPLICATE" to "STORAGE_ERROR", "STALE" to "", "FAILED" to "EXPIRED")
            .map { (result, reason) -> Samples.ack(result, reason).build().confirmsApplied }
        assertEquals(listOf(true, true, false, false, false), outcomes)
    }

    @Test
    fun `a duplicate tells the result of the first copy`() {
        val originals = listOf("DUPLICATE" to "", "DUPLICATE" to "FORBIDDEN", "APPLIED" to "", "STALE" to "", "REJECTED" to "FORBIDDEN")
            .map { (result, reason) -> Samples.ack(result, reason).build().duplicateOf }
        assertEquals(listOf(AckResult.APPLIED, AckResult.REJECTED, null, null, null), originals)
    }

    @TestFactory
    fun `status, presence and hello`() = listOf(
        refuses("missing", "seq", Payload.Heartbeat(Samples.status().clearSeq().build())),
        refuses("unknown", "power_mode", Payload.Heartbeat(Samples.status().setPowerMode("SOLAR").build())),
        refuses("unknown", "readiness", Payload.DeviceStatus(Samples.status().setReadiness("MAYBE").build())),
        accepts("device that never synchronized", Payload.DeviceStatus(Samples.status().clearLastSyncUtcMs().build())),
        refuses("alias", "owner_id", Payload.PresenceUpdate(Samples.presence().setOwnerId("P").build())),
        refuses("unknown", "state", Payload.PresenceUpdate(Samples.presence().setState("HOME").build())),
        refuses("not after observed", "valid_until_utc_ms", Payload.PresenceUpdate(Samples.presence().setValidUntilUtcMs(Scenario.T0700).build())),
        refuses("missing", "supported_versions", Payload.Hello(Samples.hello().clearSupportedVersions().build())),
        refuses(
            "repeated major",
            "supported_versions",
            Payload.Hello(Samples.hello().addSupportedVersions(ProtocolVersion.newBuilder().setMajor(1).setMinor(2)).build()),
        ),
        refuses("unknown", "device_role", Payload.Hello(Samples.hello().setDeviceRole("KITCHEN").build())),
        refuses("missing", "epoch", Payload.Hello(Samples.hello().clearEpoch().build())),
    )

    @TestFactory
    fun `sync and snapshot`() = listOf(
        refuses("repeated", "revision_vector", Payload.SyncRequest(Samples.syncRequest().addRevisionVector(Samples.syncRequest().getRevisionVector(0)).build())),
        refuses("bad", "active_ids[1]", Payload.SyncRequest(Samples.syncRequest().addActiveIds("x").build())),
        refuses("long", "cursor", Payload.SyncRequest(Samples.syncRequest().setCursor("x".repeat(257)).build())),
        refuses("zero", "page", Payload.Snapshot(Samples.snapshot().setPage(0).build())),
        refuses("over total", "page", Payload.Snapshot(Samples.snapshot().setPage(2).build())),
        refuses("over the limit", "total", Payload.Snapshot(Samples.snapshot().setTotal(1025).build())),
        refuses("empty record", "records[3]", Payload.Snapshot(Samples.snapshot().addRecords(SnapshotRecord.getDefaultInstance()).build())),
        refuses("another author", "records[0].alarm.spec.writer_id", Payload.Snapshot(Samples.snapshot().setWriterId(Scenario.O).build())),
        refuses(
            "alarm with its tombstone",
            "records",
            Payload.Snapshot(Samples.snapshot().addRecords(SnapshotRecord.newBuilder().setDeletion(Samples.delete(Scenario.ALARM))).build()),
        ),
        refuses(
            "snooze without resume",
            "records[0].outcome.resume_utc_ms",
            Payload.Snapshot(
                Samples.snapshot().clearRecords()
                    .addRecords(SnapshotRecord.newBuilder().setOutcome(Samples.outcome().clearResumeUtcMs())).build(),
            ),
        ),
        accepts("empty state", Payload.Snapshot(Samples.snapshot().clearRecords().setWatermark(0).build())),
    )
}
