package dev.wakemesh.simulator.core

import java.util.PriorityQueue

/** The only source of true time. Events of one instant run in the order they were scheduled. */
class EventLoop(start: Long) {
    var now: Long = start
        private set

    /** Runs before and after every event. */
    var watcher: () -> Unit = {}

    private class Event(val time: Long, val order: Long, val action: () -> Unit)

    private val queue = PriorityQueue<Event>(compareBy<Event> { it.time }.thenBy { it.order })
    private var scheduled = 0L

    fun at(time: Long, action: () -> Unit) {
        queue += Event(maxOf(time, now), scheduled++, action)
    }

    fun after(delayMs: Long, action: () -> Unit) = at(now + delayMs, action)

    fun runTo(target: Long) {
        require(target >= now) { "true time goes forward" }
        while (true) {
            val next = queue.peek() ?: break
            if (next.time > target) break
            queue.poll()
            now = next.time
            next.action()
            watcher()
        }
        now = target
        watcher()
    }
}
