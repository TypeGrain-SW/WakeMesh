package dev.wakemesh.runtime.core.ipc;

import dev.wakemesh.runtime.core.ipc.AlarmViewParcel;
import dev.wakemesh.runtime.core.ipc.DeviceParcel;

parcelable ScheduleParcel {
    String selfId;
    String zoneId;
    String[] issues;
    AlarmViewParcel[] alarms;
    /** False when this session may only look. */
    boolean canEdit;
    DeviceParcel[] devices;
    /** The phone has removed this station, and the person has not dismissed the notice. */
    boolean wasRemoved;
    /** -1 when the owner is not away. */
    long awayUntilUtcMs = -1;
    /** Name of CloudUse. */
    String cloud;
}
