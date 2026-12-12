package tpm2.vault

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.fileSize
import kotlin.io.path.inputStream
import kotlin.io.path.name
import kotlin.io.path.outputStream

/**
 * Encrypts [source] into the vault folder's `files/` directory and records it in the vault. Needs no
 * confirmation on the device. [entryId]: the entry it's attached to. [progress] gets the number of
 * bytes done so far.
 */
fun Vault.importFile(folder: VaultFolder, source: Path, publicNote: String = "", entryId: String? = null, progress: (Long) -> Unit = {}): FileEntry {
    folder.filesDir.createDirectories()
    var written: Path? = null
    try {
        return addFile(source.name, source.fileSize(), publicNote, entryId) { id, key ->
            val target = folder.encryptedFile(id)
            val tmp = Files.createTempFile(folder.filesDir, ".$id", ".tmp")
            try {
                source.inputStream().buffered().use { input ->
                    tmp.outputStream().buffered().use { output -> FileCipher.encrypt(input, output, key, id, progress) }
                }
                moveAtomically(tmp, target)
                written = target
            } finally {
                tmp.deleteIfExists()
            }
        }
    } catch (e: Exception) {
        written?.deleteIfExists() // encrypted, but the vault doesn't know about it
        throw e
    }
}

/**
 * Decrypts a file to [target], which it replaces if it exists. The device asks the user to confirm.
 * Nothing is left at [target] if decryption fails. [progress] gets the number of bytes done so far.
 */
fun Vault.exportFile(folder: VaultFolder, id: String, target: Path, progress: (Long) -> Unit = {}) {
    val source = folder.encryptedFile(id)
    if (!Files.exists(source)) throw VaultException("The encrypted content of “${file(id).name}” is missing: $source")
    val dir = target.toAbsolutePath().parent
    dir.createDirectories()
    val tmp = Files.createTempFile(dir, ".${target.name}", ".tmp")
    try {
        openFile(id) { key ->
            source.inputStream().buffered().use { input ->
                tmp.outputStream().buffered().use { output -> FileCipher.decrypt(input, output, key, id, progress) }
            }
        }
        moveAtomically(tmp, target)
    } finally {
        tmp.deleteIfExists()
    }
}

/** Forgets a file and deletes its encrypted content. */
fun Vault.deleteFile(folder: VaultFolder, id: String) {
    removeFile(id)
    folder.encryptedFile(id).deleteIfExists()
}

/** Deletes the encrypted content of files removed (here or on another copy of the vault). */
fun Vault.deleteRemovedFiles(folder: VaultFolder) {
    for (id in removedFiles) folder.encryptedFile(id).deleteIfExists()
}

private fun moveAtomically(from: Path, to: Path) {
    try {
        Files.move(from, to, ATOMIC_MOVE, REPLACE_EXISTING)
    } catch (e: java.nio.file.AtomicMoveNotSupportedException) {
        Files.move(from, to, REPLACE_EXISTING)
    }
}
