package dev.wakemesh.simulator.check

import dev.wakemesh.domain.model.AlarmId
import dev.wakemesh.domain.model.AlarmSpec
import dev.wakemesh.domain.model.AlarmTarget
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Input
import dev.wakemesh.domain.model.OccurrenceId
import dev.wakemesh.domain.model.OccurrenceStamp
import dev.wakemesh.domain.model.Origin
import dev.wakemesh.domain.model.PresenceReport
import dev.wakemesh.domain.model.PresenceRule
import dev.wakemesh.domain.model.PresenceSource
import dev.wakemesh.domain.model.PresenceStatus
import dev.wakemesh.domain.model.TimeSample
import java.time.Instant
import java.time.LocalDate

/** When one node must ring for one occurrence, as follows from the messages it has accepted. */
class ExpectedRing(val id: OccurrenceId, val baseUtcMs: Long, val target: AlarmTarget, var since: Long) {
    /** When the current snooze was accepted, by the clocks of the node. */
    private var snoozedAt: TimeSample? = null

    var round = 0
        private set
    private var resumeUtcMs = 0L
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

    /** Boot in which the clock of the node reached the trigger of [reachedRound]. */
    private var reachedBoot: String? = null
    private var reachedRound = -1
    private var reachedUtcMs = 0L
    private var reachedAt = 0L

    /** Defect of the domain that explains why this ring is missing, see [KnownDefect]. */
    var defect: KnownDefect? = null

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

    /** The node decided to ring in time, then a crash and a clock change came before the sound. */
    fun wasReachedInTime(now: Long) =
        reachedRound == round && reachedUtcMs - triggerUtcMs <= LATE_MS && now - reachedAt <= LATE_MS

    val triggerUtcMs: Long get() = (if (round == 0) baseUtcMs else resumeUtcMs) + target.offsetSec * 1000L

    val isPending: Boolean get() = !stopped && !suppressed && doneRound < round

    fun isStarted(utcMs: Long) = utcMs >= baseUtcMs || round > 0 || stopped || suppressed || doneRound >= 0

    /** Ignores a snooze that is not newer than the known one. */
    fun postpone(newRound: Int, resume: Long, sample: TimeSample, now: Long) {
        if (newRound == round && resume == resumeUtcMs && round > 0 && doneRound == round && !sounding) defect = KnownDefect.SNOOZE_REPEATED
        if (newRound < round || newRound == round && resume <= resumeUtcMs) return
        snoozedAt = sample
        optional = false
        round = newRound
        resumeUtcMs = resume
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

    private companion object {
        const val LATE_MS = 10 * 60_000L
        const val WINDOW_MS = 2 * 60 * 60_000L
    }
}

/**
 * Second, much simpler implementation of the schedule rules for one node. It reads only accepted
 * inputs and never the engine state, so an engine defect shows up as a difference.
 */
class ExpectedPlan(private val self: DeviceId) {
    private data class Alarm(
        val spec: AlarmSpec?,
        val revision: Long,
        val bases: Map<LocalDate, Long> = emptyMap(),
        val skips: Map<LocalDate, Pair<Long, Boolean>> = emptyMap(),
        /** The author's clock when the plan was sent. */
        val authoredUtcMs: Long = 0,
    )

    private val alarms = HashMap<AlarmId, Alarm>()
    val rings = LinkedHashMap<OccurrenceId, ExpectedRing>()

    /** A Stop also ends a date that is skipped here, so a late cancellation of the skip must not ring. */
    private val stopped = HashSet<OccurrenceId>()

    /** Dates that an edit took out of the plan here, and those that a later edit brought back. */
    private val removed = HashSet<OccurrenceId>()

    /** Earliest start that each date had while it was skipped here. */
    private val skippedStart = HashMap<OccurrenceId, Long>()
    val plannedAgain = HashSet<OccurrenceId>()

    /** Own edits that hit [KnownDefect.EDIT_JUST_BEFORE_START]: this date is now different on every node. */
    val editedJustBeforeStart = HashSet<OccurrenceId>()
    private val presence = HashMap<PresenceSource, PresenceReport>()

    fun plan(input: Input.UpsertAlarm, utcMs: Long, now: Long) {
        val spec = input.spec
        val known = alarms[spec.alarmId]
        if (known != null && spec.revision <= known.revision) {
            if (spec.revision == known.revision && known.spec != null) repeat(known, input.stamps, utcMs, now)
            return
        }
        val stamps = if (input.origin is Origin.Local && input.stamps.isEmpty()) labels(spec, known, utcMs) else input.stamps
        // A skipped date stays skipped after an edit of the time until the author restores it.
        val kept = if (input.origin is Origin.Local) known?.skips.orEmpty().filterValues { it.second } else emptyMap()
        val own = kept + marks(spec.revision, stamps)
        val newer = known?.skips.orEmpty().filter { (date, mark) -> mark.first > maxOf(spec.revision, own[date]?.first ?: 0) }
        known?.bases.orEmpty().keys.filter { date -> stamps.none { it.date == date } }.forEach { removed += OccurrenceId(spec.alarmId, it) }
        stamps.map { OccurrenceId(spec.alarmId, it.date) }.filterTo(plannedAgain) { it in removed }
        val bases = if (spec.enabled) stamps.associate { it.date to it.baseUtcMs } else emptyMap()
        alarms[spec.alarmId] = Alarm(spec, spec.revision, bases, own + newer, (input.origin as? Origin.Remote)?.sentUtcMs ?: utcMs)
        val nearStart = rings.values.filter {
            it.id.alarmId == spec.alarmId && !it.isStarted(utcMs) && it.baseUtcMs <= utcMs + TOLERANCE_MS
        }.map { it.id }
        correctAuthorClock(utcMs)
        rebuild(spec.alarmId, utcMs, now)
        if (input.origin is Origin.Local) editedJustBeforeStart += nearStart
    }

    /** The same revision repeats the plan, but may bring a newer Skip or its cancellation. */
    private fun repeat(known: Alarm, stamps: List<OccurrenceStamp>, utcMs: Long, now: Long) {
        val revision = checkNotNull(known.spec).revision
        val newer = marks(revision, stamps).filter { (date, mark) -> mark.first > (known.skips[date]?.first ?: 0) }
        if (newer.isEmpty()) return
        alarms[known.spec.alarmId] = known.copy(skips = known.skips + newer)
        rebuild(known.spec.alarmId, utcMs, now)
    }

    private fun marks(revision: Long, stamps: List<OccurrenceStamp>): Map<LocalDate, Pair<Long, Boolean>> = stamps
        .filter { it.skipped || it.skipRevision != null }
        .associate { it.date to ((it.skipRevision ?: revision) to it.skipped) }

    fun delete(input: Input.DeleteAlarm, utcMs: Long, now: Long) {
        alarms[input.alarmId] = Alarm(null, input.revision)
        rebuild(input.alarmId, utcMs, now)
    }

    fun skip(input: Input.SkipOccurrence, utcMs: Long, now: Long) {
        val known = alarms[input.occurrenceId.alarmId] ?: return
        val mark = input.occurrenceId.date to (input.revision to input.skip)
        alarms[input.occurrenceId.alarmId] = known.copy(skips = known.skips + mark)
        rebuild(input.occurrenceId.alarmId, utcMs, now)
    }

    fun presence(source: PresenceSource, report: PresenceReport, utcMs: Long) {
        val observed = minOf(report.observedUtcMs, utcMs)
        val until = if (source == PresenceSource.MANUAL) report.validUntilUtcMs else minOf(report.validUntilUtcMs, observed + AUTO_PRESENCE_MS)
        presence[source] = report.copy(observedUtcMs = observed, validUntilUtcMs = until)
    }

    /** True only when valid data say that the owner has left. */
    fun isAway(utcMs: Long): Boolean {
        val valid = { source: PresenceSource -> presence[source]?.takeIf { utcMs < it.validUntilUtcMs } }
        val automatic = valid(PresenceSource.AUTOMATIC)?.takeIf { it.observedUtcMs <= utcMs + TOLERANCE_MS }
        return (valid(PresenceSource.MANUAL) ?: automatic)?.status == PresenceStatus.AWAY_CONFIRMED
    }

    /**
     * After a wrong clock is corrected the time of a finished ring may be ahead again. Then it is
     * due once more, unless the user stopped it.
     */
    fun reopen(bootId: String, utcMs: Long, now: Long) {
        correctAuthorClock(utcMs).forEach { rebuild(it, utcMs, now) }
        val premature = rings.values.filter {
            val ahead = utcMs + TOLERANCE_MS
            !it.stopped && !it.sounding && !it.isCutByReboot(bootId) &&
                (it.suppressed && it.baseUtcMs > ahead || !it.suppressed && it.doneRound >= it.round && it.triggerUtcMs > ahead)
        }
        for (ring in premature) {
            ring.suppressed = false
            ring.forgetReached()
            ring.doneRound = ring.round - 1
            ring.since = now
        }
        premature.filter(::isWithdrawn).forEach { it.optional = true }
        premature.map { it.id.alarmId }.distinct().forEach { rebuild(it, utcMs, now) }
    }

    /** The author took the date out of the plan before it started, only the fast clock here said otherwise. */
    private fun isWithdrawn(ring: ExpectedRing): Boolean {
        val alarm = alarms.getValue(ring.id.alarmId)
        val planned = ring.id.date in alarm.bases && alarm.skips[ring.id.date]?.second != true
        return alarm.spec != null && !planned && ring.round == 0 && ring.baseUtcMs > alarm.authoredUtcMs
    }

    /** The node saw its clock go back while a ring was on: the ring was false and ends, a reboot does not keep it. */
    fun clockCorrected(bootId: String, utcMs: Long) = rings.values
        .filter { it.sounding && it.wasReachedIn(bootId) && it.triggerUtcMs > utcMs + TOLERANCE_MS }
        .forEach { it.forgetReached() }

    /** A plan written under a fast clock lacks the dates between now and its first label. */
    private fun correctAuthorClock(utcMs: Long): List<AlarmId> {
        val wrong = alarms.filterValues { it.spec?.enabled == true && it.authoredUtcMs > utcMs + AUTHOR_AHEAD_MS }
        for ((id, alarm) in wrong) {
            val dates = alarm.spec?.let { calendar(it, utcMs) }.orEmpty()
            alarms[id] = alarm.copy(bases = dates + alarm.bases, authoredUtcMs = utcMs)
        }
        return wrong.keys.toList()
    }

    /** Started occurrences keep their own plan, the others follow the last accepted one. */
    private fun rebuild(alarmId: AlarmId, utcMs: Long, now: Long) {
        val alarm = alarms.getValue(alarmId)
        val target = alarm.spec?.target(self)
        val wanted = if (target == null) emptyMap() else alarm.bases.filterKeys { alarm.skips[it]?.second != true }
        val waiting = rings.values.filter { it.id.alarmId == alarmId && !it.sounding && !it.isStarted(utcMs) }
        for (ring in waiting) {
            val date = ring.id.date
            if (wanted[date] == ring.baseUtcMs && ring.target == target) continue
            // An edit after the start of a date does not cancel it on a node with a slower clock.
            if (!isStartedForAuthor(ring)) rings -= ring.id
        }
        for ((date, base) in alarm.bases) {
            if (alarm.skips[date]?.second == true) skippedStart.merge(OccurrenceId(alarmId, date), base, ::minOf)
        }
        for ((date, base) in wanted) {
            val id = OccurrenceId(alarmId, date)
            if (id in rings || target == null) continue
            rings[id] = ExpectedRing(id, base, target, now).also {
                it.stopped = id in stopped
                if ((skippedStart[id] ?: Long.MAX_VALUE) <= utcMs) it.defect = KnownDefect.LATE_UNSKIP
            }
        }
    }

    private fun isStartedForAuthor(ring: ExpectedRing): Boolean {
        val alarm = alarms.getValue(ring.id.alarmId)
        val date = ring.id.date
        return alarm.spec?.enabled == true && date !in alarm.bases && alarm.skips[date]?.second != true &&
            ring.baseUtcMs <= alarm.authoredUtcMs
    }

    fun defectOf(id: OccurrenceId): KnownDefect? = rings[id]?.let {
        it.defect ?: KnownDefect.EDIT_AFTER_START.takeIf { _ -> isStartedForAuthor(it) }
    }

    fun stop(id: OccurrenceId) {
        stopped += id
        rings[id]?.stopped = true
    }

    /** What the author is expected to plan. A date that has already started is not planned again. */
    private fun labels(spec: AlarmSpec, known: Alarm?, utcMs: Long): List<OccurrenceStamp> = calendar(spec, utcMs)
        .filterKeys { date ->
            val started = rings[OccurrenceId(spec.alarmId, date)]?.isStarted(utcMs) == true
            !started && (known?.bases?.get(date) ?: Long.MAX_VALUE) > utcMs
        }
        .map { (date, base) -> OccurrenceStamp(date, base, known?.skips?.get(date)?.second == true, known?.skips?.get(date)?.first) }

    /** Start times of the next [HORIZON_DAYS] local days. */
    private fun calendar(spec: AlarmSpec, utcMs: Long): Map<LocalDate, Long> {
        val today = Instant.ofEpochMilli(utcMs).atZone(spec.zoneId).toLocalDate()
        return (0L until HORIZON_DAYS).map { today.plusDays(it) }
            .filter { if (spec.oneShotDate != null) it == spec.oneShotDate else it.dayOfWeek in spec.weekdays }
            .associateWith { start(spec, it) }
            .filterValues { it > utcMs }
    }

    /** In a DST gap the first valid minute; java.time takes the earlier offset in an overlap. */
    private fun start(spec: AlarmSpec, date: LocalDate): Long {
        val local = date.atTime(spec.localTime)
        val gap = spec.zoneId.rules.getTransition(local)?.takeIf { it.isGap }
        return (gap?.instant ?: local.atZone(spec.zoneId).toInstant()).toEpochMilli()
    }

    companion object {
        const val TOLERANCE_MS = 5_000L

        /** A smaller lead of the author's clock is usual and changes nothing (ADR-002). */
        private const val AUTHOR_AHEAD_MS = 10 * 60_000L
        private const val HORIZON_DAYS = 14L
        private const val AUTO_PRESENCE_MS = 12 * 60 * 60_000L

        fun mustBeSilent(target: AlarmTarget, away: Boolean) = target.presence == PresenceRule.HOME_ONLY && away
    }
}
