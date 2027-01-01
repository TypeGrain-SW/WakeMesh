package dev.wakemesh.runtime.diary

import dev.wakemesh.domain.model.TimeSample
import dev.wakemesh.domain.publicapi.PublicAction
import dev.wakemesh.runtime.core.AlarmEdit
import dev.wakemesh.runtime.core.CoreDevice
import dev.wakemesh.runtime.core.DevicePair
import dev.wakemesh.runtime.core.EditResult
import dev.wakemesh.runtime.core.PrivateUi
import dev.wakemesh.runtime.core.daily
import dev.wakemesh.runtime.core.occurrence
import dev.wakemesh.runtime.core.removeStation
import dev.wakemesh.runtime.core.startWithAlarm
import dev.wakemesh.runtime.scheduling.FakeAudio
import dev.wakemesh.runtime.security.OWN_UID
import dev.wakemesh.runtime.storage.at
import java.io.File
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

private val LINE = Regex("[a-z-]+( [a-z]+=[A-Za-z0-9_-]+)*")
private const val DAY_MS = 24 * 3_600_000L

@OptIn(ExperimentalCoroutinesApi::class)
class DiaryTest {
    @TempDir
    lateinit var directory: File

    private fun onDevice(test: suspend TestScope.(CoreDevice) -> Unit) =
        runTest { test(CoreDevice(this, directory).also { it.core.refresh() }) }

    private suspend fun CoreDevice.press(action: PublicAction) =
        hub.openPublic(OWN_UID) {}.act(OWN_UID, checkNotNull(public.station.ringing).token, action)

    private fun CoreDevice.events() = diary.map { it.substringBefore(' ') }

    private fun value(line: String, key: String) = line.substringAfter(" $key=").substringBefore(' ')

    @Test
    fun `a night is told from the timer to the silence`() = onDevice {
        assertEquals(EditResult.SAVED, it.save(daily(it)))
        val today = it.diary.single { line -> line.startsWith("armed") && line.endsWith("due=${at("2027-01-04T07:00")}") }
        it.diary.clear()
        it.advanceTo("2027-01-04T07:00")
        it.press(PublicAction.SNOOZE)
        it.advanceTo("2027-01-04T07:10")
        it.press(PublicAction.STOP)

        val own = it.diary.filter { line -> value(line, "occ") == value(today, "occ") }.map { line -> line.substringBefore(' ') }
        assertEquals(listOf("ring", "sound", "snooze", "silent", "armed", "ring", "sound", "stop", "silent"), own)
        assertEquals("${at("2027-01-04T07:10")}", value(it.diary.last { line -> line.startsWith("ring") }, "due"))
        val armed = it.diary.filter { line -> line.startsWith("armed") }
        assertEquals(armed.distinct(), armed, "a step that leaves a timer alone does not tell about it")
    }

    @Test
    fun `a skipped and a deleted alarm explain the silence`() = onDevice {
        it.save(daily(it))
        val alarm = it.onlyAlarm()
        val date = it.occurrence("2027-01-04").date
        it.diary.clear()
        it.save(AlarmEdit.Skip(alarm.alarmId.value, date, skip = true))
        assertEquals(1, it.events().count("off"::equals))
        it.diary.clear()
        it.save(AlarmEdit.Remove(alarm.alarmId.value, it.onlyAlarm().latestRevision))
        assertEquals(listOf("off"), it.events().filter("off"::equals), "the skipped date is not repeated")
    }

    @Test
    fun `deleting an alarm with a refused timer explains the silence`() = onDevice {
        it.alarms.failure = IllegalStateException("refused")
        it.save(daily(it))
        assertTrue("arm-failed" in it.events(), it.diary.toString())
        it.diary.clear()
        it.save(AlarmEdit.Remove(it.onlyAlarm().alarmId.value, it.onlyAlarm().latestRevision))
        assertEquals(listOf("off"), it.events().filter("off"::equals))
    }

    @Test
    fun `a removal from the group explains only the alarms of the phone`() = runTest {
        val pair = DevicePair(this, directory).apply { startWithAlarm() }
        assertEquals(EditResult.SAVED, PrivateUi(pair.station, manages = true).edit(daily(pair.station, "08:00")))
        assertEquals(1, pair.station.diary.count { it.matches(Regex("group epoch=\\d+ members=2")) })
        val own = pair.station.onlyArmed("08:00")
        val shared = pair.station.onlyArmed("07:00")
        pair.station.diary.clear()
        pair.removeStation()
        assertTrue("left-group" in pair.station.diary)
        val off = pair.station.diary.filter { it.startsWith("off") }.map { value(it, "occ") }
        assertTrue(shared in off && own !in off, off.toString())
    }

    private fun CoreDevice.onlyArmed(time: String): String =
        diary.filter { it.startsWith("armed") && it.endsWith("due=${at("2027-01-04T$time")}") }.map { value(it, "occ") }.distinct().single()

    @Test
    fun `a Stop has the same mark in the diaries of both devices`() = runTest {
        val pair = DevicePair(this, directory).apply { startWithAlarm() }
        pair.advanceBothTo("2027-01-04T07:00")
        pair.phone.press(PublicAction.STOP)
        runCurrent()
        fun CoreDevice.stop() = diary.single { it.startsWith("stop") }.substringAfter(" by=")
        assertEquals(pair.phone.stop(), pair.station.stop())
        assertEquals(DiaryEvents.alias(pair.phone.state.self.value), pair.phone.stop().substringBefore(' '))
        assertTrue(pair.station.events().let { it.indexOf("stop") < it.lastIndexOf("silent") })
        assertTrue((pair.phone.diary + pair.station.diary).all(LINE::matches))
    }

    @Test
    fun `no private text and no identity gets into it`() = onDevice {
        it.save(daily(it))
        it.advanceTo("2027-01-04T07:00")
        it.press(PublicAction.STOP)
        it.core.reconcilePeriodically()
        assertTrue(it.diary.all(LINE::matches), it.diary.joinToString("\n"))
        // The generated IDs of this device have one prefix, the messages too.
        val ids = it.state.alarms.keys.map { id -> id.value } + it.state.self.value + it.clock.now().bootId + "00000000-0000"
        assertFalse(it.diary.any { line -> ids.any(line::contains) })
        assertTrue("Private" !in it.diary.joinToString())
    }

    @Test
    fun `a refused timer and a silent player are there`() = onDevice {
        (it.audio as FakeAudio).fails = true
        it.save(daily(it))
        it.advanceTo("2027-01-04T07:00")
        assertTrue("sound-failed" in it.events())
        assertFalse("sound" in it.events())
    }

    @Test
    fun `a ring before the first unlock and the life of the process are there`() = onDevice {
        it.save(daily(it))
        it.diary.clear()
        it.boot(isUnlocked = false)
        it.advanceTo("2027-01-04T07:00")
        assertTrue(it.diary.first().startsWith("open mode=LOCKED source=BOOT self="), it.diary.first())
        assertTrue("ring" in it.events())
        it.core.reconcilePeriodically()
        assertTrue("alive ready=true battery=null power=null self=${DiaryEvents.alias(it.state.self.value)}" in it.diary)
    }

    private val noon = Instant.parse("2027-01-04T12:00:00Z").toEpochMilli()
    private fun time(days: Int, settled: Boolean = true) = TimeSample(noon + days * DAY_MS, if (settled) DAY_MS else 1, "boot")
    private fun names() = directory.list().orEmpty().sorted()

    @Test
    fun `it keeps seven days`() {
        val files = DiaryFiles(directory)
        for (day in 0..9) files.append(time(day), listOf("alive"))
        assertEquals((7..13).map { "2027-01-%02d.log".format(it) }, names())
        files.append(time(12), listOf("alive"))
        assertEquals(listOf("2027-01-10.log", "2027-01-11.log", "2027-01-12.log", "2027-01-13.log", "2027-01-16.log"), names())
    }

    @Test
    fun `the whole diary is read from the oldest day`() {
        val files = DiaryFiles(directory)
        assertEquals(0, files.read().size)
        for (day in listOf(1, 0)) files.append(time(day), listOf("alive", "ring"))
        File(directory, "other").writeText("foreign")
        val days = files.read().decodeToString().lines().dropLast(1).map { it.substringBefore(' ').toLong() - noon }
        assertEquals(listOf(0L, 0L, DAY_MS, DAY_MS), days)
        assertEquals(0, DiaryFiles(File(directory, "none")).read().size)
    }

    @Test
    fun `a wrong clock after a boot deletes nothing`() {
        val files = DiaryFiles(directory)
        files.append(time(0), listOf("alive"))
        files.append(time(900, settled = false), listOf("open"))
        assertEquals(2, names().size)
        files.append(time(1), listOf("alive"))
        assertEquals(listOf("2027-01-04.log", "2027-01-05.log"), names(), "the future one goes when the clock is right")
    }

    @Test
    fun `a clock that fell back does not delete the real days`() {
        val files = DiaryFiles(directory)
        for (day in 10..12) files.append(time(day), listOf("alive"))
        files.append(time(0), listOf("alive"))
        assertEquals(4, names().size)
    }

    @Test
    fun `a clock that jumps does not add files without end`() {
        val files = DiaryFiles(directory)
        for (day in 0..20) files.append(time(day, settled = false), listOf("open"))
        assertEquals(7, names().size)
    }

    @Test
    fun `nothing follows the mark of a full day`() {
        val files = DiaryFiles(directory, maxBytesPerDay = 200)
        for (line in listOf("x".repeat(200), "alive")) files.append(time(0), listOf(line))
        assertEquals(listOf("full"), File(directory, "2027-01-04.log").readLines().map { it.substringAfterLast(' ') })
    }

    @Test
    fun `it stops at the limit of the day and goes on the next day`() {
        val files = DiaryFiles(directory, maxBytesPerDay = 100)
        repeat(50) { files.append(time(0), listOf("alive")) }
        val lines = File(directory, "2027-01-04.log").readLines().map { it.substringAfterLast(' ') }
        assertEquals(listOf("alive", "alive", "full"), lines)
        repeat(50) { DiaryFiles(directory, maxBytesPerDay = 100).append(time(0), listOf("alive")) }
        assertTrue(File(directory, "2027-01-04.log").length() < 1_200)
        files.append(time(1), listOf("alive"))
        assertEquals(2, names().size)
    }

    @Test
    fun `a line has both clocks and the boot, and a failure stays inside`() = runTest {
        val logs = mutableListOf<String>()
        val diary = FileDiary(backgroundScope, DiaryFiles(directory), Dispatchers.Unconfined) { logs += it }
        diary.add(time(0)) { error("private text") }
        diary.add(time(0)) { emptyList() }
        diary.add(time(0)) { listOf("ring occ=1") }
        assertEquals("$noon $DAY_MS ${DiaryEvents.alias("boot")} ring occ=1\n", File(directory, "2027-01-04.log").readText())
        assertEquals(listOf("The diary lost an entry: IllegalStateException"), logs)
    }

    @Test
    fun `a directory that cannot be made loses only the entry`() = runTest {
        val logs = mutableListOf<String>()
        val blocked = File(directory, "file").apply { writeText("") }
        val diary = FileDiary(backgroundScope, DiaryFiles(blocked), Dispatchers.Unconfined) { logs += it }
        diary.add(time(0)) { listOf("ring") }
        assertEquals(1, logs.size)
    }
}
