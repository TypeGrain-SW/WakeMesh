package dev.wakemesh.runtime.storage

import com.google.protobuf.ByteString
import dev.wakemesh.domain.model.AlarmRecord
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Effect
import dev.wakemesh.domain.model.InboxEntry
import dev.wakemesh.domain.model.InboxKey
import dev.wakemesh.domain.model.MessageId
import dev.wakemesh.domain.model.Occurrence
import dev.wakemesh.domain.model.Reason
import dev.wakemesh.domain.model.Reply
import dev.wakemesh.domain.model.ResultCode
import dev.wakemesh.domain.model.State
import dev.wakemesh.protocol.MembershipTrust

/** Contents of all state tables. */
data class StateRows(
    val node: NodeRow,
    val alarms: List<AlarmRow>,
    val occurrences: List<OccurrenceRow>,
    val inbox: List<InboxRow>,
    val effects: List<EffectRow>,
    val membership: MembershipRow? = null,
    val farewells: List<FarewellRow> = emptyList(),
    val keyChanges: List<KeyChangeRow> = emptyList(),
) {
    /** @throws CorruptDataException when a row cannot be read; nothing is dropped silently. */
    fun toStored(): StoredState {
        val header = StateCodec.decodeHeader(node.payload)
        val state = State(
            self = DeviceId(node.deviceId),
            household = header.household,
            alarms = alarms.map { StateCodec.decodeAlarm(it.payload) }.associateBy { it.alarmId },
            occurrences = occurrences.map { StateCodec.decodeOccurrence(it.payload) }.associateBy { it.id },
            inbox = inbox.associate { it.toEntry() },
            pendingEffects = effects.map { EffectCodec.decodeEffect(it.payload) }.associateBy { it.id },
            presence = header.presence,
            bootId = header.bootId,
        )
        return StoredState(
            state,
            node.sequence,
            membership?.toRecord(),
            farewells.associate { it.deviceId to it.toRecord() },
            keyChanges.associate { it.deviceId to it.toChange() },
            node.wasRemoved,
        )
    }
}

/** Rows that one commit writes and removes. */
data class RowChanges(
    val node: NodeRow,
    val alarms: List<AlarmRow>,
    val occurrences: List<OccurrenceRow>,
    val inbox: List<InboxRow>,
    val effects: List<EffectRow>,
    val deletedAlarms: List<String>,
    val deletedOccurrences: List<String>,
    val deletedInbox: List<InboxKey>,
    val deletedEffects: List<String>,
    /** Null when it has not changed. */
    val membership: MembershipRow?,
    val deletesMembership: Boolean,
    val farewells: List<FarewellRow>,
    val deletedFarewells: List<String>,
    val keyChanges: List<KeyChangeRow>,
    val deletedKeyChanges: List<String>,
) {
    companion object {
        /** Difference between two commits; [before] is null for a new node. */
        fun between(before: StoredState?, after: StoredState): RowChanges {
            val previous = before?.state
            val next = after.state
            val sequence = after.sequence
            val effects = changed(previous?.pendingEffects, next.pendingEffects)
            return RowChanges(
                node = NodeRow(
                    sequence = sequence,
                    deviceId = next.self.value,
                    payload = StateCodec.encode(NodeHeader(next.household, next.presence, next.bootId)),
                    wasRemoved = after.wasRemoved,
                ),
                alarms = changed(previous?.alarms, next.alarms).map { it.toRow() },
                occurrences = changed(previous?.occurrences, next.occurrences).map { it.toRow() },
                inbox = next.inbox.filter { (key, entry) -> previous?.inbox?.get(key) != entry }
                    .map { (key, entry) -> entry.toRow(key) },
                effects = effects.mapIndexed { index, effect -> effect.toRow((sequence shl POSITION_BITS) + index) },
                deletedAlarms = removed(previous?.alarms, next.alarms).map { it.value },
                deletedOccurrences = removed(previous?.occurrences, next.occurrences).map { it.toString() },
                deletedInbox = removed(previous?.inbox, next.inbox).toList(),
                deletedEffects = removed(previous?.pendingEffects, next.pendingEffects).map { it.value },
                membership = after.group?.takeIf { it != before?.group }?.toRow(),
                deletesMembership = after.group == null && before?.group != null,
                farewells = after.farewells.filter { (id, record) -> before?.farewells?.get(id) != record }
                    .map { (id, record) -> record.toFarewell(id) },
                deletedFarewells = removed(before?.farewells, after.farewells).toList(),
                keyChanges = after.keyChanges.filter { (id, change) -> before?.keyChanges?.get(id) != change }
                    .map { (id, change) -> change.toRow(id) },
                deletedKeyChanges = removed(before?.keyChanges, after.keyChanges).toList(),
            )
        }

        private const val POSITION_BITS = 16

        private fun <K, V> changed(previous: Map<K, V>?, next: Map<K, V>): List<V> =
            next.filter { (key, value) -> previous?.get(key) != value }.values.toList()

        private fun <K, V> removed(previous: Map<K, V>?, next: Map<K, V>): Set<K> = previous?.keys.orEmpty() - next.keys
    }
}

private fun GroupRecord.toRow() = MembershipRow(
    groupId = trust.groupId,
    ownerId = trust.ownerId,
    ownerSignKey = trust.ownerSignKey.toByteArray(),
    message = message.toByteArray(),
)

private fun MembershipRow.toRecord() = GroupRecord(
    MembershipTrust(groupId, ownerId, ByteString.copyFrom(ownerSignKey)),
    ByteString.copyFrom(message),
)

private fun GroupRecord.toFarewell(deviceId: String) = FarewellRow(
    deviceId = deviceId,
    groupId = trust.groupId,
    ownerId = trust.ownerId,
    ownerSignKey = trust.ownerSignKey.toByteArray(),
    message = message.toByteArray(),
)

private fun FarewellRow.toRecord() = GroupRecord(
    MembershipTrust(groupId, ownerId, ByteString.copyFrom(ownerSignKey)),
    ByteString.copyFrom(message),
)

private fun KeyChange.toRow(deviceId: String) = KeyChangeRow(
    deviceId = deviceId,
    groupId = next.trust.groupId,
    ownerId = next.trust.ownerId,
    lastSignKey = last.trust.ownerSignKey.toByteArray(),
    lastMessage = last.message.toByteArray(),
    nextSignKey = next.trust.ownerSignKey.toByteArray(),
    nextMessage = next.message.toByteArray(),
)

private fun KeyChangeRow.toChange(): KeyChange {
    fun record(signKey: ByteArray, message: ByteArray) =
        GroupRecord(MembershipTrust(groupId, ownerId, ByteString.copyFrom(signKey)), ByteString.copyFrom(message))
    return KeyChange(record(lastSignKey, lastMessage), record(nextSignKey, nextMessage))
}

private fun AlarmRecord.toRow() = AlarmRow(alarmId.value, writerId.value, revision, StateCodec.encode(this))

private fun Occurrence.toRow() =
    OccurrenceRow(id.toString(), id.alarmId.value, planRevision, round, phase.name, StateCodec.encode(this))

private fun Effect.toRow(position: Long) = EffectRow(
    effectId = id.value,
    position = position,
    kind = EffectCodec.kindOf(this),
    planRevision = version.planRevision,
    round = version.round,
    generation = version.generation,
    payload = EffectCodec.encode(this),
)

private fun InboxEntry.toRow(key: InboxKey) = InboxRow(
    senderId = key.senderId.value,
    messageId = key.messageId.value,
    code = reply.code.name,
    reason = reply.reason?.name,
    original = reply.original?.name,
    receivedUtcMs = receivedUtcMs,
)

private fun InboxRow.toEntry(): Pair<InboxKey, InboxEntry> = try {
    val reply = Reply(
        code = ResultCode.valueOf(code),
        reason = reason?.let(Reason::valueOf),
        original = original?.let(ResultCode::valueOf),
    )
    InboxKey(DeviceId(senderId), MessageId(messageId)) to InboxEntry(reply, receivedUtcMs)
} catch (e: IllegalArgumentException) {
    throw CorruptDataException("Unreadable inbox row", e)
}
