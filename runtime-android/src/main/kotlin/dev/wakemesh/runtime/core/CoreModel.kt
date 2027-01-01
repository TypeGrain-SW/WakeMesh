package dev.wakemesh.runtime.core

import dev.wakemesh.domain.engine.Scheduler
import dev.wakemesh.domain.model.State
import dev.wakemesh.domain.model.TimeSample
import dev.wakemesh.domain.publicapi.PublicStationState
import dev.wakemesh.runtime.audio.AlarmAudio
import dev.wakemesh.runtime.diary.Diary
import dev.wakemesh.runtime.scheduling.NoticeSink
import dev.wakemesh.runtime.security.NodeKeys
import dev.wakemesh.runtime.security.PublicSettings
import dev.wakemesh.runtime.security.SignKeys
import dev.wakemesh.runtime.storage.DirectBootStorage
import dev.wakemesh.runtime.storage.GroupRecord
import dev.wakemesh.runtime.storage.NotReadyStore
import dev.wakemesh.runtime.storage.Outbox
import dev.wakemesh.runtime.storage.StateStore
import dev.wakemesh.runtime.storage.StorageException
import java.time.ZoneId

/** Facts of the platform, read again before every publication. */
data class PlatformFacts(
    val exactAlarms: Boolean = true,
    val notifications: Boolean = true,
    val fullScreen: Boolean = true,
    /** The ring screen may open while another application is in front. */
    val overApps: Boolean = true,
    /** False while "Do not disturb" mutes alarms too. */
    val audible: Boolean = true,
    val batteryPercent: Int? = null,
    val externalPower: Boolean? = null,
)

/** Credential-protected storage; opened only after the first unlock. */
class MainStorage(val store: StateStore, val outbox: Outbox, val notReady: NotReadyStore)

/** Tells the user, without private data, that the main storage does not open or that it is back. */
fun interface StorageNotice {
    fun onStorage(isDamaged: Boolean)
}

/** Keeps this process alive while there are peers. Called often and only after the sounds. Must not wait or throw. */
fun interface LinkKeeper {
    /** @param hasCloud the peers can also be reached without the local network */
    fun keep(hasPeers: Boolean, hasCloud: Boolean)
}

/** Everything the core needs from the outside. */
class CoreParts(
    val isUnlocked: () -> Boolean,
    val directBoot: DirectBootStorage,
    val openMain: () -> MainStorage,
    val scheduler: Scheduler,
    val audio: AlarmAudio,
    val notices: NoticeSink,
    val now: () -> TimeSample,
    /** Random UUIDs: device, alarm and message identities. */
    val newId: () -> String,
    val zone: () -> ZoneId,
    val facts: () -> PlatformFacts = { PlatformFacts() },
    val settings: PublicSettings = PublicSettings(),
    /** Throws a [StorageException] when they cannot be used. Asked again after every change of the group. */
    val nodeKeys: () -> NodeKeys = { throw StorageException("No keys") },
    /** Only the owner of a group uses it. Asked at the first use: opening the key store must not delay or stop an alarm. */
    val signKeys: () -> SignKeys = { SignKeys.None },
    val transport: PeerTransport = PeerTransport.None,
    val mailboxes: Mailboxes = Mailboxes.None,
    val linkKeeper: LinkKeeper = LinkKeeper { _, _ -> },
    val storageNotice: StorageNotice = StorageNotice {},
    val diary: Diary = Diary.None,
    /** Technical messages only: no names, tokens or IDs. */
    val log: (String) -> Unit = {},
)

/**
 * What a locked screen may know. [otherStationMayRing] stays true until every node has confirmed the
 * last Stop or Snooze, or until it can no longer ring; it survives the next ring and a restart of the UI.
 */
data class PublicSnapshot(val station: PublicStationState, val otherStationMayRing: Boolean)

/**
 * This node and its group. [group] is null while the node is alone.
 *
 * @property farewells see [dev.wakemesh.runtime.storage.StoredState.farewells]
 */
data class NodeGroup(
    val deviceId: String,
    val epoch: Long,
    val group: GroupRecord?,
    val farewells: Map<String, GroupRecord> = emptyMap(),
)

/** Whether a peer has the plans that this node has sent to it. */
enum class PlanDelivery {
    CONFIRMED,

    /** The peer has not confirmed the last changes or has refused them, so it may ring by its old plan. */
    WAITING,

    /** Since the start of the process the peer has not confirmed anything. */
    UNKNOWN,
}

data class PeerContact(
    val isConnected: Boolean,
    /** Null when nothing was heard since the start of the process. */
    val lastUtcMs: Long?,
    val plans: PlanDelivery,
    /** It has another composition of the group with the same epoch, so neither of the two replaces the other. */
    val hasOtherGroup: Boolean = false,
    /** The same as [plans] for the last word of the owner about being away. CONFIRMED also when there is none, and for the owner. */
    val presence: PlanDelivery = PlanDelivery.CONFIRMED,
)

/** Whether the devices of this group may also meet at the relay (ADR-009). */
enum class CloudUse {
    /** This build knows no relay. */
    UNAVAILABLE,
    OFF,
    ON,
}

/** Input for private views. It never leaves the core process as a whole. */
internal data class CoreView(
    val state: State,
    val facts: PlatformFacts,
    val storageOk: Boolean,
    /** Null while the main storage is not open. */
    val group: NodeGroup?,
    /** The other members by device ID. */
    val peers: Map<String, PeerContact>,
    /** Members that have told that an alarm may not ring there. */
    val notReady: Set<String>,
    /** Members whose last word about that could not be used, so nobody knows. */
    val unclear: Set<String> = emptySet(),
    /** Devices that have not confirmed the new signing key of this phone, also removed ones. */
    val awaitKey: Set<String> = emptySet(),
    /** See [dev.wakemesh.runtime.storage.StoredState.wasRemoved]. */
    val wasRemoved: Boolean = false,
    val cloud: CloudUse = CloudUse.UNAVAILABLE,
)

enum class ReadinessIssue { STORAGE_FAILED, EXACT_ALARMS_OFF, NOTIFICATIONS_OFF, FULL_SCREEN_OFF, OVER_APPS_OFF, ALARMS_MUTED }

/** Answer to an address that the person has typed. */
enum class ConnectResult {
    /** The address is kept and tried. The list of devices shows whether it was right. */
    STARTED,

    /** The session has ended, may not manage members or needs a new confirmation of the person. */
    REFUSED,

    /** The address is kept until the owner allows the application to use the local network. */
    NO_PERMISSION,

    /** The address is kept for the next local network. */
    NO_NETWORK,

    /** Not an address, not a member, or the connections do not work. */
    FAILED,
}

/** Answer to a change of the group by its owner: a station is removed or forgotten, the signing key is replaced. */
enum class GroupResult {
    DONE,

    /** The session has ended, may not manage members or needs a new confirmation of the person. */
    REFUSED,

    /**
     * The storage or the keys do not work, or the change is not possible now. Over IPC also when the answer took too
     * long: then the change may still happen, and only the list of devices is right.
     */
    FAILED,
}

/** Answer to a private command. */
enum class EditResult {
    SAVED,
    SESSION_ENDED,

    /** This node is a station: the person has to confirm for ADMIN. */
    ADMIN_REQUIRED,

    /** The alarm has changed since the edited revision. */
    CONFLICT,

    /** The date and time are over. */
    IN_PAST,
    SKIP_LIMIT,
    INVALID,

    /** Nothing was changed, for example because the storage does not work. */
    FAILED,
}

