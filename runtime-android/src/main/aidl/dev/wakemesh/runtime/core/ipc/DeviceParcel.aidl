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
    boolean isConnected;
    /** -1 when nothing was heard since the start of the core. */
    long lastContactUtcMs = -1;
    /** Null for this device and for one that was removed. The two fields above then mean nothing. */
    @nullable String plans;
    /** Its composition of the group differs, and neither of the two replaces the other. */
    boolean hasOtherGroup;
    /** In the local network: of this device now, of another one when it was last seen. */
    @nullable String address;
    /** It has not confirmed the new signing key of the phone. */
    boolean awaitsKey;
}
