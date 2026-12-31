package dev.wakemesh.runtime.core.ipc;

/** Everything a locked screen may ask for. */
interface IPublicChannel {
    /** Name of PublicAction and an opaque ring token; returns the name of PublicActionResult. */
    String act(String token, String action);
    /** The screen is visible again: permissions may have changed in the system settings. */
    oneway void recheck();
}
