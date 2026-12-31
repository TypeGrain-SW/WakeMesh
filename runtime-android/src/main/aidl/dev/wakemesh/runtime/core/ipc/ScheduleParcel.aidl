package dev.wakemesh.runtime.core.ipc;

import dev.wakemesh.runtime.core.ipc.AlarmViewParcel;

parcelable ScheduleParcel {
    String selfId;
    String zoneId;
    String[] issues;
    AlarmViewParcel[] alarms;
}
