package dev.wakemesh.runtime.core.ipc;

import dev.wakemesh.runtime.core.ipc.ScheduleParcel;

oneway interface IPrivateCallback {
    void onSchedule(String sessionId, in ScheduleParcel schedule);
    void onSessionEnded(String reason);
}
