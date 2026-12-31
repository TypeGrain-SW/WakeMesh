package dev.wakemesh.runtime.core

import dev.wakemesh.domain.model.Effect
import dev.wakemesh.domain.model.EffectId
import dev.wakemesh.domain.model.EffectVersion
import dev.wakemesh.domain.model.Notice
import dev.wakemesh.runtime.storage.occ
import java.io.File
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class ShownNoticeTest {
    @TempDir
    lateinit var directory: Path
    private var shown = 0

    private fun notice(boot: String = "boot-1", file: File = directory.resolve("notice").toFile()) = ShownNotice(file, boot)

    private fun ShownNotice.post(event: String, isAllowed: Boolean = true) = once(event) {
        if (isAllowed) shown++
        isAllowed
    }

    @Test
    fun `a repeated failure of one ring is shown once, also by a new process`() {
        val first = notice()
        repeat(40) { first.post("ring-1") }
        notice().post("ring-1")
        assertEquals(1, shown)
    }

    @Test
    fun `recovery keeps the ring, snooze makes another one`() {
        val id = occ("2027-01-04", "a")
        fun failure(round: Int, generation: Long) = Effect.Notify(
            EffectId("notice/$generation"), EffectVersion(1, round, generation), Notice.AUDIO_FAILED, id.alarmId, id,
        )
        listOf(failure(0, 1), failure(0, 2), failure(1, 3)).forEach { notice().post(ringOf(it)) }
        assertEquals(2, shown)
    }

    @Test
    fun `two failing rings do not bring back the notices of each other`() {
        repeat(3) { listOf("ring-1", "ring-2").forEach { notice().post(it) } }
        assertEquals(2, shown)
    }

    @Test
    fun `the file does not grow without a limit`() {
        repeat(100) { notice().post("ring-$it") }
        assertEquals(33, directory.resolve("notice").toFile().readLines().size)
    }

    @Test
    fun `another ring and a reboot show it again`() {
        notice().post("ring-1")
        notice().post("ring-2")
        assertEquals(2, shown)
        notice(boot = "boot-2").post("ring-2")
        assertEquals(3, shown)
    }

    @Test
    fun `a notice that could not be shown is not lost`() {
        notice().post("ring-1", isAllowed = false)
        notice().post("ring-1")
        assertEquals(1, shown)
    }

    @Test
    fun `a broken disk does not hide the notice`() {
        notice(file = directory.toFile()).post("ring-1")
        assertEquals(1, shown)
    }
}
