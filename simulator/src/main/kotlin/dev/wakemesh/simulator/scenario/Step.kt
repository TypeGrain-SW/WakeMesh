package dev.wakemesh.simulator.scenario

import dev.wakemesh.domain.model.PresenceRule
import dev.wakemesh.domain.model.PresenceSource
import dev.wakemesh.domain.model.PresenceStatus
import dev.wakemesh.domain.model.ResultCode
import dev.wakemesh.domain.model.UnknownPolicy
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.protocol.Kind
import dev.wakemesh.simulator.WorldSettings
import dev.wakemesh.simulator.net.LinkProfile
import dev.wakemesh.simulator.net.Station
import dev.wakemesh.simulator.node.CrashPlan
import java.time.LocalDateTime
import java.time.Instant
import java.time.ZoneId

val JERUSALEM: ZoneId = ZoneId.of("Asia/Jerusalem")

/** Jerusalem local time, or UTC when the text ends with Z, as Unix milliseconds. */
fun at(text: String): Long =
    if (text.endsWith("Z")) Instant.parse(text).toEpochMilli() else LocalDateTime.parse(text).atZone(JERUSALEM).toInstant().toEpochMilli()

/** Work days Sunday to Thursday of RFC section 6. */
val WORKDAYS = listOf(7, 1, 2, 3, 4)

/** One instruction or expectation of a scenario. Times are true times. */
sealed interface Step {
    /** Written by P. Offsets: P 0, B 0, O [officeOffsetSec]. */
    data class SetAlarm(
        val revision: Long,
        val time: String,
        val weekdays: List<Int> = WORKDAYS,
        val date: String? = null,
        val homePresence: PresenceRule = PresenceRule.ALWAYS,
        val unknownPolicy: UnknownPolicy = UnknownPolicy.RING,
        val officeOffsetSec: Int = 300,
        val alarm: Int = 1,
    ) : Step

    data class DeleteAlarm(val revision: Long, val alarm: Int = 1) : Step
    data class Skip(val date: String, val revision: Long, val skip: Boolean, val alarm: Int = 1) : Step
    data class Stop(val on: Station, val date: String, val expect: ResultCode = ResultCode.APPLIED, val alarm: Int = 1) : Step
    data class Snooze(
        val on: Station,
        val date: String,
        val durationSec: Int,
        val expect: ResultCode = ResultCode.APPLIED,
        val alarm: Int = 1,
    ) : Step

    data class PowerOff(val on: Station) : Step
    data class PowerOn(val on: Station) : Step
    data class Reboot(val on: Station) : Step
    data class KillProcess(val on: Station) : Step
    data class Crash(val on: Station, val plan: CrashPlan) : Step

    data class SetClock(val on: Station, val time: String) : Step
    data class SetZone(val on: Station, val zone: String) : Step

    data class Network(val profile: LinkProfile) : Step
    data class Partition(val a: Station, val b: Station, val blocked: Boolean) : Step

    /** Cuts [on] off from everybody, or connects it again. */
    data class Isolate(val on: Station, val blocked: Boolean) : Step

    /** The owner turns the cloud relay on. [limit]: frames of one sender that a mailbox keeps. */
    data class CloudOn(val limit: Int = 128) : Step

    /** Cuts [on] off from the relay only, or connects it again. */
    data class CloudOffline(val on: Station, val offline: Boolean) : Step

    /** The relay has taken no more than [count] frames so far. */
    data class ExpectPosts(val count: Int) : Step

    /** Stations have learned about losses of their mailboxes [times] times so far. */
    data class ExpectLosses(val times: IntRange) : Step
    data class Drop(val kind: Kind, val from: Station, val to: Station, val count: Int) : Step

    /** Sends the bytes of an earlier frame again; [index] counts from the oldest, -1 is the newest. */
    data class Replay(val kind: Kind, val from: Station, val to: Station, val index: Int = 0) : Step

    data class Presence(val status: PresenceStatus, val source: PresenceSource, val seq: Long, val hours: Long) : Step

    /** Hands a new composition to [to]. */
    data class SetMembers(val to: List<Station>, val epoch: Long, val members: List<Station>) : Step

    data class ExpectPhase(val on: Station, val date: String, val phase: Phase, val alarm: Int = 1) : Step

    /** System timers of one date, by the clock of the node. */
    data class ExpectTimers(val on: Station, val date: String, val times: List<String>, val alarm: Int = 1) : Step

    /** True times of all rings so far, with one second of tolerance. */
    data class ExpectRings(val on: Station, val date: String, val times: List<String>, val alarm: Int = 1) : Step
    data class ExpectSound(val on: Station, val playing: Boolean) : Step

    /** What [viewer] may show about [target]: a receipt for exactly [time], or none. */
    data class ExpectReceipt(val viewer: Station, val target: Station, val date: String, val time: String?) : Step
    data class ExpectUnconfirmed(val on: Station, val date: String, val peers: Set<Station>) : Step

    /** Messages of [kind] from [on] to [to] still waiting for a final answer. */
    data class ExpectOutbox(val on: Station, val to: Station, val kind: Kind, val count: Int) : Step
    data class ExpectRevision(val on: Station, val revision: Long?, val deleted: Boolean = false, val alarm: Int = 1) : Step
}

class Scenario(
    val name: String,
    val covers: String,
    val settings: WorldSettings,
    val end: String,
    /** Compare all nodes at [end]. False when a node stays off or revoked. */
    val converges: Boolean = true,
    val steps: List<Pair<String, Step>>,
)

/** Collects steps in time order: `at("...", step, step)`. */
class Steps {
    val list = ArrayList<Pair<String, Step>>()

    fun at(time: String, vararg steps: Step) {
        steps.forEach { list += time to it }
    }
}

fun steps(build: Steps.() -> Unit): List<Pair<String, Step>> = Steps().apply(build).list
