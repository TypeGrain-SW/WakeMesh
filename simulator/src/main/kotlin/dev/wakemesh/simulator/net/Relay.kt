package dev.wakemesh.simulator.net

import dev.wakemesh.simulator.core.EventLoop

/**
 * The cloud relay as the nodes see it (ADR-008, ADR-009): one mailbox for every station, in order, with a deadline and
 * a limit for each sender. Its own code is tested in `cloud/worker`.
 */
class Relay(
    private val loop: EventLoop,
    private val isRunning: (Station) -> Boolean,
    /** Returns when the node has handled the frame or has died over it. */
    private val deliver: (Frame) -> Unit,
    private val onLoss: (Station) -> Unit,
) {
    private class Letter(val frame: Frame, val expiresUtcMs: Long)

    /** The owner has turned the cloud on. */
    var isOn = false
        private set

    /** Frames of one sender that one mailbox keeps. */
    var limit = 128

    /** Everything that a mailbox has ever taken. */
    var taken = 0
        private set

    /** How often a station has learned that its mailbox lost something. */
    var losses = 0
        private set

    private val offline = HashSet<Station>()
    private val held = Station.entries.associateWith { ArrayList<Letter>() }
    private val boxes = Station.entries.associateWith { ArrayDeque<Letter>() }
    private val losers = HashSet<Station>()

    fun turnOn() {
        isOn = true
    }

    fun isOffline(station: Station) = station in offline

    fun setOffline(station: Station, value: Boolean) {
        if (value) offline += station else offline -= station
        refresh()
    }

    /** The process of the sender holds the frame until the relay can take it. */
    fun post(frame: Frame, expiresUtcMs: Long) {
        held.getValue(frame.from) += Letter(frame, expiresUtcMs)
        refresh()
    }

    fun onProcessEnd(station: Station) = held.getValue(station).clear()

    /** The frames that [station] still holds are for the previous composition (ADR-009). */
    fun onMembers(station: Station) = held.getValue(station).clear()

    /** Call after any change of a process. */
    fun refresh() {
        for (station in Station.entries.filter(::isThere)) {
            val ready = held.getValue(station).toList()
            held.getValue(station).clear()
            ready.filter { it.expiresUtcMs > loop.now }.forEach(::take)
        }
        Station.entries.filter { isThere(it) && (it in losers || boxes.getValue(it).isNotEmpty()) }
            .forEach { station -> loop.after(DELAY_MS) { empty(station) } }
    }

    private fun isThere(station: Station) = isOn && station !in offline && isRunning(station)

    private fun take(letter: Letter) {
        check(++taken < RUNAWAY) { "the nodes write to each other without end: ${letter.frame.kind}" }
        val box = boxes.getValue(letter.frame.to)
        box += letter
        val same = box.filter { it.frame.from == letter.frame.from }
        if (same.size > limit) {
            box -= same.first()
            losers += letter.frame.to
        }
    }

    private fun empty(station: Station) {
        val box = boxes.getValue(station)
        while (isThere(station) && box.isNotEmpty()) {
            val letter = box.first()
            if (letter.expiresUtcMs > loop.now) deliver(letter.frame) else losers += station
            // A node that died over the frame gets it again.
            if (isThere(station)) box -= letter
        }
        if (isThere(station) && losers.remove(station)) {
            losses++
            onLoss(station)
        }
    }

    private companion object {
        const val DELAY_MS = 150L
        const val RUNAWAY = 20_000
    }
}
