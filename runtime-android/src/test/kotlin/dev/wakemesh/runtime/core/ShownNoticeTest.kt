package dev.wakemesh.runtime.core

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
