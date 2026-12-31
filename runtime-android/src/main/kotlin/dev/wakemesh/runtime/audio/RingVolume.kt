package dev.wakemesh.runtime.audio

/** Alarm volume of the device. */
interface DeviceVolume {
    val max: Int

    /**
     * False when the volume is fixed, "Do not disturb" mutes it, or the sound goes to headphones or
     * another personal output. [level] then does not show what the user has set for the speaker.
     */
    val mayRaise: Boolean

    /** The device may be at the ear. Focus does not tell it when the call is older than the ring. */
    val isInCall: Boolean

    var level: Int
}

/**
 * A change that is about to be made: the level [own] of the user, and the device goes [from] one level [to]
 * the next. Any other level found later was set by somebody else.
 */
data class SavedVolume(val own: Int, val from: Int, val to: Int)

/** Remembers the volume of the user across the death of the process and a reboot. */
interface VolumeMemory {
    fun load(): SavedVolume?

    /** Returns false when the value has not reached the disk. */
    fun save(volume: SavedVolume): Boolean

    fun clear()
}

/** The part of the ring that belongs to the device volume. Every call is made on the audio thread. */
interface RingVolume {
    /** Repeated while the ring sounds; [elapsedMs] counts from its beginning. */
    fun onRinging(elapsedMs: Long)

    /** The last ring is over. */
    fun onSilence()

    /**
     * Gives back the volume that a dead process or a ring with headphones has left raised. Does nothing
     * during a ring.
     */
    fun recover()
}

/** For the silent test and for tests: the device volume stays as it is. */
object UntouchedVolume : RingVolume {
    override fun onRinging(elapsedMs: Long) = Unit

    override fun onSilence() = Unit

    override fun recover() = Unit
}

/**
 * Raises the alarm volume of the device during a ring and gives it back afterwards. The level of the
 * user is on the disk before the first change. A change made by somebody else during the ring wins: the
 * volume then stays as they have set it.
 */
class RaisedVolume(
    private val device: DeviceVolume,
    private val memory: VolumeMemory,
    private val ramp: VolumeRamp = VolumeRamp(),
) : RingVolume {
    private sealed interface State {
        data object Idle : State

        /** [expected] is the level that we have seen last; another one means that somebody has changed it. */
        data class Raising(val initial: Int, val expected: Int) : State

        /** This ring leaves the volume alone. [raised] still has to be given back. */
        data class HandsOff(val raised: Raising?) : State
    }

    private var state: State = State.Idle

    override fun onRinging(elapsedMs: Long) {
        val now = state
        state = guarded(State.HandsOff(now as? State.Raising)) { next(now, elapsedMs) }
    }

    private fun next(now: State, elapsedMs: Long): State = when (now) {
        is State.HandsOff -> now
        State.Idle -> if (device.mayRaise && !device.isInCall) begin(elapsedMs) else now
        is State.Raising -> when {
            // The level seen now is not the one of the speaker, so it says nothing about the user's wish.
            !device.mayRaise -> now
            device.level != now.expected -> {
                memory.clear()
                State.HandsOff(raised = null)
            }
            device.isInCall -> now
            else -> raise(elapsedMs, now)
        }
    }

    private fun begin(elapsedMs: Long): State {
        recover()
        return raise(elapsedMs, State.Raising(device.level, device.level))
    }

    private fun raise(elapsedMs: Long, now: State.Raising): State {
        val target = ramp.deviceLevelAt(elapsedMs, now.initial, device.max)
        if (target <= now.expected) return now
        if (!memory.save(SavedVolume(now.initial, now.expected, target))) {
            return if (now.expected == now.initial) State.HandsOff(raised = null) else now
        }
        device.level = target
        return now.copy(expected = device.level)
    }

    override fun onSilence() {
        val last = when (val now = state) {
            State.Idle -> null
            is State.Raising -> now
            is State.HandsOff -> now.raised
        }
        state = State.Idle
        if (last == null || last.expected == last.initial) return
        guarded(Unit) {
            // The level of the speaker is hidden now; [recover] returns it later.
            if (!device.mayRaise) return@guarded
            if (device.level != last.expected || lowerTo(last.initial)) memory.clear()
        }
    }

    override fun recover() = guarded(Unit) {
        if (state != State.Idle) return@guarded
        val saved = memory.load() ?: return@guarded
        if (!device.mayRaise) return@guarded
        val isOurs = device.level == saved.from || device.level == saved.to
        if (!isOurs || device.level <= saved.own || lowerTo(saved.own)) memory.clear()
    }

    /**
     * Android 17 ignores the change without a word when no foreground service runs, for example in a process
     * that has just started again. The level then stays on the disk for the next attempt, at the latest the next ring.
     */
    private fun lowerTo(level: Int): Boolean {
        device.level = level
        return device.level == level
    }

    /** The system may refuse a change of the volume; the alarm sounds without it too. */
    private fun <T> guarded(fallback: T, action: () -> T): T = try {
        action()
    } catch (_: RuntimeException) {
        fallback
    }
}
