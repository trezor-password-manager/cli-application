package tpm2.vault

import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.io.path.exists
import kotlin.io.path.readText

/** Where [AppConfig] is stored: `config.json` in the platform's config folder (see [AppDirs]). */
class AppConfigFile(val path: Path = AppDirs.config().resolve(FILE_NAME)) {
    /**
     * The saved configuration. Without one yet, the defaults, with the settings from [legacy]
     * (a data folder that kept its own settings before they moved here) if it has any.
     *
     * @throws SettingsException if the file can't be read
     */
    fun load(legacy: AppFolder? = null): AppConfig = when {
        path.exists() -> AppConfig.decode(path.readText())
        else -> AppConfig(settings = legacy?.let { runCatching { it.legacySettings() }.getOrNull() } ?: Settings())
    }

    fun save(config: AppConfig) = writeAtomically(path, config.encode().encodeToByteArray())

    override fun toString() = path.toString()

    companion object {
        const val FILE_NAME = "config.json"
    }
}

/** The platform's folders for tpm2. */
object AppDirs {
    private val os = System.getProperty("os.name").lowercase()
    private val home = System.getProperty("user.home")

    /** The default data folder (vaults): `$XDG_DATA_HOME/tpm2`, `~/Library/Application Support/tpm2` or `%APPDATA%\tpm2`. */
    fun data(): Path = when {
        isWindows() -> appData()
        isMac() -> macSupport()
        else -> Path(env("XDG_DATA_HOME") ?: "$home/.local/share", "tpm2")
    }

    /** The config folder: `$XDG_CONFIG_HOME/tpm2` on Linux, the same as [data] on macOS and Windows. */
    fun config(): Path = when {
        isWindows() -> appData()
        isMac() -> macSupport()
        else -> Path(env("XDG_CONFIG_HOME") ?: "$home/.config", "tpm2")
    }

    private fun appData() = Path(env("APPDATA") ?: "$home\\AppData\\Roaming", "tpm2")
    private fun macSupport() = Path(home, "Library", "Application Support", "tpm2")
    private fun isWindows() = os.contains("win")
    private fun isMac() = os.contains("mac")
    private fun env(name: String) = System.getenv(name)?.takeIf { it.isNotEmpty() }
}
