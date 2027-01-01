package dev.wakemesh.runtime.core.ipc;

/** Editable part of an alarm. Private: it may be sent only inside a session. */
parcelable AlarmParcel {
    /** Null for a new alarm. */
    @nullable String alarmId;
    /** Revision that was edited, 0 for a new alarm. */
    long baseRevision;
    boolean enabled;
    int minuteOfDay;
    /** Null means the zone of the station. */
    @nullable String zoneId;
    int[] isoDays;
    @nullable String oneShotDate;
    String[] targetIds;
    int[] targetOffsetsSec;
    /** Those of the targets that stay silent while the owner is away. */
    String[] homeOnlyIds;
    int snoozeSec;
    String label;
}
