package tpm2.vault

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlin.io.encoding.Base64

/**
 * An unlocked vault: the entry list is decrypted; every entry's passwords and notes are still sealed
 * to the entry's own key pair, whose private key only the device can unwrap. Changes are written to
 * [storage] immediately.
 *
 * Every change to an entry adds a version; nothing is overwritten. Adding entries and versions needs
 * no confirmation on the device. Revealing an entry needs one and shows its whole history.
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
    private var fingerprintKey: ByteArray? = null

    val entries: List<Entry>
        get() = content.entries.map { it.toEntry() }

    fun entry(id: String): Entry = stored(id).toEntry()

    /** Entries matching [query]; see [EntryQuery] for the syntax. */
    fun search(query: EntryQuery): List<Entry> = entries.filter(query::matches)

    /** Decrypts all versions of an entry. The device asks the user to confirm, once. */
    fun reveal(id: String): Revealed {
        val entry = stored(id)
        val privateKey = unwrap(entry)
        try {
            val publicKey = entry.publicKey.hexToByteArray()
            val versions = entry.versions.map { v ->
                Version(
                    v.title, v.username, v.url, v.publicNote, v.modified,
                    Secret(
                        SealedBox.open(privateKey, publicKey, v.password, aad(id, PASSWORD)).decodeToString(),
                        SealedBox.open(privateKey, publicKey, v.note, aad(id, NOTE)).decodeToString(),
                    ),
                )
            }
            return Revealed(id, versions, privateKey)
        } catch (e: Exception) {
            privateKey.fill(0)
            throw e
        }
    }

    /** Adds an entry. Needs no confirmation on the device. */
    fun add(title: String, username: String, url: String, secret: Secret, publicNote: String = ""): Entry =
        addAll(listOf(NewEntry(title, username, url, secret, publicNote))).single()

    /**
     * Adds many entries and writes the vault once. Needs no confirmation on the device.
     * [progress] gets the number of entries done so far.
     */
    fun addAll(entries: List<NewEntry>, progress: (done: Int) -> Unit = {}): List<Entry> {
        entries.forEach { require(it.title.isNotBlank()) { "Title must not be empty" } }
        val now = currentTimeMillis()
        val stored = entries.mapIndexed { i, e -> newEntry(e, now).also { progress(i + 1) } }
        update(content.entries + stored)
        return stored.map { it.toEntry() }
    }

    /**
     * Changes an entry by adding a version; `null` arguments keep the current value, and if nothing
     * actually changes no version is added. Needs no confirmation on the device, except that a new
     * title or username is shown by the device from then on (the key is re-wrapped under the new
     * label), which needs the entry's private key: from [revealed] if given, otherwise the device
     * asks once. With [relabel] false the device keeps showing the old label.
     */
    fun edit(
        id: String,
        title: String? = null,
        username: String? = null,
        url: String? = null,
        password: String? = null,
        note: String? = null,
        publicNote: String? = null,
        revealed: Revealed? = null,
        relabel: Boolean = true,
    ): Entry {
        val old = stored(id)
        val updated = changed(old, title, username, url, publicNote, password, note, currentTimeMillis())
            ?.let { if (relabel) relabeled(it, revealed) else it }
            ?: return old.toEntry()
        update(content.entries.map { if (it.id == id) updated else it })
        return updated.toEntry()
    }

    fun remove(id: String) {
        stored(id)
        update(content.entries.filter { it.id != id })
    }

    /** The encrypted files, in the order they were added. */
    val files: List<FileEntry>
        get() = content.files.map { it.toFileEntry() }

    fun file(id: String): FileEntry = storedFile(id).toFileEntry()

    /**
     * Adds an encrypted file. Generates the file's content key and calls [encrypt] with the new ID
     * and that key to write the encrypted content; the vault is only updated if that succeeds.
     * Needs no confirmation on the device.
     */
    fun addFile(name: String, size: Long, publicNote: String = "", encrypt: (id: String, key: ByteArray) -> Unit): FileEntry {
        require(name.isNotBlank()) { "The file name must not be empty" }
        val id = secureRandomBytes(16).toHexString()
        val key = secureRandomBytes(KEY_SIZE)
        try {
            val label = fileLabel(name)
            val wrapped = device.cipherKeyValue(KEY_PATH, label, key, encrypt = true, askOnEncrypt = false, askOnDecrypt = true)
            encrypt(id, key)
            val stored = StoredFile(id, name, size, publicNote, currentTimeMillis(), label, wrapped.toHexString())
            updateFiles(content.files + stored)
            return stored.toFileEntry()
        } finally {
            key.fill(0)
        }
    }

    /** Calls [decrypt] with the file's content key. The device asks the user to confirm. */
    fun <T> openFile(id: String, decrypt: (key: ByteArray) -> T): T {
        val file = storedFile(id)
        val key = device.cipherKeyValue(
            KEY_PATH, file.keyLabel, file.wrappedKey.hexToByteArray(),
            encrypt = false, askOnEncrypt = false, askOnDecrypt = true,
        )
        try {
            return decrypt(key)
        } finally {
            key.fill(0)
        }
    }

    /**
     * Renames a file or changes its note. A new name is shown by the device from then on, which
     * re-wraps the content key: the device asks to confirm once.
     */
    fun editFile(id: String, name: String? = null, publicNote: String? = null): FileEntry {
        val old = storedFile(id)
        var updated = old.copy(name = name ?: old.name, publicNote = publicNote ?: old.publicNote)
        require(updated.name.isNotBlank()) { "The file name must not be empty" }
        if (updated == old) return old.toFileEntry()
        val label = fileLabel(updated.name)
        if (label != old.keyLabel) {
            val wrapped = openFile(id) { key ->
                device.cipherKeyValue(KEY_PATH, label, key, encrypt = true, askOnEncrypt = false, askOnDecrypt = true)
            }
            updated = updated.copy(keyLabel = label, wrappedKey = wrapped.toHexString())
        }
        updateFiles(content.files.map { if (it.id == id) updated else it })
        return updated.toFileEntry()
    }

    /** Forgets a file; deleting its encrypted content is up to the caller. */
    fun removeFile(id: String) {
        storedFile(id)
        updateFiles(content.files.filter { it.id != id })
    }

    /**
     * Works out what importing [incoming] would do, without changing anything: which entries are
     * new, which existing ones changed (they get a new version) and which are the same. Entries match
     * by import ID, or else by title (ignoring case) and username when that's unambiguous. Needs no
     * confirmation on the device: changed secrets are spotted by their fingerprints.
     */
    fun planImport(incoming: List<NewEntry>): ImportPlan {
        val byImportId = content.entries.filter { it.importId != null }.associateBy { it.importId }
        val byName = content.entries.groupBy { nameKey(it.current.title, it.current.username) }
        val matched = mutableSetOf<String>()
        val items = incoming.map { new ->
            val match = new.importId?.let { byImportId[it] }
                ?: byName[nameKey(new.title, new.username)]
                    ?.filter { it.importId == null || it.importId == new.importId }
                    ?.singleOrNull()
            if (match == null || !matched.add(match.id)) {
                ImportItem(new, null, ImportAction.ADD)
            } else {
                val s = new.secret
                val differs = changed(match, new.title, new.username, new.url, new.publicNote, s.password, s.note, 0) != null
                ImportItem(new, match.id, if (differs) ImportAction.UPDATE else ImportAction.UNCHANGED)
            }
        }
        return ImportPlan(items)
    }

    /**
     * Carries out [plan] and writes the vault once. Needs no confirmation on the device; updated
     * entries keep the label the device shows. [progress] gets the number of items done so far.
     */
    fun applyImport(plan: ImportPlan, progress: (done: Int) -> Unit = {}) {
        val now = currentTimeMillis()
        val byId = content.entries.associateBy { it.id }.toMutableMap()
        val added = mutableListOf<StoredEntry>()
        plan.items.forEachIndexed { i, item ->
            val new = item.entry
            when (item.action) {
                ImportAction.ADD -> {
                    require(new.title.isNotBlank()) { "Title must not be empty" }
                    added += newEntry(new, now)
                }
                ImportAction.UPDATE, ImportAction.UNCHANGED -> {
                    val old = byId[item.existingId] ?: throw EntryNotFoundException(item.existingId ?: "")
                    val s = new.secret
                    val changed = changed(old, new.title, new.username, new.url, new.publicNote, s.password, s.note, now)
                    byId[old.id] = (changed ?: old).copy(importId = new.importId ?: old.importId)
                }
            }
            progress(i + 1)
        }
        update(content.entries.map { byId.getValue(it.id) } + added)
    }

    override fun close() {
        vaultKey.fill(0)
        fingerprintKey?.fill(0)
    }

    private fun stored(id: String) = content.entries.find { it.id == id } ?: throw EntryNotFoundException(id)

    private fun storedFile(id: String) = content.files.find { it.id == id } ?: throw EntryNotFoundException(id)

    private fun update(entries: List<StoredEntry>) = write(content.copy(entries = entries))

    private fun updateFiles(files: List<StoredFile>) = write(content.copy(files = files))

    private fun write(updated: VaultContent) {
        storage.write(encodeFile(nonce, vaultKey, updated))
        content = updated
    }

    private fun newEntry(new: NewEntry, now: Long): StoredEntry {
        val id = secureRandomBytes(16).toHexString()
        val privateKey = secureRandomBytes(32)
        try {
            val publicKey = SealedBox.publicKey(privateKey)
            val label = entryLabel(new.title, new.username)
            val version = StoredVersion(
                title = new.title,
                username = new.username,
                url = new.url,
                publicNote = new.publicNote,
                modified = now,
                password = SealedBox.seal(publicKey, new.secret.password.encodeToByteArray(), aad(id, PASSWORD)),
                note = SealedBox.seal(publicKey, new.secret.note.encodeToByteArray(), aad(id, NOTE)),
                passwordFingerprint = fingerprint(id, PASSWORD, new.secret.password),
                noteFingerprint = fingerprint(id, NOTE, new.secret.note),
            )
            return StoredEntry(
                id = id,
                created = now,
                keyLabel = label,
                wrappedKey = wrap(privateKey, label),
                publicKey = publicKey.toHexString(),
                importId = new.importId,
                versions = listOf(version),
            )
        } finally {
            privateKey.fill(0)
        }
    }

    /** [old] with a new version holding the changes, or `null` if nothing differs. */
    private fun changed(
        old: StoredEntry, title: String?, username: String?, url: String?, publicNote: String?,
        password: String?, note: String?, now: Long,
    ): StoredEntry? {
        val current = old.current
        val newTitle = title ?: current.title
        require(newTitle.isNotBlank()) { "Title must not be empty" }
        val passwordPrint = password?.let { fingerprint(old.id, PASSWORD, it) }?.takeIf { it != current.passwordFingerprint }
        val notePrint = note?.let { fingerprint(old.id, NOTE, it) }?.takeIf { it != current.noteFingerprint }
        val version = current.copy(
            title = newTitle,
            username = username ?: current.username,
            url = url ?: current.url,
            publicNote = publicNote ?: current.publicNote,
        )
        if (version == current && passwordPrint == null && notePrint == null) return null

        val publicKey = old.publicKey.hexToByteArray()
        return old.copy(
            versions = old.versions + version.copy(
                modified = now,
                password = if (passwordPrint != null) SealedBox.seal(publicKey, password!!.encodeToByteArray(), aad(old.id, PASSWORD)) else current.password,
                passwordFingerprint = passwordPrint ?: current.passwordFingerprint,
                note = if (notePrint != null) SealedBox.seal(publicKey, note!!.encodeToByteArray(), aad(old.id, NOTE)) else current.note,
                noteFingerprint = notePrint ?: current.noteFingerprint,
            ),
        )
    }

    /** Re-wraps the private key if the device label (title or username) changed. */
    private fun relabeled(entry: StoredEntry, revealed: Revealed?): StoredEntry {
        val label = entryLabel(entry.current.title, entry.current.username)
        if (label == entry.keyLabel) return entry
        val privateKey = revealed?.takeIf { it.entryId == entry.id }?.privateKey?.copyOf() ?: unwrap(entry)
        try {
            return entry.copy(keyLabel = label, wrappedKey = wrap(privateKey, label))
        } finally {
            privateKey.fill(0)
        }
    }

    private fun wrap(privateKey: ByteArray, label: String): String =
        device.cipherKeyValue(KEY_PATH, label, privateKey, encrypt = true, askOnEncrypt = false, askOnDecrypt = true)
            .toHexString()

    /** The entry's private key. The device asks the user to confirm. */
    private fun unwrap(entry: StoredEntry): ByteArray {
        val privateKey = device.cipherKeyValue(
            KEY_PATH, entry.keyLabel, entry.wrappedKey.hexToByteArray(),
            encrypt = false, askOnEncrypt = false, askOnDecrypt = true,
        )
        if (!SealedBox.publicKey(privateKey).contentEquals(entry.publicKey.hexToByteArray())) {
            privateKey.fill(0)
            throw VaultCryptoException("The entry's key doesn't match: a different Trezor or a damaged vault")
        }
        return privateKey
    }

    /**
     * A keyed fingerprint of one secret value. The key comes from the device without confirmation
     * (once per session), so fingerprints can only be checked with the device connected.
     */
    private fun fingerprint(id: String, part: String, value: String): String {
        val key = fingerprintKey ?: device.cipherKeyValue(
            KEY_PATH, FINGERPRINT_LABEL, sha256(nonce + "fingerprint".encodeToByteArray()),
            encrypt = true, askOnEncrypt = false, askOnDecrypt = true,
        ).also { fingerprintKey = it }
        return hmacSha256(key, "$id\u0000$part\u0000$value".encodeToByteArray()).copyOf(16).toHexString()
    }

    companion object {
        const val FORMAT = "tpm2-vault"
        const val VERSION = 2
        const val KEY_PATH = "m/10016'/0"
        const val VAULT_LABEL = "Unlock password vault?"
        internal const val FINGERPRINT_LABEL = "tpm2 fingerprints"
        private const val NONCE_SIZE = 32
        private const val PASSWORD = "password"
        private const val NOTE = "note"

        private val json = Json {
            ignoreUnknownKeys = true
            prettyPrint = true
        }

        /** Creates an empty vault. The device asks the user to confirm. */
        fun create(storage: VaultStorage, device: DeviceCipher): Vault {
            if (storage.read() != null) throw VaultExistsException()
            val nonce = secureRandomBytes(NONCE_SIZE)
            val vault = Vault(storage, device, nonce, deriveVaultKey(device, nonce), VaultContent())
            vault.write(VaultContent())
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
            if (file.version == 1) {
                throw VaultException("This vault was made by an early development version (format 1), which can't be opened any more. Create a new vault.")
            }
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

        /** What the device shows when a file is decrypted; long names are shortened. */
        fun fileLabel(name: String) = "Decrypt ${if (name.length <= 40) name else name.take(39) + "…"}?"

        /** What the device shows when an entry is revealed. */
        fun entryLabel(title: String, username: String) =
            if (username.isEmpty()) "Unlock $title?" else "Unlock $title for $username?"

        private fun nameKey(title: String, username: String) = title.trim().lowercase() to username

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

        /** Binds a sealed value to its entry and field, so values can't be swapped around. */
        private fun aad(id: String, part: String) = "tpm2-entry:$id:$part".encodeToByteArray()
    }
}

enum class ImportAction { ADD, UPDATE, UNCHANGED }

/** One imported entry and what importing does with it; [existingId] is the matching entry, if any. */
data class ImportItem(val entry: NewEntry, val existingId: String?, val action: ImportAction)

class ImportPlan(val items: List<ImportItem>) {
    val added: Int get() = items.count { it.action == ImportAction.ADD }
    val updated: Int get() = items.count { it.action == ImportAction.UPDATE }
    val unchanged: Int get() = items.count { it.action == ImportAction.UNCHANGED }
}
