package dev.wakemesh.runtime.core.ipc;

/** State of an alarm on one of its devices. */
parcelable TargetParcel {
    String deviceId;
    String armed;
    String risk;
    /** It does not ring next time because the owner is away. */
    boolean isSilent;
}
