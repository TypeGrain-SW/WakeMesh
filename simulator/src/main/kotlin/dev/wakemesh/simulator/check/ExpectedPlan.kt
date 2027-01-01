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
import dev.wakemesh.domain.model.UnknownPolicy
import java.time.Instant
import java.time.LocalDate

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

        /** Last revision that moved any date to a later time, 0 for none. */
        val moved: Long = 0,

        /** The same for the dates where the author or its message says something else. */
        val moves: Map<LocalDate, Long> = emptyMap(),

        /**
         * Dates before the first label, which the author has planned only after a correction of its clock. A plan
         * acts from its first label (ADR-002), so they start no ring of their own, but a move opens them.
         */
        val late: Map<LocalDate, Long> = emptyMap(),

        /** Last day that the known dates cover. The node plans the later ones itself, day by day. */
        val covered: LocalDate = LocalDate.MIN,
    ) {
        val policy: UnknownPolicy get() = spec?.unknownPolicy ?: UnknownPolicy.RING

        fun base(date: LocalDate): Long? = bases[date] ?: late[date]

        fun moved(date: LocalDate): Long = moves[date] ?: moved
    }

    /** A Stop belongs to the time that it has stopped: [revision] of the Stop and the start of the date then. */
    private data class Stopped(val revision: Long, val baseUtcMs: Long)

    private class Snoozed(val round: Int, val resumeUtcMs: Long, val pressedOffsetSec: Int, val sample: TimeSample, val revision: Long)

    private val alarms = HashMap<AlarmId, Alarm>()
    val rings = LinkedHashMap<OccurrenceId, ExpectedRing>()

    /** Also Stops of dates that are skipped here: a late cancellation of the skip must not ring. */
    private val stops = HashMap<OccurrenceId, Stopped>()

    /** Snoozes of dates that are skipped here. */
    private val snoozes = HashMap<OccurrenceId, Snoozed>()
    private val presence = HashMap<PresenceSource, PresenceReport>()

    /** Local midnight is always at a full quarter of an hour, so the days are compared only that often. */
    private var checkedQuarter = -1L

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
        val bases = if (spec.enabled) stamps.associate { it.date to it.baseUtcMs } else emptyMap()
        val authored = (input.origin as? Origin.Remote)?.sentUtcMs ?: utcMs
        val moves = if (input.origin is Origin.Local) movedByAuthor(spec, known, utcMs) else received(input.stamps)
        // A date gets the revision of its edit, so the largest one is the last move of the alarm.
        val moved = if (input.origin is Origin.Local) maxOf(known?.moved ?: 0, moves.values.maxOrNull() ?: 0) else spec.movedRevision
        alarms[spec.alarmId] = Alarm(spec, spec.revision, bases, own + newer, authored, moved, moves, covered = lastDay(spec, authored))
        correctAuthorClock(utcMs)
        rebuild(spec.alarmId, utcMs, now)
    }

    /** ADR-002: the author counts for every date the last revision with a later time and repeats it in the next ones. */
    private fun movedByAuthor(spec: AlarmSpec, known: Alarm?, utcMs: Long): Map<LocalDate, Long> {
        val previous = known?.spec ?: return emptyMap()
        val today = Instant.ofEpochMilli(utcMs).atZone(spec.zoneId).toLocalDate()
        val special = known.moves.filter { (date, mark) -> mark != known.moved && date >= today.minusDays(2) }.keys
        val dates = (-1L until HORIZON_DAYS).map { today.plusDays(it) } + listOfNotNull(spec.oneShotDate, previous.oneShotDate) + special
        return known.moves + dates.associateWith { if (start(spec, it) > start(previous, it)) spec.revision else known.moved(it) }
    }

    private fun received(stamps: List<OccurrenceStamp>): Map<LocalDate, Long> =
        stamps.filter { it.movedRevision != null }.associate { it.date to checkNotNull(it.movedRevision) }

    /** The last move of the alarm, or of one [date]. */
    fun movedRevision(alarmId: AlarmId, date: LocalDate? = null): Long =
        alarms[alarmId]?.let { if (date == null) it.moved else it.moved(date) } ?: 0

    /**
     * The same revision repeats the plan, but may bring a newer Skip or its cancellation, and the dates that the
     * author has planned only after the correction of a fast clock.
     */
    private fun repeat(known: Alarm, stamps: List<OccurrenceStamp>, utcMs: Long, now: Long) {
        val spec = checkNotNull(known.spec)
        val revision = spec.revision
        val newer = marks(revision, stamps).filter { (date, mark) -> mark.first > (known.skips[date]?.first ?: 0) }
        val added = if (spec.enabled) stamps.associate { it.date to it.baseUtcMs } - known.bases.keys else emptyMap()
        val moves = known.moves + received(stamps)
        if (newer.isEmpty() && added.isEmpty() && moves == known.moves) return
        val first = known.bases.values.minOrNull() ?: Long.MIN_VALUE
        val (late, planned) = added.entries.partition { it.value < first }
        alarms[known.spec.alarmId] = known.copy(
            skips = known.skips + newer,
            bases = known.bases + planned.associate { it.toPair() },
            late = known.late + late.associate { it.toPair() },
            moves = moves,
        )
        rebuild(known.spec.alarmId, utcMs, now)
    }

    private fun marks(revision: Long, stamps: List<OccurrenceStamp>): Map<LocalDate, Pair<Long, Boolean>> = stamps
        .filter { it.skipped || it.skipRevision != null }
        .associate { it.date to ((it.skipRevision ?: revision) to it.skipped) }

    fun delete(input: Input.DeleteAlarm, utcMs: Long, now: Long) {
        val authored = (input.origin as? Origin.Remote)?.sentUtcMs ?: utcMs
        alarms[input.alarmId] = Alarm(null, input.revision, authoredUtcMs = authored)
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

    /** RFC section 11: a valid manual mode wins, an outdated contact at home still makes home probable. */
    fun status(utcMs: Long): PresenceStatus {
        presence[PresenceSource.MANUAL]?.takeIf { utcMs < it.validUntilUtcMs }?.let { return it.status }
        val last = presence[PresenceSource.AUTOMATIC] ?: return PresenceStatus.UNKNOWN
        val isFresh = utcMs < last.validUntilUtcMs && last.observedUtcMs <= utcMs + TOLERANCE_MS
        return when {
            isFresh -> last.status
            last.status == PresenceStatus.HOME_CONFIRMED || last.status == PresenceStatus.HOME_PROBABLE -> PresenceStatus.HOME_PROBABLE
            else -> PresenceStatus.UNKNOWN
        }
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
        val wrong = alarms.filterValues { it.authoredUtcMs > utcMs + AUTHOR_AHEAD_MS }
        for ((id, alarm) in wrong) {
            val dates = alarm.spec?.takeIf { it.enabled }?.let { calendar(it, utcMs) }.orEmpty()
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
            if (wanted[date] == ring.baseUtcMs && ring.target == target) {
                ring.revision = alarm.revision
                ring.moved = alarm.moved(date)
                ring.unknownPolicy = alarm.policy
                continue
            }
            // A change after the start of a date does not cancel it on a node with a slower clock.
            if (!isStartedForAuthor(ring)) rings -= ring.id
        }
        for ((date, base) in wanted) {
            val id = OccurrenceId(alarmId, date)
            if (id !in rings && target != null) rings[id] = newRing(alarm, id, base, target, now)
        }
        openMoved(utcMs, now)
    }

    private fun newRing(alarm: Alarm, id: OccurrenceId, base: Long, target: AlarmTarget, now: Long): ExpectedRing {
        val moved = alarm.moved(id.date)
        val ring = ExpectedRing(id, base, target, now, alarm.revision, moved, alarm.policy)
        ring.stopped = stops[id]?.let { it.revision >= moved || base <= it.baseUtcMs } == true
        snoozes[id]?.takeIf { it.revision >= moved }?.let { ring.postpone(it.round, it.resumeUtcMs, it.pressedOffsetSec, it.sample, now) }
        return ring
    }

    /** The ring that replaces [old]: a newer plan has moved the date to a later time (ADR-002, issue 10). */
    private fun successor(old: ExpectedRing, utcMs: Long, now: Long): ExpectedRing? {
        val alarm = alarms.getValue(old.id.alarmId)
        val base = alarm.base(old.id.date) ?: return null
        val target = alarm.spec?.target(self) ?: return null
        return if (isReplaced(old, utcMs)) newRing(alarm, old.id, base, target, now) else null
    }

    private fun isReplaced(old: ExpectedRing, utcMs: Long): Boolean {
        val alarm = alarms.getValue(old.id.alarmId)
        val base = alarm.base(old.id.date) ?: return false
        // A time that is out of the window by the clock here, right or wrong, opens nothing.
        return alarm.moved(old.id.date) > maxOf(old.revision, stops[old.id]?.revision ?: 0) && base > old.baseUtcMs && utcMs - base <= WINDOW_MS
    }

    /** The ring that starts when the sound of [id] ends; the current one when nothing sounds. */
    fun nextRing(id: OccurrenceId, utcMs: Long, now: Long): ExpectedRing? = rings[id]?.let { if (it.isAudible) successor(it, utcMs, now) ?: it else it }

    /** True when this node already waits for, or plays, a time later than the one that a Stop of [revision] is about. */
    fun isPast(id: OccurrenceId, revision: Long, utcMs: Long): Boolean =
        rings[id]?.let { it.moved > revision || isReplaced(it, utcMs) } ?: (movedRevision(id.alarmId, id.date) > revision)

    private fun isSkipped(id: OccurrenceId) = alarms.getValue(id.alarmId).skips[id.date]?.second == true

    /** Everything but an audible ring gives way to the new time at once. */
    fun openMoved(utcMs: Long, now: Long) = rings.values.filter { !it.isAudible && isReplaced(it, utcMs) }.forEach { old ->
        // The new time may be skipped already, and the old one is over in any case.
        val next = successor(old, utcMs, now)?.takeIf { !isSkipped(old.id) }
        // The Stop has done its work: it was about the time before this move.
        stops.remove(old.id)
        if (next == null) rings -= old.id else rings[old.id] = next
    }

    /** The ring that an action is about. [revision] is null for a button here: the user means what is heard now. */
    private fun addressed(id: OccurrenceId, revision: Long?, utcMs: Long, now: Long): ExpectedRing? {
        val ring = rings[id] ?: return null
        val next = if (ring.isAudible && !isSkipped(id)) successor(ring, utcMs, now) else null
        if (next == null || !(next.triggerUtcMs <= utcMs || revision != null && revision >= next.moved)) return ring
        next.takeSoundOf(ring)
        rings[id] = next
        return next
    }

    private fun isLeftOut(ring: ExpectedRing): Boolean {
        val alarm = alarms.getValue(ring.id.alarmId)
        return alarm.spec != null && alarm.spec.target(self) == null && alarm.moved(ring.id.date) > ring.revision
    }

    private fun isStartedForAuthor(ring: ExpectedRing): Boolean {
        val alarm = alarms.getValue(ring.id.alarmId)
        val date = ring.id.date
        return date !in alarm.bases && alarm.skips[date]?.second != true && ring.baseUtcMs <= alarm.authoredUtcMs
    }

    /** Returns the revision that the Stop is about. */
    fun stop(id: OccurrenceId, revision: Long?, utcMs: Long, now: Long): Long {
        val ring = addressed(id, revision, utcMs, now)
        val own = revision ?: ring?.revision ?: 0
        val base = ring?.baseUtcMs ?: alarms[id.alarmId]?.bases?.get(id.date) ?: Long.MAX_VALUE
        val known = stops[id]
        if (known == null || own > known.revision) stops[id] = Stopped(own, base)
        ring?.stopped = true
        return own
    }

    fun snooze(id: OccurrenceId, revision: Long?, round: Int?, resumeUtcMs: Long, pressedOffsetSec: Int?, sample: TimeSample, now: Long) {
        val ring = addressed(id, revision, sample.utcMs, now)
        if (ring != null && revision != null && isLeftOut(ring)) {
            // Only the old sound is left here, and it ends for good.
            if (ring.isAudible) ring.stopped = true
            return
        }
        if (ring != null) return ring.postpone(round ?: (ring.round + 1), resumeUtcMs, pressedOffsetSec ?: ring.target.offsetSec, sample, now)
        val known = snoozes[id]
        val newer = known == null || (round ?: 0) > known.round || round == known.round && 
            (resumeUtcMs > known.resumeUtcMs || resumeUtcMs == known.resumeUtcMs && (pressedOffsetSec ?: 0) > known.pressedOffsetSec)
        if (round != null && revision != null && newer) snoozes[id] = Snoozed(round, resumeUtcMs, pressedOffsetSec ?: 0, sample, revision)
    }

    /** What the author is expected to plan: every date whose time is still ahead. */
    private fun labels(spec: AlarmSpec, known: Alarm?, utcMs: Long): List<OccurrenceStamp> = calendar(spec, utcMs)
        .map { (date, base) -> OccurrenceStamp(date, base, known?.skips?.get(date)?.second == true, known?.skips?.get(date)?.first) }

    /** With every new local day the horizon grows by the stored rule, without a message from the author. */
    fun extend(utcMs: Long, now: Long) {
        val quarter = utcMs / QUARTER_MS
        if (quarter == checkedQuarter) return
        checkedQuarter = quarter
        for ((id, alarm) in alarms.toMap()) {
            val spec = alarm.spec?.takeIf { it.enabled } ?: continue
            val last = lastDay(spec, utcMs)
            if (last <= alarm.covered) continue
            alarms[id] = alarm.copy(bases = calendar(spec, utcMs).filterKeys { it > alarm.covered } + alarm.bases, covered = last)
            rebuild(id, utcMs, now)
        }
    }

    private fun lastDay(spec: AlarmSpec, utcMs: Long): LocalDate =
        Instant.ofEpochMilli(utcMs).atZone(spec.zoneId).toLocalDate().plusDays(HORIZON_DAYS - 1)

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
        private const val QUARTER_MS = 15 * 60_000L
        private const val WINDOW_MS = 2 * 60 * 60_000L
        private const val AUTO_PRESENCE_MS = 12 * 60 * 60_000L

        /** The whole table of RFC section 11. Only a confirmed status decides against the rule of the target. */
        fun mustRing(rule: PresenceRule, unknownPolicy: UnknownPolicy, status: PresenceStatus): Boolean {
            val opposite = if (rule == PresenceRule.HOME_ONLY) PresenceStatus.AWAY_CONFIRMED else PresenceStatus.HOME_CONFIRMED
            val fitting = if (rule == PresenceRule.HOME_ONLY) HOME else setOf(PresenceStatus.AWAY_CONFIRMED)
            return when {
                rule == PresenceRule.ALWAYS || status in fitting -> true
                status == opposite -> false
                else -> unknownPolicy == UnknownPolicy.RING
            }
        }

        private val HOME = setOf(PresenceStatus.HOME_CONFIRMED, PresenceStatus.HOME_PROBABLE)
    }
}
