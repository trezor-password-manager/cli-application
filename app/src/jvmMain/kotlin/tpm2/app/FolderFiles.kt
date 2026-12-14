package tpm2.app

import tpm2.sync.SignInRequiredException
import tpm2.vault.AppFolder
import tpm2.vault.DeviceCipher
import tpm2.vault.SyncTarget
import tpm2.vault.Vault
import tpm2.vault.VaultFolder
import tpm2.vault.VaultLocation
import tpm2.vault.deleteFile
import tpm2.vault.deleteRemovedFiles
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/** The open vault's encrypted files in its folder, on the desktop. */
class FolderFiles(private val vault: Vault, private val folder: VaultFolder) : ItemFiles {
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
