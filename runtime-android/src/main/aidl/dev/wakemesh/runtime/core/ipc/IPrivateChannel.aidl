package dev.wakemesh.runtime.core.ipc;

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
    /** Takes a station out of the group of this phone. Returns the name of RemovalResult. */
    String removeDevice(String sessionId, String deviceId);
    /** Where the person has seen the device. False when it is refused, as in the pairing, or cannot be an address. */
    boolean connectDevice(String sessionId, String deviceId, String address);
}
