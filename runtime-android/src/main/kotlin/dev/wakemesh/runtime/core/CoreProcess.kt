package dev.wakemesh.runtime.core

import android.app.ActivityOptions
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.publicapi.PublicAction
import dev.wakemesh.runtime.audio.AlarmAudioController
import dev.wakemesh.runtime.audio.AlarmAudioFactory
import dev.wakemesh.runtime.audio.DefaultRingNotification
import dev.wakemesh.runtime.audio.PlaybackOutput
import dev.wakemesh.runtime.audio.RingNotificationFactory
import dev.wakemesh.runtime.cloud.CloudEvents
import dev.wakemesh.runtime.cloud.CloudServer
import dev.wakemesh.runtime.cloud.CloudTransport
import dev.wakemesh.runtime.cloud.internetWay
import dev.wakemesh.runtime.core.ipc.CoreBinder
import dev.wakemesh.runtime.diary.FileDiary
import dev.wakemesh.runtime.lan.AndroidLanSystem
import dev.wakemesh.runtime.lan.LanEvents
import dev.wakemesh.runtime.lan.LanTransport
import dev.wakemesh.runtime.lan.StoredPeerAddresses
import dev.wakemesh.runtime.lan.SystemLinkKeeper
import dev.wakemesh.runtime.pairing.AndroidPairingHost
import dev.wakemesh.runtime.pairing.PairingManager
import dev.wakemesh.runtime.receiver.UserUnlockedReceiver
import dev.wakemesh.runtime.scheduling.AlarmClockScheduler
import dev.wakemesh.runtime.scheduling.SystemAlarmClock
import dev.wakemesh.runtime.security.NodeKeyStore
import dev.wakemesh.runtime.security.SecureTokenSource
import dev.wakemesh.runtime.storage.DatabaseFactory
import dev.wakemesh.runtime.storage.DirectBootStorage
import dev.wakemesh.runtime.storage.RoomCloudStore
import dev.wakemesh.runtime.storage.RoomNotReadyStore
import dev.wakemesh.runtime.storage.RoomOutbox
import dev.wakemesh.runtime.storage.RoomStateStore
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Screens of the application, given by it because this module has no UI. */
class CoreScreens(
    /** Public ring screen above the keyguard. */
    val ring: () -> PendingIntent?,
    /** Opened from the system view of the next alarm. */
    val home: () -> PendingIntent?,
)

/** Object graph of the `:core` process. Create it once, only there. */
class CoreProcess(
    private val context: Context,
    private val screens: CoreScreens,
    output: PlaybackOutput,
    /** Null in a build that knows no relay. */
    server: CloudServer? = null,
) {
    val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, error ->
            // Messages may contain private values, so only the type is logged.
            Log.e(TAG, "Core work failed: ${error.javaClass.name}")
        },
    )
    private val platform = AndroidPlatform(context)
    private val actions = RingActions(context)
    private val notifier = NoticeNotifier(context, platform.bootId)

    val audio: AlarmAudioController = AlarmAudioFactory.create(context, scope, output) { core }

    val ringNotification: RingNotificationFactory = DefaultRingNotification(
        fullScreen = screens.ring,
        actions = { hub.core.publicState.value?.station?.ringing?.let(actions::of).orEmpty() },
    )

    /** Slow, and locked before the first unlock, so it opens at the first message. */
    private val keyStore by lazy { NodeKeyStore(context) }

    private val addresses = StoredPeerAddresses(context)

    private val lan = LanTransport(
        system = AndroidLanSystem(context) { Log.w(TAG, it) },
        keys = { keyStore.require() },
        events = object : LanEvents {
            override suspend fun onLinkUp(peer: DeviceId) = core.onLinkUp(peer)

            override suspend fun onLinkDown(peer: DeviceId) = core.onLinkDown(peer)

            override suspend fun onFrame(peer: DeviceId, frame: ByteArray) = core.onFrame(peer, frame)
        },
        addresses = addresses,
        log = { Log.w(TAG, it) },
    )

    /** Opened by the core, which decides when. The cloud uses it only while the core has a group. */
    private val database by lazy { DatabaseFactory.open(context) }

    private val cloud = CloudTransport(
        server = server,
        network = context.internetWay(),
        store = { RoomCloudStore(database) },
        keys = { keyStore.require() },
        events = object : CloudEvents {
            override suspend fun onFrame(frame: ByteArray) = core.onMail(frame)

            override suspend fun onLoss() = core.onMailboxLoss()
        },
        now = platform::now,
        log = { Log.w(TAG, it) },
    )

    val hub: ClientHub = ClientHub(
        ownUid = Process.myUid(),
        clock = SystemClock::elapsedRealtime,
        tokens = SecureTokenSource(),
        scope = scope,
        parts = CoreParts(
            isUnlocked = platform::isUnlocked,
            directBoot = DirectBootStorage.open(context),
            openMain = {
                MainStorage(RoomStateStore(database), RoomOutbox(database), RoomNotReadyStore(database))
            },
            scheduler = AlarmClockScheduler(SystemAlarmClock(context, screens.home)),
            audio = audio,
            notices = notifier,
            storageNotice = notifier,
            now = platform::now,
            newId = { UUID.randomUUID().toString() },
            zone = ZoneId::systemDefault,
            facts = platform::facts,
            nodeKeys = { keyStore.require() },
            signKeys = { keyStore },
            transport = lan,
            mailboxes = cloud,
            linkKeeper = SystemLinkKeeper(context),
            diary = FileDiary.open(context, scope, TAG),
            log = { Log.w(TAG, it) },
        ),
        createPairing = { PairingManager(AndroidPairingHost(context, it::nodeGroup, it::changeGroup, addresses), scope) },
    )
    val core: NodeCore get() = hub.core
    val binder: CoreBinder = CoreBinder(hub)

    /** Buttons of the notification act as one more public client of this process. */
    private val notificationClient = hub.openPublic(Process.myUid()) {}

    internal fun homeScreen(): PendingIntent? = screens.home()

    fun start() {
        watchSystem()
        if (platform.isUnlocked()) ReconcileJobService.schedule(context)
        keepRingNotificationCurrent()
        core.start()
        scope.launch(Dispatchers.IO) { lan.run(core.group) }
        scope.launch { cloud.run(core.group) }
    }

    internal suspend fun onNotificationAction(token: String, action: PublicAction) {
        notificationClient.act(Process.myUid(), token, action)
    }

    private fun watchSystem() {
        if (!platform.isUnlocked()) UserUnlockedReceiver.register(context)
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(Intent.ACTION_USER_UNLOCKED)
            addAction(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED)
            addAction(NotificationManager.ACTION_NOTIFICATION_POLICY_CHANGED)
        }
        context.registerReceiver(SystemWatcher(), filter, Context.RECEIVER_NOT_EXPORTED)
    }

    /** The first of two rings may be stopped: the buttons must then carry the token of the second one. */
    private fun keepRingNotificationCurrent() {
        val hasSound = audio.state.map { it.phases.isNotEmpty() }
        val token = core.publicState.map { it?.station?.ringing?.token }
        scope.launch(Dispatchers.Main) {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return@launch
            followRing(
                token = token,
                hasSound = hasSound,
                reach = platform::ringReach,
                show = {
                    manager.cancel(REOPEN_ID)
                    manager.notify(ringNotification.notificationId, ringNotification.create(context))
                },
                again = {
                    if (it != RingReach.LEAVE) manager.cancel(REOPEN_ID)
                    when (it) {
                        RingReach.OWN_SCREEN, RingReach.LEAVE -> Unit
                        RingReach.OTHER_APP -> manager.notify(ringNotification.notificationId, ringNotification.create(context))
                        // The system opens the full-screen intent of a new notification only, not of an updated one.
                        RingReach.LOCK_SCREEN -> manager.notify(REOPEN_ID, ringNotification.create(context))
                        RingReach.OVER_APP -> openRing()
                    }
                },
                // Does nothing while the service still shows it; the service removes it with itself.
                hide = {
                    manager.cancel(REOPEN_ID)
                    manager.cancel(ringNotification.notificationId)
                },
            )
        }
    }

    /** The system allows it from the background because the owner has let this application appear on top. */
    private fun openRing() {
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_ALWAYS
        } else {
            @Suppress("DEPRECATION")
            ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
        }
        val options = ActivityOptions.makeBasic()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            options.setPendingIntentBackgroundActivityStartMode(mode)
        }
        try {
            screens.ring()?.send(context, 0, null, null, null, null, options.toBundle())
        } catch (e: PendingIntent.CanceledException) {
            Log.e(TAG, "The ring screen did not open", e)
        }
    }

    private inner class SystemWatcher : BroadcastReceiver() {
        private var power: Pair<Int?, Boolean?>? = null

        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> hub.onScreenOff()
                Intent.ACTION_USER_UNLOCKED -> ReconcileJobService.schedule(context)
                NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED,
                NotificationManager.ACTION_NOTIFICATION_POLICY_CHANGED,
                -> scope.launch { core.refreshIfOpen() }
                Intent.ACTION_BATTERY_CHANGED -> {
                    val facts = platform.facts()
                    val next = facts.batteryPercent to facts.externalPower
                    if (next == power) return
                    power = next
                    scope.launch { core.refreshIfOpen() }
                }
            }
        }
    }

    private companion object {
        const val TAG = "WakeMeshCore"

        /** A second notification of the same ring, only to open its screen again. */
        const val REOPEN_ID = 1_002
    }
}
