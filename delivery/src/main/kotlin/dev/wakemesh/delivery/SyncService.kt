package dev.wakemesh.delivery

import dev.wakemesh.domain.model.ArmState
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.Origin
import dev.wakemesh.domain.model.Outbound
import dev.wakemesh.domain.model.PresenceReport
import dev.wakemesh.domain.model.PresenceSource
import dev.wakemesh.domain.model.Reason
import dev.wakemesh.domain.model.Reply
import dev.wakemesh.domain.model.ResultCode
import dev.wakemesh.protocol.Kind
import dev.wakemesh.protocol.Payload
import dev.wakemesh.protocol.SnapshotAssembly
import dev.wakemesh.protocol.assembleSnapshot
import dev.wakemesh.protocol.v1.OccurrenceOutcome
import dev.wakemesh.protocol.v1.Snapshot
import dev.wakemesh.protocol.v1.SnapshotRecord

/**
 * Reconciliation after a link returns, a deadline passes or a peer refuses a message. Every node
 * pulls from its peer: SYNC_REQUEST, then all SNAPSHOT pages, applied in one transaction. What a
 * snapshot cannot carry (presence, readiness) follows as ordinary messages.
 */
class SyncService internal constructor(
    private val node: DeliveryNode,
    private val messenger: Messenger,
    private val pageRecords: Int,
) {
    /** Volatile, in monotonic time. A request is open until a complete snapshot is applied. */
    private val open = HashMap<DeviceId, Long>()
    private val lastRequest = HashMap<DeviceId, Long>()

    /** Peers whose open request lies in their mailbox. Its answer will have everything up to then. */
    private val asked = HashSet<DeviceId>()

    /** Unfinished snapshots by ID: pages of two of them may arrive mixed. */
    private val pages = HashMap<DeviceId, LinkedHashMap<String, List<Snapshot>>>()

    /** Answer to the last whole snapshot of each peer, for its pages that come again. */
    private val answered = HashMap<DeviceId, Pair<String, Reply>>()

    /** Time of the next comparison with a peer, because of rings of its old plans here. */
    private val outdatedUntil = HashMap<DeviceId, Long>()

    /** Stop and Snooze results in the last snapshot made for each peer. */
    private val shown = HashMap<DeviceId, List<OccurrenceOutcome>>()

    internal fun reset() {
        open.clear()
        lastRequest.clear()
        asked.clear()
        pages.clear()
        answered.clear()
        outdatedUntil.clear()
        shown.clear()
    }

    suspend fun requestAll(cause: String) = (node.state.household.members - node.state.self).sortedBy { it.value }.forEach { request(it, cause) }

    /** @param isLost the answer to an earlier request may be lost too */
    suspend fun request(peer: DeviceId, cause: String, isLost: Boolean = false) {
        // A new link starts a new exchange anyway.
        if (peer !in node.state.household.members || !messenger.isReachable(peer)) return
        val isConnected = node.isConnected(peer)
        if (!isConnected && !isLost && peer in asked && peer in open) return
        if (isConnected) asked -= peer else asked += peer
        val now = node.monotonicMs
        lastRequest[peer] = now
        open[peer] = now
        messenger.dropFor(peer, Kind.SYNC_REQUEST)
        val corr = "sync:${node.state.self.value}-${peer.value}"
        node.trace("SYNC_START", cause, corr) { listOf("with" to peer) }
        messenger.enqueueStatus(peer, Payload.SyncRequest(node.state.toSyncRequest()), corr)
        node.later(messenger.lifetimeMs(peer)) {
            if (open[peer] == now) {
                asked -= peer
                request(peer, "no-snapshot")
            }
        }
    }

    internal suspend fun onRequest(peer: DeviceId, corr: String): Reply {
        val isConnected = node.isConnected(peer)
        // An answer of the peer may be lost, and nothing else would repeat the question.
        if (!isConnected) messenger.postCommands(peer)
        sendSnapshot(peer, corr)
        val state = node.state
        sendPresence(peer, corr)
        receipts(peer).forEach { messenger.enqueueStatus(peer, it.toPayload(state.household.ownerId), corr) }
        // The peer had a reason to compare, so this node compares too, but does not answer forever.
        val last = lastRequest[peer]
        // Two devices that are never there together would ask each other for ever, so through mailboxes only once a day.
        val pause = if (isConnected) DEBOUNCE_MS else DeliveryPolicy.MAILBOX_TTL_MS
        if (last == null || node.monotonicMs - last > pause) request(peer, "mutual")
        return Messenger.ACCEPTED
    }

    /** The present one instead of everything that [peer] has not confirmed. Only the owner has something to send. */
    internal suspend fun sendPresence(peer: DeviceId, corr: String) {
        if (peer !in node.state.household.members || !messenger.isReachable(peer)) return
        val present = presence().ifEmpty { return }
        messenger.dropFor(peer, Kind.PRESENCE_UPDATE)
        present.forEach { messenger.enqueueStatus(peer, it.toPayload(node.state.household.ownerId), corr) }
    }

    private suspend fun sendSnapshot(peer: DeviceId, corr: String) {
        // Pages of an older snapshot are useless once a new one is made.
        messenger.dropFor(peer, Kind.SNAPSHOT)
        val all = node.state.toSnapshotRecords(node.utcMs)
        shown[peer] = all.outcomes()
        val chunks = all.pages(pageRecords)
        val id = node.newId().value
        val sent = chunks.mapIndexed { index, records ->
            val page = Snapshot.newBuilder()
                .setSnapshotId(id)
                .setWriterId(node.state.self.value)
                .setWatermark(node.state.alarms.values.maxOfOrNull { it.latestRevision } ?: 0)
                .setPage(index + 1)
                .setTotal(chunks.size)
                .addAllRecords(records)
                .build()
            messenger.enqueueStatus(peer, Payload.Snapshot(page), corr)
        }
        messenger.plans.onSnapshot(peer, sent.toSet())
    }

    /**
     * Pages are kept in memory: an unfinished snapshot changes nothing and is requested again. The sender takes the
     * answers as a confirmation of the whole, so no page is accepted before all of them are applied and saved. Until
     * then the answer is FAILED, and the page comes again.
     */
    internal suspend fun onPage(origin: Origin.Remote, page: Snapshot, corr: String): Reply {
        val peer = origin.senderId
        if (page.writerId != peer.value) return Reply(ResultCode.REJECTED, Reason.FORBIDDEN)
        answered[peer]?.let { (id, reply) -> if (id == page.snapshotId) return reply }
        val unfinished = pages.getOrPut(peer, ::LinkedHashMap)
        val collected = (unfinished.remove(page.snapshotId).orEmpty() + page).distinct()
        if (unfinished.size >= MAX_UNFINISHED) unfinished.remove(unfinished.keys.first())
        unfinished[page.snapshotId] = collected
        return when (val assembly = assembleSnapshot(collected)) {
            is SnapshotAssembly.Incomplete -> {
                node.trace("SNAPSHOT_PARTIAL", "page", corr) { listOf("missing" to assembly.missingPages.sorted()) }
                Reply(ResultCode.FAILED, Reason.INVALID_STATE)
            }
            is SnapshotAssembly.Inconsistent -> {
                unfinished.remove(page.snapshotId)
                // The open request in the mailbox has had its answer. With a pause: the next one may be as bad.
                if (node.isConnected(peer)) request(peer, "bad-snapshot") else messenger.onMailboxLoss()
                Reply(ResultCode.REJECTED, Reason.INVALID_STATE)
            }
            is SnapshotAssembly.Complete -> {
                unfinished.remove(page.snapshotId)
                complete(origin, assembly, corr).also { if (it.code != ResultCode.FAILED) answered[peer] = page.snapshotId to it }
            }
        }
    }

    private suspend fun complete(origin: Origin.Remote, snapshot: SnapshotAssembly.Complete, corr: String): Reply {
        val peer = origin.senderId
        val state = node.state
        val inputs = snapshotInputs(state, peer, snapshot.snapshotId, origin.sentUtcMs, origin.membershipEpoch, snapshot.records)
        val outcomes = snapshot.records.outcomes()
        val confirmed = state.occurrences.values.mapNotNull { occurrence ->
            occurrence.delivery?.takeIf { peer in it.unconfirmed && isCovered(occurrence, outcomes) }
        }.map { Input.PeerAck(origin, it.messageId, ResultCode.APPLIED) }
        node.trace("SNAPSHOT_COMPLETE", "sync", corr) { listOf("from" to peer, "records" to snapshot.records.size) }
        val all = inputs + confirmed
        val replies = if (all.isEmpty()) emptyList() else node.apply(all, "sync", corr)
        open.remove(peer)
        asked.remove(peer)
        // The peer may wait for a confirmation of its Stop or Snooze. The result could come from a
        // third node after the last snapshot for this peer, so compare with what it was shown.
        if (shown[peer] != node.state.toSnapshotRecords(node.utcMs).outcomes()) sendSnapshot(peer, corr)
        val plans = all.zip(replies).filter { (input, _) -> input is Input.UpsertAlarm || input is Input.DeleteAlarm }.map { it.second }
        return answer(peer, plans)
    }

    /** The peer shows its plans as confirmed after this, so a plan that is not in force here must not be accepted. */
    private fun answer(peer: DeviceId, plans: List<Reply>): Reply {
        plans.firstOrNull { it.code == ResultCode.FAILED }?.let { return it }
        plans.firstOrNull { it.code == ResultCode.REJECTED || it.original == ResultCode.REJECTED }
            ?.let { return Reply(ResultCode.REJECTED, it.reason) }
        return refusalForOldRing(peer) ?: Messenger.ACCEPTED
    }

    /** Not null while this node rings or will ring by an old plan of [peer], although its changes are saved. */
    internal fun refusalForOldRing(peer: DeviceId): Reply? {
        val until = node.state.outdatedRingUntilUtcMs(peer, node.utcMs)
        if (until == null) {
            outdatedUntil.remove(peer)
            return null
        }
        // Before that time the answer would be the same.
        if (outdatedUntil.put(peer, until) != until) {
            node.later(until - node.utcMs + AFTER_RING_MS) { if (outdatedUntil.remove(peer, until)) request(peer, "old-ring-over") }
        }
        return Reply(ResultCode.REJECTED, Reason.CLOCK_SKEW)
    }

    private fun List<SnapshotRecord>.outcomes(): List<OccurrenceOutcome> = filter { it.hasOutcome() }.map { it.outcome }

    /** Current readiness of this node: an old receipt may have expired on the way. */
    private fun receipts(peer: DeviceId): List<Outbound> = node.state.occurrences.values.mapNotNull { occurrence ->
        val plan = occurrence.targets[node.state.self]
        val concerned = peer in occurrence.targets || peer == node.state.household.ownerId
        if (plan == null || plan.armState != ArmState.ARMED || !concerned) return@mapNotNull null
        Outbound.Armed(occurrence.id, occurrence.planRevision, occurrence.round, plan.triggerUtcMs)
    }

    private fun presence(): List<Outbound> {
        val state = node.state
        if (state.household.ownerId != node.state.self) return emptyList()
        val known = state.presence
        return listOfNotNull(
            known.manual?.let { message(known.manualSeq, PresenceSource.MANUAL, it) },
            known.automatic?.let { message(known.automaticSeq, PresenceSource.AUTOMATIC, it) },
        )
    }

    private fun message(seq: Long, source: PresenceSource, report: PresenceReport) = Outbound.Presence(seq, source, report)

    private companion object {
        const val DEBOUNCE_MS = 30_000L
        const val MAX_UNFINISHED = 3
        const val AFTER_RING_MS = 5_000L
    }
}

/** Leaves room for the envelope and the lengths of the records. */
private const val PAGE_BYTES = 48 * 1024

/** By number and by size: a page has to fit into one frame. At least one page, also without records. */
internal fun List<SnapshotRecord>.pages(maxRecords: Int): List<List<SnapshotRecord>> {
    val pages = mutableListOf(mutableListOf<SnapshotRecord>())
    var bytes = 0
    for (record in this) {
        val isFull = pages.last().size == maxRecords || bytes + record.serializedSize > PAGE_BYTES
        if (isFull && pages.last().isNotEmpty()) {
            pages += mutableListOf<SnapshotRecord>()
            bytes = 0
        }
        pages.last() += record
        bytes += record.serializedSize
    }
    return pages
}
