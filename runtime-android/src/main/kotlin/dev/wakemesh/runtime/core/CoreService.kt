package dev.wakemesh.runtime.core

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder

/** Implemented by the Application of the core process next to `RuntimeHost`. */
interface CoreProcessHost {
    val coreProcess: CoreProcess
}

internal fun Context.coreProcess(): CoreProcess? = (applicationContext as? CoreProcessHost)?.coreProcess

/** Bound by the UI. It owns nothing: the core lives in the process, not in this service. */
class CoreService : Service() {
    override fun onBind(intent: Intent?): IBinder? = coreProcess()?.binder
}
