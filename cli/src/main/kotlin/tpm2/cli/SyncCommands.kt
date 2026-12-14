package tpm2.cli

import tpm2.app.openBrowser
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
        if (target.workspace.config.sync.isEmpty()) throw CliktError("The vault isn't synced anywhere yet. Set it up with: tpm2 sync add gdrive (or: tpm2 sync add folder PATH)")
        if (!target.workspace.syncOn(folder)) throw CliktError("Sync is off for this vault. Turn it on with: tpm2 sync on")
        val targets = target.workspace.syncTargets(folder)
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
    private val clientId by option("--client-id", envvar = "TPM2_GOOGLE_CLIENT_ID", help = "For gdrive: an OAuth client of your own instead of tpm2's (see docs/google-oauth.md)")
    private val clientSecret by option("--client-secret", envvar = "TPM2_GOOGLE_CLIENT_SECRET", help = "For gdrive: its client secret")

    override fun help(context: Context) =
        "Sync with Google Drive or a folder from now on, and turn sync on for this vault. Every vault whose sync is on goes to every place. " +
            "Without a vault here yet (a second computer), it only signs in; then get the vaults with: tpm2 sync clone"

    override fun run() {
        // On a second computer there's no vault yet: the place is only set up, for "sync clone".
        val folder = if (target.folder.vaults().isEmpty()) null else target.vaultFolder()
        val workspace = target.workspace
        val config = workspace.config
        var place = when (kind) {
            SyncTarget.FOLDER -> {
                val dir = Path(path ?: throw UsageError("Give the folder: tpm2 sync add folder PATH")).absolute().normalize().toString()
                config.sync.firstOrNull { it.type == kind && it.path == dir }
                    ?: SyncTarget(id = id ?: SyncTargets.newId(kind, config.sync.map { it.id }), type = kind, name = "Folder $dir", path = dir)
            }
            else -> {
                // Every time a sign-in: it may be another account (several are fine); the same one is merged afterwards.
                val existing = id?.let { config.syncTarget(it) }
                val fresh = existing ?: SyncTarget(
                    id = id ?: SyncTargets.newId(kind, config.sync.map { it.id }),
                    type = kind,
                    clientId = clientId,
                    clientSecret = clientSecret,
                )
                val auth = try {
                    SyncTargets.googleAuth(fresh)
                } catch (e: SyncException) {
                    throw CliktError(e.message)
                }
                if (existing == null || !auth.signedIn) signIn(auth)
                val account = GoogleDriveProvider(auth).account()
                if (existing != null) existing.copy(account = account ?: existing.account)
                else SyncTargets.settleGoogleTarget(fresh, account, config.sync)
            }
        }
        if (folder == null) {
            workspace.saveSyncTarget(place)
            echo("Set up ${place.title} as “${place.id}”. There's no vault here yet; copy the ones there with: tpm2 sync clone ${place.id}")
            return
        }
        place = place.copy(vaults = (place.vaults + folder.id).distinct())
        workspace.saveSyncTarget(place)
        // Adding a place here is asking to sync this vault.
        workspace.setSync(folder.id, true)
        echo("The vault is synced with ${place.title} (as “${place.id}”) from now on; other vaults when their sync is on (tpm2 sync on).")
        report(syncVault(folder, listOf(place)), quiet = false)
    }

    /** Signs in in the browser; the address can also be copied, and the answer pasted (a browser elsewhere). */
    private fun signIn(auth: tpm2.sync.GoogleAuth) {
        auth.startSignIn().use { session ->
            val copied = tpm2.app.SystemClipboard().copy(session.url) == "Copied."
            val opened = openBrowser(session.url)
            echo("Sign in to Google in the browser; tpm2 only gets access to the files it makes in your Drive.")
            echo(if (opened) "If no browser opened, open this address" + (if (copied) " (it's in the clipboard too):" else ":") else "Open this address in a browser" + (if (copied) " (it's in the clipboard):" else ":"))
            echo(session.url)
            echo()
            echo("If the browser runs on another computer, the last page won't load: paste its address here and press Enter.")
            // The pasted address, if any, in the background: the browser may answer first.
            val reader = Thread({
                while (true) {
                    val line = readlnOrNull() ?: break
                    if (line.isBlank()) continue
                    try {
                        session.complete(line)
                        break
                    } catch (e: SyncException) {
                        echo(e.message, err = true)
                    }
                }
            }, "tpm2-paste").apply { isDaemon = true }
            reader.start()
            try {
                session.await(java.time.Duration.ofMinutes(10))
            } catch (e: SyncException) {
                throw CliktError(e.message)
            }
            echo("Signed in.")
        }
    }
}

/** `tpm2 sync on` / `off`: whether this vault is synced (as Settings › Vault › Sync). */
internal class SyncSwitchCommand(private val on: Boolean) : CliktCommand(if (on) "on" else "off") {
    private val target by requireObject<Target>()

    override fun help(context: Context) =
        if (on) "Sync this vault to every place from now on (and now)." else "Stop syncing this vault (what's synced stays there)."

    override fun run() {
        val folder = target.vaultFolder()
        target.workspace.setSync(folder.id, on)
        if (!on) return echo("This vault isn't synced any more.")
        val targets = target.workspace.syncTargets(folder)
        if (targets.isEmpty()) return echo("Sync is on for this vault. Set up where with: tpm2 sync add gdrive (or: tpm2 sync add folder PATH)")
        echo("Sync is on for this vault.")
        report(syncVault(folder, targets), quiet = false)
    }
}

internal class SyncListCommand : CliktCommand("list") {
    private val target by requireObject<Target>()

    override fun help(context: Context) = "Show where vaults are synced to (every vault whose sync is on, to every place)."

    override fun run() {
        val places = target.workspace.config.sync
        if (places.isEmpty()) {
            echo("Nothing is synced yet. Set it up with: tpm2 sync add gdrive (or: tpm2 sync add folder PATH)")
            return
        }
        for (p in places) echo("${p.id}  ${p.title}")
        echo("The vaults there: tpm2 sync vaults PLACE")
    }
}

internal class SyncRemoveCommand : CliktCommand("remove") {
    private val target by requireObject<Target>()
    private val id by argument("place", help = "The place's short name (see: tpm2 sync list)")

    override fun help(context: Context) =
        "Stop syncing with a place, and sign out of it (what's there is kept)."

    override fun run() {
        val workspace = target.workspace
        val place = workspace.config.syncTarget(id) ?: throw CliktError("No place is called “$id” (see: tpm2 sync list)")
        workspace.removeSyncTarget(place.id)
        SyncTargets.tokenFile(place).deleteIfExists()
        echo("Stopped syncing with ${place.title}; signed out.")
    }
}

internal class SyncVaultsCommand : CliktCommand("vaults") {
    private val target by requireObject<Target>()
    private val id by argument("place", help = "The place's short name (see: tpm2 sync list)")

    override fun help(context: Context) = "List the vaults a place holds, and whether they're in the data folder."

    override fun run() {
        val place = target.workspace.config.syncTarget(id) ?: throw CliktError("No place is called “$id” (see: tpm2 sync list)")
        val remote = tpm2.sync.remoteVaults(SyncTargets.provider(place), place.id)
        if (remote.isEmpty()) return echo("There are no vaults in ${place.title} yet.")
        val local = target.folder.vaults().map { it.id }.toSet()
        for (v in remote) {
            val devices = v.info?.devices?.joinToString { it.label.ifEmpty { it.id.take(8) } }.orEmpty()
            echo("${v.id.take(8)}  ${v.label.ifEmpty { "(no name)" }}" + (if (devices.isEmpty()) "" else "  [$devices]") + (if (v.id in local) "  (here)" else ""))
        }
        echo()
        echo("Get one into ${target.folder.path} with: tpm2 sync clone ${place.id} NAME   (another folder: tpm2 --dir FOLDER sync clone …)")
    }
}

internal class SyncCloneCommand : CliktCommand("clone") {
    private val target by requireObject<Target>()
    private val id by argument("place", help = "The place's short name (see: tpm2 sync list)")
    private val vault by argument("vault", help = "The vault to get, by its name or the start of its ID (see: tpm2 sync vaults PLACE); default: every one not here").optional()

    override fun help(context: Context) =
        "Copy vaults from a place into the data folder (--dir chooses which), e.g. on a second computer, and sync them from now on."

    override fun run() {
        val workspace = target.workspace
        val place = workspace.config.syncTarget(id) ?: throw CliktError("No place is called “$id” (see: tpm2 sync list)")
        val provider = SyncTargets.provider(place)
        val remote = tpm2.sync.remoteVaults(provider, place.id)
        val local = target.folder.vaults().map { it.id }.toSet()
        val wanted = when (val selector = vault) {
            null -> remote.filter { it.id !in local }.also { if (it.isEmpty()) echo("Every vault in ${place.title} is here already.") }
            else -> {
                val byName = remote.filter { it.label.equals(selector, ignoreCase = true) }
                val matches = byName.ifEmpty { remote.filter { it.id.startsWith(selector.lowercase()) } }
                when (matches.size) {
                    1 -> matches
                    0 -> throw CliktError("${place.title} has no vault “$selector” (see: tpm2 sync vaults ${place.id})")
                    else -> throw CliktError("Several vaults match “$selector”; give the start of the ID (see: tpm2 sync vaults ${place.id})")
                }
            }
        }
        for (v in wanted) {
            val (folder, result) = tpm2.sync.cloneVault(target.folder, place.id, provider, v.id)
            workspace.setSync(v.id, true) // got from a place: kept in sync with it
            echo("${if (v.id in local) "Synced" else "Copied"} vault ${v.label.ifEmpty { v.id.take(8) }} into ${folder.path}: $result")
        }
        if (wanted.isNotEmpty()) workspace.config.syncTarget(place.id)?.let { workspace.saveSyncTarget(it.copy(vaults = (it.vaults + wanted.map { v -> v.id }).distinct())) }
    }
}

/** The folder of the vault the commands work on. */
internal fun Target.vaultFolder(): VaultFolder = when (val location = requireVault()) {
    is VaultLocation.Found -> location.folder
    else -> throw CliktError("Open the vault once to convert it to the current format first (e.g. tpm2 list).")
}
