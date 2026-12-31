package dev.wakemesh.runtime.core.ipc;

/** One state of the pairing for a private screen with the right to manage members. */
parcelable PairingParcel {
    /** Name of PairingStage. The fields below are empty when they do not belong to it. */
    String stage;
    /** Text of the QR code, a secret. */
    @nullable String code;
    @nullable String host;
    int port;
    /** Monotonic time of the device. */
    long deadlineMs;
    /** Short code to compare. Null when the fingerprints have to be compared. */
    @nullable String digits;
    /** Groups of the fingerprint. */
    String[] stationKey = {};
    String[] phoneKey = {};
    @nullable String role;
    String[] rights = {};
    @nullable String model;
    boolean replacesMember;
    boolean leavesGroup;
    boolean isConfirmed;
    /** Name of PairingProblem. */
    @nullable String problem;
}
