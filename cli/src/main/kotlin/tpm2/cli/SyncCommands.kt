package tpm2.cli

import com.github.ajalt.clikt.core.*
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.choice
import tpm2.sync.FolderProvider
import tpm2.sync.GoogleDriveProvider
import tpm2.sync.SyncException
import tpm2.sync.SyncTargets
import tpm2.sync.VaultSync
import tpm2.sync.syncVault
import tpm2.vault.SyncTarget
import tpm2.vault.VaultFolder
import tpm2.vault.VaultLocation
import kotlin.io.path.Path
import kotlin.io.path.absolute
import kotlin.io.path.deleteIfExists

/** `tpm2 sync`: syncs the vault now; its subcommands set up where. */
internal class SyncCommand : CliktCommand("sync") {
    private val target by requireObject<Target>()
    override val invokeWithoutSubcommand = true

    override fun help(context: Context) =
        "Sync the vault with the places it's synced to, now (no Trezor needed). The full-screen interface and " +
            "the other commands sync on their own. Set up where with: tpm2 sync add"

    override fun run() {
        if (currentContext.invokedSubcommand != null) return
        val folder = target.vaultFolder()
        val targets = target.workspace.syncTargets(folder.id)
        if (targets.isEmpty()) throw CliktError("The vault isn't synced anywhere yet. Set it up with: tpm2 sync add gdrive (or: tpm2 sync add folder PATH)")
        val results = syncVault(folder, targets)
        report(results, quiet = false)
        if (results.any { it.error != null }) throw ProgramResult(1)
    }
}

internal class SyncAddCommand : CliktCommand("add") {
    private val target by requireObject<Target>()
    private val kind by argument("kind", help = "gdrive (Google Drive) or folder (e.g. one the Dropbox or Proton Drive app syncs)")
        .choice(*SyncTarget.TYPES.toTypedArray())
    private val path by argument("path", help = "For folder: the folder").optional()
    private val id by option("--id", help = "A short name for this place, used in commands (default: the kind)")
    private val clientId by option("--client-id", envvar = "TPM2_GOOGLE_CLIENT_ID", help = "For gdrive: your Google OAuth client ID (see the README)")
    private val clientSecret by option("--client-secret", envvar = "TPM2_GOOGLE_CLIENT_SECRET", help = "For gdrive: its client secret")

    override fun help(context: Context) =
        "Sync the vault to Google Drive or to a folder from now on (other vaults can be added to the same place). " +
            "Without a vault here yet (a second computer), it only signs in; then get the vaults with: tpm2 sync clone"

    override fun run() {
        // On a second computer there's no vault yet: the place is only set up, for "sync clone".
        val folder = if (target.folder.vaults().isEmpty() && !target.folder.legacyVaultFile.toFile().exists()) null else target.vaultFolder()
        val workspace = target.workspace
        val config = workspace.config
        val existing = config.sync.firstOrNull { t ->
            t.type == kind && (id == null || t.id == id) && when (kind) {
                SyncTarget.FOLDER -> t.path == path?.let { Path(it).absolute().normalize().toString() }
                else -> clientId == null || t.clientId == clientId
            }
        }
        var place = existing ?: SyncTarget(
            id = id ?: uniqueId(kind, config.sync.map { it.id }),
            type = kind,
            path = if (kind == SyncTarget.FOLDER) Path(path ?: throw UsageError("Give the folder: tpm2 sync add folder PATH")).absolute().normalize().toString() else null,
            clientId = clientId,
            clientSecret = clientSecret,
        )
        if (kind == SyncTarget.GOOGLE_DRIVE) {
            val auth = try {
                SyncTargets.googleAuth(place)
            } catch (e: SyncException) {
                throw CliktError(e.message)
            }
            if (!auth.signedIn) {
                echo("Sign in to Google in the browser; tpm2 only gets access to the files it makes.")
                auth.signIn({ url ->
                    echo("If no browser opens, open this address:\n$url")
                    openBrowser(url)
                })
            }
            val account = GoogleDriveProvider(auth).account()
            place = place.copy(name = "Google Drive" + (account?.let { " ($it)" } ?: ""))
        } else {
            place = place.copy(name = "Folder ${place.path}")
        }
        if (folder == null) {
            workspace.saveSyncTarget(place)
            echo("Set up ${place.title} as “${place.id}”. There's no vault here yet; copy the ones there with: tpm2 sync clone ${place.id}")
            return
        }
        place = place.copy(vaults = (place.vaults + folder.id).distinct())
        workspace.saveSyncTarget(place)
        echo("The vault is synced with ${place.title} (as “${place.id}”) from now on.")
        report(syncVault(folder, listOf(place)), quiet = false)
    }
}

internal class SyncListCommand : CliktCommand("list") {
    private val target by requireObject<Target>()

    override fun help(context: Context) = "Show where vaults are synced to."

    override fun run() {
        val places = target.workspace.config.sync
        if (places.isEmpty()) {
            echo("Nothing is synced yet. Set it up with: tpm2 sync add gdrive (or: tpm2 sync add folder PATH)")
            return
        }
        val local = target.folder.vaults().associate { v -> v.id to runCatching { v.info().label }.getOrDefault("") }
        for (p in places) {
            echo("${p.id}  ${p.title}")
            for (v in p.vaults) {
                val label = local[v]?.ifEmpty { "(no name)" } ?: "(not in ${target.folder})"
                echo("    ${v.take(8)}  $label")
            }
        }
    }
}

internal class SyncRemoveCommand : CliktCommand("remove") {
    private val target by requireObject<Target>()
    private val id by argument("place", help = "The place's short name (see: tpm2 sync list)")

    override fun help(context: Context) =
        "Stop syncing the vault with a place (what's there is kept). The last vault removed signs out."

    override fun run() {
        val workspace = target.workspace
        val place = workspace.config.syncTarget(id) ?: throw CliktError("No place is called “$id” (see: tpm2 sync list)")
        val folder = target.vaultFolder()
        val left = place.copy(vaults = place.vaults - folder.id)
        if (left.vaults.isEmpty()) {
            workspace.removeSyncTarget(place.id)
            SyncTargets.tokenFile(place).deleteIfExists()
            echo("Stopped syncing with ${place.title}; signed out.")
        } else {
            workspace.saveSyncTarget(left)
            echo("Stopped syncing the vault with ${place.title}.")
        }
    }
}

internal class SyncCloneCommand : CliktCommand("clone") {
    private val target by requireObject<Target>()
    private val id by argument("place", help = "The place's short name (see: tpm2 sync list)")

    override fun help(context: Context) =
        "Copy the vaults a place holds that aren't in the data folder yet (e.g. on a second computer), and sync them from now on."

    override fun run() {
        val workspace = target.workspace
        var place = workspace.config.syncTarget(id) ?: throw CliktError("No place is called “$id” (see: tpm2 sync list)")
        val provider = SyncTargets.provider(place)
        val local = target.folder.vaults().map { it.id }.toSet()
        val remote = provider.vaults()
        val missing = remote - local
        if (missing.isEmpty()) echo("Every vault in ${place.title} is here already.")
        for (vaultId in missing) {
            val folder = target.folder.vault(vaultId)
            val result = VaultSync(folder, place.id, provider.store(vaultId)).run()
            echo("Copied vault ${runCatching { folder.info().label }.getOrNull()?.ifEmpty { null } ?: vaultId.take(8)}: $result")
        }
        place = place.copy(vaults = (place.vaults + remote).distinct())
        workspace.saveSyncTarget(place)
    }
}

/** `--id` for a new place: [kind], or kind2, kind3… if taken. */
private fun uniqueId(kind: String, taken: List<String>): String =
    generateSequence(1) { it + 1 }.map { if (it == 1) kind else "$kind$it" }.first { it !in taken }

/** The folder of the vault the commands work on. */
internal fun Target.vaultFolder(): VaultFolder = when (val location = requireVault()) {
    is VaultLocation.Found -> location.folder
    else -> throw CliktError("Open the vault once to convert it to the current format first (e.g. tpm2 list).")
}

/** Opens [url] in the browser, if there's a way; never fails. */
private fun openBrowser(url: String) {
    runCatching {
        if (java.awt.Desktop.isDesktopSupported() && java.awt.Desktop.getDesktop().isSupported(java.awt.Desktop.Action.BROWSE)) {
            java.awt.Desktop.getDesktop().browse(java.net.URI(url))
            return
        }
    }
    val os = System.getProperty("os.name").lowercase()
    val command = when {
        "win" in os -> listOf("rundll32", "url.dll,FileProtocolHandler", url)
        "mac" in os -> listOf("open", url)
        else -> listOf("xdg-open", url)
    }
    runCatching { ProcessBuilder(command).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start() }
}
