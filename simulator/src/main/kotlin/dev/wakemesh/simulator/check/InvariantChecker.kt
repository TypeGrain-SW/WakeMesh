package dev.wakemesh.simulator.check

import dev.wakemesh.domain.model.AlarmId
import dev.wakemesh.domain.model.ArmState
import dev.wakemesh.domain.model.Effect
import dev.wakemesh.domain.model.EffectVersion
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.MessageId
import dev.wakemesh.domain.model.OccurrenceId
import dev.wakemesh.domain.model.Origin
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.ResultCode
import dev.wakemesh.domain.model.State
import dev.wakemesh.domain.model.Transition
import dev.wakemesh.domain.model.TriggerKey
import dev.wakemesh.protocol.Payload
import dev.wakemesh.simulator.World
import dev.wakemesh.simulator.net.Station
import dev.wakemesh.simulator.node.SimNode
import java.time.Instant
import java.time.LocalDate
import kotlin.math.abs

data class Violation(val rule: String, val timeUtcMs: Long, val node: String, val text: String) {
    override fun toString() = "$rule at ${Instant.ofEpochMilli(timeUtcMs)} on $node: $text"
}

/**
 * Rules R1-R7 of RFC section 2 as far as they apply without hardware. The facts come from the
 * virtual timers, players and frames, the expectations from [ExpectedPlan].
 */
class InvariantChecker(private val world: World) : WorldObserver {
    private data class Started(val station: Station, val id: OccurrenceId, val planRevision: Long, val round: Int)

    private val found = ArrayList<Violation>()
    private val plans = Station.entries.associateWith { ExpectedPlan(it.id) }
    /** Sounds that have really started. Every round and every plan of a date needs its own. */
    private val started = HashSet<Started>()

    /** Revisions of the rings that the user has stopped somewhere. */
    private val userStops = HashMap<OccurrenceId, Long>()

    /** Messages of these Stops with the revisions that they are about. */
    private val stopMessages = HashMap<MessageId, Long>()

    /** Stops that a node has received and dropped for good as outdated, with their revisions. */
    private val droppedStops = HashMap<Pair<Station, OccurrenceId>, Long>()

    /** Stops of a ring that came too early under a fast clock: final only on that node (ADR-002). */
    val falseStops = HashSet<OccurrenceId>()

    /** Rings that were silenced by presence in the step that ends the previous sound of their date. */
    private val suppressedNext = HashSet<Pair<Station, OccurrenceId>>()

    /** What the engine of the author must have marked, by alarm and revision. */
    /** Marks of a revision by its author: of the whole alarm under null and of every labelled date. */
    private val movedMarks = HashMap<Pair<AlarmId, Long>, Map<LocalDate?, Long>>()

    fun isStop(message: MessageId?) = message in stopMessages

    /** Snoozes made with a wrong clock: a snapshot has no send time, so a peer may refuse the end time. */
    val doubtfulSnoozes = HashSet<OccurrenceId>()

    val violations: List<Violation> get() = found

    /** Stopped occurrences; the value is the newest revision that a Stop was about. */
    val stops: Map<OccurrenceId, Long> get() = userStops

    /** Every real start of a sound with its true time, resumed sounds excluded. */
    val ringLog = ArrayList<Triple<Station, OccurrenceId, Long>>()

    fun fail(rule: String, node: SimNode, text: String) {
        node.trace("VIOLATION", rule, "-") { listOf("text" to text) }
        if (found.size < MAX_VIOLATIONS) found += Violation(rule, world.loop.now, node.station.name, text)
    }

    override fun problem(node: SimNode, text: String) = fail("SIM", node, text)

    override fun beforeInput(node: SimNode) = sweep(node)

    override fun afterEvent() = world.nodes.values.forEach { if (it.running) sweep(it) }

    /** Finds rings that did not happen. Time in which the device was off is not held against it. */
    private fun sweep(node: SimNode) {
        val utc = node.clock.utcMs
        val now = world.loop.now
        val plan = plan(node)
        plan.extend(utc, now)
        plan.reopen(node.clock.bootId, utc, now)
        plan.openMoved(utc, now)
        for (ring in plan.rings.values) {
            val hadTime = now - maxOf(ring.since, node.stableSince) > REACTION_MS
            if (ring.isPending && utc - ring.triggerUtcMs > REACTION_MS) {
                if (hadTime && !ring.optional) {
                    fail("R1", node, "${name(ring.id)} round ${ring.round} did not ring at ${Instant.ofEpochMilli(ring.triggerUtcMs)}")
                }
                if (hadTime || ring.isTooLate(node.clock.sample())) ring.doneRound = ring.round
            }
            if (ring.cut && !ring.stopped && hadTime) {
                ring.cut = false
                if (!isRingOver(ring, utc) && ring.doneRound == ring.round) {
                    fail("R1", node, "${name(ring.id)} was cut by a process loss and did not resume")
                }
            }
        }
    }

    override fun reduced(node: SimNode, input: Input, before: State, transition: Transition) {
        val applied = transition.reply.code == ResultCode.APPLIED
        val plan = plan(node)
        val utc = node.clock.utcMs
        val now = world.loop.now
        if (applied) {
            when (input) {
                is Input.UpsertAlarm -> {
                    plan.plan(input, utc, now)
                    movedRevision(node, input, transition.state)
                }
                is Input.DeleteAlarm -> plan.delete(input, utc, now)
                is Input.SkipOccurrence -> plan.skip(input, utc, now)
                is Input.PresenceUpdate -> plan.presence(input.source, input.report, utc)
                is Input.LocalStop -> {
                    if (plan.rings[input.occurrenceId]?.let { now < it.baseUtcMs - ExpectedPlan.TOLERANCE_MS } == true) falseStops += input.occurrenceId
                    val revision = stop(node, input.occurrenceId, null, before, transition.state)
                    stopMessages[input.origin.messageId] = revision
                    userStops.merge(input.occurrenceId, revision, ::maxOf)
                }
                is Input.RemoteStop -> stop(node, input.occurrenceId, input.planRevision, before, transition.state)
                is Input.LocalSnooze -> {
                    val id = input.occurrenceId
                    if (abs(node.clock.errorMs) > ExpectedPlan.TOLERANCE_MS) doubtfulSnoozes += id
                    val duration = input.durationSec ?: transition.state.occurrences.getValue(id).snoozeSec
                    plan.snooze(id, null, null, utc + duration * 1000L, null, node.clock.sample(), now)
                }
                is Input.RemoteSnooze -> {
                    val sample = node.clock.sample()
                    plan.snooze(input.occurrenceId, input.planRevision, input.round, input.resumeUtcMs, input.fromOffsetSec, sample, now)
                }
                is Input.PeerArmed -> receipt(node, input)
                is Input.Reconcile -> {
                    plan.clockCorrected(node.clock.bootId, utc)
                    // After a reboot the ten minutes are counted by the clock, right or wrong.
                    plan.rings.values.filter { it.cut && it.soundBoot != node.clock.bootId && utc - it.soundUtcMs >= RING_MS }.forEach { it.cut = false }
                }
                is Input.PeerAck -> confirmation(node, input, before, transition.state)
                else -> Unit
            }
        }
        if (input is Input.RemoteStop && transition.reply.code == ResultCode.STALE) {
            droppedStops.merge(node.station to input.occurrenceId, input.planRevision, ::maxOf)
        }
        suppression(node, before, transition.state)
        for (effect in transition.effects.filterIsInstance<Effect.StartAudio>()) {
            plan.nextRing(effect.occurrenceId, utc, now)?.takeIf { it === plan.rings[it.id] }?.reach(node.clock.bootId, utc, now)
        }
    }

    /** R3: a Stop ends one occurrence and leaves all the others as they were. */
    private fun stop(node: SimNode, id: OccurrenceId, revision: Long?, before: State, after: State): Long {
        val stopped = plan(node).stop(id, revision, node.clock.utcMs, world.loop.now)
        for ((other, was) in before.occurrences) {
            if (other == id || was.phase in CLOSED) continue
            val phase = after.occurrences[other]?.phase
            if (phase == null || phase in CLOSED) fail("R3", node, "Stop of ${name(id)} changed ${name(other)} to $phase")
        }
        return stopped
    }

    /** ADR-002: the engine of the author marks a move to a later time, and the mark reaches every node unchanged. */
    private fun movedRevision(node: SimNode, input: Input.UpsertAlarm, after: State) {
        val id = input.spec.alarmId
        val record = after.alarms[id] ?: return
        val key = id to input.spec.revision
        if (input.origin is Origin.Local) {
            val dates: List<LocalDate?> = record.stamps.keys.toList() + null
            movedMarks[key] = dates.associateWith { plan(node).movedRevision(id, it) }
        }
        for ((date, expected) in movedMarks[key].orEmpty()) {
            if (date != null && date !in record.stamps) continue
            val known = if (date == null) record.spec?.movedRevision else record.movedRevision(date)
            if (known != expected) {
                fail("R3", node, "${date ?: "revision ${input.spec.revision}"} is marked as moved in $known instead of $expected")
            }
        }
    }

    /** R2: a receipt is true only if that very timer was set on the sender. */
    private fun receipt(node: SimNode, input: Input.PeerArmed) {
        val sender = Station.of(input.origin.senderId) ?: return
        val key = TriggerKey(sender.id, input.occurrenceId, input.planRevision, input.round)
        if (!world.node(sender).scheduler.wasArmed(key, input.triggerUtcMs)) {
            fail("R2", node, "$sender is shown ARMED for ${name(input.occurrenceId)}, but it has never set this timer")
        }
    }

    /** R4: the warning about a possible extra ring disappears only when the peer has really stopped. */
    private fun confirmation(node: SimNode, input: Input.PeerAck, before: State, after: State) {
        val revision = stopMessages[input.inReplyTo] ?: return
        val peer = Station.of(input.origin.senderId) ?: return
        val changed = after.occurrences.values.filter { occurrence ->
            val was = before.occurrences[occurrence.id]?.delivery?.unconfirmed.orEmpty()
            occurrence.phase == Phase.DISMISSED && peer.id in was && peer.id !in occurrence.delivery?.unconfirmed.orEmpty()
        }
        for (occurrence in changed) {
            val other = world.node(peer).state.occurrences[occurrence.id] ?: continue
            // The answer is about this very Stop: the peer has ended that ring too and already waits for the time after it.
            if (plan(world.node(peer)).isPast(other.id, revision, world.node(peer).clock.utcMs)) continue
            val phase = other.phase
            if (phase != Phase.DISMISSED) fail("R4", node, "Stop of ${name(occurrence.id)} is shown as confirmed by $peer, which is $phase")
        }
    }

    /** R6: only the presence rule of the target and what is known about the owner may silence it. */
    private fun suppression(node: SimNode, before: State, after: State) {
        if (before.occurrences === after.occurrences) return
        plan(node).openMoved(node.clock.utcMs, world.loop.now)
        for ((id, occurrence) in after.occurrences) {
            val was = before.occurrences[id]
            if (occurrence.phase != Phase.SUPPRESSED || was?.phase == Phase.SUPPRESSED && was.generation == occurrence.generation) continue
            val plan = plan(node)
            val ring = plan.nextRing(id, node.clock.utcMs, world.loop.now) ?: continue
            val status = plan.status(node.clock.utcMs)
            if (ring.mustRing(status)) fail("R6", node, "${name(id)} was silenced, but must ring by ${ring.target.presence} at $status")
            // The old sound ends in this very step, and the new time is silent at once.
            if (ring !== plan.rings[id] || ring.isAudible) suppressedNext += node.station to id else ring.suppressed = true
        }
    }

    /** R1, R2 and R7 on the stored state. */
    override fun committed(node: SimNode) {
        for (occurrence in node.state.occurrences.values) {
            val own = occurrence.targets[node.station.id] ?: continue
            if (own.armState != ArmState.ARMED) continue
            val key = TriggerKey(node.station.id, occurrence.id, occurrence.planRevision, occurrence.round)
            if (node.scheduler.timers[key] != own.triggerUtcMs) fail("R2", node, "${name(occurrence.id)} is ARMED without a system timer")
        }
        if (node.station != Station.P && node.state.alarms.values.any { it.spec?.privateLabel != null }) {
            fail("R7", node, "a private label is stored on a station")
        }
    }

    override fun soundStarted(node: SimNode, id: OccurrenceId, version: EffectVersion) {
        started += Started(node.station, id, version.planRevision, version.round)
        val plan = plan(node)
        val utc = node.clock.utcMs
        plan.openMoved(utc, world.loop.now)
        val ring = plan.rings[id] ?: return fail("R3", node, "${name(id)} rings, but this node has no such plan")
        val resumed = ring.cut
        if (!resumed && !ring.stopped && (droppedStops[node.station to id] ?: -1) >= ring.moved) {
            fail("R3", node, "${name(id)} rings although its Stop has reached this node")
        }
        val lag = utc - ring.triggerUtcMs
        when {
            ring.stopped -> fail("R3", node, "${name(id)} rings after its Stop was applied here")
            resumed -> Unit
            ring.soundedRound >= ring.round -> fail("R3", node, "${name(id)} round ${ring.round} rings twice")
            ring.isFromEarlierBoot(node.clock.bootId, utc) -> Unit
            lag < -ExpectedPlan.TOLERANCE_MS -> fail("R3", node, "${name(id)} rings ${-lag} ms before its time")
            ring.isTooLate(node.clock.sample()) && !ring.wasReachedInTime(world.loop.now) -> fail("R3", node, "${name(id)} rings $lag ms late")
            !ring.mustRing(plan.status(utc)) ->
                fail("R6", node, "${name(id)} rings, but must be silent by ${ring.target.presence} at ${plan.status(utc)}")
        }
        if (!resumed) {
            ring.soundUtcMs = utc
            ring.soundSince = world.loop.now
            ringLog += Triple(node.station, id, world.loop.now)
        }
        ring.soundBoot = node.clock.bootId
        ring.cut = false
        ring.sounding = true
        ring.doneRound = ring.round
        ring.soundedRound = ring.round
    }

    /** R1: nothing but Stop, a newer Snooze or the ring limit may end a sound. */
    override fun soundStopped(node: SimNode, id: OccurrenceId) {
        val plan = plan(node)
        val ring = plan.rings[id] ?: return
        ring.sounding = false
        val expired = isRingOver(ring, node.clock.utcMs) || world.loop.now - node.stableSince < REACTION_MS
        if (!ring.stopped && ring.doneRound == ring.round && !expired) fail("R1", node, "${name(id)} went silent without a reason")
        plan.openMoved(node.clock.utcMs, world.loop.now)
        if (suppressedNext.remove(node.station to id)) plan.rings[id]?.suppressed = true
    }

    override fun soundCut(node: SimNode, ids: Set<OccurrenceId>) = ids.forEach { id ->
        plan(node).rings[id]?.let {
            it.sounding = false
            it.cut = true
        }
    }

    /** R5: "triggered" is sent only after the player has started. R7: no private text on the wire. */
    override fun frameSent(node: SimNode, payload: Payload, bytes: ByteArray) {
        if (payload is Payload.AlarmTriggered) {
            val id = OccurrenceId.parse(payload.message.occurrenceId)
            val round = payload.message.round
            if (id != null && Started(node.station, id, payload.message.planRevision, round) !in started) {
                fail("R5", node, "reports a sound of ${name(id)} round $round that never started")
            }
        }
        if (contains(bytes, PRIVATE_LABEL_BYTES)) fail("R7", node, "a private label is in a ${payload.kind} frame")
    }

    /** No stored effect may be forgotten once everything is quiet. */
    fun checkQuiet() = world.nodes.values.filter { it.running }.forEach { node ->
        if (node.disk.image.journal.isNotEmpty()) fail("R1", node, "effects are left in the journal: ${node.disk.image.journal.keys}")
    }

    /** The ten minutes of a sound have passed, by true time or by the clock of the node. */
    private fun isRingOver(ring: ExpectedRing, utcMs: Long) =
        maxOf(utcMs - ring.soundUtcMs, world.loop.now - ring.soundSince, ring.decidedAgo(world.loop.now)) >= RING_MS - LIMIT_MARGIN_MS

    private fun plan(node: SimNode) = plans.getValue(node.station)

    private fun name(id: OccurrenceId) = world.alias(id)

    private fun contains(bytes: ByteArray, part: ByteArray): Boolean {
        for (start in 0..bytes.size - part.size) {
            if (bytes[start] == part[0] && part.indices.all { bytes[start + it] == part[it] }) return true
        }
        return false
    }

    companion object {
        /** Synthetic private text; every simulated alarm carries it. */
        const val PRIVATE_LABEL = "PRIVATE-LABEL-CANARY"
        private val PRIVATE_LABEL_BYTES = PRIVATE_LABEL.toByteArray()
        private const val MAX_VIOLATIONS = 20
        private const val REACTION_MS = 2_000L
        private const val RING_MS = 10 * 60_000L

        /** The limit is monotonic, after a reboot it is wall time, and clocks may be set meanwhile. */
        private const val LIMIT_MARGIN_MS = 120_000L
        private val CLOSED = setOf(Phase.DISMISSED, Phase.SKIPPED, Phase.TIMED_OUT, Phase.MISSED, Phase.SUPPRESSED)
    }
}
