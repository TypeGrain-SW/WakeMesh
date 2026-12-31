package dev.wakemesh.protocol

import com.google.protobuf.ByteString
import com.google.protobuf.MessageLite
import dev.wakemesh.protocol.v1.Ack as AckMessage
import dev.wakemesh.protocol.v1.AlarmArmed as AlarmArmedMessage
import dev.wakemesh.protocol.v1.AlarmDelete as AlarmDeleteMessage
import dev.wakemesh.protocol.v1.AlarmSkip as AlarmSkipMessage
import dev.wakemesh.protocol.v1.AlarmTriggered as AlarmTriggeredMessage
import dev.wakemesh.protocol.v1.AlarmUpsert as AlarmUpsertMessage
import dev.wakemesh.protocol.v1.DeviceStatus as DeviceStatusMessage
import dev.wakemesh.protocol.v1.Hello as HelloMessage
import dev.wakemesh.protocol.v1.Membership as MembershipMessage
import dev.wakemesh.protocol.v1.OccurrenceAction
import dev.wakemesh.protocol.v1.PresenceUpdate as PresenceUpdateMessage
import dev.wakemesh.protocol.v1.Snapshot as SnapshotMessage
import dev.wakemesh.protocol.v1.SyncRequest as SyncRequestMessage

/** Typed payload. The class defines the kind, so kinds that share a message stay distinct. */
sealed class Payload(val kind: Kind) {
    abstract val message: MessageLite

    data class Hello(override val message: HelloMessage) : Payload(Kind.HELLO)
    data class Heartbeat(override val message: DeviceStatusMessage) : Payload(Kind.HEARTBEAT)
    data class DeviceStatus(override val message: DeviceStatusMessage) : Payload(Kind.DEVICE_STATUS)
    data class SyncRequest(override val message: SyncRequestMessage) : Payload(Kind.SYNC_REQUEST)
    data class Snapshot(override val message: SnapshotMessage) : Payload(Kind.SNAPSHOT)
    data class AlarmUpsert(override val message: AlarmUpsertMessage) : Payload(Kind.ALARM_UPSERT)
    data class AlarmDelete(override val message: AlarmDeleteMessage) : Payload(Kind.ALARM_DELETE)
    data class AlarmArmed(override val message: AlarmArmedMessage) : Payload(Kind.ALARM_ARMED)
    data class AlarmTriggered(override val message: AlarmTriggeredMessage) : Payload(Kind.ALARM_TRIGGERED)
    data class AlarmDismiss(override val message: OccurrenceAction) : Payload(Kind.ALARM_DISMISS)
    data class AlarmSnooze(override val message: OccurrenceAction) : Payload(Kind.ALARM_SNOOZE)
    data class AlarmSkip(override val message: AlarmSkipMessage) : Payload(Kind.ALARM_SKIP)
    data class PresenceUpdate(override val message: PresenceUpdateMessage) : Payload(Kind.PRESENCE_UPDATE)

    /** Not verified: get a [VerifiedMembership] before using the document. */
    data class Membership(override val message: MembershipMessage) : Payload(Kind.MEMBERSHIP)
    data class Ack(override val message: AckMessage) : Payload(Kind.ACK)
    data class Error(override val message: AckMessage) : Payload(Kind.ERROR)

    internal companion object {
        /** Throws InvalidProtocolBufferException on malformed bytes, only [WireCodec] may call it. */
        fun parse(kind: Kind, bytes: ByteString): Payload = when (kind) {
            Kind.HELLO -> Hello(HelloMessage.parseFrom(bytes))
            Kind.HEARTBEAT -> Heartbeat(DeviceStatusMessage.parseFrom(bytes))
            Kind.DEVICE_STATUS -> DeviceStatus(DeviceStatusMessage.parseFrom(bytes))
            Kind.SYNC_REQUEST -> SyncRequest(SyncRequestMessage.parseFrom(bytes))
            Kind.SNAPSHOT -> Snapshot(SnapshotMessage.parseFrom(bytes))
            Kind.ALARM_UPSERT -> AlarmUpsert(AlarmUpsertMessage.parseFrom(bytes))
            Kind.ALARM_DELETE -> AlarmDelete(AlarmDeleteMessage.parseFrom(bytes))
            Kind.ALARM_ARMED -> AlarmArmed(AlarmArmedMessage.parseFrom(bytes))
            Kind.ALARM_TRIGGERED -> AlarmTriggered(AlarmTriggeredMessage.parseFrom(bytes))
            Kind.ALARM_DISMISS -> AlarmDismiss(OccurrenceAction.parseFrom(bytes))
            Kind.ALARM_SNOOZE -> AlarmSnooze(OccurrenceAction.parseFrom(bytes))
            Kind.ALARM_SKIP -> AlarmSkip(AlarmSkipMessage.parseFrom(bytes))
            Kind.PRESENCE_UPDATE -> PresenceUpdate(PresenceUpdateMessage.parseFrom(bytes))
            Kind.MEMBERSHIP -> Membership(MembershipMessage.parseFrom(bytes))
            Kind.ACK -> Ack(AckMessage.parseFrom(bytes))
            Kind.ERROR -> Error(AckMessage.parseFrom(bytes))
        }
    }
}
