package dev.wakemesh.runtime.core.ipc;

import dev.wakemesh.runtime.core.ipc.IPrivateCallback;
import dev.wakemesh.runtime.core.ipc.IPrivateChannel;
import dev.wakemesh.runtime.core.ipc.IPublicCallback;
import dev.wakemesh.runtime.core.ipc.IPublicChannel;

/** Binder of the core process. A caller with another UID gets a SecurityException. */
interface ICore {
    IPublicChannel openPublic(IPublicCallback callback);
    IPrivateChannel openPrivate(IPrivateCallback callback);
}
