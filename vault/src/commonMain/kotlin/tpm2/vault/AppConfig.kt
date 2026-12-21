package tpm2.vault

import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * This computer's configuration (`config.json` in the platform's config folder): the settings and
 * the recently used data folders. Nothing in here is secret.
 */
@Serializable
data class AppConfig(
    val settings: Settings = Settings(),
    /** Most recently used first. */
    val recent: List<RecentFolder> = emptyList(),
    /** Where vaults are synced to: every vault whose sync is on, to every place (all are the user's own). */
    val sync: List<SyncTarget> = emptyList(),
    /**
     * Whether each vault (by ID) is synced, as chosen (Settings › Vault › Sync). One not here is
     * synced if it was before (see [syncTargets]); a new one isn't.
     */
    val syncVaults: Map<String, Boolean> = emptyMap(),
    /** Browser extensions paired with this computer (they may ask for logins). */
    val browsers: List<BrowserLink> = emptyList(),
) {
    /** [link] paired. */
    fun withBrowser(link: BrowserLink): AppConfig = copy(browsers = browsers.filter { it.id != link.id } + link)

    /** The browser [id] unpaired: it can't ask any more. */
    fun withoutBrowser(id: String): AppConfig = copy(browsers = browsers.filter { it.id != id })

    /**
     * The sync targets [vault] is synced with: all of them if its sync is on, else none.
     * [syncedBefore]: whether it was synced before sync was chosen per vault (it stays on then).
     */
    fun syncTargets(vault: String, syncedBefore: Boolean = false): List<SyncTarget> =
        if (syncOn(vault, syncedBefore)) sync else emptyList()

    fun syncOn(vault: String, syncedBefore: Boolean = false): Boolean = syncVaults[vault] ?: syncedBefore

    /** Sync turned on or off for [vault]. */
    fun withSync(vault: String, on: Boolean): AppConfig = copy(syncVaults = syncVaults + (vault to on))

    fun syncTarget(id: String): SyncTarget? = sync.find { it.id == id }

    /** [target] added, or replacing the one with its ID. */
    fun withSyncTarget(target: SyncTarget): AppConfig =
        copy(sync = sync.map { if (it.id == target.id) target else it } + listOf(target).filter { t -> sync.none { it.id == t.id } })

    fun withoutSyncTarget(id: String): AppConfig = copy(sync = sync.filter { it.id != id })

    /** The vault last opened in [folder], by ID; `null` if none is remembered. */
    fun lastVault(folder: String): String? = recent.firstOrNull { it.path == folder }?.vault

    /** Remembers that [vault] in [folder] was opened just now: it moves to the top of [recent]. */
    fun opened(folder: String, vault: String?): AppConfig =
        copy(recent = (listOf(RecentFolder(folder, vault ?: lastVault(folder))) + recent.filter { it.path != folder }).take(MAX_RECENT))

    /**
     * Remembers [folder] among the recent ones (e.g. a vault was saved there), after the one in use:
     * the next start still opens that one. Known already: as it was.
     */
    fun known(folder: String): AppConfig =
        if (recent.any { it.path == folder }) this
        else copy(recent = (recent.take(1) + RecentFolder(folder, null) + recent.drop(1)).take(MAX_RECENT))

    /** Forgets the recent folders but [keep] (the one in use: the next start still opens it). */
    fun clearRecent(keep: String): AppConfig = copy(recent = recent.filter { it.path == keep })

    fun forget(folder: String): AppConfig = copy(recent = recent.filter { it.path != folder })

    fun encode(): String = json.encodeToString(serializer(), this)

    companion object {
        const val MAX_RECENT = 10

        private val json = Json {
            prettyPrint = true
            encodeDefaults = true
            ignoreUnknownKeys = true
        }

        /** @throws SettingsException if [text] isn't a valid configuration */
        fun decode(text: String): AppConfig =
            try {
                json.decodeFromString(serializer(), text).also { it.settings.generator.validate() }
            } catch (e: SerializationException) {
                throw SettingsException("Invalid configuration: ${e.message}", e)
            } catch (e: IllegalArgumentException) {
                throw SettingsException("Invalid configuration: ${e.message}", e)
            }
    }
}

/**
 * A browser extension paired with this computer: its [name] (as the user allowed it), and the
 * SHA-256 of the token it proves itself with ([tokenHash], hex: the token itself isn't kept here).
 */
@Serializable
data class BrowserLink(val id: String, val name: String, val tokenHash: String, val added: Long)

/** A data folder (holding `vaults/`) and the vault last opened there. */
@Serializable
data class RecentFolder(val path: String, val vault: String? = null)

/**
 * A place vaults are synced to: an account of a cloud service, or a folder (e.g. one a Dropbox or
 * Proton Drive app keeps in sync). Each vault synced there has its own folder, named by its ID.
 */
@Serializable
data class SyncTarget(
    /** Short and unique among the targets, e.g. `gdrive`; names the target in commands. */
    val id: String,
    /** [GOOGLE_DRIVE] or [FOLDER]. */
    val type: String,
    /** What to show, e.g. "Google Drive (pavel@example.com)". */
    val name: String = "",
    /** [GOOGLE_DRIVE]: the account signed in, e.g. its email address. */
    val account: String? = null,
    /** [FOLDER]: the folder. */
    val path: String? = null,
    /** [GOOGLE_DRIVE]: an OAuth client of one's own to sign in with; by default tpm2's own. */
    val clientId: String? = null,
    val clientSecret: String? = null,
    /** The IDs of the vaults synced here. */
    val vaults: List<String> = emptyList(),
) {
    val title: String get() = name.ifEmpty { id }

    companion object {
        const val GOOGLE_DRIVE = "gdrive"
        const val FOLDER = "folder"
        val TYPES = listOf(GOOGLE_DRIVE, FOLDER)
    }
}
