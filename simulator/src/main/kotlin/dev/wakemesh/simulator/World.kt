package dev.wakemesh.simulator

import dev.wakemesh.domain.engine.Engine
import dev.wakemesh.domain.engine.WakeEngine
import dev.wakemesh.domain.model.AlarmId
import dev.wakemesh.domain.model.Household
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.OccurrenceId
import dev.wakemesh.domain.model.ReconcileReason
import dev.wakemesh.domain.model.State
import dev.wakemesh.protocol.WireCodec
import dev.wakemesh.simulator.check.WorldObserver
import dev.wakemesh.simulator.core.EventLoop
import dev.wakemesh.simulator.core.SimRandom
import dev.wakemesh.simulator.core.VirtualClock
import dev.wakemesh.simulator.net.LinkProfile
import dev.wakemesh.simulator.net.Network
import dev.wakemesh.simulator.net.Relay
import dev.wakemesh.simulator.net.Station
import dev.wakemesh.simulator.node.SimNode
import dev.wakemesh.simulator.trace.Trace

/** Error of one device clock at the start. */
data class ClockError(val offsetMs: Long = 0, val driftPpm: Int = 0)

data class WorldSettings(
    val startUtcMs: Long,
    val clocks: Map<Station, ClockError> = emptyMap(),
    val profile: LinkProfile = LinkProfile(),
    val snapshotPageRecords: Int = 8,
)

/** Three independent nodes, one network and one true time. Everything random comes from [seed]. */
class World(val settings: WorldSettings, val seed: Long, val trace: Trace, val engine: Engine = WakeEngine()) {
    private val random = SimRandom(seed)
    val ids = random.fork("ids")
    val jitter = random.fork("jitter")
    val codec = WireCodec()
    val loop = EventLoop(settings.startUtcMs)
    var observer: WorldObserver = WorldObserver.None

    val network = Network(
        loop,
        random.fork("network"),
        isRunning = { node(it).running },
        deliver = { node(it.to).delivery.receive(it) },
        onLinkUp = { a, b ->
            linkUp(a, b)
            linkUp(b, a)
        },
    ).also { it.profile = settings.profile }

    val relay = Relay(
        loop,
        isRunning = { node(it).running },
        deliver = { node(it.to).delivery.receive(it) },
        onLoss = { station -> node(station).run { guarded { delivery.run { onMailboxLoss() } } } },
    )

    /** The owner turns the cloud on for all nodes. */
    fun turnCloudOn() {
        relay.turnOn()
        nodes.values.forEach(::useMailboxes)
    }

    /** A little later: a connection in the home may come up first. */
    fun useMailboxes(node: SimNode) {
        if (relay.isOn && node.running) node.later(MAILBOX_PAUSE_MS) { node.delivery.run { onMailboxes() } }
        relay.refresh()
    }

    private val aliases = HashMap<AlarmId, String>()

    val nodes: Map<Station, SimNode> = Station.entries.associateWith { station ->
        val error = settings.clocks[station] ?: ClockError()
        SimNode(station, this, VirtualClock(loop, station.name, error.offsetMs, error.driftPpm), State(station.id, HOUSEHOLD))
    }

    private fun linkUp(station: Station, peer: Station) = node(station).run {
        guarded { delivery.run { onLinkUp(peer.id) } }
    }

    /** Call once, after the observer is set. */
    fun start() {
        loop.watcher = { observer.afterEvent() }
        nodes.values.forEach { it.startProcess(ReconcileReason.BOOT) }
    }

    fun node(station: Station): SimNode = nodes.getValue(station)

    /** The security layer hands a verified composition to one node. */
    fun updateHousehold(station: Station, household: Household) {
        val node = node(station)
        node.guarded {
            node.apply(Input.UpdateHousehold(household), "security", "household")
            relay.onMembers(station)
            if (relay.isOn) node.delivery.run { onMailboxes() }
        }
    }

    fun alias(id: AlarmId): String = aliases.getOrPut(id) { "alarm-${id.value.takeLast(4).trimStart('0')}" }

    fun alias(id: OccurrenceId): String = "${alias(id.alarmId)}/${id.date}"

    companion object {
        private const val MAILBOX_PAUSE_MS = 2_000L
        const val GROUP_ID = "10000000-0000-4000-8000-000000000001"
        val HOUSEHOLD = Household(Station.P.id, membershipEpoch = 1, members = Station.entries.map { it.id }.toSet())

        fun alarmId(number: Int) = AlarmId("30000000-0000-4000-8000-%012d".format(java.util.Locale.ROOT, number))
    }
}
