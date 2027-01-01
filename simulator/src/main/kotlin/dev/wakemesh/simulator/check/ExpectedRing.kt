package dev.wakemesh.simulator.check

import dev.wakemesh.domain.model.AlarmTarget
import dev.wakemesh.domain.model.OccurrenceId
import dev.wakemesh.domain.model.PresenceStatus
import dev.wakemesh.domain.model.TimeSample
import dev.wakemesh.domain.model.UnknownPolicy

/**
 * When one node must ring for one occurrence, as follows from the messages it has accepted.
 *
 * @property revision plan that this time belongs to.
 * @property moved last revision up to [revision] that moved the alarm later: older actions are about another ring.
 */
class ExpectedRing(
    val id: OccurrenceId,
    val baseUtcMs: Long,
    val target: AlarmTarget,
    var since: Long,
    var revision: Long,
    var moved: Long,
    var unknownPolicy: UnknownPolicy,
) {
    /** When the current snooze was accepted, by the clocks of the node. */
    private var snoozedAt: TimeSample? = null

    var round = 0
        private set
    private var resumeUtcMs = 0L
    private var pressedOffsetSec = 0
    var stopped = false

    /** Silenced by a confirmed Away. */
    var suppressed = false

    /**
     * The author took the date out before its start, but the fast clock here had already started it.
     * After the correction an extra ring is allowed, a missing one is right (R4).
     */
    var optional = false

    /** Last round that has rung, or was missed because the device was off; -1 for none. */
    var doneRound = -1
        set(value) {
            field = value
            soundedRound = minOf(soundedRound, value)
        }

    /** Last round that was heard here. */
    var soundedRound = -1
    var sounding = false

    /** The process died while sounding. */
    var cut = false
    var soundUtcMs = 0L

    /** Boot of the last sound, resumed ones included. */
    var soundBoot = ""

    /** The same moment in true time: the clock of the node may be corrected while it rings. */
    var soundSince = 0L

    /** Boot in which the node decided to ring in [reachedRound], and the time of this decision. */
    private var reachedBoot: String? = null
    private var reachedRound = -1
    private var reachedUtcMs = 0L
    private var reachedAt = 0L

    /** Also between a process loss and the return of the sound. */
    val isAudible: Boolean get() = sounding || cut && !stopped

    fun mustRing(status: PresenceStatus): Boolean = ExpectedPlan.mustRing(target.presence, unknownPolicy, status)

    /** The node has stored the decision to ring. A resumed sound is not a new one. */
    fun reach(bootId: String, utcMs: Long, now: Long) {
        if (reachedRound == round) return
        reachedRound = round
        reachedUtcMs = utcMs
        reachedAt = now
        reachedBoot = bootId
    }

    /** A ring of an earlier boot goes on although the clock lost the time after it (ADR-002). */
    fun isFromEarlierBoot(bootId: String, utcMs: Long) =
        reachedRound == round && reachedBoot != bootId && utcMs - reachedUtcMs <= LATE_MS

    /** Such a sound goes on after the reboot even if the clock lost the time, so it is not due anew (ADR-002). */
    fun isCutByReboot(bootId: String) = cut && reachedRound == round && reachedBoot != bootId

    fun wasReachedIn(bootId: String) = reachedRound == round && reachedBoot == bootId

    fun forgetReached() {
        reachedRound = -1
    }

    /** The ten minutes count from the decision, also when the device was off before the sound could start. */
    fun decidedAgo(now: Long): Long = if (reachedRound == round) now - reachedAt else 0

    /** The node decided to ring in time, then a crash and a clock change came before the sound. */
    fun wasReachedInTime(now: Long) =
        reachedRound == round && reachedUtcMs - triggerUtcMs <= LATE_MS && now - reachedAt <= LATE_MS

    val triggerUtcMs: Long get() = when {
        round == 0 -> baseUtcMs + target.offsetSec * 1000L
        // The device where Snooze was pressed rings on time, a later one by the difference, an earlier one with it.
        target.offsetSec > pressedOffsetSec -> resumeUtcMs + (target.offsetSec - pressedOffsetSec) * 1000L
        else -> resumeUtcMs
    }

    val isPending: Boolean get() = !stopped && !suppressed && doneRound < round

    fun isStarted(utcMs: Long) = utcMs >= baseUtcMs || round > 0 || stopped || suppressed || doneRound >= 0

    /** Ignores a snooze that is not newer than the known one. */
    fun postpone(newRound: Int, resume: Long, pressedOffset: Int, sample: TimeSample, now: Long) {
        if (newRound < round || newRound == round && (resume < resumeUtcMs || resume == resumeUtcMs && pressedOffset <= pressedOffsetSec)) return
        snoozedAt = sample
        optional = false
        round = newRound
        resumeUtcMs = resume
        pressedOffsetSec = pressedOffset
        since = now
        // The sound that is on now is the ring of a time that has already come.
        val isThatRing = sounding && triggerUtcMs <= sample.utcMs
        doneRound = if (isThatRing) round else minOf(doneRound, round - 1)
        if (isThatRing) soundedRound = round
    }

    /**
     * Too late to ring. A wall clock that jumped over the end of a snooze does not count while the
     * monotonic clock shows that the snooze has just ended (ADR-002).
     */
    fun isTooLate(sample: TimeSample): Boolean {
        if (sample.utcMs - triggerUtcMs <= LATE_MS) return false
        val accepted = snoozedAt?.takeIf { it.bootId == sample.bootId && sample.utcMs <= baseUtcMs + WINDOW_MS } ?: return true
        return sample.monotonicMs - accepted.monotonicMs > triggerUtcMs - accepted.utcMs + LATE_MS
    }

    /** The sound that is on now is from now on the ring of a new time that has already come (ADR-002). */
    fun takeSoundOf(old: ExpectedRing) {
        sounding = old.sounding
        cut = old.cut
        soundUtcMs = old.soundUtcMs
        soundBoot = old.soundBoot
        soundSince = old.soundSince
        reachedBoot = old.reachedBoot
        reachedUtcMs = old.reachedUtcMs
        reachedAt = old.reachedAt
        reachedRound = round
        doneRound = round
        soundedRound = round
    }

    private companion object {
        const val LATE_MS = 10 * 60_000L
        const val WINDOW_MS = 2 * 60 * 60_000L
    }
}
