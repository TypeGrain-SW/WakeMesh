package dev.wakemesh.runtime.core.ipc;

/** Allow list of a locked screen. Never add names, IDs, dates of plans, network or diagnostics here. */
parcelable PublicStateParcel {
    String mode;
    String readiness;
    /** -1 when unknown. */
    int batteryPercent = -1;
    /** 1 external, 0 battery, -1 unknown. */
    int externalPower = -1;
    @nullable String ringToken;
    boolean canStop;
    boolean canSnooze;
    int snoozeSec;
    /** -1 when absent, for both times. */
    long snoozedUntilUtcMs = -1;
    long nextAlarmUtcMs = -1;
    boolean otherStationMayRing;
}
