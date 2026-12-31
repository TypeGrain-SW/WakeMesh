package dev.wakemesh.runtime.core.ipc;

import dev.wakemesh.runtime.core.ipc.AlarmParcel;

parcelable AlarmViewParcel {
    AlarmParcel alarm;
    String armed;
    String risk;
    /** Next date that will ring, null when there is none. */
    @nullable String nextDate;
    long nextUtcMs = -1;
    String[] skippedDates;
}
