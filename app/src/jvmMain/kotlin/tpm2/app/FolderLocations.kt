package tpm2.app

import tpm2.vault.AppFolder
import kotlin.io.path.Path

/** The vaults in data folders on the desktop. */
class FolderLocations : VaultLocations {
    override fun vaults(folder: String): List<VaultEntry> =
        runCatching { AppFolder(Path(folder)).vaults() }.getOrDefault(emptyList()).map { v ->
            val info = runCatching { v.info() }.getOrNull()
            VaultEntry(v.id, info?.label.orEmpty(), info?.devices.orEmpty())
        }
}
