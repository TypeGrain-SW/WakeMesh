package dev.wakemesh.runtime.core.ipc;

import dev.wakemesh.runtime.core.ipc.PublicStateParcel;

oneway interface IPublicCallback {
    void onState(in PublicStateParcel state);
}
