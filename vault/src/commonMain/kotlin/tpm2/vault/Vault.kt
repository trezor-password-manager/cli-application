package tpm2.vault

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlin.io.encoding.Base64

/**
 * An unlocked vault: the entry list is decrypted, every entry's secret is still sealed with its own
 * device-wrapped key. Changes are written to [storage] immediately.
 *
 * Close it when done to wipe the vault key from memory.
 */
class Vault private constructor(
    private val storage: VaultStorage,
    private val device: DeviceCipher,
    private val nonce: ByteArray,
    private val vaultKey: ByteArray,
    private var content: VaultContent,
) : AutoCloseable {

    val entries: List<Entry>
        get() = content.entries.map { it.toEntry() }

    fun entry(id: String): Entry = stored(id).toEntry()

    /** Entries matching [query]; see [EntryQuery] for the syntax. */
    fun search(query: EntryQuery): List<Entry> = entries.filter(query::matches)

    /** Decrypts an entry's secret. The device asks the user to confirm. */
    fun reveal(id: String): Secret = unseal(stored(id))

    /** Adds an entry. Needs no confirmation on the device. */
    fun add(title: String, username: String, url: String, secret: Secret, publicNote: String = ""): Entry {
        require(title.isNotBlank()) { "Title must not be empty" }
        val now = currentTimeMillis()
        val id = secureRandomBytes(16).toHexString()
        val stored = StoredEntry(
            id = id,
            title = title,
            username = username,
            url = url,
            publicNote = publicNote,
            created = now,
            modified = now,
            secret = seal(id, title, username, secret),
        )
        update(content.entries + stored)
        return stored.toEntry()
    }

    /**
     * Changes an entry; `null` arguments keep the current value. The secret is re-sealed when the
     * password, note, title or username changes (the last two are part of the entry key). If the
     * new secret isn't fully given, the current one is revealed first, which needs confirmation.
     */
    fun edit(
        id: String,
        title: String? = null,
        username: String? = null,
        url: String? = null,
        password: String? = null,
        note: String? = null,
        publicNote: String? = null,
    ): Entry {
        val old = stored(id)
        val newTitle = title ?: old.title
        val newUsername = username ?: old.username
        require(newTitle.isNotBlank()) { "Title must not be empty" }

        val labelChanged = newTitle != old.title || newUsername != old.username
        val secret = when {
            password != null && note != null -> Secret(password, note)
            labelChanged || password != null || note != null -> unseal(old).let {
                Secret(password ?: it.password, note ?: it.note)
            }
            else -> null
        }
        val updated = old.copy(
            title = newTitle,
            username = newUsername,
            url = url ?: old.url,
            publicNote = publicNote ?: old.publicNote,
            modified = currentTimeMillis(),
            secret = secret?.let { seal(id, newTitle, newUsername, it) } ?: old.secret,
        )
        update(content.entries.map { if (it.id == id) updated else it })
        return updated.toEntry()
    }

    fun remove(id: String) {
        stored(id)
        update(content.entries.filter { it.id != id })
    }

    override fun close() = vaultKey.fill(0)

    private fun stored(id: String) = content.entries.find { it.id == id } ?: throw EntryNotFoundException(id)

    private fun update(entries: List<StoredEntry>) {
        val updated = VaultContent(entries)
        storage.write(encodeFile(nonce, vaultKey, updated))
        content = updated
    }

    private fun seal(id: String, title: String, username: String, secret: Secret): SealedSecret {
        val entryKey = secureRandomBytes(KEY_SIZE)
        try {
            val wrappedKey = device.cipherKeyValue(
                KEY_PATH, entryLabel(title, username), entryKey,
                encrypt = true, askOnEncrypt = false, askOnDecrypt = true,
            )
            val iv = secureRandomBytes(IV_SIZE)
            val plaintext = json.encodeToString(Secret.serializer(), secret).encodeToByteArray()
            return SealedSecret(
                wrappedKey = wrappedKey.toHexString(),
                iv = Base64.encode(iv),
                data = Base64.encode(aesGcmEncrypt(entryKey, iv, plaintext, entryAad(id))),
            )
        } finally {
            entryKey.fill(0)
        }
    }

    private fun unseal(entry: StoredEntry): Secret {
        val sealed = entry.secret
        val entryKey = device.cipherKeyValue(
            KEY_PATH, entryLabel(entry.title, entry.username), sealed.wrappedKey.hexToByteArray(),
            encrypt = false, askOnEncrypt = false, askOnDecrypt = true,
        )
        try {
            val plaintext = aesGcmDecrypt(
                entryKey, Base64.decode(sealed.iv), Base64.decode(sealed.data), entryAad(entry.id),
            )
            return json.decodeFromString(Secret.serializer(), plaintext.decodeToString())
        } finally {
            entryKey.fill(0)
        }
    }

    companion object {
        const val FORMAT = "tpm2-vault"
        const val VERSION = 1
        const val KEY_PATH = "m/10016'/0"
        const val VAULT_LABEL = "Unlock password vault?"
        private const val NONCE_SIZE = 32

        private val json = Json {
            ignoreUnknownKeys = true
            prettyPrint = true
        }

        /** Creates an empty vault. The device asks the user to confirm. */
        fun create(storage: VaultStorage, device: DeviceCipher): Vault {
            if (storage.read() != null) throw VaultExistsException()
            val nonce = secureRandomBytes(NONCE_SIZE)
            val vault = Vault(storage, device, nonce, deriveVaultKey(device, nonce), VaultContent())
            vault.update(emptyList())
            return vault
        }

        /** Unlocks the vault's entry list. The device asks the user to confirm. */
        fun open(storage: VaultStorage, device: DeviceCipher): Vault {
            val bytes = storage.read() ?: throw VaultNotFoundException()
            val file = try {
                json.decodeFromString(VaultFile.serializer(), bytes.decodeToString())
            } catch (e: SerializationException) {
                throw VaultException("Not a vault file", e)
            } catch (e: IllegalArgumentException) {
                throw VaultException("Not a vault file", e)
            }
            if (file.format != FORMAT) throw VaultException("Not a vault file")
            if (file.version != VERSION) throw VaultException("Unsupported vault version ${file.version}")

            val nonce = file.nonce.hexToByteArray()
            val key = deriveVaultKey(device, nonce)
            val plaintext = try {
                aesGcmDecrypt(key, Base64.decode(file.iv), Base64.decode(file.data), vaultAad(nonce))
            } catch (e: VaultCryptoException) {
                key.fill(0)
                throw VaultCryptoException(
                    "Cannot decrypt the vault: a different Trezor, seed or passphrase, or a damaged file", e,
                )
            }
            val content = json.decodeFromString(VaultContent.serializer(), plaintext.decodeToString())
            return Vault(storage, device, nonce, key, content)
        }

        /** What the device shows when an entry's secret is revealed; it is part of the entry key. */
        fun entryLabel(title: String, username: String) =
            if (username.isEmpty()) "Unlock $title?" else "Unlock $title for $username?"

        private fun deriveVaultKey(device: DeviceCipher, nonce: ByteArray) = device.cipherKeyValue(
            KEY_PATH, VAULT_LABEL, nonce, encrypt = true, askOnEncrypt = true, askOnDecrypt = true,
        )

        private fun encodeFile(nonce: ByteArray, key: ByteArray, content: VaultContent): ByteArray {
            val iv = secureRandomBytes(IV_SIZE)
            val plaintext = json.encodeToString(VaultContent.serializer(), content).encodeToByteArray()
            val file = VaultFile(
                format = FORMAT,
                version = VERSION,
                nonce = nonce.toHexString(),
                iv = Base64.encode(iv),
                data = Base64.encode(aesGcmEncrypt(key, iv, plaintext, vaultAad(nonce))),
            )
            return json.encodeToString(VaultFile.serializer(), file).encodeToByteArray()
        }

        private fun vaultAad(nonce: ByteArray) = "$FORMAT:$VERSION:${nonce.toHexString()}".encodeToByteArray()

        private fun entryAad(id: String) = "tpm2-entry:$id".encodeToByteArray()
    }
}
