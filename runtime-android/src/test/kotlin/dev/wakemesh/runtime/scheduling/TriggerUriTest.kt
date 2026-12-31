package dev.wakemesh.runtime.scheduling

import dev.wakemesh.domain.model.AlarmId
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.OccurrenceId
import dev.wakemesh.domain.model.TriggerKey
import dev.wakemesh.domain.model.TriggerPurpose
import java.time.LocalDate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class TriggerUriTest {
    private val key = TriggerKey(DeviceId("B"), OccurrenceId(AlarmId("work"), LocalDate.parse("2027-01-04")), 42, 1)

    @Test
    fun `every part of the key makes another timer and survives a round trip`() {
        val keys = listOf(
            key,
            key.copy(deviceId = DeviceId("O")),
            key.copy(occurrenceId = key.occurrenceId.copy(alarmId = AlarmId("a b+c%?#ж"))),
            key.copy(occurrenceId = key.occurrenceId.copy(date = LocalDate.parse("2027-01-05"))),
            key.copy(planRevision = 43),
            key.copy(round = 2),
            key.copy(purpose = TriggerPurpose.DAWN),
            key.copy(purpose = TriggerPurpose.CHECK),
        )
        assertEquals(keys.size, keys.map { it.toUri() }.toSet().size)
        keys.forEach { assertEquals(it, TriggerUri.parse(it.toUri())) }
    }

    @Test
    fun `foreign and damaged URIs are refused`() {
        val good = key.toUri()
        listOf(
            "", "https://example.com", "wakemesh://trigger/", good.dropLast(1), "$good/x",
            good.replace("2027-01-04", "2027-13-04"), good.replace("/42/", "/x/"), good.replace("/42/", "/042/"),
            good.replace("/B/", "//"), good.replace("/B/", "/%zz/"),
        ).forEach { assertNull(TriggerUri.parse(it), it) }
    }
}
