package dev.wakemesh.runtime.storage

import dev.wakemesh.domain.model.AlarmId
import dev.wakemesh.domain.model.Effect
import dev.wakemesh.domain.model.EffectId
import dev.wakemesh.domain.model.EffectVersion
import dev.wakemesh.domain.model.LocalPlan
import dev.wakemesh.domain.model.MessageId
import dev.wakemesh.domain.model.OccurrenceStamp
import dev.wakemesh.domain.model.Outbound
import dev.wakemesh.domain.model.TriggerKey

/** Payloads of the effect journal and of the Outbox. Versioned in the same way as [StateCodec]. */
internal object EffectCodec {
    const val VERSION = StateCodec.VERSION

    fun kindOf(effect: Effect): String = when (effect) {
        is Effect.ArmTimer -> "ARM_TIMER"
        is Effect.CancelTimer -> "CANCEL_TIMER"
        is Effect.StartAudio -> "START_AUDIO"
        is Effect.StopAudio -> "STOP_AUDIO"
        is Effect.Broadcast -> "BROADCAST"
        is Effect.Notify -> "NOTIFY"
        is Effect.RequestSnapshot -> "REQUEST_SNAPSHOT"
    }

    fun encode(effect: Effect) = encodePayload(VERSION) {
        text(kindOf(effect))
        text(effect.id.value)
        long(effect.version.planRevision)
        int(effect.version.round)
        long(effect.version.generation)
        when (effect) {
            is Effect.ArmTimer -> {
                triggerKey(effect.plan.key)
                long(effect.plan.triggerUtcMs)
                text(effect.plan.soundProfile)
            }
            is Effect.CancelTimer -> triggerKey(effect.key)
            is Effect.StartAudio -> {
                occurrenceId(effect.occurrenceId)
                text(effect.soundProfile)
                long(effect.maxDurationMs)
            }
            is Effect.StopAudio -> occurrenceId(effect.occurrenceId)
            is Effect.Broadcast -> {
                text(effect.messageId.value)
                list(effect.recipients) { text(it.value) }
                outbound(effect.message)
            }
            is Effect.Notify -> {
                enum(effect.notice)
                text(effect.alarmId.value)
                optional(effect.occurrenceId, ::occurrenceId)
            }
            is Effect.RequestSnapshot -> text(effect.peer.value)
        }
    }

    fun decodeEffect(bytes: ByteArray): Effect = decodeVersioned(bytes) { format ->
        val kind = text()
        val id = EffectId(text())
        val version = EffectVersion(long(), int(), long())
        when (kind) {
            "ARM_TIMER" -> Effect.ArmTimer(id, version, LocalPlan(triggerKey(), long(), text()))
            "CANCEL_TIMER" -> Effect.CancelTimer(id, version, triggerKey())
            "START_AUDIO" -> Effect.StartAudio(id, version, occurrenceId(), text(), long())
            "STOP_AUDIO" -> Effect.StopAudio(id, version, occurrenceId())
            "BROADCAST" -> Effect.Broadcast(id, version, MessageId(text()), list(::deviceId).toSet(), outbound(format))
            "NOTIFY" -> Effect.Notify(id, version, enum(), AlarmId(text()), optional(::occurrenceId))
            "REQUEST_SNAPSHOT" -> Effect.RequestSnapshot(id, version, deviceId())
            else -> throw CorruptDataException("Unknown effect kind")
        }
    }

    fun encode(message: Outbound) = encodePayload(VERSION) { outbound(message) }

    fun decodeOutbound(bytes: ByteArray): Outbound = decodeVersioned(bytes) { format -> outbound(format) }
}

private fun FieldWriter.triggerKey(key: TriggerKey) {
    text(key.deviceId.value)
    occurrenceId(key.occurrenceId)
    long(key.planRevision)
    int(key.round)
    enum(key.purpose)
}

private fun FieldReader.triggerKey() = TriggerKey(deviceId(), occurrenceId(), long(), int(), enum())

private fun FieldWriter.outbound(message: Outbound) = when (message) {
    is Outbound.Upsert -> {
        text("UPSERT")
        spec(message.spec)
        list(message.stamps) {
            date(it.date)
            long(it.baseUtcMs)
            bool(it.skipped)
            optional(it.skipRevision, ::long)
            optional(it.movedRevision, ::long)
        }
    }
    is Outbound.Delete -> {
        text("DELETE")
        text(message.alarmId.value)
        long(message.revision)
    }
    is Outbound.Skip -> {
        text("SKIP")
        occurrenceId(message.occurrenceId)
        long(message.revision)
        bool(message.skip)
    }
    is Outbound.Stop -> {
        text("STOP")
        occurrenceId(message.occurrenceId)
        long(message.planRevision)
        int(message.round)
    }
    is Outbound.Snooze -> {
        text("SNOOZE")
        occurrenceId(message.occurrenceId)
        long(message.planRevision)
        int(message.round)
        long(message.resumeUtcMs)
    }
    is Outbound.Armed -> {
        text("ARMED")
        occurrenceId(message.occurrenceId)
        long(message.planRevision)
        int(message.round)
        long(message.triggerUtcMs)
    }
    is Outbound.Triggered -> {
        text("TRIGGERED")
        occurrenceId(message.occurrenceId)
        long(message.planRevision)
        int(message.round)
    }
    is Outbound.Presence -> {
        text("PRESENCE")
        long(message.seq)
        enum(message.source)
        report(message.report)
    }
}

private fun FieldReader.outbound(format: Int): Outbound = when (text()) {
    "UPSERT" -> Outbound.Upsert(
        spec(format),
        list { OccurrenceStamp(date(), long(), bool(), optional(::long), if (format >= DATE_MOVES) optional(::long) else null) },
    )
    "DELETE" -> Outbound.Delete(AlarmId(text()), long())
    "SKIP" -> Outbound.Skip(occurrenceId(), long(), bool())
    "STOP" -> Outbound.Stop(occurrenceId(), long(), int())
    "SNOOZE" -> Outbound.Snooze(occurrenceId(), long(), int(), long())
    "ARMED" -> Outbound.Armed(occurrenceId(), long(), int(), long())
    "TRIGGERED" -> Outbound.Triggered(occurrenceId(), long(), int())
    "PRESENCE" -> Outbound.Presence(long(), enum(), report())
    else -> throw CorruptDataException("Unknown message kind")
}
