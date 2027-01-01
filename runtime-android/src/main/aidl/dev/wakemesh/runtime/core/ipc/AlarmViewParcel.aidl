package dev.wakemesh.runtime.core.ipc;

import dev.wakemesh.runtime.core.ipc.AlarmParcel;
import dev.wakemesh.runtime.core.ipc.TargetParcel;

parcelable AlarmViewParcel {
    AlarmParcel alarm;
    TargetParcel[] targets;
    /** Date of the next ring, null when there is none or when it has started. */
    @nullable String nextDate;
    long nextUtcMs = -1;
    String[] skippedDates;
    /** False for an alarm of another device. */
    boolean canChange;
}
