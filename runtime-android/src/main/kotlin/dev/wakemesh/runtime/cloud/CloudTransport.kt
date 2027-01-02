package dev.wakemesh.runtime.cloud

import com.google.protobuf.ByteString
import dev.wakemesh.channel.FrameSigner
import dev.wakemesh.channel.cloud.CloudEnd
import dev.wakemesh.channel.cloud.CloudPosition
import dev.wakemesh.channel.cloud.CloudRefusal
import dev.wakemesh.channel.cloud.CloudRoster
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.TimeSample
import dev.wakemesh.protocol.VerifiedMembership
import dev.wakemesh.runtime.core.Mailboxes
import dev.wakemesh.runtime.core.NodeGroup
import dev.wakemesh.runtime.security.NodeKeys
import dev.wakemesh.runtime.storage.CloudRecord
import dev.wakemesh.runtime.storage.CloudStore
import dev.wakemesh.runtime.storage.GroupRecord
import dev.wakemesh.runtime.storage.StorageException
import java.io.IOException
import java.net.URI
import java.security.GeneralSecurityException
import java.security.ProviderException
import kotlin.random.Random
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Where the relay is. Only a device with [enrollKey] can start a group there. */
class CloudServer(val address: URI, val enrollKey: String?)

/** Receives what comes out of the mailbox of this node, in order. */
interface CloudEvents {
    /** @return false when it was not saved. Then it comes again */
    suspend fun onFrame(frame: ByteArray): Boolean

    /** Something for this node was lost. */
    suspend fun onLoss()
}

/**
 * Mailboxes at the relay (ADR-008, ADR-009). Works only while the composition of the group has a route, which only the
 * owner gives to it. Without it only the earlier group of this owner is deleted there. The alarms of this process do not
 * depend on it.
 *
 * @param network a new value for every change of the way to the internet, null without one
 */
class CloudTransport(
    private val server: CloudServer?,
    private val network: Flow<Any?>,
    private val store: () -> CloudStore,
    private val keys: () -> NodeKeys,
    private val events: CloudEvents,
    private val now: () -> TimeSample,
    private val log: (String) -> Unit = {},
    private val connect: (route: String, deviceId: String, signer: FrameSigner) -> CloudLink = { route, deviceId, signer ->
        RelayLink(checkNotNull(server).address, route, deviceId, signer)
    },
) : Mailboxes {
    private data class Place(val deviceId: String, val group: GroupRecord)

    private val held = HeldFrames(now)

    @Volatile
    private var record: CloudRecord? = null

    /** Until then nobody knows which key the relay has. */
    @Volatile
    private var isLoaded = false

    override val isAvailable: Boolean get() = server != null

    override fun post(peer: DeviceId, frame: ByteArray, expiresUtcMs: Long) = held.add(peer, frame, expiresUtcMs)

    override fun clear() = held.clear()

    override fun knowsSignKey(route: String, key: ByteString): Boolean {
        if (server == null) return true
        if (!isLoaded) return false
        val known = record
        // Without a route only the group that is still to be deleted needs a key.
        if (route.isEmpty()) return known?.ownerKey == null || known.ownerKey == key
        return known != null && known.route == route && known.rosterEpoch > 0 && known.ownerKey == key
    }

    /** Works until it is cancelled. */
    suspend fun run(groups: Flow<NodeGroup?>) {
        if (server == null) return
        val places = groups.map { node -> node?.group?.let { Place(node.deviceId, it) } }.distinctUntilChanged()
        combine(places, network.distinctUntilChanged()) { place, way -> place to way }
            .collectLatest { (place, way) -> place?.let { work(it, hasWay = way != null) } }
    }

    private suspend fun work(place: Place, hasWay: Boolean) {
        val composition = place.group.verified() ?: return
        val pause = Pause()
        while (true) {
            try {
                record = onDisk { store().load() }
                isLoaded = true
                if (!hasWay) return
                deleteFormerGroup(place, composition)
                if (composition.document.cloudRoute.isEmpty()) return
                Session(place.deviceId, composition, signingKeys(place, composition)).run()
            } catch (e: IOException) {
                delay(pause.after(e))
            }
        }
    }

    /**
     * The owner has turned the cloud off, or off and on again: then the relay has no reason to keep the earlier group.
     *
     * @throws IOException when the relay has not done it and it must be tried again
     */
    private suspend fun deleteFormerGroup(place: Place, composition: VerifiedMembership) {
        val route = composition.document.cloudRoute
        val former = record?.takeIf { it.route != route } ?: return
        val knownKey = former.ownerKey ?: return
        val own = signingKeys(place, composition)
        // The relay may have the current key already when its answer was lost.
        val known = own.signingWith(knownKey)
        val isDeleted = listOfNotNull(known, own).distinctBy { it.signKey }
            .any { connect(former.route, place.deviceId, it.signer).isGroupDeleted() }
        if (!isDeleted) {
            if (route.isEmpty() && known != null) throw CloudRefusal(FORBIDDEN, null)
            // Without the key nothing can delete it, and a new group must not wait for it. The relay forgets the earlier
            // one by itself after months.
            log("The relay does not delete the earlier group")
        }
        save(CloudRecord(route))
    }

    /** @return false when the relay does not take the key */
    private suspend fun CloudLink.isGroupDeleted(): Boolean = try {
        deleteGroup()
        true
    } catch (e: CloudRefusal) {
        when (e.status) {
            NOT_FOUND -> true
            FORBIDDEN -> false
            else -> throw e
        }
    }

    private suspend fun save(next: CloudRecord) {
        onDisk { store().save(next) }
        record = next
    }

    private suspend fun <T> onDisk(work: suspend () -> T): T = try {
        work()
    } catch (e: StorageException) {
        throw OwnFailureException(e)
    }

    /** @throws IOException when they cannot be used now */
    private fun signingKeys(place: Place, composition: VerifiedMembership): NodeKeys {
        val own = try {
            keys().signingIn(composition, place.deviceId)
        } catch (e: StorageException) {
            throw OwnFailureException(e)
        } catch (e: GeneralSecurityException) {
            throw OwnFailureException(e)
        } catch (e: ProviderException) {
            throw OwnFailureException(e)
        }
        return own ?: throw IOException("the signing key is lost")
    }

    /** One composition in one network. */
    private inner class Session(private val deviceId: String, private val composition: VerifiedMembership, private val own: NodeKeys) {
        private val route = composition.document.cloudRoute
        private val isOwner = composition.document.ownerId == deviceId
        private val link = connect(route, deviceId, own.signer)

        /** @throws IOException when the relay does not know this composition yet. Never returns */
        suspend fun run() {
            val known = record?.takeIf { it.route == route } ?: CloudRecord(route)
            record = known
            if (isOwner) tellRoster(known)
            coroutineScope {
                launch { sendAll() }
                receiveAll()
            }
        }

        private suspend fun tellRoster(known: CloudRecord) {
            val epoch = composition.document.epoch
            if (known.rosterEpoch >= epoch && known.ownerKey == own.signKey) return
            if (known.rosterEpoch == 0L) enroll(known) else replaceRoster(checkNotNull(known.ownerKey))
            save(checkNotNull(record).copy(rosterEpoch = epoch, ownerKey = own.signKey))
        }

        private suspend fun enroll(known: CloudRecord) {
            val key = checkNotNull(server).enrollKey ?: throw IOException("this device cannot start a group at the relay")
            val firstKey = known.ownerKey ?: own.signKey
            // First: when the answer is lost, this phone still knows that there may be a group to delete.
            if (known.ownerKey == null) save(known.copy(ownerKey = firstKey))
            try {
                link.createGroup(key, roster(own.signer))
            } catch (e: CloudRefusal) {
                // Started earlier, but the disk does not know it.
                if (e.status != CONFLICT) throw e
                replaceRoster(firstKey)
            }
        }

        /** The relay believes a new key when the one that it knows has signed it (ADR-007). */
        private suspend fun replaceRoster(knownKey: ByteString) {
            val last = own.signingWith(knownKey)?.signer?.takeIf { knownKey != own.signKey } ?: return putRoster(link, own.signer)
            try {
                putRoster(connect(route, deviceId, last), last)
            } catch (e: CloudRefusal) {
                // It has the new key already, and its answer was lost.
                if (e.status != FORBIDDEN) throw e
                putRoster(link, own.signer)
            }
        }

        private suspend fun putRoster(link: CloudLink, signer: FrameSigner) = try {
            link.replaceRoster(roster(signer))
        } catch (e: CloudRefusal) {
            if (e.status == NOT_FOUND) save(CloudRecord(route))
            // It has this epoch or a newer one.
            if (e.status != CONFLICT) throw e
            Unit
        }

        private fun roster(signer: FrameSigner): ByteArray = composition.document.run {
            try {
                CloudRoster(route, groupId, epoch, ownerId, membersList.associate { it.deviceId to it.signKey }).sign(signer)
            } catch (e: GeneralSecurityException) {
                throw OwnFailureException(e)
            } catch (e: ProviderException) {
                throw OwnFailureException(e)
            }
        }

        private suspend fun sendAll() {
            val pause = Pause()
            while (true) {
                val next = held.next()
                try {
                    val seconds = ((next.expiresUtcMs - now().utcMs) / MS_IN_SECOND).coerceIn(1, MAX_TTL_SECONDS)
                    link.send(next.frame, next.key, seconds)
                    held.remove(next)
                    pause.reset()
                } catch (e: CloudRefusal) {
                    when (e.status) {
                        // The relay may not know this recipient yet. The others must not wait for it.
                        FORBIDDEN -> held.rest(next.peer, LONG_PAUSE_MS)
                        BAD_REQUEST, CONFLICT, TOO_LARGE -> {
                            log("The relay does not take a frame: ${e.status}")
                            held.remove(next)
                        }
                        else -> if (e.status >= SERVER_ERROR && e.retryAfterMs == null) held.awaitNews(pause.after(e)) else delay(pause.after(e))
                    }
                } catch (e: IOException) {
                    held.awaitNews(pause.after(e))
                }
            }
        }

        private suspend fun receiveAll() {
            val pause = Pause()
            while (true) {
                val wait = try {
                    while (link.pull(sink)) currentCoroutineContext().ensureActive()
                    val start = now().monotonicMs
                    val end = try {
                        link.listen(sink)
                    } finally {
                        // Most connections end with an exception.
                        if (now().monotonicMs - start >= STEADY_MS) pause.reset()
                    }
                    when (end) {
                        // Another process of this device. They would replace each other for ever.
                        CloudEnd.REPLACED -> LONG_PAUSE_MS
                        CloudEnd.ACCESS_ENDED -> pause.afterRefusal()
                        CloudEnd.LOST, CloudEnd.OTHER -> pause.next()
                    }
                } catch (e: CloudRefusal) {
                    // The relay forgets a group that nobody has used for months.
                    if (e.status == NOT_FOUND && isOwner) {
                        save(CloudRecord(route))
                        throw e
                    }
                    pause.after(e)
                } catch (e: IOException) {
                    pause.after(e)
                }
                delay(wait)
            }
        }

        private val sink = object : CloudSink {
            override fun position() = checkNotNull(record).position

            override suspend fun save(frames: List<ByteArray>, position: CloudPosition, isLost: Boolean) {
                // All of it may come again: the core knows the messages that it has had.
                // Every one of them, also behind a refused one: a Stop must silence the ring with a full disk, too (R4).
                val areSaved = frames.map { events.onFrame(it) }
                if (false in areSaved) throw OwnFailureException(null)
                save(checkNotNull(record).copy(position = position))
                // Not on the disk: every start of the process compares everything anyway.
                if (isLost) events.onLoss()
            }
        }
    }

    private companion object {
        const val BAD_REQUEST = 400
        const val FORBIDDEN = 403
        const val NOT_FOUND = 404
        const val CONFLICT = 409
        const val TOO_LARGE = 413
        const val SERVER_ERROR = 500
        const val MS_IN_SECOND = 1_000L
        const val MAX_TTL_SECONDS = 86_400L
        const val LONG_PAUSE_MS = 5 * 60_000L

        /** A connection that lasts so long was a good one. */
        const val STEADY_MS = 60_000L
    }
}

/** The disk or the key store of this node has refused. The relay is not the reason. */
private class OwnFailureException(cause: Exception?) : IOException("disk or keys", cause)

/** Growing pauses, up to a fifth longer so that the devices do not try in step. */
internal class Pause {
    private var failures = 0

    fun reset() {
        failures = 0
    }

    fun next(): Long = grown(FIRST_MS, LONGEST_MS)

    /** Mostly nothing changes until the owner does something, and every attempt counts for the whole home network. */
    fun afterRefusal(): Long = grown(FIRST_REFUSED_MS, LONGEST_REFUSED_MS)

    fun after(e: IOException): Long {
        if (e is OwnFailureException) return minOf(next(), LONGEST_OWN_MS)
        val refusal = e as? CloudRefusal ?: return next()
        val pause = if (refusal.status in REFUSALS) afterRefusal() else next()
        return maxOf(pause, refusal.retryAfterMs ?: 0)
    }

    private fun grown(first: Long, longest: Long): Long {
        val pause = (first shl failures).coerceAtMost(longest)
        if (failures < DOUBLINGS) failures++
        return pause + Random.nextLong(pause / 5)
    }

    private companion object {
        const val FIRST_MS = 1_000L
        const val LONGEST_MS = 5 * 60_000L

        /** The relay is there, and a Stop may come at any moment. Without a saved position there is no live connection. */
        const val LONGEST_OWN_MS = 30_000L
        const val FIRST_REFUSED_MS = 30_000L
        const val LONGEST_REFUSED_MS = 15 * 60_000L
        const val DOUBLINGS = 10
        val REFUSALS = setOf(403, 404)
    }
}
