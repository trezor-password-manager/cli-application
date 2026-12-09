package tpm2.sync

import tpm2.vault.AppDirs
import tpm2.vault.AppFolder
import tpm2.vault.SyncTarget
import tpm2.vault.VaultFolder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.exists
import kotlin.io.path.Path

/** Makes the [SyncProvider] for a configured [SyncTarget]. */
object SyncTargets {
    /** Where a target's sign-in tokens are kept: `tokens/<target>.json` in the config folder. */
    fun tokenFile(target: SyncTarget, configDir: Path = AppDirs.config()): Path = configDir.resolve("tokens").resolve("${target.id}.json")

    /** The Google OAuth client built into tpm2 (`google-client.properties`); `null` if this build has none. */
    val builtInGoogleClient: Pair<String, String?>? by lazy {
        val props = java.util.Properties()
        SyncTargets::class.java.getResourceAsStream("google-client.properties")?.use(props::load)
        props.getProperty("clientId")?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { it to props.getProperty("clientSecret")?.trim()?.takeIf(String::isNotEmpty) }
    }

    /** Whether there's a Google client to sign in with: the target's own, the environment's or the built-in one. */
    fun hasGoogleClient(target: SyncTarget? = null): Boolean =
        target?.clientId != null || env("TPM2_GOOGLE_CLIENT_ID") != null || builtInGoogleClient != null

    /** Signs in to Google for [target]: with its own client if it has one, else TPM2_GOOGLE_CLIENT_ID, else the built-in one. */
    fun googleAuth(target: SyncTarget, configDir: Path = AppDirs.config()): GoogleAuth {
        val (clientId, clientSecret) = target.clientId?.let { it to target.clientSecret }
            ?: env("TPM2_GOOGLE_CLIENT_ID")?.let { it to env("TPM2_GOOGLE_CLIENT_SECRET") }
            ?: builtInGoogleClient
            ?: throw SyncException("This build of tpm2 has no Google client: give one with --client-id or TPM2_GOOGLE_CLIENT_ID (see docs/google-oauth.md)")
        return GoogleAuth(clientId, clientSecret, tokenFile(target, configDir))
    }

    /** A new, unused target ID for [type]: gdrive, gdrive2, … */
    fun newId(type: String, taken: Collection<String>): String =
        generateSequence(1) { it + 1 }.map { if (it == 1) type else "$type$it" }.first { it !in taken }

    /**
     * After signing in to a new Google target [signedIn] (as [account]): the target already set up for
     * that account, if any, takes over the new sign-in (so the same account isn't there twice); else
     * the new target, named after the account.
     */
    fun settleGoogleTarget(signedIn: SyncTarget, account: String?, existing: List<SyncTarget>, configDir: Path = AppDirs.config()): SyncTarget {
        val same = existing.firstOrNull { it.type == SyncTarget.GOOGLE_DRIVE && it.id != signedIn.id && account != null && it.account == account }
        if (same != null) syncLog.info { "signed in to ${same.id} again (the same Google account as before)" }
        if (same == null) return signedIn.copy(name = "Google Drive" + (account?.let { " ($it)" } ?: ""), account = account)
        val from = tokenFile(signedIn, configDir)
        if (from.exists()) Files.move(from, tokenFile(same, configDir), StandardCopyOption.REPLACE_EXISTING)
        return same
    }

    fun provider(target: SyncTarget, configDir: Path = AppDirs.config()): SyncProvider = when (target.type) {
        SyncTarget.FOLDER -> FolderProvider(Path(target.path ?: throw SyncException("The folder target ${target.id} has no folder")))
        SyncTarget.GOOGLE_DRIVE -> GoogleDriveProvider(googleAuth(target, configDir))
        else -> throw SyncException("Unknown kind of sync target: ${target.type}. Update tpm2.")
    }

    private fun env(name: String) = System.getenv(name)?.takeIf { it.isNotBlank() }
}

/**
 * Copies the vaults [provider] holds that [folder] doesn't have yet (e.g. on a second computer).
 * Returns the IDs of the vaults there, copied or not.
 */
fun cloneVaults(folder: AppFolder, targetId: String, provider: SyncProvider, onCopied: (VaultFolder, SyncResult) -> Unit = { _, _ -> }): List<String> {
    val local = folder.vaults().map { it.id }.toSet()
    val remote = provider.vaults()
    for (vaultId in remote - local) {
        val vault = folder.vault(vaultId)
        syncLog.info { "copying vault ${vaultId.take(8)} from $targetId" }
        onCopied(vault, VaultSync(vault, targetId, provider.store(vaultId)).run())
    }
    return remote
}

/**
 * A vault in a sync place: its ID, what its header tells (name, Trezors) if it could be read, and
 * its size there in bytes (`null`: unknown).
 */
data class RemoteVault(val id: String, val info: tpm2.vault.VaultInfo?, val size: Long? = null) {
    val label: String get() = info?.label.orEmpty()
}

/**
 * The vaults [provider] holds, with their names: each one's header is read (small; it isn't
 * encrypted, it only names the vault and the Trezors that open it).
 */
fun remoteVaults(provider: SyncProvider, placeId: String = "there"): List<RemoteVault> = provider.vaults().map { id ->
    val store = provider.store(id)
    // The listing gives the sizes (and Google Drive needs it for the download anyway).
    val size = runCatching { store.list().values.sum() }.getOrNull()
    val info = runCatching {
        val tmp = Files.createTempFile("tpm2-header", ".tmp")
        try {
            store.download(tpm2.vault.Vault.HEADER, tmp)
            val bytes = Files.readAllBytes(tmp)
            tpm2.vault.Vault.info(object : tpm2.vault.VaultStorage {
                override fun read(name: String) = bytes.takeIf { name == tpm2.vault.Vault.HEADER }
                override fun write(name: String, data: ByteArray) = throw UnsupportedOperationException()
                override fun delete(name: String) = throw UnsupportedOperationException()
                override fun list(dir: String) = emptyList<String>()
            })
        } finally {
            Files.deleteIfExists(tmp)
        }
    }.onFailure { syncLog.warn { "can't read the header of vault ${id.take(8)} in $placeId: ${it.message}" } }.getOrNull()
    RemoteVault(id, info, size)
}.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.label.ifEmpty { "\uffff" + it.id } })

/**
 * Copies vault [vaultId] from [provider] (place [targetId]) into [folder], or brings the copy
 * there up to date if it's there already. Returns its local folder.
 */
fun cloneVault(
    folder: AppFolder, targetId: String, provider: SyncProvider, vaultId: String,
    progress: (SyncProgress) -> Unit = {}, cancelled: () -> Boolean = { false },
): Pair<VaultFolder, SyncResult> {
    val vault = folder.vault(vaultId)
    syncLog.info { "getting vault ${vaultId.take(8)} from $targetId into ${folder.path}" }
    return vault to VaultSync(vault, targetId, provider.store(vaultId), progress, cancelled).run()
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
            if (e is SignInRequiredException) syncLog.warn { "sync ${folder.id.take(8)} ⇄ ${target.id}: ${e.message}" }
            else syncLog.warn(e) { "sync ${folder.id.take(8)} ⇄ ${target.id} failed: ${e.message}" }
            TargetResult(target, null, e)
        }
    }
