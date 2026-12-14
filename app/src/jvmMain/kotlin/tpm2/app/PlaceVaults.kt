package tpm2.app

import tpm2.sync.RemoteVault
import tpm2.sync.SyncCancelledException
import tpm2.sync.SyncProvider
import tpm2.sync.SyncTargets
import tpm2.sync.cloneVault
import tpm2.sync.remoteVaults
import tpm2.vault.AppFolder
import tpm2.vault.SyncTarget
import java.nio.file.Files
import java.nio.file.Path

/**
 * Getting vaults from sync places, on the desktop: what a place holds, checking a vault out into a
 * folder here (showing how far it is; it can be stopped), removing one there, where one is here
 * already. Long steps run through [tasks]; a failure is told through [notices].
 */
class PlaceVaults(
    private val workspace: Workspace,
    private val tasks: Tasks,
    private val progress: Progress,
    private val notices: Notices,
    /** A place's provider (the tests give their own). */
    private val provider: (SyncTarget) -> SyncProvider = { SyncTargets.provider(it) },
) {
    /** What a place holds: its vaults, read once. */
    class Listing(val place: SyncTarget, val provider: SyncProvider, val vaults: List<RemoteVault>) {
        /** The vaults as the browse window lists them. */
        val entries: List<VaultEntry> get() = vaults.map { VaultEntry(it.id, it.label, it.info?.devices.orEmpty(), it.size) }

        fun name(id: String) = vaults.find { it.id == id }?.label?.ifEmpty { null } ?: id.take(8)
    }

    /** Where vault [id] is on this computer: in [current] or a folder used recently; `null` if nowhere. */
    fun localCopy(id: String, current: Path): Path? =
        (listOf(current) + workspace.recentFolders).distinct().firstOrNull { dir ->
            runCatching { AppFolder(dir).vaults().any { it.id == id } }.getOrDefault(false)
        }

    /** The vaults [place] holds; `null` if it couldn't be read (said why). */
    suspend fun list(place: SyncTarget): Listing? = try {
        val p = provider(place)
        val vaults = tasks.run("Looking for vaults in ${place.title}…") { remoteVaults(p, place.id) }
        appLog.info { "browsing ${place.id}: ${vaults.size} vaults" }
        Listing(place, p, vaults)
    } catch (e: Exception) {
        notices.problem(e)
        null
    }

    /** The vaults in [listing] this computer doesn't have (in [current] or a recent folder). */
    fun notHere(listing: Listing, current: Path): List<RemoteVault> = listing.vaults.filter { localCopy(it.id, current) == null }

    /**
     * Copies vault [id] from the place into [destination] (a folder), showing how far it is; it can
     * be stopped (what was copied so far goes again). Synced from then on. Whether it was copied.
     */
    suspend fun checkOut(listing: Listing, id: String, destination: Path): Boolean {
        val name = listing.name(id)
        val target = AppFolder(destination)
        val vaultDir = target.vault(id).path
        val existed = Files.exists(vaultDir)
        return try {
            tasks.run("Checking out “$name” from ${listing.place.title}…") {
                progress.status("Starting…", cancellable = true)
                cloneVault(
                    target, listing.place.id, listing.provider, id,
                    progress = { p ->
                        progress.status("${p.files} of ${p.totalFiles} files, ${formatSize(p.bytes)} of ${formatSize(p.totalBytes)}", cancellable = true)
                    },
                    cancelled = { progress.isCancelled },
                )
            }
            appLog.info { "vault ${id.take(8)} checked out from ${listing.place.id} into $destination" }
            workspace.setSync(id, true) // got from a place: kept in sync with it
            true
        } catch (e: SyncCancelledException) {
            // Half a vault would look like one: away with it (unless it was there before).
            if (!existed) runCatching { vaultDir.toFile().deleteRecursively() }
            appLog.info { "checking out vault ${id.take(8)} from ${listing.place.id} cancelled" }
            notices.info("Check-out cancelled")
            false
        } catch (e: Exception) {
            if (!existed) runCatching { vaultDir.toFile().deleteRecursively() }
            notices.problem(e)
            false
        }
    }

    /** Deletes vault [id] from the place (asking first is the front end's). Whether it did. */
    suspend fun remove(listing: Listing, id: String): Boolean = try {
        tasks.run("Removing “${listing.name(id)}” from ${listing.place.title}…") { listing.provider.remove(id) }
        appLog.info { "vault ${id.take(8)} removed from ${listing.place.id}" }
        true
    } catch (e: Exception) {
        notices.problem(e)
        false
    }
}
