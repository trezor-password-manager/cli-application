package tpm2.app

import tpm2.vault.AppConfig
import tpm2.vault.AppConfigFile
import tpm2.vault.AppDirs
import tpm2.vault.AppFolder
import tpm2.vault.Settings
import tpm2.vault.SyncTarget
import tpm2.vault.VaultFolder
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.io.path.absolute
import kotlin.io.path.isDirectory

/**
 * This computer's configuration as the commands and the TUI use it: the settings and the recently
 * used data folders and vaults. If the file is broken, [error] says so, the defaults are used and
 * nothing is saved (so the file stays as it is to be fixed).
 */
class Workspace(private val file: AppConfigFile = AppConfigFile()) {
    /** Where the configuration (this computer's settings) is kept. */
    val configPath: java.nio.file.Path get() = file.path

    var config: AppConfig
        private set

    /** Why the configuration couldn't be read; `null` if it could. */
    val error: String?

    init {
        var problem: String? = null
        config = try {
            file.load(legacy = AppFolder(AppDirs.data()))
        } catch (e: Exception) {
            problem = "$file: ${e.message}"
            AppConfig()
        }
        error = problem
    }

    val settings: Settings get() = config.settings

    /** The recently used data folders that still exist, most recent first. */
    val recentFolders: List<Path>
        get() = config.recent.map { Path(it.path) }.filter { it.isDirectory() }

    /** The data folder to use: [explicit] if given, else the one used last, else the default one. */
    fun folder(explicit: Path?): AppFolder = AppFolder(explicit ?: recentFolders.firstOrNull() ?: AppDirs.data())

    /** The vault last opened in [folder], if it's still there. */
    fun lastVault(folder: AppFolder): String? =
        config.lastVault(key(folder))?.takeIf { id -> folder.vaults().any { it.id == id } }

    /** Remembers that [vaultId] in [folder] was opened (or only [folder] was chosen, if `null`). */
    fun opened(folder: AppFolder, vaultId: String?) = update(config.opened(key(folder), vaultId))

    /** Remembers [folder] among the recent ones, after the one in use (see [AppConfig.known]). */
    fun known(folder: AppFolder) = update(config.known(key(folder)))

    /** Forgets the recent folders but [keep]; the ones left, as [recentFolders]. */
    fun clearRecent(keep: AppFolder): List<Path> {
        update(config.clearRecent(key(keep)))
        return recentFolders
    }

    fun saveSettings(settings: Settings) = update(config.copy(settings = settings))

    /** Where the vault in [folder] is synced to: every place, if its sync is on; else nowhere. */
    fun syncTargets(folder: VaultFolder): List<SyncTarget> = config.syncTargets(folder.id, syncedBefore(folder))

    /** Whether the vault in [folder] is synced (Settings › Vault › Sync). */
    fun syncOn(folder: VaultFolder): Boolean = config.syncOn(folder.id, syncedBefore(folder))

    fun setSync(vaultId: String, on: Boolean) = update(config.withSync(vaultId, on))

    /** The browser extensions paired with this computer. */
    val browsers: List<tpm2.vault.BrowserLink> get() = config.browsers

    fun addBrowser(link: tpm2.vault.BrowserLink) = update(config.withBrowser(link))

    fun removeBrowser(id: String) = update(config.withoutBrowser(id))

    /** Synced before sync was chosen per vault: it has a sync record. Such a vault stays synced. */
    private fun syncedBefore(folder: VaultFolder) = folder.path.resolve(tpm2.sync.VaultSync.SYNC_DIR).isDirectory()

    fun saveSyncTarget(target: SyncTarget) = update(config.withSyncTarget(target))

    fun removeSyncTarget(id: String) = update(config.withoutSyncTarget(id))

    /** Replaces all the sync targets. */
    fun saveSyncTargets(targets: List<SyncTarget>) = update(config.copy(sync = targets))

    private fun update(updated: AppConfig) {
        config = updated
        if (error == null) file.save(updated)
    }

    private fun key(folder: AppFolder) = folder.path.absolute().normalize().toString()
}

/**
 * This computer's settings as the dialog models use them; [open] is the open vault's folder (whether
 * it's synced also depends on how it was synced before, see [Workspace.syncOn]).
 */
fun Workspace.asComputerConfig(open: () -> VaultFolder?): ComputerConfig = object : ComputerConfig {
    override val settings get() = this@asComputerConfig.settings
    override fun saveSettings(settings: Settings) = this@asComputerConfig.saveSettings(settings)
    override val places get() = config.sync
    override fun savePlaces(places: List<SyncTarget>) = saveSyncTargets(places)
    override fun syncOn(vaultId: String) = open()?.takeIf { it.id == vaultId }?.let { syncOn(it) } ?: (config.syncVaults[vaultId] ?: false)
    override fun setSync(vaultId: String, on: Boolean) = this@asComputerConfig.setSync(vaultId, on)
    override val browsers get() = this@asComputerConfig.browsers
    override fun unpair(id: String) = removeBrowser(id)
}
