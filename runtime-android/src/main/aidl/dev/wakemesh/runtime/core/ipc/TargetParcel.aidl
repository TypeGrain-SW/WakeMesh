package dev.wakemesh.runtime.core.ipc;

/** State of an alarm on one of its devices. */
parcelable TargetParcel {
    String deviceId;
    String armed;
    String risk;
}
