package tpm2.sync

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import tpm2.vault.Vault
import tpm2.vault.VaultFolder
import tpm2.vault.writeAtomically
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.*

/** What one sync did. */
data class SyncResult(
    val downloaded: Int = 0,
    val uploaded: Int = 0,
    /** Blobs deleted here because they were deleted there (squashed by another computer), and the other way round. */
    val deletedHere: Int = 0,
    val deletedThere: Int = 0,
) {
    val changedHere: Boolean get() = downloaded > 0 || deletedHere > 0
    val nothing: Boolean get() = this == SyncResult()

    operator fun plus(other: SyncResult) = SyncResult(
        downloaded + other.downloaded, uploaded + other.uploaded, deletedHere + other.deletedHere, deletedThere + other.deletedThere,
    )

    override fun toString() = if (nothing) "up to date" else listOfNotNull(
        "$downloaded down".takeIf { downloaded > 0 },
        "$uploaded up".takeIf { uploaded > 0 },
        "${deletedHere + deletedThere} squashed".takeIf { deletedHere + deletedThere > 0 },
    ).joinToString(", ")
}

/**
 * Syncs a vault's folder with its copy in [remote]. Needs neither the Trezor nor the vault key: it
 * copies encrypted blobs. Every blob but the header is written once, so syncing is copying what the
 * other side lacks; the headers are merged.
 *
 * A blob missing on one side is either new on the other (copy it) or deleted on this one (delete it
 * there too: squashed records, removed files). Which, tells the list of blobs both sides had after
 * the last sync, kept in `.sync/<target>.json`. Downloads come before deletions, so a squash is
 * only followed once its snapshot is here.
 */
/** How far a sync's downloads are: files and bytes so far, of the total. */
data class SyncProgress(val files: Int, val totalFiles: Int, val bytes: Long, val totalBytes: Long)

class VaultSync(
    private val folder: VaultFolder,
    private val targetId: String,
    private val remote: RemoteStore,
    /** Told before and after each download (from the syncing thread). */
    private val progress: (SyncProgress) -> Unit = {},
    /** Checked before each copy: true stops the sync with [SyncCancelledException]. */
    private val cancelled: () -> Boolean = { false },
) {
    private val baseFile: Path = folder.path.resolve(SYNC_DIR).resolve("$targetId.json")

    private val tag = "sync ${folder.id.take(8)} ⇄ $targetId"

    fun run(): SyncResult {
        val started = System.currentTimeMillis()
        val remoteAll = remote.list()
        var base = loadBase()
        if (Vault.HEADER !in remoteAll && base.isNotEmpty()) {
            syncLog.warn { "$tag: the vault is gone there (emptied or replaced): copying everything again" }
            base = emptySet() // emptied or replaced there: start over
        }
        syncHeader(Vault.HEADER in remoteAll)

        val local = localNames()
        val there = remoteAll.keys.filter { it != Vault.HEADER && synced(it) }.toSet()
        var result = SyncResult()

        val toDownload = (there - local - base).sorted()
        val totalBytes = toDownload.sumOf { remoteAll[it] ?: 0L }
        var bytes = 0L
        progress(SyncProgress(0, toDownload.size, 0, totalBytes))
        for ((index, name) in toDownload.withIndex()) {
            if (cancelled()) throw SyncCancelledException()
            val target = folder.path.resolve(name)
            val tmp = tmpFor(target)
            try {
                remote.download(name, tmp)
                tmp.moveTo(target, overwrite = true)
            } finally {
                tmp.deleteIfExists()
            }
            result += SyncResult(downloaded = 1)
            bytes += remoteAll[name] ?: 0L
            progress(SyncProgress(index + 1, toDownload.size, bytes, totalBytes))
            syncLog.info { "$tag: downloaded $name" }
        }
        val toUpload = (local - there - base).sorted()
        for (name in toUpload) {
            if (cancelled()) throw SyncCancelledException()
            remote.upload(name, folder.path.resolve(name))
            result += SyncResult(uploaded = 1)
            syncLog.info { "$tag: uploaded $name" }
        }
        // Gone there since the last sync: delete here, and the other way round.
        for (name in (local intersect base) - there) {
            folder.path.resolve(name).deleteIfExists()
            result += SyncResult(deletedHere = 1)
            syncLog.info { "$tag: deleted here $name (deleted there since the last sync: squashed or removed)" }
        }
        val deleteThere = (there intersect base) - local
        for (name in deleteThere) {
            remote.delete(name)
            result += SyncResult(deletedThere = 1)
            syncLog.info { "$tag: deleted there $name (deleted here since the last sync: squashed or removed)" }
        }
        saveBase(localNames() intersect (there + toUpload - deleteThere))
        val took = System.currentTimeMillis() - started
        if (result.nothing) syncLog.debug { "$tag: up to date ($took ms)" } else syncLog.info { "$tag: $result ($took ms)" }
        return result
    }

    /** Merges the two headers and writes the result wherever it differs. */
    private fun syncHeader(remoteHas: Boolean) {
        val localFile = folder.path.resolve(Vault.HEADER)
        if (!localFile.exists()) { // a copy of the vault starts here
            if (!remoteHas) throw SyncException("The vault isn't there")
            syncLog.info { "$tag: copying the vault from there (new here)" }
            val tmp = tmpFor(localFile)
            try {
                remote.download(Vault.HEADER, tmp)
                tmp.moveTo(localFile, overwrite = true)
            } finally {
                tmp.deleteIfExists()
            }
            return
        }
        val local = localFile.readBytes()
        if (!remoteHas) {
            syncLog.info { "$tag: copying the vault there (new there)" }
            remote.upload(Vault.HEADER, localFile)
            return
        }
        val tmp = tmpFor(folder.path.resolve(".remote-header"))
        try {
            remote.download(Vault.HEADER, tmp)
            val theirs = tmp.readBytes()
            val merged = Vault.mergeHeaders(local, theirs)
                ?: throw SyncException("The synced folder holds a different vault (or one this version can't read)")
            if (!merged.contentEquals(local)) {
                writeAtomically(localFile, merged)
                syncLog.info { "$tag: header merged from there" }
            }
            if (!merged.contentEquals(theirs)) {
                syncLog.info { "$tag: header merged there" }
                tmp.writeBytes(merged)
                remote.upload(Vault.HEADER, tmp)
            }
        } finally {
            tmp.deleteIfExists()
        }
    }

    /** The blobs to sync that are here. */
    private fun localNames(): Set<String> = SYNCED_DIRS.flatMap { dir ->
        val path = folder.path.resolve(dir)
        if (!path.isDirectory()) emptyList()
        else path.listDirectoryEntries().filter { it.isRegularFile() }.map { "$dir/${it.name}" }.filter(::synced)
    }.toSet()

    private fun tmpFor(target: Path): Path {
        target.parent.createDirectories()
        return Files.createTempFile(target.parent, ".${target.name}", ".tmp")
    }

    private fun loadBase(): Set<String> =
        if (!baseFile.exists()) emptySet()
        else runCatching { json.decodeFromString(Base.serializer(), baseFile.readText()).names.toSet() }.getOrDefault(emptySet())

    private fun saveBase(names: Set<String>) = writeAtomically(baseFile, json.encodeToString(Base.serializer(), Base(names.sorted())).encodeToByteArray())

    @Serializable
    private data class Base(val names: List<String>)

    companion object {
        const val SYNC_DIR = ".sync"
        private val SYNCED_DIRS = listOf(Vault.CHANGES, Vault.SNAPSHOTS, "files")
        private val json = Json { ignoreUnknownKeys = true }

        /** Whether [name] is a blob to sync: a record, a snapshot or an encrypted file, not a temporary file. */
        internal fun synced(name: String): Boolean {
            val parts = name.split('/')
            if (parts.size != 2 || parts[1].startsWith(".")) return false
            return when (parts[0]) {
                Vault.CHANGES -> parts[1].endsWith(Vault.CHANGE_SUFFIX)
                Vault.SNAPSHOTS -> parts[1].endsWith(Vault.SNAPSHOT_SUFFIX)
                "files" -> parts[1].endsWith(".tpm2f")
                else -> false
            }
        }
    }
}
