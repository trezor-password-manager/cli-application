package tpm2.sync

import tpm2.vault.AppDirs
import tpm2.vault.SyncTarget
import tpm2.vault.VaultFolder
import java.nio.file.Path
import kotlin.io.path.Path

/** Makes the [SyncProvider] for a configured [SyncTarget]. */
object SyncTargets {
    /** Where a target's sign-in tokens are kept: `tokens/<target>.json` in the config folder. */
    fun tokenFile(target: SyncTarget, configDir: Path = AppDirs.config()): Path = configDir.resolve("tokens").resolve("${target.id}.json")

    fun googleAuth(target: SyncTarget, configDir: Path = AppDirs.config()): GoogleAuth {
        val clientId = target.clientId ?: env("TPM2_GOOGLE_CLIENT_ID")
            ?: throw SyncException("No Google OAuth client: give --client-id (see the README), or set TPM2_GOOGLE_CLIENT_ID")
        return GoogleAuth(clientId, target.clientSecret ?: env("TPM2_GOOGLE_CLIENT_SECRET"), tokenFile(target, configDir))
    }

    fun provider(target: SyncTarget, configDir: Path = AppDirs.config()): SyncProvider = when (target.type) {
        SyncTarget.FOLDER -> FolderProvider(Path(target.path ?: throw SyncException("The folder target ${target.id} has no folder")))
        SyncTarget.GOOGLE_DRIVE -> GoogleDriveProvider(googleAuth(target, configDir))
        else -> throw SyncException("Unknown kind of sync target: ${target.type}. Update tpm2.")
    }

    private fun env(name: String) = System.getenv(name)?.takeIf { it.isNotBlank() }
}

/** The outcome of syncing with one target. */
data class TargetResult(val target: SyncTarget, val result: SyncResult?, val error: Exception?) {
    override fun toString() = "${target.title}: " + (error?.let { it.message ?: it.javaClass.simpleName } ?: result.toString())
}

/** Syncs [folder]'s vault with each of [targets] in turn; one failing doesn't stop the others. */
fun syncVault(folder: VaultFolder, targets: List<SyncTarget>, provider: (SyncTarget) -> SyncProvider = { SyncTargets.provider(it) }): List<TargetResult> =
    targets.map { target ->
        try {
            TargetResult(target, VaultSync(folder, target.id, provider(target).store(folder.id)).run(), null)
        } catch (e: Exception) {
            TargetResult(target, null, e)
        }
    }
