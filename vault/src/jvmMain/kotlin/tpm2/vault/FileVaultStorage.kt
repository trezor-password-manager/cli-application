package tpm2.vault

import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes

class FileVaultStorage(val path: Path) : VaultStorage {
    override fun read(): ByteArray? = if (path.exists()) path.readBytes() else null

    override fun write(data: ByteArray) = writeAtomically(path, data)
}

/** Writes a temporary file next to [path], then renames it over [path]. */
internal fun writeAtomically(path: Path, data: ByteArray) {
    val dir = path.toAbsolutePath().parent
    dir.createDirectories()
    val tmp = Files.createTempFile(dir, ".${path.fileName}", ".tmp")
    try {
        tmp.writeBytes(data)
        try {
            Files.move(tmp, path, ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (e: AtomicMoveNotSupportedException) {
            Files.move(tmp, path, REPLACE_EXISTING)
        }
    } finally {
        Files.deleteIfExists(tmp)
    }
}
