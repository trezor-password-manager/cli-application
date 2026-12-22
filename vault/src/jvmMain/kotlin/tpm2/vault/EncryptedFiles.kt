package tpm2.vault

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import kotlin.io.path.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.isRegularFile
import kotlin.io.path.deleteIfExists
import kotlin.io.path.fileSize
import kotlin.io.path.inputStream
import kotlin.io.path.name
import kotlin.io.path.outputStream

/**
 * Encrypts [source] into the vault folder's `files/` directory and records it in the vault, with
 * where it came from and its SHA-256. Needs no confirmation on the device. [entryId]: the entry it's
 * attached to. [progress] gets the number of bytes done so far.
 */
fun Vault.importFile(folder: VaultFolder, source: Path, publicNote: String = "", entryId: String? = null, progress: (Long) -> Unit = {}): FileEntry {
    val sha = sha256Of(source)
    return writeEncrypted(folder, source, progress) { encrypt ->
        addFile(source.name, source.fileSize(), publicNote, entryId, placeOf(source), sha, encrypt)
    }
}

/**
 * Imports [source] (by default where the file was imported from) again as the file's content: see
 * [Vault.replaceFile]; the old content is deleted. Needs no confirmation on the device.
 */
fun Vault.reimportFile(folder: VaultFolder, id: String, source: Path? = null, progress: (Long) -> Unit = {}): FileEntry {
    val from = source ?: file(id).path?.let { Path(it) } ?: throw IllegalArgumentException("Where “${file(id).name}” came from isn't known.")
    val sha = sha256Of(from)
    val replaced = writeEncrypted(folder, from, progress) { encrypt ->
        replaceFile(id, from.fileSize(), placeOf(from), sha, encrypt)
    }
    folder.encryptedFile(id).deleteIfExists()
    return replaced
}

/** How the file at its original location compares with the vault's, by SHA-256. Needs no confirmation. */
fun fileStatus(file: FileEntry): FileStatus {
    val path = file.path?.let { Path(it) } ?: return FileStatus.UNKNOWN
    if (!path.isRegularFile()) return FileStatus.MISSING
    val sha = file.sha256 ?: return FileStatus.UNKNOWN
    val here = runCatching { sha256Of(path) }.getOrNull() ?: return FileStatus.UNKNOWN
    return if (here == sha) FileStatus.SAME else FileStatus.CHANGED
}

/** Decrypts a file back to where it was imported from (see [exportFile]); returns that place. */
fun Vault.restoreFile(folder: VaultFolder, id: String, progress: (Long) -> Unit = {}): Path {
    val target = file(id).path?.let { Path(it) } ?: throw IllegalArgumentException("Where “${file(id).name}” came from isn't known.")
    exportFile(folder, id, target, progress)
    return target
}

/** The SHA-256 of a file's content, hex; read in chunks (files of any size). */
fun sha256Of(path: Path): String {
    val digest = MessageDigest.getInstance("SHA-256")
    path.inputStream().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            digest.update(buffer, 0, n)
        }
    }
    return digest.digest().toHexString()
}

private fun placeOf(source: Path) = source.toAbsolutePath().normalize().toString()

/** Encrypts [source] under the ID [add] chooses; nothing stays behind if that fails. */
private fun <T> writeEncrypted(folder: VaultFolder, source: Path, progress: (Long) -> Unit, add: ((String, ByteArray) -> Unit) -> T): T {
    folder.filesDir.createDirectories()
    var written: Path? = null
    try {
        return add { id, key ->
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

/**
 * Decrypts a file into memory only (nothing is written anywhere): its content. The device asks the
 * user to confirm. A file over [max] bytes is refused before that.
 */
fun Vault.readFile(folder: VaultFolder, id: String, max: Long, progress: (Long) -> Unit = {}): ByteArray {
    val file = file(id)
    if (file.size > max) throw VaultException("“${file.name}” is too large to show (over ${max / 1024} KiB).")
    val source = folder.encryptedFile(id)
    if (!Files.exists(source)) throw VaultException("The encrypted content of “${file.name}” is missing: $source")
    val output = java.io.ByteArrayOutputStream(file.size.toInt().coerceAtLeast(32))
    openFile(id) { key ->
        source.inputStream().buffered().use { input -> FileCipher.decrypt(input, output, key, id, progress) }
    }
    return output.toByteArray()
}

/**
 * Saves [content] (from memory: nothing decrypted is written) as the file's new content: see
 * [Vault.replaceFile]; the old content is deleted. Where it came from stays; its SHA-256 is the new
 * content's (the file there differs from it now). Needs no confirmation on the device.
 */
fun Vault.writeFile(folder: VaultFolder, id: String, content: ByteArray, progress: (Long) -> Unit = {}): FileEntry {
    val old = file(id)
    folder.filesDir.createDirectories()
    var written: Path? = null
    try {
        val sha = MessageDigest.getInstance("SHA-256").digest(content).toHexString()
        val replaced = replaceFile(id, content.size.toLong(), old.path, sha) { newId, key ->
            val target = folder.encryptedFile(newId)
            val tmp = Files.createTempFile(folder.filesDir, ".$newId", ".tmp")
            try {
                tmp.outputStream().buffered().use { output -> FileCipher.encrypt(content.inputStream(), output, key, newId, progress) }
                moveAtomically(tmp, target)
                written = target
            } finally {
                tmp.deleteIfExists()
            }
        }
        folder.encryptedFile(id).deleteIfExists()
        return replaced
    } catch (e: Exception) {
        written?.deleteIfExists()
        throw e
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

/**
 * Saves a copy of the whole vault (in [from]) as a new vault named [label] in [app] (see
 * [Vault.copyTo]): the records, and the files' encrypted content copied as it is. No confirmation
 * on the Trezor. The copy, open (close it when done); nothing is left of it if copying fails.
 */
fun Vault.saveAs(app: AppFolder, from: VaultFolder, label: String, progress: (done: Int, total: Int) -> Unit = { _, _ -> }): Vault {
    val copy = copyTo(label) { id -> app.vault(id).storage() }
    val to = app.vault(copy.id)
    try {
        val ids = files.map { it.id }.filter { Files.exists(from.encryptedFile(it)) }
        ids.forEachIndexed { i, id ->
            to.filesDir.createDirectories()
            Files.copy(from.encryptedFile(id), to.encryptedFile(id), REPLACE_EXISTING)
            progress(i + 1, ids.size)
        }
        return copy
    } catch (e: Exception) {
        copy.close()
        to.path.toFile().deleteRecursively()
        throw e
    }
}

/**
 * What merging the vault in [from] (a copy of this one, as Save as makes) into this one would do
 * (see [Vault.planMerge]); no confirmation on the Trezor. `null` if it isn't a copy of this vault.
 */
fun Vault.planMerge(from: VaultFolder): MergePlan? {
    val storage = from.storage()
    openCopy(storage)?.use { return planMerge(it) }
    // Another vault of the same seed: opened with its own key (the Trezor confirms), only read.
    if (!sameSeed(storage)) return null
    return openOther(storage).use { planMerge(it) }
}

/**
 * Merges the [groups] of [plan] from the vault in [from] into this one, in [to] (see
 * [Vault.applyMerge]): the new files' encrypted content is copied first. How many items were merged.
 */
fun Vault.merge(plan: MergePlan, groups: Set<MergeGroup>, from: VaultFolder, to: VaultFolder): Int {
    for (id in plan.filesToCopy(groups)) {
        val source = from.encryptedFile(id)
        if (!Files.exists(source)) continue // not there either (not synced yet): the record says what it was
        to.filesDir.createDirectories()
        if (!Files.exists(to.encryptedFile(id))) Files.copy(source, to.encryptedFile(id))
    }
    return applyMerge(plan, groups)
}
