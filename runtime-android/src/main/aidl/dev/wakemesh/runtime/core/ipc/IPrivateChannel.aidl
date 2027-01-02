package dev.wakemesh.runtime.core.ipc;

import android.os.SharedMemory;
import dev.wakemesh.runtime.core.ipc.AlarmParcel;

/** One private client. Every command needs the live session ID and is checked again by Core. */
interface IPrivateChannel {
    /** Returns a request ID for the system dialog. Only a session that manages may change the group. */
    @nullable String beginAuth(boolean manages);
    /** Returns a session ID, or null when the request is refused. */
    @nullable String finishAuth(String requestId, String method);
    oneway void cancelAuth(String requestId);
    oneway void touch(String sessionId);
    oneway void lock();
    oneway void hidden();
    /** The commands return the name of EditResult. */
    String save(String sessionId, in AlarmParcel alarm);
    String remove(String sessionId, String alarmId, long baseRevision);
    String skip(String sessionId, String alarmId, String date, boolean skip);
    /** The owner is away until the start of this date, or at home when it is null. */
    String setAway(String sessionId, @nullable String returnDate);
    /** Hides the notice that the phone has removed this station. */
    String dismissRemoval(String sessionId);
    /**
     * Pairing. False means that nothing was done: the session has ended, its confirmation is too old, or an
     * argument is unknown. The course is reported by onPairing.
     */
    boolean pairInvite(String sessionId, boolean withCode);
    boolean pairByCode(String sessionId, String code, String role, in String[] rights);
    boolean pairByAddress(String sessionId, String address, int port, String role, in String[] rights);
    boolean pairConfirm(String sessionId);
    /** Says no after the comparison. */
    boolean pairDecline(String sessionId);
    boolean pairCancel(String sessionId);
    /** The diary as UTF-8, only for a session that manages. Null when it is refused, empty or unreadable. */
    @nullable SharedMemory readDiary(String sessionId);
    /** Takes a station out of the group of this phone. Returns the name of GroupResult. */
    String removeDevice(String sessionId, String deviceId);
    /** No longer waits for a removed station, which may still work. Returns the name of GroupResult. */
    String forgetDevice(String sessionId, String deviceId);
    /** Replaces the signing key of this phone. Returns the name of GroupResult. */
    String replaceKey(String sessionId);
    /** Lets the devices of this phone meet at the cloud relay, or ends that. Returns the name of GroupResult. */
    String useCloud(String sessionId, boolean isOn);
    /** Where the person has seen the device. Returns the name of ConnectResult. */
    String connectDevice(String sessionId, String deviceId, String address);
}
