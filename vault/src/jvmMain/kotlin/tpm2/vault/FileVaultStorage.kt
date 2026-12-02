package tpm2.vault

import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes

/** A vault's blobs as files in the folder [dir]; temporary files start with a dot and are never listed. */
class FileVaultStorage(val dir: Path) : VaultStorage {
    override fun read(name: String): ByteArray? = file(name).let { if (it.exists()) it.readBytes() else null }

    override fun write(name: String, data: ByteArray) = writeAtomically(file(name), data)

    override fun delete(name: String) {
        file(name).deleteIfExists()
    }

    override fun list(dir: String): List<String> {
        val path = file(dir)
        return if (!path.isDirectory()) emptyList()
        else path.listDirectoryEntries().filter { it.isRegularFile() && !it.name.startsWith(".") }.map { it.name }.sorted()
    }

    private fun file(name: String): Path {
        require(name.isNotEmpty() && name.split('/').none { it.isEmpty() || it == "." || it == ".." }) { "Invalid blob name: $name" }
        return dir.resolve(name)
    }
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
