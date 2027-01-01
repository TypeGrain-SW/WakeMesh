package dev.wakemesh.channel.ble

import dev.wakemesh.channel.SecureFrame
import kotlin.random.Random
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource

class FragmentTest {
    private var now = 1_000L
    private val assembler = FragmentAssembler { now }

    private fun frame(size: Int, seed: Int = size) = Random(seed).nextBytes(size)

    private fun parts(frame: ByteArray, maxBytes: Int = 20): List<ByteArray> {
        val sender = FragmentSender(maxBytes)
        assertTrue(sender.offer(frame, isUrgent = false))
        return generateSequence(sender::next).toList()
    }

    private fun part(id: Int, index: Int, count: Int, total: Int, size: Int) =
        Fragment(id, index, count, total, ByteArray(size) { 7 }).toBytes()

    private fun accept(parts: List<ByteArray>) = parts.map(assembler::accept)

    @ParameterizedTest
    @CsvSource("1, 20", "8, 20", "9, 20", "500, 20", "500, 512", "501, 512", "65536, 20", "65536, 244", "65536, 512")
    fun `a frame arrives unchanged in parts that fit`(size: Int, maxBytes: Int) {
        val frame = frame(size)
        val parts = parts(frame, maxBytes)
        assertTrue(parts.all { it.size <= maxBytes })
        val results = accept(parts)
        assertTrue(results.dropLast(1).all { it == null })
        assertArrayEquals(frame, results.last())
    }

    @Test
    fun `the header is big-endian and has the documented order`() {
        val parts = parts(ByteArray(9) { 7 })
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0, 1, 0, 2, 0, 0, 0, 9, 7), parts[1])
    }

    @Test
    fun `an urgent frame overtakes a long one, and both arrive`() {
        val sender = FragmentSender(20)
        val plan = frame(80)
        val stop = frame(16)
        sender.offer(plan, isUrgent = false)
        sender.offer(frame(8), isUrgent = false)
        val first = checkNotNull(sender.next())
        sender.offer(stop, isUrgent = true)

        val frames = (listOf(first) + generateSequence(sender::next)).mapIndexedNotNull { index, part ->
            assembler.accept(part)?.let { index to it }
        }
        assertEquals(listOf(2, 11, 12), frames.map { it.first })
        assertArrayEquals(stop, frames[0].second)
        assertArrayEquals(plan, frames[1].second)
        assertNull(sender.next())
    }

    @Test
    fun `a second urgent frame waits for the end of the first`() {
        val sender = FragmentSender(20)
        val stop = frame(16)
        val snooze = frame(24)
        sender.offer(stop, isUrgent = true)
        val first = checkNotNull(sender.next())
        sender.offer(snooze, isUrgent = true)
        val frames = accept(listOf(first) + generateSequence(sender::next)).filterNotNull()
        assertEquals(listOf(stop, snooze).map { it.toList() }, frames.map { it.toList() })
    }

    @Test
    fun `a full queue refuses a frame and keeps a place for urgent ones`() {
        val sender = FragmentSender(20)
        val accepted = (1..20).count { sender.offer(frame(8), isUrgent = false) }
        assertEquals(16, accepted)
        val acceptedUrgent = (1..20).count { sender.offer(frame(8), isUrgent = true) }
        assertEquals(16, acceptedUrgent)
        repeat(acceptedUrgent) { sender.next() }
        sender.next()
        assertTrue(sender.offer(frame(8), isUrgent = false))
    }

    @Test
    fun `a sender refuses sizes that cannot work`() {
        for (size in listOf(19, 513)) assertThrows(IllegalArgumentException::class.java) { FragmentSender(size) }
        for (size in listOf(0, SecureFrame.MAX_BYTES + 1)) {
            assertThrows(IllegalArgumentException::class.java) { FragmentSender(20).offer(ByteArray(size), true) }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [0, 1, 2, 3])
    fun `a frame with a lost part never appears, and its repetition does`(lost: Int) {
        val frame = frame(32)
        val parts = parts(frame)
        assertTrue(accept(parts.filterIndexed { index, _ -> index != lost }).all { it == null })
        assertArrayEquals(frame, accept(parts).last())
    }

    @Test
    fun `a repeated or a swapped part drops the frame`() {
        val parts = parts(frame(32))
        for (order in listOf(listOf(0, 1, 1, 2, 3), listOf(0, 2, 1, 3), listOf(1, 0, 2, 3))) {
            assertTrue(accept(order.map(parts::get)).all { it == null }, "$order")
        }
    }

    @Test
    fun `parts of different frames are never joined`() {
        assertTrue(accept(listOf(part(1, 0, 2, 16, 8), part(2, 1, 2, 16, 8))).all { it == null })
        assertTrue(accept(listOf(part(3, 0, 3, 16, 8), part(3, 1, 2, 16, 8))).all { it == null })
        assertTrue(accept(listOf(part(4, 0, 2, 17, 8), part(4, 1, 2, 16, 8))).all { it == null })
    }

    @Test
    fun `a wrong length is refused`() {
        assertNull(accept(listOf(part(1, 0, 2, 16, 8), part(1, 1, 2, 16, 7))).last())
        assertNull(accept(listOf(part(2, 0, 2, 16, 8), part(2, 1, 2, 16, 9))).last())
        val impossible = listOf(
            ByteArray(0),
            ByteArray(12),
            part(4, 0, 0, 8, 8),
            part(4, 1, 1, 8, 8),
            part(4, 0, 1, 0, 8),
            part(4, 0, 9, 8, 1),
            part(4, 0, 1, -1, 8),
            part(4, 0, 2, SecureFrame.MAX_BYTES + 1, 8),
        )
        for (data in impossible) assertNull(Fragment.parse(data))
    }

    @Test
    fun `a frame that grows over its length is dropped at once and takes no place`() {
        assembler.accept(part(1, 0, 2, 16, 8))
        assembler.accept(part(2, 0, 3, 16, 15))
        assembler.accept(part(3, 0, 2, 16, 8))
        assertEquals(16, assembler.accept(part(1, 1, 2, 16, 8))?.size)
    }

    @Test
    fun `a pause of ten seconds drops the frame, a slow one arrives`() {
        val frame = frame(32)
        val parts = parts(frame)
        val slow = parts.map {
            now += 9_999
            assembler.accept(it)
        }
        assertArrayEquals(frame, slow.last())

        accept(parts.take(3))
        now += 10_000
        assertNull(assembler.accept(parts[3]))
    }

    @Test
    fun `an ordinary frame survives a long urgent one`() {
        val sender = FragmentSender(20)
        val plan = frame(80)
        val stop = frame(800)
        sender.offer(plan, isUrgent = false)
        val first = checkNotNull(sender.next())
        sender.offer(stop, isUrgent = true)
        val frames = (listOf(first) + generateSequence(sender::next)).mapNotNull {
            now += 200
            assembler.accept(it)
        }
        assertEquals(listOf(stop, plan).map { it.toList() }, frames.map { it.toList() })
    }

    @Test
    fun `a frame in one part also prolongs the wait`() {
        assembler.accept(part(1, 0, 2, 16, 8))
        now += 9_000
        assertEquals(8, assembler.accept(part(2, 0, 1, 8, 8))?.size)
        now += 9_000
        assertEquals(16, assembler.accept(part(1, 1, 2, 16, 8))?.size)
    }

    @Test
    fun `broken parts do not prolong the wait`() {
        assembler.accept(part(1, 0, 2, 16, 8))
        now += 9_999
        assembler.accept(part(2, 1, 2, 16, 8))
        now += 1
        assertNull(assembler.accept(part(1, 1, 2, 16, 8)))
    }

    @Test
    fun `a third frame takes the place of the one that waits longest`() {
        assertNull(assembler.accept(part(1, 0, 3, 24, 8)))
        assertNull(assembler.accept(part(2, 0, 2, 16, 8)))
        assertNull(assembler.accept(part(1, 1, 3, 24, 8)))
        assertNull(assembler.accept(part(3, 0, 2, 16, 8)))
        assertNull(assembler.accept(part(2, 1, 2, 16, 8)), "the second one has waited longest")
        assertEquals(24, assembler.accept(part(1, 2, 3, 24, 8))?.size)
        assertEquals(16, assembler.accept(part(3, 1, 2, 16, 8))?.size)
    }

    @Test
    fun `a frame in one part does not push out the two that wait`() {
        assembler.accept(part(1, 0, 2, 16, 8))
        assembler.accept(part(2, 0, 2, 16, 8))
        assertEquals(8, assembler.accept(part(3, 0, 1, 8, 8))?.size)
        assertEquals(16, assembler.accept(part(1, 1, 2, 16, 8))?.size)
        assertEquals(16, assembler.accept(part(2, 1, 2, 16, 8))?.size)
    }

    @Test
    fun `a changed header never gives a frame`() {
        val random = Random(20)
        repeat(20_000) {
            val parts = parts(frame(random.nextInt(1, 60), it)).toMutableList()
            val broken = random.nextInt(parts.size)
            val original = parts[broken]
            parts[broken] = original.copyOf().also { data -> data[random.nextInt(12)] = random.nextInt().toByte() }
            val isChanged = !original.contentEquals(parts[broken])
            // One per connection, like in the app: the numbers of two senders repeat.
            val connection = FragmentAssembler { now }
            val result = parts.mapNotNull(connection::accept)
            // The number of a frame with a single part does not matter to anybody.
            if (parts.size > 1) assertEquals(isChanged, result.isEmpty())
        }
    }
}
