package tpm2.vault

import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readText

/**
 * The folder that holds everything tpm2 stores: the vault, the settings and (later) encrypted files.
 */
class AppFolder(val path: Path) {
    val vaultFile: Path = path.resolve(VAULT_FILE)
    val settingsFile: Path = path.resolve(SETTINGS_FILE)

    /** Where encrypted files are kept, named by their ID only. */
    val filesDir: Path = path.resolve(FILES_DIR)

    fun encryptedFile(id: String): Path {
        require(id.matches(Regex("[0-9a-f]+"))) { "Invalid file ID" }
        return filesDir.resolve("$id.tpm2f")
    }

    fun vaultStorage() = FileVaultStorage(vaultFile)

    /**
     * The saved settings, or the defaults if there are none yet.
     *
     * @throws SettingsException if the settings file can't be read
     */
    fun loadSettings(): Settings = if (settingsFile.exists()) Settings.decode(settingsFile.readText()) else Settings()

    fun saveSettings(settings: Settings) = writeAtomically(settingsFile, settings.encode().encodeToByteArray())

    override fun toString() = path.toString()

    companion object {
        const val VAULT_FILE = "vault.tpm2"
        const val SETTINGS_FILE = "settings.json"
        const val FILES_DIR = "files"
    }
}
