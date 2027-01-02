package dev.wakemesh.app

import android.app.Application
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import dev.wakemesh.app.client.CoreConnection
import dev.wakemesh.app.client.CorePublicClient
import dev.wakemesh.app.client.PrivateAccess
import dev.wakemesh.runtime.core.CoreProcess
import dev.wakemesh.runtime.core.CoreProcessHost
import dev.wakemesh.runtime.core.CoreScreens
import dev.wakemesh.runtime.receiver.RuntimeHost
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Created in both processes. Only `:core` builds the node; the UI process gets a Binder client and never
 * opens the storage.
 */
class WakeMeshApp : Application(), RuntimeHost, CoreProcessHost {
    private var node: CoreProcess? = null

    override val coreProcess get() = checkNotNull(node) { "The core lives only in the :core process" }
    override val core get() = coreProcess.core
    override val audio get() = coreProcess.audio
    override val ringNotification get() = coreProcess.ringNotification
    override val scope get() = coreProcess.scope

    /** Clients of the UI process. Created with the first screen. */
    val clients: UiClients by lazy {
        check(node == null) { "The core process has no screens" }
        UiClients(this)
    }

    override fun onCreate() {
        super.onCreate()
        if (getProcessName() != "$packageName:core") return
        val screens = CoreScreens(
            ring = { screen(Intent(this, RingActivity::class.java)) },
            home = { screen(Intent(this, MainActivity::class.java)) },
        )
        node = CoreProcess(this, screens, playbackOutput(this), cloudServer()).also { it.start() }
    }

    /** Explicit, immutable and without any data: a screen asks Core what to show. */
    private fun screen(intent: Intent): PendingIntent =
        PendingIntent.getActivity(this, 0, intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE)
}

class UiClients(context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val connection = CoreConnection(context)
    val public = CorePublicClient(connection, scope)
    val private = PrivateAccess(connection, scope, SystemClock::elapsedRealtime)

    /** Call it when a screen starts. */
    fun onScreenStarted() {
        connection.connect()
        public.recheck()
    }
}

internal val Context.uiClients: UiClients get() = (applicationContext as WakeMeshApp).clients
