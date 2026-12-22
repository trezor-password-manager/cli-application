package tpm2.app

import tpm2.sync.SignInRequiredException
import tpm2.vault.AppFolder
import tpm2.vault.DeviceCipher
import tpm2.vault.SyncTarget
import tpm2.vault.Vault
import tpm2.vault.VaultFolder
import tpm2.vault.VaultLocation
import tpm2.vault.FileEntry
import tpm2.vault.deleteFile
import tpm2.vault.exportFile
import tpm2.vault.saveAs
import tpm2.vault.merge
import tpm2.vault.planMerge
import tpm2.vault.MergeGroup
import tpm2.vault.MergePlan
import tpm2.vault.VaultException
import tpm2.vault.fileStatus
import tpm2.vault.importFile
import tpm2.vault.reimportFile
import tpm2.vault.readFile
import tpm2.vault.writeFile
import tpm2.vault.restoreFile
import kotlin.io.path.Path
import kotlin.io.path.fileSize
import tpm2.vault.deleteRemovedFiles
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/** The open vault's encrypted files in its folder, on the desktop. */
class FolderFiles(private val vault: Vault, private val folder: VaultFolder) : ItemFiles {
    override fun add(source: String, entryId: String?, progress: (Long) -> Unit) = vault.importFile(folder, Path(source), entryId = entryId, progress = progress)
    override fun export(id: String, target: String, progress: (Long) -> Unit) = vault.exportFile(folder, id, Path(target), progress)
    override fun read(id: String, max: Long, progress: (Long) -> Unit) = vault.readFile(folder, id, max, progress)
    override fun write(id: String, content: ByteArray, progress: (Long) -> Unit) = vault.writeFile(folder, id, content, progress)
    override fun reimport(id: String, source: String?, progress: (Long) -> Unit) = vault.reimportFile(folder, id, source?.let(::Path), progress)
    override fun restore(id: String, progress: (Long) -> Unit) = vault.restoreFile(folder, id, progress).toString()
    override fun status(file: FileEntry) = fileStatus(file)
    override fun sizeOf(path: String) = runCatching { Path(path).fileSize() }.getOrDefault(0)

    override fun shown(path: String, max: Int): String {
        val home = System.getProperty("user.home")
        val text = Path(path).toAbsolutePath().toString().let { if (it == home || it.startsWith("$home/")) "~" + it.removePrefix(home) else it }
        return if (text.length <= max) text else "…" + text.takeLast(max - 1)
    }

    override fun delete(id: String) = vault.deleteFile(folder, id)
    override fun deleteRemoved() = vault.deleteRemovedFiles(folder)
}

/**
 * The vault in [folder] (of the data folder [data]), on the desktop; synced with [targets] (this
 * computer's places, if its sync is on) while it's open.
 */
class FolderVault(
    val folder: VaultFolder,
    private val data: AppFolder,
    private val targets: () -> List<SyncTarget>,
) : VaultSource {
    override fun info() = folder.info()
    override fun open(device: DeviceCipher) = data.open(VaultLocation.Found(folder), device)
    override fun files(vault: Vault): ItemFiles = FolderFiles(vault, folder)
    override fun sync(): VaultSyncer? = if (targets().isEmpty()) null else FolderSync(folder, targets)
    override val dataFolder: String? get() = data.path.toAbsolutePath().normalize().toString()
    override fun saveAs(vault: Vault, label: String, folder: String?): String {
        val target = folder?.let { AppFolder(java.nio.file.Path.of(expandHome(it)).toAbsolutePath().normalize()) } ?: data
        java.nio.file.Files.createDirectories(target.path)
        return vault.saveAs(target, this.folder, label).use { it.id }
    }

    override fun copies(vault: Vault, folders: List<String>): List<VaultCopy> {
        val here = folder.path.toAbsolutePath().normalize()
        return folders.map { dataFolderOf(java.nio.file.Path.of(expandHome(it)).toAbsolutePath().normalize()) }.distinct().flatMap { dir ->
            val app = AppFolder(dir)
            FolderLocations().vaults(dir.toString())
                .filter { v -> app.vault(v.id).path.toAbsolutePath().normalize() != here }
                .mapNotNull { v ->
                    val storage = app.vault(v.id).storage()
                    when {
                        runCatching { vault.isCopy(storage) }.getOrDefault(false) -> VaultCopy(dir.toString(), v.id, v.label, v.changed)
                        vault.sameSeed(storage) -> VaultCopy(dir.toString(), v.id, v.label, v.changed, copy = false)
                        else -> null
                    }
                }
        }
    }

    override fun planMerge(vault: Vault, copy: VaultCopy): MergePlan =
        vault.planMerge(copyFolder(copy)) ?: throw VaultException("“${copy.label.ifEmpty { copy.id.take(8) }}” isn't a copy of this vault, nor of its seed: it can't be merged")

    override fun merge(vault: Vault, copy: VaultCopy, plan: MergePlan, groups: Set<MergeGroup>): Int =
        vault.merge(plan, groups, copyFolder(copy), folder)

    /** The data folder [dir] is, or is in: a vault's folder, or its `vaults/`, chosen instead. */
    private fun dataFolderOf(dir: java.nio.file.Path): java.nio.file.Path = when {
        java.nio.file.Files.exists(dir.resolve(VaultFolder.VAULT_FILE)) && dir.parent?.fileName?.toString() == AppFolder.VAULTS_DIR -> dir.parent.parent
        dir.fileName?.toString() == AppFolder.VAULTS_DIR -> dir.parent
        else -> dir
    }

    private fun copyFolder(copy: VaultCopy) = AppFolder(java.nio.file.Path.of(copy.folder)).vault(copy.id)

    companion object {
        /** Makes vaults in [data], synced with what [targets] gives for each. */
        fun maker(data: AppFolder, targets: (VaultFolder) -> List<SyncTarget>) = VaultMaker { device, label ->
            val vault = data.createVault(device, label)
            val folder = data.vault(vault.id)
            vault to FolderVault(folder, data) { targets(folder) }
        }
    }
}

/** A vault folder's sync in the background ([SyncService]). */
class FolderSync(private val folder: VaultFolder, private val targets: () -> List<SyncTarget>) : VaultSyncer {
    private var service: SyncService? = null

    override fun start(onStart: () -> Unit, onDone: (SyncOutcome) -> Unit) {
        service = SyncService(folder, targets, onStart = onStart) { results ->
            onDone(SyncOutcome(
                LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm")),
                results.filter { it.error != null }.map { r ->
                    SyncFailure(r.target.id, r.target.title, r.error?.message ?: r.error?.javaClass?.simpleName ?: "failed", r.error is SignInRequiredException)
                },
            ))
        }.start()
    }

    override fun request() {
        service?.request()
    }

    override fun ifIdle(block: () -> Unit): Boolean {
        val lock = service?.lock ?: return false
        if (!lock.tryLock()) return false
        try {
            block()
        } finally {
            lock.unlock()
        }
        return true
    }

    override fun close() {
        service?.close()
    }
}

/** A path as typed: `~` or `~/…` is the home folder. */
fun expandHome(path: String): String {
    val p = path.trim()
    return if (p == "~" || p.startsWith("~/") || p.startsWith("~\\")) System.getProperty("user.home") + p.drop(1) else p
}
