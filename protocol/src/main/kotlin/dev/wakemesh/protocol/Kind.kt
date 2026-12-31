package dev.wakemesh.protocol

/** Message kinds of WM/1. The constant name is the value of `Envelope.kind`. */
enum class Kind {
    HELLO,
    HEARTBEAT,
    DEVICE_STATUS,
    SYNC_REQUEST,
    SNAPSHOT,
    ALARM_UPSERT,
    ALARM_DELETE,
    ALARM_ARMED,
    ALARM_TRIGGERED,
    ALARM_DISMISS,
    ALARM_SNOOZE,
    ALARM_SKIP,
    PRESENCE_UPDATE,
    MEMBERSHIP,
    ACK,
    ERROR,
}
