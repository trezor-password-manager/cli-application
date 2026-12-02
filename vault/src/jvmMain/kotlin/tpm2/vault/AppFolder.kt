package tpm2.vault

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.moveTo
import kotlin.io.path.name
import kotlin.io.path.readText

/**
 * The folder that holds everything tpm2 stores:
 * ```
 * settings.json            settings of earlier versions (now in [AppConfigFile])
 * vaults/<vault id>/       one folder per vault (see [VaultFolder])
 * ```
 */
class AppFolder(val path: Path) {
    val settingsFile: Path = path.resolve(SETTINGS_FILE)
    val vaultsDir: Path = path.resolve(VAULTS_DIR)

    /** Where format 2 kept its single vault, and its files next to it. */
    val legacyVaultFile: Path = path.resolve(VaultFolder.VAULT_FILE)
    private val legacyFilesDir: Path = path.resolve(VaultFolder.FILES_DIR)

    /** The vaults there are, by ID. */
    fun vaults(): List<VaultFolder> =
        if (!vaultsDir.isDirectory()) emptyList()
        else vaultsDir.listDirectoryEntries()
            .filter { it.name.matches(ID) && it.resolve(VaultFolder.VAULT_FILE).exists() }
            .sortedBy { it.name }
            .map(::VaultFolder)

    fun vault(id: String): VaultFolder {
        require(id.matches(ID)) { "Invalid vault ID" }
        return VaultFolder(vaultsDir.resolve(id))
    }

    /**
     * Finds the vault to open: the one whose ID starts with [selector] or whose label is [selector]
     * (ignoring case), or without one the only vault there is.
     *
     * @throws VaultException if [selector] matches no vault or several, or if there are several
     *   vaults and no [selector]
     */
    fun locate(selector: String? = null): VaultLocation {
        val all = vaults()
        if (selector != null) {
            val matches = all.filter { it.id.startsWith(selector.lowercase()) }.ifEmpty {
                all.filter { runCatching { it.info().label }.getOrNull()?.equals(selector.trim(), ignoreCase = true) == true }
            }
            return when (matches.size) {
                1 -> VaultLocation.Found(matches.single())
                0 -> throw VaultException("No vault is called “$selector” or has an ID starting with it${list(all)}")
                else -> throw VaultException("Several vaults match “$selector”${list(matches)}")
            }
        }
        return when {
            all.size == 1 -> VaultLocation.Found(all.single())
            all.size > 1 -> throw VaultException("There are several vaults; choose one with --vault${list(all)}")
            legacyVaultFile.exists() -> VaultLocation.Legacy
            else -> VaultLocation.None
        }
    }

    /** Creates a vault in a new folder named by its ID. Needs no confirmation on the device. */
    fun createVault(device: DeviceCipher, label: String = ""): Vault = Vault.create(device, label) { id -> vault(id).storage() }

    /** Opens what [locate] found; a format 2 vault is converted first (one confirmation either way). */
    fun open(location: VaultLocation, device: DeviceCipher): Vault = when (location) {
        is VaultLocation.Found -> Vault.open(location.folder.storage(), device)
        VaultLocation.Legacy -> migrateLegacy(device)
        VaultLocation.None -> throw VaultNotFoundException()
    }

    /**
     * Converts the format 2 vault into `vaults/<id>/`, moves its files along, and keeps the old
     * vault file as `vault.tpm2.format2` (it can be deleted).
     */
    private fun migrateLegacy(device: DeviceCipher): Vault {
        val vault = Vault.migrate(FileVaultStorage(path), device) { id -> vault(id).storage() }
        val target = vault(vault.id)
        if (legacyFilesDir.isDirectory()) Files.move(legacyFilesDir, target.filesDir)
        legacyVaultFile.moveTo(path.resolve("${VaultFolder.VAULT_FILE}.format2"), overwrite = true)
        return vault
    }

    /**
     * The settings this folder kept before they moved to [AppConfigFile], or `null` if it has none.
     *
     * @throws SettingsException if the settings file can't be read
     */
    fun legacySettings(): Settings? = if (settingsFile.exists()) Settings.decode(settingsFile.readText()) else null

    override fun toString() = path.toString()

    private fun list(vaults: List<VaultFolder>) =
        if (vaults.isEmpty()) "." else ":\n" + vaults.joinToString("\n") { v ->
            "  ${v.id}" + (runCatching { v.info().label }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { "  $it" } ?: "")
        }

    companion object {
        const val SETTINGS_FILE = "settings.json"
        const val VAULTS_DIR = "vaults"
        private val ID = Regex("[0-9a-f]{32}")
    }
}

/** What [AppFolder.locate] found. */
sealed interface VaultLocation {
    data class Found(val folder: VaultFolder) : VaultLocation

    /** Only a format 2 vault, converted when opened. */
    data object Legacy : VaultLocation

    /** No vault yet. */
    data object None : VaultLocation
}

/**
 * One vault's folder:
 * ```
 * vault.tpm2                the header: which Trezors open the vault
 * changes/<id>.tpm2c        encrypted change records, one per save
 * snapshots/<id>.tpm2s      encrypted snapshots, each replacing the records before it
 * files/<file id>.tpm2f     encrypted files
 * .sync/                    what was synced where (not synced itself)
 * ```
 * Everything but the header is written once and never changed.
 */
class VaultFolder(val path: Path) {
    val id: String get() = path.name
    val vaultFile: Path = path.resolve(VAULT_FILE)

    /** Where encrypted files are kept, named by their ID only. */
    val filesDir: Path = path.resolve(FILES_DIR)

    fun encryptedFile(id: String): Path {
        require(id.matches(Regex("[0-9a-f]+"))) { "Invalid file ID" }
        return filesDir.resolve("$id.tpm2f")
    }

    fun storage() = FileVaultStorage(path)

    /** What the vault file tells without unlocking it, e.g. which Trezor opened it last. */
    fun info(): VaultInfo = Vault.info(storage())

    override fun toString() = path.toString()

    companion object {
        const val VAULT_FILE = "vault.tpm2"
        const val FILES_DIR = "files"
    }
}
