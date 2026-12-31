package dev.wakemesh.protocol.fixtures

import com.google.protobuf.ByteString
import dev.wakemesh.protocol.EnvelopeHeader
import dev.wakemesh.protocol.Payload
import dev.wakemesh.protocol.Wm1
import dev.wakemesh.protocol.v1.Ack
import dev.wakemesh.protocol.v1.AlarmArmed
import dev.wakemesh.protocol.v1.AlarmSpec
import dev.wakemesh.protocol.v1.AlarmTarget
import dev.wakemesh.protocol.v1.AlarmUpsert
import dev.wakemesh.protocol.v1.Envelope
import dev.wakemesh.protocol.v1.Member
import dev.wakemesh.protocol.v1.Membership
import dev.wakemesh.protocol.v1.MembershipDocument
import dev.wakemesh.protocol.v1.Occurrence
import dev.wakemesh.protocol.v1.OccurrenceAction

/** Fixed identifiers and messages of RFC sections 4 and 8. Changing a value changes the golden bytes. */
object Scenario {
    const val GROUP = "10000000-0000-4000-8000-000000000001"
    const val P = "20000000-0000-4000-8000-000000000001"
    const val B = "20000000-0000-4000-8000-000000000002"
    const val O = "20000000-0000-4000-8000-000000000003"
    const val ALARM = "30000000-0000-4000-8000-000000000001"
    const val OCCURRENCE = "$ALARM/2026-12-31"
    const val REVISION = 42L
    const val EPOCH = 1L

    // Asia/Jerusalem is UTC+2 on all these dates.
    const val PLANNED_AT = 1798660800000L // 2026-12-30 22:00
    const val T0700 = 1798693200000L // 2026-12-31 07:00
    const val T0701 = 1798693260000L
    const val T0705 = 1798693500000L
    const val T0711 = 1798693860000L
    const val T0716 = 1798694160000L

    private const val DAY_MS = 86_400_000L
    private const val ACTION_DEADLINE = T0700 + 2 * 3_600_000L

    /** Dates of the 14-day horizon that fall on Sunday to Thursday, as days after 2026-12-31. */
    private val horizon = listOf(
        "2026-12-31" to 0, "2027-01-03" to 3, "2027-01-04" to 4, "2027-01-05" to 5, "2027-01-06" to 6,
        "2027-01-07" to 7, "2027-01-10" to 10, "2027-01-11" to 11, "2027-01-12" to 12, "2027-01-13" to 13,
    )

    fun messageId(number: Int) = "40000000-0000-4000-8000-%012d".format(java.util.Locale.ROOT, number)

    fun header(number: Int, from: String, to: String, sentUtcMs: Long, expiresUtcMs: Long = ACTION_DEADLINE) =
        EnvelopeHeader(GROUP, from, to, messageId(number), EPOCH, sentUtcMs, expiresUtcMs)

    fun planHeader(number: Int, from: String, to: String, sentUtcMs: Long) =
        header(number, from, to, sentUtcMs, sentUtcMs + DAY_MS)

    fun target(deviceId: String, offsetSec: Int, presence: String): AlarmTarget =
        AlarmTarget.newBuilder().setDeviceId(deviceId).setOffsetSec(offsetSec).setPresence(presence).build()

    fun spec(): AlarmSpec.Builder = AlarmSpec.newBuilder()
        .setAlarmId(ALARM)
        .setRevision(REVISION)
        .setWriterId(P)
        .setEnabled(true)
        .setZoneId("Asia/Jerusalem")
        .setLocalTime("07:00")
        .addAllWeekdays(listOf(7, 1, 2, 3, 4))
        .setUnknownPolicy("RING")
        .setSnoozeSec(600)
        .addTargets(target(P, 0, "ALWAYS"))
        .addTargets(target(B, 0, "HOME_ONLY"))
        .addTargets(target(O, 300, "HOME_ONLY"))

    fun occurrence(date: String, baseUtcMs: Long): Occurrence =
        Occurrence.newBuilder().setOccurrenceId("$ALARM/$date").setBaseUtcMs(baseUtcMs).build()

    fun upsert(): AlarmUpsert = AlarmUpsert.newBuilder()
        .setSpec(spec())
        .addAllOccurrences(horizon.map { (date, days) -> occurrence(date, T0700 + days * DAY_MS) })
        .build()

    /** A repeated plan 42: Skip 43 of the first date was cancelled by 44, the second date is skipped by 45. */
    fun upsertWithSkips(): AlarmUpsert = upsert().toBuilder().apply {
        setOccurrences(0, getOccurrences(0).toBuilder().setSkipRevision(44))
        setOccurrences(1, getOccurrences(1).toBuilder().setSkipped(true).setSkipRevision(45))
    }.build()

    /** Plan 43 moves 07:00 of plan 42 to 09:00, plan 44 changes something else and repeats the move. */
    fun movedUpsert(revision: Long = 44, movedRevision: Long = 43): AlarmUpsert = AlarmUpsert.newBuilder()
        .setSpec(spec().setRevision(revision).setLocalTime("09:00").setMovedRevision(movedRevision))
        .addAllOccurrences(horizon.map { (date, days) -> occurrence(date, T0700 + 2 * 3_600_000L + days * DAY_MS) })
        .build()

    /** The same plan 44, but the move of revision 43 did not change the first date: a Stop of revision 42 ends its ring. */
    fun movedByDateUpsert(firstMoved: Long = 0): AlarmUpsert = movedUpsert().toBuilder().apply {
        setOccurrences(0, getOccurrences(0).toBuilder().setMovedRevision(firstMoved))
    }.build()

    /** Recognizable bytes, not a real key: the codec checks only the size. */
    fun key(seed: Int, size: Int): ByteString = ByteString.copyFrom(ByteArray(size) { (seed * 16 + it).toByte() })

    fun member(deviceId: String, role: String, seed: Int, vararg rights: String): Member.Builder = Member.newBuilder()
        .setDeviceId(deviceId)
        .setRole(role)
        .addAllRights(rights.asList())
        .setTlsKey(key(seed, 91))
        .setSignKey(key(seed + 1, 91))
        .setHpkeKey(key(seed + 2, 32))

    fun membershipDocument(epoch: Long = 2): MembershipDocument.Builder = MembershipDocument.newBuilder()
        .setGroupId(GROUP)
        .setEpoch(epoch)
        .setOwnerId(P)
        .addMembers(member(P, "PHONE", 1))
        .addMembers(member(B, "BEDROOM", 4, "CONTROL_ACTIVE"))
        .addMembers(member(O, "OFFICE", 7))

    /** The signature is synthetic: WM/1 carries it, the security layer checks it. */
    fun membership(document: ByteString = membershipDocument().build().toByteString()): Membership =
        Membership.newBuilder().setDocument(document).setSignature(key(10, 70)).build()

    fun armed(round: Int, triggerUtcMs: Long): AlarmArmed = AlarmArmed.newBuilder()
        .setAlarmId(ALARM)
        .setOccurrenceId(OCCURRENCE)
        .setRevision(REVISION)
        .setRound(round)
        .setTriggerUtcMs(triggerUtcMs)
        .build()

    fun action(round: Int, resumeUtcMs: Long? = null): OccurrenceAction = OccurrenceAction.newBuilder()
        .setOccurrenceId(OCCURRENCE)
        .setPlanRevision(REVISION)
        .setRound(round)
        .apply { if (resumeUtcMs != null) setResumeUtcMs(resumeUtcMs) }
        .build()

    fun applied(inReplyTo: String, armedUtcMs: Long? = null): Ack = Ack.newBuilder()
        .setInReplyTo(inReplyTo)
        .setResult("APPLIED")
        .setRevision(REVISION)
        .apply { if (armedUtcMs != null) setArmedUtcMs(armedUtcMs) }
        .build()

    /** Builds an envelope without validation, for invalid input. */
    fun rawEnvelope(header: EnvelopeHeader, kind: String, payload: ByteString): Envelope.Builder =
        Envelope.newBuilder()
            .setMajor(Wm1.MAJOR)
            .setMinor(Wm1.MINOR)
            .setGroupId(header.groupId)
            .setSenderId(header.senderId)
            .setRecipientId(header.recipientId)
            .setMessageId(header.messageId)
            .setMembershipEpoch(header.membershipEpoch)
            .setSentUtcMs(header.sentUtcMs)
            .setExpiresUtcMs(header.expiresUtcMs)
            .setKind(kind)
            .setPayload(payload)

    fun rawEnvelope(header: EnvelopeHeader, payload: Payload): Envelope.Builder =
        rawEnvelope(header, payload.kind.name, payload.message.toByteString())
}
