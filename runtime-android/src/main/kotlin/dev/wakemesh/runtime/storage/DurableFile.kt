package dev.wakemesh.runtime.storage

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.zip.CRC32

sealed interface FileContent<out T> {
    data object Missing : FileContent<Nothing>

    /** [damage] is set when the last write was lost and the previous one is used. */
    data class Valid<T>(val value: T, val damage: Exception? = null) : FileContent<T>

    data class Corrupt(val cause: Exception) : FileContent<Nothing>
}

/**
 * Small file that is replaced as a whole. A write is flushed before it becomes visible, a checksum
 * reveals damage, and the previous valid version stays as a fallback. One writer at a time.
 */
internal class DurableFile<T>(
    private val directory: File,
    name: String,
    private val encode: (T) -> ByteArray,
    private val decode: (ByteArray) -> T,
) {
    private val main = File(directory, name)
    private val backup = File(directory, "$name.bak")
    private val temporary = File(directory, "$name.tmp")

    fun read(): FileContent<T> {
        val current = read(main)
        if (current is FileContent.Valid) return current
        val previous = read(backup)
        val damage = (current as? FileContent.Corrupt)?.cause ?: CorruptDataException("The last version is missing")
        return when (previous) {
            is FileContent.Valid -> FileContent.Valid(previous.value, damage)
            is FileContent.Corrupt -> previous
            FileContent.Missing -> current
        }
    }

    /** @throws StorageException when the new version is not stored; an old valid one is kept. */
    fun write(value: T) = storing {
        Files.createDirectories(directory.toPath())
        FileOutputStream(temporary).use {
            it.write(frame(encode(value)))
            it.fd.sync()
        }
        // A damaged file must not displace a valid fallback.
        if (read(main) is FileContent.Valid) Files.move(main.toPath(), backup.toPath(), REPLACE_EXISTING, ATOMIC_MOVE)
        Files.move(temporary.toPath(), main.toPath(), REPLACE_EXISTING, ATOMIC_MOVE)
    }

    /** The fallback goes first, so a crash in between cannot bring back an older version. */
    fun delete() = storing {
        listOf(temporary, backup, main).forEach { Files.deleteIfExists(it.toPath()) }
    }

    private fun read(file: File): FileContent<T> = try {
        if (file.exists()) FileContent.Valid(decode(unframe(file.readBytes()))) else FileContent.Missing
    } catch (e: IOException) {
        FileContent.Corrupt(e)
    } catch (e: StorageException) {
        FileContent.Corrupt(e)
    }

    private inline fun storing(block: () -> Unit) = try {
        block()
    } catch (e: IOException) {
        throw StorageException("File operation failed", e)
    }

    private fun frame(payload: ByteArray): ByteArray =
        ByteBuffer.allocate(HEADER_BYTES + payload.size).putInt(MAGIC).putLong(checksum(payload)).put(payload).array()

    private fun unframe(bytes: ByteArray): ByteArray {
        if (bytes.size < HEADER_BYTES) throw CorruptDataException("Truncated file")
        val buffer = ByteBuffer.wrap(bytes)
        if (buffer.getInt() != MAGIC) throw CorruptDataException("Unknown file format")
        val expected = buffer.getLong()
        val payload = bytes.copyOfRange(HEADER_BYTES, bytes.size)
        if (checksum(payload) != expected) throw CorruptDataException("Checksum mismatch")
        return payload
    }

    private fun checksum(payload: ByteArray): Long = CRC32().apply { update(payload) }.value

    private companion object {
        const val MAGIC = 0x574D4631
        const val HEADER_BYTES = 12
    }
}
