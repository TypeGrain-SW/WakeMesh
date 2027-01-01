package dev.wakemesh.runtime.core.ipc;

/** A device of the group, or a removed one that does not know it yet. */
parcelable DeviceParcel {
    String deviceId;
    /** May be unknown to this version. */
    String role;
    boolean isSelf;
    boolean isOwner;
    boolean canControlRing;
    boolean isLeaving;
}
