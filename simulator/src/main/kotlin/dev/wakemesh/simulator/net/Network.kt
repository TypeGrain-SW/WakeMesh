package dev.wakemesh.simulator.net

import dev.wakemesh.protocol.Kind
import dev.wakemesh.simulator.core.EventLoop
import dev.wakemesh.simulator.core.SimRandom

/** Quality of one direction. A random delay also reorders packets. */
data class LinkProfile(
    val lossPercent: Int = 0,
    val duplicatePercent: Int = 0,
    val minDelayMs: Long = 20,
    val maxDelayMs: Long = 20,
)

/** Frame seen on the network. [bytes] can be sent again as a replay. */
class Frame(val from: Station, val to: Station, val kind: Kind, val corr: String, val bytes: ByteArray)

enum class Fate { SENT, LOST, DUPLICATED, DROPPED_BY_SCENARIO }

/** Lossy network with a partition per pair. Frames are opaque bytes. */
class Network(
    private val loop: EventLoop,
    private val random: SimRandom,
    private val isRunning: (Station) -> Boolean,
    private val deliver: (Frame) -> Unit,
    private val onLinkUp: (Station, Station) -> Unit,
) {
    var profile = LinkProfile()
    private val blocked = HashSet<Set<Station>>()
    private val up = HashSet<Set<Station>>()
    private val drops = HashMap<Triple<Kind, Station, Station>, Int>()

    /** Last frame of every kind and direction, for replays. */
    private val seen = HashMap<Triple<Kind, Station, Station>, MutableList<Frame>>()
    var records = false

    fun isUp(a: Station, b: Station): Boolean = setOf(a, b) in up

    fun isBlocked(a: Station, b: Station): Boolean = setOf(a, b) in blocked

    fun setBlocked(a: Station, b: Station, value: Boolean) {
        val pair = setOf(a, b)
        if (value) blocked += pair else blocked -= pair
        refresh()
    }

    /** Swallows the next [count] frames of [kind]. */
    fun drop(kind: Kind, from: Station, to: Station, count: Int) {
        drops[Triple(kind, from, to)] = count
    }

    fun recorded(kind: Kind, from: Station, to: Station): List<Frame> = seen[Triple(kind, from, to)].orEmpty()

    /** Call after any change of node power, process or partition. */
    fun refresh() {
        for (a in Station.entries) {
            for (b in Station.entries.filter { it > a }) {
                val pair = setOf(a, b)
                val nowUp = pair !in blocked && isRunning(a) && isRunning(b)
                if (!nowUp) up -= pair
                if (nowUp && up.add(pair)) loop.after(CONNECT_MS) { if (pair in up) onLinkUp(a, b) }
            }
        }
    }

    fun send(frame: Frame): Fate {
        val key = Triple(frame.kind, frame.from, frame.to)
        if (records) seen.getOrPut(key, ::ArrayList) += frame
        val drop = drops[key] ?: 0
        if (drop > 0) {
            drops[key] = drop - 1
            return Fate.DROPPED_BY_SCENARIO
        }
        if (random.chance(profile.lossPercent)) return Fate.LOST
        transmit(frame)
        if (!random.chance(profile.duplicatePercent)) return Fate.SENT
        transmit(frame)
        return Fate.DUPLICATED
    }

    /** A partition or a stopped receiver also loses what is in flight. */
    fun transmit(frame: Frame) {
        val delay = random.nextLong(profile.minDelayMs, profile.maxDelayMs + 1)
        loop.after(delay) { if (isUp(frame.from, frame.to)) deliver(frame) }
    }

    private companion object {
        const val CONNECT_MS = 50L
    }
}
