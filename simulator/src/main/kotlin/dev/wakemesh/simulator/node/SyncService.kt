package dev.wakemesh.simulator.node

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
import dev.wakemesh.simulator.mapping.isCovered
import dev.wakemesh.simulator.mapping.pendingSkips
import dev.wakemesh.simulator.mapping.snapshotInputs
import dev.wakemesh.simulator.mapping.toPayload
import dev.wakemesh.simulator.mapping.toSnapshotRecords
import dev.wakemesh.simulator.mapping.toSyncRequest
import dev.wakemesh.simulator.net.Station

/**
 * Reconciliation after a link returns, a deadline passes or a peer refuses a message. Every node
 * pulls from its peer: SYNC_REQUEST, then all SNAPSHOT pages, applied in one transaction. What a
 * snapshot cannot carry (newer skips, presence, readiness) follows as ordinary messages.
 */
class SyncService(private val node: SimNode, private val messenger: Messenger) {
    /** Volatile, in monotonic time. A request is open until a complete snapshot is applied. */
    private val open = HashMap<DeviceId, Long>()
    private val lastRequest = HashMap<DeviceId, Long>()

    /** Unfinished snapshots by ID: pages of two of them may arrive mixed. */
    private val pages = HashMap<DeviceId, LinkedHashMap<String, List<Snapshot>>>()

    /** Stop and Snooze results in the last snapshot made for each peer. */
    private val shown = HashMap<DeviceId, List<OccurrenceOutcome>>()

    fun reset() {
        open.clear()
        lastRequest.clear()
        pages.clear()
        shown.clear()
    }

    fun requestAll(cause: String) = (node.state.household.members - node.station.id).sortedBy { it.value }.forEach { request(it, cause) }

    fun request(peer: DeviceId, cause: String) {
        val station = Station.of(peer) ?: return
        // A new link starts a new exchange anyway.
        if (peer !in node.state.household.members || !node.world.network.isUp(node.station, station)) return
        val now = node.clock.monotonicMs
        lastRequest[peer] = now
        open[peer] = now
        messenger.dropFor(peer, Kind.SYNC_REQUEST)
        val corr = "sync:${node.station}-$station"
        node.trace("SYNC_START", cause, corr) { listOf("with" to station) }
        messenger.enqueueStatus(peer, Payload.SyncRequest(node.state.toSyncRequest()), corr)
        node.later(DeliveryPolicy.STATUS_TTL_MS) { if (open[peer] == now) request(peer, "no-snapshot") }
    }

    fun onRequest(peer: DeviceId, corr: String): Reply {
        sendSnapshot(peer, corr)
        val state = node.state
        state.pendingSkips(node.clock.utcMs).forEach { messenger.enqueueStatus(peer, it.toPayload(state.household.ownerId), corr) }
        presence().forEach { messenger.enqueueStatus(peer, it.toPayload(state.household.ownerId), corr) }
        receipts(peer).forEach { messenger.enqueueStatus(peer, it.toPayload(state.household.ownerId), corr) }
        // The peer had a reason to compare, so this node compares too, but does not answer forever.
        val last = lastRequest[peer]
        if (last == null || node.clock.monotonicMs - last > DEBOUNCE_MS) request(peer, "mutual")
        return Messenger.ACCEPTED
    }

    private fun sendSnapshot(peer: DeviceId, corr: String) {
        // Pages of an older snapshot are useless once a new one is made.
        messenger.dropFor(peer, Kind.SNAPSHOT)
        val all = node.state.toSnapshotRecords()
        shown[peer] = all.outcomes()
        val chunks = all.chunked(node.world.settings.snapshotPageRecords).ifEmpty { listOf(emptyList()) }
        val id = node.world.ids.nextUuid()
        chunks.forEachIndexed { index, records ->
            val page = Snapshot.newBuilder()
                .setSnapshotId(id)
                .setWriterId(node.station.id.value)
                .setWatermark(node.state.alarms.values.maxOfOrNull { it.latestRevision } ?: 0)
                .setPage(index + 1)
                .setTotal(chunks.size)
                .addAllRecords(records)
                .build()
            messenger.enqueueStatus(peer, Payload.Snapshot(page), corr)
        }
    }

    /** Pages are kept in memory: an unfinished snapshot changes nothing and is requested again. */
    fun onPage(origin: Origin.Remote, page: Snapshot, corr: String): Reply {
        val peer = origin.senderId
        if (page.writerId != peer.value) return Reply(ResultCode.REJECTED, Reason.FORBIDDEN)
        val unfinished = pages.getOrPut(peer, ::LinkedHashMap)
        val collected = unfinished.remove(page.snapshotId).orEmpty() + page
        if (unfinished.size >= MAX_UNFINISHED) unfinished.remove(unfinished.keys.first())
        unfinished[page.snapshotId] = collected
        when (val assembly = assembleSnapshot(collected)) {
            is SnapshotAssembly.Incomplete ->
                node.trace("SNAPSHOT_PARTIAL", "page", corr) { listOf("missing" to assembly.missingPages.sorted()) }
            is SnapshotAssembly.Inconsistent -> {
                unfinished.remove(page.snapshotId)
                request(peer, "bad-snapshot")
            }
            is SnapshotAssembly.Complete -> {
                unfinished.remove(page.snapshotId)
                complete(origin, assembly, corr)
            }
        }
        return Messenger.ACCEPTED
    }

    private fun complete(origin: Origin.Remote, snapshot: SnapshotAssembly.Complete, corr: String) {
        val peer = origin.senderId
        val state = node.state
        val inputs = snapshotInputs(state, peer, snapshot.snapshotId, origin.sentUtcMs, origin.membershipEpoch, snapshot.records)
        val outcomes = snapshot.records.outcomes()
        val confirmed = state.occurrences.values.mapNotNull { occurrence ->
            occurrence.delivery?.takeIf { peer in it.unconfirmed && isCovered(occurrence, outcomes) }
        }.map { Input.PeerAck(origin, it.messageId, ResultCode.APPLIED) }
        node.trace("SNAPSHOT_COMPLETE", "sync", corr) { listOf("from" to Station.alias(peer), "records" to snapshot.records.size) }
        if (inputs.isNotEmpty() || confirmed.isNotEmpty()) node.applyAll(inputs + confirmed, "sync", corr)
        open.remove(peer)
        // The peer may wait for a confirmation of its Stop or Snooze. The result could come from a
        // third node after the last snapshot for this peer, so compare with what it was shown.
        if (shown[peer] != node.state.toSnapshotRecords().outcomes()) sendSnapshot(peer, corr)
    }

    private fun List<SnapshotRecord>.outcomes(): List<OccurrenceOutcome> = filter { it.hasOutcome() }.map { it.outcome }

    /** Current readiness of this node: an old receipt may have expired on the way. */
    private fun receipts(peer: DeviceId): List<Outbound> = node.state.occurrences.values.mapNotNull { occurrence ->
        val plan = occurrence.targets[node.station.id]
        val concerned = peer in occurrence.targets || peer == node.state.household.ownerId
        if (plan == null || plan.armState != ArmState.ARMED || !concerned) return@mapNotNull null
        Outbound.Armed(occurrence.id, occurrence.planRevision, occurrence.round, plan.triggerUtcMs)
    }

    private fun presence(): List<Outbound> {
        val state = node.state
        if (state.household.ownerId != node.station.id) return emptyList()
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
    }
}
