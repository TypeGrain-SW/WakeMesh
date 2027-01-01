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
}
