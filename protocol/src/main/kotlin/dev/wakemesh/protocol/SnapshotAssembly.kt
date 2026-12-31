package dev.wakemesh.protocol

import dev.wakemesh.protocol.v1.Snapshot
import dev.wakemesh.protocol.v1.SnapshotRecord

sealed interface SnapshotAssembly {
    /** All pages are present. Only this result may be applied, in one transaction. */
    data class Complete(
        val snapshotId: String,
        val writerId: String,
        val watermark: Long,
        val records: List<SnapshotRecord>,
    ) : SnapshotAssembly

    data class Incomplete(val missingPages: Set<Int>) : SnapshotAssembly

    /** The pages contradict each other: drop them and request a new snapshot. */
    data class Inconsistent(val problem: String) : SnapshotAssembly
}

/** Joins validated pages in any order. An identical repeated page is ignored. */
fun assembleSnapshot(pages: Collection<Snapshot>): SnapshotAssembly {
    val first = pages.firstOrNull() ?: return SnapshotAssembly.Incomplete(setOf(1))
    if (first.total !in 1..Wm1.MAX_SNAPSHOT_PAGES) return SnapshotAssembly.Inconsistent("total is out of range")
    if (pages.any { it.page !in 1..first.total }) return SnapshotAssembly.Inconsistent("page is out of range")
    if (pages.any { !it.isSameSnapshot(first) }) {
        return SnapshotAssembly.Inconsistent("pages belong to different snapshots")
    }

    val unique = pages.distinct().sortedBy { it.page }
    val present = unique.map { it.page }.toSet()
    if (present.size != unique.size) return SnapshotAssembly.Inconsistent("a page has two versions")
    val missing = (1..first.total).toSet() - present
    if (missing.isNotEmpty()) return SnapshotAssembly.Incomplete(missing)

    val records = unique.flatMap { it.recordsList }
    if (records.map { it.key() }.toSet().size != records.size) {
        return SnapshotAssembly.Inconsistent("a record is repeated")
    }
    return SnapshotAssembly.Complete(first.snapshotId, first.writerId, first.watermark, records)
}

private fun Snapshot.isSameSnapshot(other: Snapshot): Boolean =
    snapshotId == other.snapshotId &&
        writerId == other.writerId &&
        watermark == other.watermark &&
        total == other.total
