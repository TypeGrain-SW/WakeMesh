package dev.wakemesh.runtime.core.ipc;

import dev.wakemesh.runtime.core.ipc.AlarmParcel;
import dev.wakemesh.runtime.core.ipc.TargetParcel;

parcelable AlarmViewParcel {
    AlarmParcel alarm;
    TargetParcel[] targets;
    /** Next date that will ring, null when there is none. */
    @nullable String nextDate;
    long nextUtcMs = -1;
    String[] skippedDates;
    /** False for an alarm of another device. */
    boolean canChange;
}
