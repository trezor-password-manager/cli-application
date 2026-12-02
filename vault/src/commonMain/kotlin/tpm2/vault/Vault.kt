package tpm2.vault

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.*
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
    /** Random and permanent; names the vault's folder. */
    val id: String,
    label: String,
    private var slots: List<KeySlot>,
    private val slot: Int,
    private val vaultKey: ByteArray,
    private var content: VaultContent,
) : AutoCloseable {
    private var fingerprintKey: ByteArray? = null
    private val author: String? by lazy { device.deviceHint()?.id }

    /** The vault's name, shown before it's unlocked (e.g. to choose between vaults); may be empty. */
    var label: String = label
        private set

    /** The Trezors known to open the vault, of every slot. */
    val devices: List<DeviceHint>
        get() = slots.flatMap { it.knownDevices }.distinctBy { it.id }

    /** Renames the vault. Needs no confirmation on the device. */
    fun rename(label: String) {
        val new = label.trim()
        if (new == this.label) return
        val old = this.label
        this.label = new
        try {
            write(content)
        } catch (e: Exception) {
            this.label = old
            throw e
        }
    }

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

    /**
     * Whether the entry's latest version has a secret note, told by its fingerprint without revealing
     * it. Needs no confirmation on the device.
     */
    fun hasSecretNote(id: String): Boolean {
        val entry = stored(id)
        return entry.current.noteFingerprint != fingerprint(id, NOTE, "")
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
            val wrapped = wrap(key, fileLabel(name))
            encrypt(id, key)
            val stored = StoredFile(id, name, size, publicNote, currentTimeMillis(), wrapped, author)
            updateFiles(content.files + stored)
            return stored.toFileEntry()
        } finally {
            key.fill(0)
        }
    }

    /** Calls [decrypt] with the file's content key. The device asks the user to confirm. */
    fun <T> openFile(id: String, decrypt: (key: ByteArray) -> T): T {
        val key = unwrap(storedFile(id).key)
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
        if (label != old.key.label) {
            updated = updated.copy(key = openFile(id) { key -> wrap(key, label) }, author = author)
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
        storage.write(encodeFile(id, label, slots, vaultKey, updated))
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
                author = author,
            )
            return StoredEntry(
                id = id,
                created = now,
                key = wrap(privateKey, label),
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
                author = author,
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
        if (label == entry.key.label) return entry
        val privateKey = revealed?.takeIf { it.entryId == entry.id }?.privateKey?.copyOf() ?: unwrap(entry)
        try {
            return entry.copy(key = wrap(privateKey, label))
        } finally {
            privateKey.fill(0)
        }
    }

    private fun wrap(key: ByteArray, label: String) = wrapKey(device, key, label, TREZOR_CKV)

    private fun unwrap(key: WrappedKey) = unwrapKey(device, key)

    /** The entry's private key. The device asks the user to confirm. */
    private fun unwrap(entry: StoredEntry): ByteArray {
        val privateKey = unwrap(entry.key)
        if (!SealedBox.publicKey(privateKey).contentEquals(entry.publicKey.hexToByteArray())) {
            privateKey.fill(0)
            throw VaultCryptoException("The entry's key doesn't match: a different Trezor or a damaged vault")
        }
        return privateKey
    }

    /**
     * A keyed fingerprint of one secret value. The key is unwrapped by the device without
     * confirmation (once per session), so fingerprints can only be checked with the device connected.
     */
    private fun fingerprint(id: String, part: String, value: String): String {
        val key = fingerprintKey ?: unwrap(slots[slot].fingerprintKey).also { fingerprintKey = it }
        return hmacSha256(key, "$id\u0000$part\u0000$value".encodeToByteArray()).copyOf(16).toHexString()
    }

    companion object {
        const val FORMAT = "tpm2-vault"
        const val VERSION = 3
        const val KEY_PATH = "m/10016'/0"
        const val VAULT_LABEL = "Unlock password vault?"
        /** CipherKeyValue on [KEY_PATH]: no confirmation to wrap, one to unwrap. */
        internal const val TREZOR_CKV = "trezor-ckv"
        /** CipherKeyValue on [KEY_PATH] that never asks. */
        internal const val TREZOR_CKV_SILENT = "trezor-ckv-silent"
        internal const val FINGERPRINT_LABEL = "tpm2 fingerprints"
        internal const val SEED_ID_LABEL = "tpm2 seed id"
        private const val ID_SIZE = 16
        private const val PASSWORD = "password"
        private const val NOTE = "note"

        private val json = Json {
            ignoreUnknownKeys = true
            prettyPrint = true
        }

        /**
         * Creates an empty vault with a random ID, a random vault key and one key slot for [device].
         * Needs no confirmation on the device.
         */
        fun create(storage: VaultStorage, device: DeviceCipher, label: String = ""): Vault {
            if (storage.read() != null) throw VaultExistsException()
            return newVault(storage, device, secureRandomBytes(KEY_SIZE), secureRandomBytes(KEY_SIZE), VaultContent(), label)
        }

        /**
         * Like [create], for a vault whose storage depends on its ID (e.g. a folder named by it):
         * [target] gives the storage for the new ID.
         */
        fun create(device: DeviceCipher, label: String = "", target: (id: String) -> VaultStorage): Vault =
            newVault(null, device, secureRandomBytes(KEY_SIZE), secureRandomBytes(KEY_SIZE), VaultContent(), label, target)

        /**
         * Identifies the seed (and passphrase) of the connected Trezor without asking for a
         * confirmation: every Trezor with the same seed and passphrase gives the same ID, others a
         * different one. Derived by the device like the keys, so it can't be computed without it, and
         * it says nothing about the keys themselves. The device must be unlocked (PIN).
         */
        fun seedId(device: DeviceCipher): String {
            val value = device.cipherKeyValue(
                KEY_PATH, SEED_ID_LABEL, ByteArray(32), encrypt = true, askOnEncrypt = false, askOnDecrypt = false,
            )
            return sha256(value).copyOf(16).toHexString()
        }

        /** Reads what a vault file tells without unlocking it: its ID, label and which devices open it. */
        fun info(storage: VaultStorage): VaultInfo {
            val (version, root) = parseEnvelope(storage)
            if (version != VERSION) return VaultInfo("", version, emptyList())
            val file = decodeEnvelope(VaultFile.serializer(), root)
            return VaultInfo(
                file.id, version,
                devices = file.slots.flatMap { it.knownDevices }.distinctBy { it.id },
                label = file.label,
                seeds = file.slots.mapNotNull { it.seed }.distinct(),
            )
        }

        /** Unlocks the vault's entry list. The device asks the user to confirm. */
        fun open(storage: VaultStorage, device: DeviceCipher): Vault {
            val (version, root) = parseEnvelope(storage)
            if (version == 2) throw LegacyVaultException()
            if (version != VERSION) throw VaultException("Unsupported vault version $version")
            val file = decodeEnvelope(VaultFile.serializer(), root)
            val hint = device.deviceHint()
            val known = file.slots.flatMap { it.knownDevices }.distinctBy { it.id }

            // Slots with a seed ID tell without a confirmation whether this Trezor opens them. Older
            // slots don't know theirs: they're tried, and a wrong device yields a wrong key, which the
            // authenticated decryption tells.
            val seed = if (file.slots.any { it.seed != null }) seedId(device) else null
            val candidates = file.slots.indices.filter { i ->
                val slot = file.slots[i]
                slot.key.type == TREZOR_CKV && (slot.seed == null || slot.seed == seed)
            }
            if (candidates.isEmpty()) {
                throw WrongDeviceException(
                    "This Trezor${hint?.let { " (${describe(it)})" } ?: ""} doesn't open the vault: a different seed or passphrase" +
                        lastOpened(known),
                    known,
                )
            }
            val order = candidates.sortedBy { i ->
                val slot = file.slots[i]
                when {
                    slot.seed != null -> 0
                    hint != null && slot.knownDevices.any { it.id == hint.id } -> 1
                    else -> 2
                }
            }
            for (index in order) {
                val slot = file.slots[index]
                val key = unwrapKey(device, slot.key)
                val plaintext = try {
                    aesGcmDecrypt(key, Base64.decode(file.iv), Base64.decode(file.data), vaultAad(file.id))
                } catch (e: VaultCryptoException) {
                    key.fill(0)
                    continue
                }
                val content = json.decodeFromString(VaultContent.serializer(), plaintext.decodeToString())
                // Remember this Trezor (another one with the same seed is added), and the seed ID if
                // the slot didn't have it yet; written right away, so the next open knows.
                val updated = slot.copy(
                    seed = slot.seed ?: seedId(device),
                    devices = slot.knownDevices.let { devices ->
                        if (hint == null) devices else devices.filter { it.id != hint.id } + hint
                    },
                    device = null,
                )
                val slots = file.slots.mapIndexed { i, s -> if (i == index) updated else s }
                val vault = Vault(storage, device, file.id, file.label, slots, index, key, content)
                if (updated != slot) vault.write(content)
                return vault
            }
            throw VaultCryptoException(
                if (order.any { file.slots[it].seed != null }) "Cannot decrypt the vault: the file is damaged"
                else "Cannot decrypt the vault: a different Trezor, seed or passphrase, or a damaged file" + lastOpened(known),
            )
        }

        private fun lastOpened(known: List<DeviceHint>) =
            if (known.isEmpty()) "." else ". It opens with ${known.joinToString(" or ") { describe(it) }}."

        /**
         * Converts a format 2 vault (from [legacy]) to the current format and writes it to the storage
         * [target] gives for the new vault's ID; [legacy] is left as it is. Keeps every entry, file and
         * fingerprint. The device asks the user to confirm once.
         */
        fun migrate(legacy: VaultStorage, device: DeviceCipher, target: (id: String) -> VaultStorage): Vault {
            val (version, root) = parseEnvelope(legacy)
            if (version != 2) throw VaultException("Not a format 2 vault")
            val file = decodeEnvelope(LegacyVaultFile.serializer(), root)
            val nonce = file.nonce.hexToByteArray()
            val vaultKey = device.cipherKeyValue(KEY_PATH, VAULT_LABEL, nonce, encrypt = true, askOnEncrypt = true, askOnDecrypt = true)
            try {
                val plaintext = try {
                    aesGcmDecrypt(vaultKey, Base64.decode(file.iv), Base64.decode(file.data), "$FORMAT:2:${file.nonce}".encodeToByteArray())
                } catch (e: VaultCryptoException) {
                    throw VaultCryptoException("Cannot decrypt the vault: a different Trezor, seed or passphrase, or a damaged file", e)
                }
                // Format 2 derived the fingerprint key; keeping its value keeps the fingerprints valid.
                val fingerprintKey = device.cipherKeyValue(
                    KEY_PATH, FINGERPRINT_LABEL, sha256(nonce + "fingerprint".encodeToByteArray()),
                    encrypt = true, askOnEncrypt = false, askOnDecrypt = true,
                )
                val content = json.decodeFromJsonElement(VaultContent.serializer(), migrateContent(json.parseToJsonElement(plaintext.decodeToString())))
                return newVault(null, device, vaultKey.copyOf(), fingerprintKey, content, "", target)
            } finally {
                vaultKey.fill(0)
            }
        }

        /** Format 2 kept "keyLabel" and "wrappedKey" side by side; now they're one [WrappedKey]. */
        private fun migrateContent(content: JsonElement): JsonElement {
            fun JsonElement.withKey(): JsonObject {
                val obj = jsonObject
                val key = buildJsonObject {
                    put("type", TREZOR_CKV)
                    put("label", obj.getValue("keyLabel"))
                    put("value", obj.getValue("wrappedKey"))
                }
                return JsonObject(obj - "keyLabel" - "wrappedKey" + ("key" to key))
            }
            val obj = content.jsonObject
            return JsonObject(
                obj + listOfNotNull(
                    obj["entries"]?.let { "entries" to JsonArray(it.jsonArray.map { e -> e.withKey() }) },
                    obj["files"]?.let { "files" to JsonArray(it.jsonArray.map { f -> f.withKey() }) },
                ),
            )
        }

        private fun newVault(
            storage: VaultStorage?, device: DeviceCipher, vaultKey: ByteArray, fingerprintKey: ByteArray,
            content: VaultContent, label: String, target: ((String) -> VaultStorage)? = null,
        ): Vault {
            try {
                val id = secureRandomBytes(ID_SIZE).toHexString()
                val slot = KeySlot(
                    key = wrapKey(device, vaultKey, VAULT_LABEL, TREZOR_CKV),
                    fingerprintKey = wrapKey(device, fingerprintKey, FINGERPRINT_LABEL, TREZOR_CKV_SILENT),
                    seed = seedId(device),
                    devices = listOfNotNull(device.deviceHint()),
                )
                val vault = Vault(storage ?: target!!(id), device, id, label.trim(), listOf(slot), 0, vaultKey, content)
                vault.fingerprintKey = fingerprintKey
                vault.write(content)
                return vault
            } catch (e: Exception) {
                vaultKey.fill(0)
                fingerprintKey.fill(0)
                throw e
            }
        }

        /** What the device shows when a file is decrypted; long names are shortened. */
        fun fileLabel(name: String) = "Decrypt ${if (name.length <= 40) name else name.take(39) + "…"}?"

        /** What the device shows when an entry is revealed. */
        fun entryLabel(title: String, username: String) =
            if (username.isEmpty()) "Unlock $title?" else "Unlock $title for $username?"

        fun describe(hint: DeviceHint) = if (hint.label.isNotEmpty()) "Trezor “${hint.label}”" else "Trezor ${hint.id}"

        private fun nameKey(title: String, username: String) = title.trim().lowercase() to username

        private fun wrapKey(device: DeviceCipher, key: ByteArray, label: String, type: String): WrappedKey {
            val value = device.cipherKeyValue(
                KEY_PATH, label, key, encrypt = true, askOnEncrypt = false, askOnDecrypt = type == TREZOR_CKV,
            )
            return WrappedKey(type, label, value.toHexString())
        }

        private fun unwrapKey(device: DeviceCipher, key: WrappedKey): ByteArray {
            val ask = when (key.type) {
                TREZOR_CKV -> true
                TREZOR_CKV_SILENT -> false
                else -> throw VaultException("This vault uses a kind of key this version doesn't know (${key.type}). Update tpm2.")
            }
            return device.cipherKeyValue(
                KEY_PATH, key.label, key.value.hexToByteArray(), encrypt = false, askOnEncrypt = false, askOnDecrypt = ask,
            )
        }

        /** The envelope's version and its JSON. */
        private fun parseEnvelope(storage: VaultStorage): Pair<Int, JsonObject> {
            val bytes = storage.read() ?: throw VaultNotFoundException()
            val root = try {
                json.parseToJsonElement(bytes.decodeToString()) as? JsonObject
            } catch (e: SerializationException) {
                throw VaultException("Not a vault file", e)
            } ?: throw VaultException("Not a vault file")
            if ((root["format"] as? JsonPrimitive)?.contentOrNull != FORMAT) throw VaultException("Not a vault file")
            val version = (root["version"] as? JsonPrimitive)?.intOrNull ?: throw VaultException("Not a vault file")
            if (version == 1) {
                throw VaultException("This vault was made by an early development version (format 1), which can't be opened any more. Create a new vault.")
            }
            return version to root
        }

        private fun <T> decodeEnvelope(serializer: kotlinx.serialization.KSerializer<T>, root: JsonObject): T = try {
            json.decodeFromJsonElement(serializer, root)
        } catch (e: SerializationException) {
            throw VaultException("Damaged vault file", e)
        } catch (e: IllegalArgumentException) {
            throw VaultException("Damaged vault file", e)
        }

        private fun encodeFile(id: String, label: String, slots: List<KeySlot>, key: ByteArray, content: VaultContent): ByteArray {
            val iv = secureRandomBytes(IV_SIZE)
            val plaintext = json.encodeToString(VaultContent.serializer(), content).encodeToByteArray()
            val file = VaultFile(
                format = FORMAT,
                version = VERSION,
                id = id,
                label = label,
                slots = slots,
                iv = Base64.encode(iv),
                data = Base64.encode(aesGcmEncrypt(key, iv, plaintext, vaultAad(id))),
            )
            return json.encodeToString(VaultFile.serializer(), file).encodeToByteArray()
        }

        private fun vaultAad(id: String) = "$FORMAT:$VERSION:$id".encodeToByteArray()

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
