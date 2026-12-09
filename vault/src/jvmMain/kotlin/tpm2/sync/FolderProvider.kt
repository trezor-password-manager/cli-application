package tpm2.sync

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import kotlin.io.path.*

/**
 * Vaults in a plain folder, `<root>/<vault id>/…`: for a folder that another app syncs (Dropbox,
 * Proton Drive, Syncthing, a network drive, a USB stick).
 */
class FolderProvider(val root: Path) : SyncProvider {
    override fun vaults(): List<String> =
        if (!root.isDirectory()) emptyList()
        else root.listDirectoryEntries().filter { it.isDirectory() && it.name.matches(VAULT_ID) }.map { it.name }.sorted()

    override fun store(vaultId: String): RemoteStore {
        require(vaultId.matches(VAULT_ID)) { "Invalid vault ID" }
        return FolderStore(root.resolve(vaultId))
    }

    @OptIn(ExperimentalPathApi::class)
    override fun remove(vaultId: String) {
        require(vaultId.matches(VAULT_ID)) { "Invalid vault ID" }
        root.resolve(vaultId).deleteRecursively()
    }
}

private class FolderStore(val dir: Path) : RemoteStore {
    override fun list(): Map<String, Long> {
        if (!dir.isDirectory()) return emptyMap()
        return Files.walk(dir).use { paths ->
            paths.filter { it.isRegularFile() }
                .map { dir.relativize(it).invariantSeparatorsPathString }
                .filter { name -> name.split('/').none { it.startsWith(".") } }
                .toList()
        }.associateWith { dir.resolve(it).fileSize() }
    }

    override fun download(name: String, target: Path) = copy(file(name), target)

    override fun upload(name: String, source: Path) = copy(source, file(name))

    override fun delete(name: String) {
        file(name).deleteIfExists()
    }

    private fun file(name: String): Path {
        require(name.split('/').none { it.isEmpty() || it == "." || it == ".." }) { "Invalid name: $name" }
        return dir.resolve(name)
    }
}

/** Copies through a temporary file next to [to], so [to] never holds half a file. */
internal fun copy(from: Path, to: Path) {
    to.toAbsolutePath().parent.createDirectories()
    val tmp = Files.createTempFile(to.toAbsolutePath().parent, ".${to.name}", ".tmp")
    try {
        Files.copy(from, tmp, REPLACE_EXISTING)
        try {
            Files.move(tmp, to, ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (e: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(tmp, to, REPLACE_EXISTING)
        }
    } finally {
        tmp.deleteIfExists()
    }
}

internal val VAULT_ID = Regex("[0-9a-f]{32}")
