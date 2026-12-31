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

    /** Last round that has rung, or was missed because the device was off; -1 for none. */
    var doneRound = -1
    var sounding = false

    /** The process died while sounding. */
    var cut = false
    var soundUtcMs = 0L

    /** The same moment in true time: the clock of the node may be corrected while it rings. */
    var soundSince = 0L

    val triggerUtcMs: Long get() = (if (round == 0) baseUtcMs else resumeUtcMs) + target.offsetSec * 1000L

    val isPending: Boolean get() = !stopped && !suppressed && doneRound < round

    fun isStarted(utcMs: Long) = utcMs >= baseUtcMs || round > 0 || stopped || suppressed || doneRound >= 0

    /** Ignores a snooze that is not newer than the known one. */
    fun postpone(newRound: Int, resume: Long, sample: TimeSample, now: Long) {
        if (newRound < round || newRound == round && resume <= resumeUtcMs) return
        snoozedAt = sample
        round = newRound
        resumeUtcMs = resume
        since = now
        // The sound that is on now is the ring of a time that has already come.
        doneRound = if (sounding && triggerUtcMs <= sample.utcMs) round else minOf(doneRound, round - 1)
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
        /** Skipped dates of older revisions that had already started: an edit does not bring them back. */
        val closed: Map<LocalDate, Long> = emptyMap(),
    )

    private val alarms = HashMap<AlarmId, Alarm>()
    val rings = LinkedHashMap<OccurrenceId, ExpectedRing>()
    private val presence = HashMap<PresenceSource, PresenceReport>()

    fun plan(input: Input.UpsertAlarm, utcMs: Long, now: Long) {
        val spec = input.spec
        val known = alarms[spec.alarmId]
        // The same revision may only repeat what is known.
        if (known != null && spec.revision <= known.revision) return
        val stamps = if (input.origin is Origin.Local && input.stamps.isEmpty()) labels(spec, known, utcMs) else input.stamps
        val own = stamps.filter { it.skipped }.associate { it.date to (spec.revision to true) }
        val newer = known?.skips.orEmpty().filterValues { it.first > spec.revision }
        val bases = if (spec.enabled) stamps.associate { it.date to it.baseUtcMs } else emptyMap()
        val closed = known?.closed.orEmpty() + known?.bases.orEmpty().filter { (date, base) -> base <= utcMs && known?.skips?.get(date)?.second == true }
        alarms[spec.alarmId] = Alarm(spec, spec.revision, bases, own + newer, (input.origin as? Origin.Remote)?.sentUtcMs ?: utcMs, closed)
        correctAuthorClock(utcMs)
        rebuild(spec.alarmId, utcMs, now)
    }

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
    fun reopen(utcMs: Long, now: Long) {
        correctAuthorClock(utcMs).forEach { rebuild(it, utcMs, now) }
        val premature = rings.values.filter {
            val ahead = utcMs + TOLERANCE_MS
            !it.stopped && !it.sounding &&
                (it.suppressed && it.baseUtcMs > ahead || !it.suppressed && it.doneRound >= it.round && it.triggerUtcMs > ahead)
        }
        for (ring in premature) {
            ring.suppressed = false
            ring.doneRound = ring.round - 1
            ring.since = now
        }
        premature.map { it.id.alarmId }.distinct().forEach { rebuild(it, utcMs, now) }
    }

    /** A plan written under a fast clock lacks the dates between now and its first label. */
    private fun correctAuthorClock(utcMs: Long): List<AlarmId> {
        val wrong = alarms.filterValues { it.spec?.enabled == true && it.authoredUtcMs > utcMs + TOLERANCE_MS }
        for ((id, alarm) in wrong) {
            val dates = alarm.spec?.let { calendar(it, utcMs) }.orEmpty().filterKeys { (alarm.closed[it] ?: Long.MAX_VALUE) > utcMs }
            alarms[id] = alarm.copy(bases = dates + alarm.bases, authoredUtcMs = utcMs)
        }
        return wrong.keys.toList()
    }

    /** Started occurrences keep their own plan, the others follow the last accepted one. */
    private fun rebuild(alarmId: AlarmId, utcMs: Long, now: Long) {
        val alarm = alarms.getValue(alarmId)
        val target = alarm.spec?.target(self)
        val wanted = if (target == null) emptyMap() else alarm.bases.filterKeys { alarm.skips[it]?.second != true }
        rings.values.removeAll { ring ->
            ring.id.alarmId == alarmId && !ring.sounding && !ring.isStarted(utcMs) &&
                (wanted[ring.id.date] != ring.baseUtcMs || ring.target != target)
        }
        for ((date, base) in wanted) {
            val id = OccurrenceId(alarmId, date)
            if (id !in rings && target != null) rings[id] = ExpectedRing(id, base, target, now)
        }
    }

    /** What the author is expected to plan. A date that has already started is not planned again. */
    private fun labels(spec: AlarmSpec, known: Alarm?, utcMs: Long): List<OccurrenceStamp> = calendar(spec, utcMs)
        .filterKeys { date ->
            val started = rings[OccurrenceId(spec.alarmId, date)]?.isStarted(utcMs) == true
            !started && (known?.bases?.get(date) ?: Long.MAX_VALUE) > utcMs
        }
        .map { (date, base) -> OccurrenceStamp(date, base, known?.skips?.get(date)?.second == true) }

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
        private const val HORIZON_DAYS = 14L
        private const val AUTO_PRESENCE_MS = 12 * 60 * 60_000L

        fun mustBeSilent(target: AlarmTarget, away: Boolean) = target.presence == PresenceRule.HOME_ONLY && away
    }
}
