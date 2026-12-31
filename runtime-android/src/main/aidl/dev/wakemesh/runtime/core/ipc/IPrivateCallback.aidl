package dev.wakemesh.runtime.core.ipc;

import dev.wakemesh.runtime.core.ipc.PairingParcel;
import dev.wakemesh.runtime.core.ipc.ScheduleParcel;

oneway interface IPrivateCallback {
    void onSchedule(String sessionId, in ScheduleParcel schedule);
    /** Only for the session that has started the pairing. */
    void onPairing(String sessionId, in PairingParcel pairing);
    void onSessionEnded(String reason);
}
