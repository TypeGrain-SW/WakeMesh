package dev.wakemesh.runtime.storage

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.time.LocalDate

/** Stored bytes do not describe a valid value. */
class CorruptDataException(message: String, cause: Throwable? = null) : StorageException(message, cause)

/** Minimal field writer. The reader must ask for the same fields in the same order. */
internal class FieldWriter {
    private val buffer = ByteArrayOutputStream()
    private val out = DataOutputStream(buffer)

    fun int(value: Int) = out.writeInt(value)

    fun long(value: Long) = out.writeLong(value)

    fun bool(value: Boolean) = out.writeBoolean(value)

    fun date(value: LocalDate) = long(value.toEpochDay())

    /** Names survive reordering of the constants. */
    fun enum(value: Enum<*>) = text(value.name)

    fun text(value: String) = bytes(value.toByteArray(Charsets.UTF_8))

    fun bytes(value: ByteArray) {
        out.writeInt(value.size)
        out.write(value)
    }

    fun <T> list(values: Collection<T>, write: (T) -> Unit) {
        out.writeInt(values.size)
        values.forEach(write)
    }

    fun <T : Any> optional(value: T?, write: (T) -> Unit) {
        out.writeBoolean(value != null)
        if (value != null) write(value)
    }

    fun toByteArray(): ByteArray = buffer.toByteArray()
}

internal class FieldReader(bytes: ByteArray) {
    private val input = DataInputStream(ByteArrayInputStream(bytes))

    fun int(): Int = input.readInt()

    fun long(): Long = input.readLong()

    fun bool(): Boolean = input.readBoolean()

    fun date(): LocalDate = LocalDate.ofEpochDay(long())

    inline fun <reified E : Enum<E>> enum(): E = enumValueOf(text())

    fun text(): String = bytes().toString(Charsets.UTF_8)

    fun bytes(): ByteArray = ByteArray(size()).also(input::readFully)

    fun <T> list(read: () -> T): List<T> = List(size()) { read() }

    fun <T : Any> optional(read: () -> T): T? = if (bool()) read() else null

    /** Every element takes at least one byte, so a damaged length cannot cause a huge allocation. */
    private fun size(): Int = int().also { if (it < 0 || it > input.available()) throw CorruptDataException("Bad length $it") }

    fun expectEnd() {
        if (input.available() != 0) throw CorruptDataException("Unexpected data after the last field")
    }
}

/** A payload is one version byte and the fields of that version. */
internal fun encodePayload(version: Int, write: FieldWriter.() -> Unit): ByteArray =
    byteArrayOf(version.toByte()) + FieldWriter().apply(write).toByteArray()

/** Any damage becomes [CorruptDataException]; domain constructors also validate the values here. */
internal fun <T> decodePayload(bytes: ByteArray, read: FieldReader.(version: Int) -> T): T {
    if (bytes.isEmpty()) throw CorruptDataException("Empty payload")
    val reader = FieldReader(bytes.copyOfRange(1, bytes.size))
    return try {
        reader.read(bytes[0].toInt()).also { reader.expectEnd() }
    } catch (e: CorruptDataException) {
        throw e
    } catch (e: Exception) {
        throw CorruptDataException("Unreadable payload", e)
    }
}

internal fun unsupportedVersion(version: Int): Nothing = throw CorruptDataException("Unsupported payload version $version")
