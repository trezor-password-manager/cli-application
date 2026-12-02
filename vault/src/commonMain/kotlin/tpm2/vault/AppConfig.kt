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
) {
    /** The vault last opened in [folder], by ID; `null` if none is remembered. */
    fun lastVault(folder: String): String? = recent.firstOrNull { it.path == folder }?.vault

    /** Remembers that [vault] in [folder] was opened just now: it moves to the top of [recent]. */
    fun opened(folder: String, vault: String?): AppConfig =
        copy(recent = (listOf(RecentFolder(folder, vault ?: lastVault(folder))) + recent.filter { it.path != folder }).take(MAX_RECENT))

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

/** A data folder (holding `vaults/`) and the vault last opened there. */
@Serializable
data class RecentFolder(val path: String, val vault: String? = null)
