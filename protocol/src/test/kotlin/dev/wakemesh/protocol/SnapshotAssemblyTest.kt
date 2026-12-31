package dev.wakemesh.protocol

import dev.wakemesh.protocol.fixtures.Scenario
import dev.wakemesh.protocol.v1.Snapshot
import dev.wakemesh.protocol.v1.SnapshotRecord
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test

class SnapshotAssemblyTest {
    private val pages = (1..3).map { number ->
        val id = "60000000-0000-4000-8000-00000000000$number"
        page(number).addRecords(SnapshotRecord.newBuilder().setDeletion(Samples.delete(id))).build()
    }

    private fun page(number: Int): Snapshot.Builder =
        Samples.snapshot().clearRecords().setTotal(3).setPage(number)

    private fun assertInconsistent(vararg input: Snapshot) {
        assertInstanceOf(SnapshotAssembly.Inconsistent::class.java, assembleSnapshot(input.toList()))
    }

    @Test
    fun `joins pages in page order and ignores an identical repeat`() {
        val result = assembleSnapshot(listOf(pages[2], pages[0], pages[1], pages[0]))
        assertEquals(
            SnapshotAssembly.Complete(Samples.SNAPSHOT, Scenario.P, 43, pages.flatMap { it.recordsList }),
            result,
        )
    }

    @Test
    fun `reports missing pages`() {
        assertEquals(SnapshotAssembly.Incomplete(setOf(1, 3)), assembleSnapshot(listOf(pages[1])))
        assertEquals(SnapshotAssembly.Incomplete(setOf(1)), assembleSnapshot(emptyList()))
    }

    @Test
    fun `refuses pages of different snapshots`() {
        val second = pages[1].toBuilder()
        assertInconsistent(pages[0], second.clone().setSnapshotId(Samples.OTHER_ALARM).build(), pages[2])
        assertInconsistent(pages[0], second.clone().setWriterId(Scenario.O).build(), pages[2])
        assertInconsistent(pages[0], second.clone().setWatermark(44).build(), pages[2])
        assertInconsistent(pages[0], second.clone().setTotal(4).build(), pages[2])
    }

    @Test
    fun `refuses contradictory pages`() {
        assertInconsistent(pages[0], page(1).build())
        assertInconsistent(pages[0], pages[1], pages[0].toBuilder().setPage(3).build())
    }

    @Test
    fun `refuses unvalidated page numbers`() {
        assertInconsistent(page(0).build())
        assertInconsistent(page(4).build())
        assertInconsistent(page(1).setTotal(Int.MAX_VALUE).build())
        assertInconsistent(page(1).setTotal(0).build())
    }
}
