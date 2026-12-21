package tpm2.app

import tpm2.vault.AppFolder
import tpm2.vault.VaultFolder
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import kotlin.io.path.Path
import kotlin.io.path.isRegularFile
import kotlin.streams.asSequence

/** The vaults in data folders on the desktop. */
class FolderLocations : VaultLocations {
    override fun vaults(folder: String): List<VaultEntry> =
        runCatching { AppFolder(Path(folder)).vaults() }.getOrDefault(emptyList()).map { v ->
            val info = runCatching { v.info() }.getOrNull()
            val (created, changed) = runCatching { dates(v) }.getOrDefault(null to null)
            VaultEntry(v.id, info?.label.orEmpty(), info?.devices.orEmpty(), created = created, changed = changed)
        }

    /**
     * When the vault was made (its folder's birth, where the file system keeps it; else its oldest
     * file) and last changed (its newest file).
     */
    private fun dates(v: VaultFolder): Pair<Long?, Long?> {
        val times = Files.walk(v.path, 2).use { paths ->
            paths.asSequence().filter { it.isRegularFile() }.map { Files.getLastModifiedTime(it).toMillis() }.toList()
        }
        val born = Files.readAttributes(v.path, BasicFileAttributes::class.java).creationTime().toMillis()
        val oldest = times.minOrNull()
        return listOfNotNull(born, oldest).minOrNull() to times.maxOrNull()
    }
}
