package tpm2.vault

import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** The date the list shows: when each item was last [MODIFIED], last [USED] (read, copied, filled in or changed), or [CREATED]. */
@Serializable
enum class ListDate { MODIFIED, USED, CREATED }

/** User preferences, stored unencrypted next to the vault (`settings.json`). Nothing in here is secret. */
@Serializable
data class Settings(
    /**
     * On: passwords are masked, typed twice and shown only on request.
     * Off: passwords are typed once in plain sight and shown as soon as they are revealed.
     */
    val privacyMode: Boolean = true,
    /**
     * Opening a vault asks for the Trezor's passphrase (when the Trezor wants one); off: the empty
     * one is given without asking, the standard wallet.
     */
    val askPassphrase: Boolean = true,
    val generator: GeneratorSettings = GeneratorSettings(),
    /** The list shows when entries changed to the minute, not just the day. */
    val showTime: Boolean = false,
    /** Which date the list shows (and sorts by, newest first): when items were changed, used or created. */
    val listDate: ListDate = ListDate.MODIFIED,
    /** Seconds after which a copied password (or other secret) is cleared from the clipboard. */
    val clipboardSeconds: Int = 30,
    /** The log gets the details too (what TPM2_LOG=debug does; that wins if set). */
    val debugLog: Boolean = false,
    /** The selected item's details show under the list; off: the list takes their room. */
    val showDetails: Boolean = true,
    /** The F-key bar shows at the bottom; off: the keys still work, the menus name them. */
    val showKeyBar: Boolean = true,
    /** The search matches whole words only (`git` doesn't find `github`); off: parts of words too. */
    val searchWholeWords: Boolean = true,
    /** The search looks in the items' previous versions too (their public fields). */
    val searchHistory: Boolean = false,
    /** Browser extensions may connect (pair, then ask for the logins of the page shown); off: none can. */
    val browser: Boolean = false,
) {
    fun encode(): String = json.encodeToString(serializer(), this)

    /** @throws IllegalArgumentException with a message for the user */
    fun validate() {
        generator.validate()
        require(clipboardSeconds in MIN_CLIPBOARD_SECONDS..MAX_CLIPBOARD_SECONDS) {
            "The clipboard is cleared after $MIN_CLIPBOARD_SECONDS to $MAX_CLIPBOARD_SECONDS seconds."
        }
    }

    companion object {
        const val MIN_CLIPBOARD_SECONDS = 5
        const val MAX_CLIPBOARD_SECONDS = 600

        private val json = Json {
            prettyPrint = true
            encodeDefaults = true
            ignoreUnknownKeys = true
        }

        /** @throws SettingsException if [text] isn't valid settings JSON */
        fun decode(text: String): Settings =
            try {
                json.decodeFromString(serializer(), text).also { it.validate() }
            } catch (e: SerializationException) {
                throw SettingsException("Invalid settings: ${e.message}", e)
            } catch (e: IllegalArgumentException) {
                throw SettingsException("Invalid settings: ${e.message}", e)
            }
    }
}

@Serializable
data class GeneratorSettings(
    val length: Int = 20,
    val lowercase: Boolean = true,
    val uppercase: Boolean = true,
    val digits: Boolean = true,
    val symbols: Boolean = true,
    /** Leave out characters that are easy to mix up, such as `I`, `l`, `1`, `O` and `0`. */
    val avoidAmbiguous: Boolean = false,
) {
    /** The character classes in use; the generator puts at least one character of each into a password. */
    val classes: List<String>
        get() = listOfNotNull(
            LOWERCASE.takeIf { lowercase },
            UPPERCASE.takeIf { uppercase },
            DIGITS.takeIf { digits },
            SYMBOLS.takeIf { symbols },
        ).map { set -> if (avoidAmbiguous) set.filterNot { it in AMBIGUOUS } else set }

    /** @throws IllegalArgumentException with a message for the user */
    fun validate() {
        require(length in MIN_LENGTH..MAX_LENGTH) { "The length must be between $MIN_LENGTH and $MAX_LENGTH." }
        require(lowercase || uppercase || digits || symbols) { "Choose at least one kind of character." }
    }

    companion object {
        const val MIN_LENGTH = 4
        const val MAX_LENGTH = 128
        const val LOWERCASE = "abcdefghijklmnopqrstuvwxyz"
        const val UPPERCASE = "ABCDEFGHIJKLMNOPQRSTUVWXYZ"
        const val DIGITS = "0123456789"

        /** No quotes, backslash, backtick or space, so passwords survive shells and most forms. */
        const val SYMBOLS = "!#$%&()*+,-./:;<=>?@[]^_{|}~"
        const val AMBIGUOUS = "Il1|O0o"
    }
}

class SettingsException(message: String, cause: Throwable? = null) : Exception(message, cause)
