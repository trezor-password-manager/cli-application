package tpm2.vault

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.*
import kotlin.io.encoding.Base64

/**
 * An unlocked vault: the entry list is decrypted; every entry's passwords and notes are still sealed
 * to the entry's own key pair, whose private key only the device can unwrap.
 *
 * Every change is written to [storage] immediately, as a new encrypted change record; nothing is
 * overwritten. The vault is all its records merged (see [VaultContent.merge]), so copies of a vault
 * kept on several computers or in the cloud are synced just by copying the records they lack, and
 * never conflict. [squash] folds the records into one snapshot now and then.
 *
 * Every change to an entry adds a version. Adding entries and versions needs no confirmation on the
 * device. Revealing an entry needs one and shows its whole history.
 *
 * Close it when done to wipe the vault key from memory.
 */
class Vault private constructor(
    private val storage: VaultStorage,
    private val device: DeviceCipher,
    /** Random and permanent; names the vault's folder. */
    val id: String,
    private var header: VaultHeader,
    private val fingerprintSlot: WrappedKey,
    private val vaultKey: ByteArray,
) : AutoCloseable {
    private var content = VaultContent()
    /** The merged content as it is now (for tests and the log). */
    internal val currentContent: VaultContent get() = content
    private var fingerprintKey: ByteArray? = null
    private val author: String? by lazy { device.deviceHint()?.id }

    /** The records merged into [content], by blob name. */
    private val loaded = mutableSetOf<String>()

    /** The latest time used, so that changes made here sort after every change seen (a hybrid clock). */
    private var clock = 0L

    /** Records that couldn't be decrypted (damaged, or not of this vault), by blob name; they're skipped. */
    val damaged: List<String> get() = damagedNames.toList()
    private val damagedNames = mutableSetOf<String>()

    /** Called after every change is written, e.g. to sync it right away. */
    var onCommit: (() -> Unit)? = null

    /** The vault's name, shown before it's unlocked (e.g. to choose between vaults); may be empty. */
    val label: String get() = content.label ?: header.label

    /** The Trezors known to open the vault, of every slot. */
    val devices: List<DeviceHint>
        get() = header.slots.flatMap { it.knownDevices }.distinctBy { it.id }

    /** Renames the vault. Needs no confirmation on the device. */
    fun rename(label: String) {
        val new = label.trim()
        if (new == this.label) return
        val at = now()
        commit(VaultContent(label = new, labelAt = at))
        writeHeader(header.copy(label = new, labelAt = at))
    }

    val entries: List<Entry>
        get() = liveEntries().map { it.toEntry() }

    fun entry(id: String): Entry = stored(id).toEntry()

    /** Entries matching [query]; see [EntryQuery] for the syntax. */
    fun search(query: EntryQuery): List<Entry> = entries.filter(query::matches)

    /** Decrypts all versions of an entry. The device asks the user to confirm, once. */
    fun reveal(id: String): Revealed {
        val entry = stored(id)
        vaultLog.info { "vault ${this.id.take(8)}: revealing entry ${Changes.ref(id, entry.current.title)} (${entry.versions.size} versions; confirm on the Trezor)" }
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
        val now = now()
        val stored = entries.mapIndexed { i, e -> newEntry(e, now).also { progress(i + 1) } }
        commit(VaultContent(entries = stored))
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
        val updated = changed(old, title, username, url, publicNote, password, note, now())
            ?.let { if (relabel) relabeled(it, revealed) else it }
            ?: return old.toEntry()
        commit(VaultContent(entries = listOf(updated.delta())))
        return stored(id).toEntry()
    }

    /**
     * Removes an entry with its history. Should it be changed meanwhile on another copy of the vault,
     * the entry comes back when they're synced, with the versions made there.
     */
    fun remove(id: String) {
        val old = stored(id)
        commit(VaultContent(entries = listOf(old.copy(versions = emptyList(), removed = old.versions.map { it.id }.toSet()))))
    }

    /** The encrypted files, in the order they were added. */
    val files: List<FileEntry>
        get() = content.files.filter { !it.removed }.map { it.toFileEntry() }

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
            val now = now()
            val stored = StoredFile(id, name, size, publicNote, now, wrapped, author, at = now)
            commit(VaultContent(files = listOf(stored)))
            return stored.toFileEntry()
        } finally {
            key.fill(0)
        }
    }

    /** Calls [decrypt] with the file's content key. The device asks the user to confirm. */
    fun <T> openFile(id: String, decrypt: (key: ByteArray) -> T): T {
        val file = storedFile(id)
        vaultLog.info { "vault ${this.id.take(8)}: decrypting file ${Changes.ref(id, file.name)} (confirm on the Trezor)" }
        val key = unwrap(file.key)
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
        commit(VaultContent(files = listOf(updated.copy(at = now()))))
        return updated.toFileEntry()
    }

    /** Forgets a file; deleting its encrypted content is up to the caller. */
    fun removeFile(id: String) {
        val old = storedFile(id)
        commit(VaultContent(files = listOf(old.copy(removed = true, at = now()))))
    }

    /**
     * Works out what importing [incoming] would do, without changing anything: which entries are
     * new, which existing ones changed (they get a new version) and which are the same. Entries match
     * by import ID, or else by title (ignoring case) and username when that's unambiguous. Needs no
     * confirmation on the device: changed secrets are spotted by their fingerprints.
     */
    fun planImport(incoming: List<NewEntry>): ImportPlan {
        val live = liveEntries()
        val byImportId = live.filter { it.importId != null }.associateBy { it.importId }
        val byName = live.groupBy { nameKey(it.current.title, it.current.username) }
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
        val now = now()
        val byId = liveEntries().associateBy { it.id }
        val added = mutableListOf<StoredEntry>()
        val changed = mutableListOf<StoredEntry>()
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
                    val version = changed(old, new.title, new.username, new.url, new.publicNote, s.password, s.note, now)
                    val importId = new.importId ?: old.importId
                    if (version != null || importId != old.importId) {
                        changed += (version?.delta() ?: old.copy(versions = emptyList(), removed = emptySet()))
                            .let { if (importId != old.importId) it.copy(importId = importId, importIdAt = now) else it }
                    }
                }
            }
            progress(i + 1)
        }
        if (added.isNotEmpty() || changed.isNotEmpty()) commit(VaultContent(entries = changed + added))
    }

    override fun close() {
        vaultKey.fill(0)
        fingerprintKey?.fill(0)
    }

    private fun liveEntries() = content.entries.filter { it.visible }

    private fun stored(id: String) = content.entries.find { it.id == id && it.visible } ?: throw EntryNotFoundException(id)

    private fun storedFile(id: String) = content.files.find { it.id == id && !it.removed } ?: throw EntryNotFoundException(id)

    /** Only what [changed] (and [relabeled]) added: the new version, and the key if it was re-wrapped. */
    private fun StoredEntry.delta() = copy(versions = listOf(current), removed = emptySet())

    /** Writes [delta] as a new change record and merges it in. */
    private fun commit(delta: VaultContent) {
        val name = "$CHANGES/${recordId()}$CHANGE_SUFFIX"
        storage.write(name, seal(name, delta))
        loaded += name
        val before = content
        content = content.merge(delta)
        vaultLog.info { "vault ${id.take(8)}: wrote $name: ${Changes(before, content)}" }
        onCommit?.invoke()
    }

    /** A time for a change: now, but later than anything seen, even if this computer's clock is behind. */
    private fun now(): Long = maxOf(currentTimeMillis(), clock + 1).also { clock = it }

    private fun seal(name: String, value: VaultContent): ByteArray {
        val iv = secureRandomBytes(IV_SIZE)
        val plaintext = compactJson.encodeToString(VaultContent.serializer(), value).encodeToByteArray()
        return RECORD_MAGIC + iv + aesGcmEncrypt(vaultKey, iv, plaintext, recordAad(id, name))
    }

    /** The record [name], decrypted; `null` (and noted in [damaged]) if it can't be. */
    private fun unseal(name: String, bytes: ByteArray): VaultContent? = try {
        decryptRecord(vaultKey, id, name, bytes)
    } catch (e: VaultException) {
        damagedNames += name
        null
    }

    /** The names of the records in [storage]. */
    private fun recordNames(): List<String> =
        storage.list(SNAPSHOTS).filter { it.endsWith(SNAPSHOT_SUFFIX) }.map { "$SNAPSHOTS/$it" } +
            storage.list(CHANGES).filter { it.endsWith(CHANGE_SUFFIX) }.map { "$CHANGES/$it" }

    /**
     * Merges in the records written since the vault was opened (or last refreshed) by others, e.g.
     * by a sync, and forgets those that are gone (squashed). Needs no confirmation on the device.
     * Returns whether the content changed.
     */
    fun refresh(): Boolean {
        val before = content
        val names = recordNames()
        val gone = loaded - names.toSet()
        if (gone.isNotEmpty()) vaultLog.info { "vault ${id.take(8)}: ${gone.size} records gone (squashed or deleted elsewhere): ${gone.joinToString()}" }
        loaded.retainAll(names.toSet())
        for (name in names) {
            if (name in loaded || name in damagedNames) continue
            val bytes = storage.read(name) ?: continue
            val record = unseal(name, bytes)
            if (record == null) {
                vaultLog.warn { "vault ${id.take(8)}: skipped $name: it can't be decrypted (damaged, or not of this vault)" }
            } else {
                val previous = content
                content = content.merge(record)
                vaultLog.info { "vault ${id.take(8)}: merged $name: ${Changes(previous, content)}" }
            }
            loaded += name
        }
        clock = maxOf(clock, content.latest())
        storage.read(HEADER)?.let { bytes ->
            runCatching { decodeHeader(bytes) }.getOrNull()?.takeIf { it.id == id }?.let { other ->
                val merged = header.merge(other)
                if (merged != header) vaultLog.info { "vault ${id.take(8)}: header updated (${merged.slots.size} key slots, ${merged.slots.sumOf { it.knownDevices.size }} known Trezors)" }
                header = merged
            }
        }
        return content != before
    }

    /** Whether there are enough records that [squash] is worth it. */
    val squashDue: Boolean
        get() = loaded.count { it.startsWith("$CHANGES/") } >= SQUASH_AFTER || loaded.count { it.startsWith("$SNAPSHOTS/") } > 1

    /**
     * Writes the whole content as one snapshot and deletes the records it replaces (those seen so
     * far; any written meanwhile are kept). Removed entries' history is dropped from the snapshot.
     * Needs no confirmation on the device. Returns whether anything was squashed.
     */
    fun squash(): Boolean {
        refresh()
        val replaced = loaded.toList()
        if (replaced.size <= 1 && replaced.none { it.startsWith("$CHANGES/") }) return false
        val name = "$SNAPSHOTS/${recordId()}$SNAPSHOT_SUFFIX"
        storage.write(name, seal(name, content))
        loaded += name
        for (old in replaced) {
            storage.delete(old)
            loaded -= old
        }
        val changes = replaced.count { it.startsWith("$CHANGES/") }
        vaultLog.info {
            "vault ${id.take(8)}: squashed $changes changes and ${replaced.size - changes} snapshots into $name " +
                "(${content.entries.count { it.visible }} entries, ${content.files.count { !it.removed }} files); deleted: ${replaced.joinToString()}"
        }
        return true
    }

    /** IDs of removed files, whose encrypted content can be deleted wherever it's still around. */
    val removedFiles: List<String> get() = content.files.filter { it.removed }.map { it.id }

    private fun writeHeader(updated: VaultHeader) {
        if (updated == header) return
        storage.write(HEADER, encodeHeader(updated))
        header = updated
    }

    private fun newEntry(new: NewEntry, now: Long): StoredEntry {
        val id = secureRandomBytes(16).toHexString()
        val privateKey = secureRandomBytes(32)
        try {
            val publicKey = SealedBox.publicKey(privateKey)
            val label = entryLabel(new.title, new.username)
            val version = StoredVersion(
                id = newVersionId(),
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
                keyAt = now,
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
                id = newVersionId(),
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
            return entry.copy(key = wrap(privateKey, label), keyAt = entry.current.modified)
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
        val key = fingerprintKey ?: unwrap(fingerprintSlot).also { fingerprintKey = it }
        return hmacSha256(key, "$id\u0000$part\u0000$value".encodeToByteArray()).copyOf(16).toHexString()
    }

    companion object {
        const val FORMAT = "tpm2-vault"
        const val VERSION = 4
        const val KEY_PATH = "m/10016'/0"
        const val VAULT_LABEL = "Unlock password vault?"

        /** The header's blob name. */
        const val HEADER = "vault.tpm2"
        /** Directories of the change records and snapshots, and their names' endings. */
        const val CHANGES = "changes"
        const val SNAPSHOTS = "snapshots"
        const val CHANGE_SUFFIX = ".tpm2c"
        const val SNAPSHOT_SUFFIX = ".tpm2s"
        /** How many change records make a [squash] due. */
        const val SQUASH_AFTER = 32

        /** CipherKeyValue on [KEY_PATH]: no confirmation to wrap, one to unwrap. */
        internal const val TREZOR_CKV = "trezor-ckv"
        /** CipherKeyValue on [KEY_PATH] that never asks. */
        internal const val TREZOR_CKV_SILENT = "trezor-ckv-silent"
        internal const val FINGERPRINT_LABEL = "tpm2 fingerprints"
        internal const val SEED_ID_LABEL = "tpm2 seed id"
        private const val ID_SIZE = 16
        private const val PASSWORD = "password"
        private const val NOTE = "note"
        private val RECORD_MAGIC = byteArrayOf('t'.code.toByte(), '2'.code.toByte(), 'r'.code.toByte(), 1)

        private val json = Json {
            ignoreUnknownKeys = true
            prettyPrint = true
        }
        private val compactJson = Json {
            ignoreUnknownKeys = true
            encodeDefaults = false
        }

        /**
         * Creates an empty vault with a random ID, a random vault key and one key slot for [device].
         * Needs no confirmation on the device.
         */
        fun create(storage: VaultStorage, device: DeviceCipher, label: String = ""): Vault {
            if (storage.read(HEADER) != null) throw VaultExistsException()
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

        /** Reads what a vault's header tells without unlocking it: its ID, label and which devices open it. */
        fun info(storage: VaultStorage): VaultInfo {
            val (version, root) = parseHeader(storage)
            if (version != VERSION && version != 3) return VaultInfo("", version, emptyList())
            val header = decode(VaultHeader.serializer(), root)
            return VaultInfo(
                header.id, version,
                devices = header.slots.flatMap { it.knownDevices }.distinctBy { it.id },
                label = header.label,
                seeds = header.slots.mapNotNull { it.seed }.distinct(),
            )
        }

        /**
         * Two copies of a header (e.g. the local one and a synced one) merged, or `null` if they're
         * not both headers of the same vault in this format.
         */
        fun mergeHeaders(a: ByteArray, b: ByteArray): ByteArray? {
            val first = runCatching { decodeHeader(a) }.getOrNull() ?: return null
            val second = runCatching { decodeHeader(b) }.getOrNull() ?: return null
            if (first.id != second.id || first.check != second.check) return null
            return encodeHeader(first.merge(second))
        }

        /**
         * Unlocks the vault's entry list. The device asks the user to confirm. A format 3 vault is
         * converted on the way (its old file is kept as `vault.tpm2.format3`).
         */
        fun open(storage: VaultStorage, device: DeviceCipher): Vault {
            val (version, root) = parseHeader(storage)
            if (version == 2) throw LegacyVaultException()
            if (version == 3) return migrateFormatThree(storage, device, root)
            if (version != VERSION) throw VaultException("This vault was made by a newer version of tpm2 (format $version). Update tpm2.")
            val header = decode(VaultHeader.serializer(), root)
            val (index, key) = unlock(device, header.id, header.slots) { key -> checkValue(key, header.id) == header.check }
            val vault = Vault(storage, device, header.id, header, header.slots[index].fingerprintKey, key)
            vaultLog.info { "vault ${header.id.take(8)}: unlocked with key slot $index (${device.deviceHint()?.let(::describe) ?: "a Trezor"})" }
            vault.refresh()
            val content = vault.content
            val named = if (content.label != null && content.labelAt >= vault.header.labelAt) {
                vault.header.copy(label = content.label, labelAt = content.labelAt)
            } else {
                vault.header
            }
            vault.writeHeader(named.copy(slots = learned(device, vault.header.slots, index)))
            vaultLog.info {
                "vault ${vault.id.take(8)}: opened: ${vault.content.entries.count { it.visible }} entries, " +
                    "${vault.content.files.count { !it.removed }} files, ${vault.loaded.size} records" +
                    (if (vault.damagedNames.isEmpty()) "" else ", ${vault.damagedNames.size} damaged")
            }
            if (vault.squashDue) vault.squash()
            return vault
        }

        /**
         * Finds the slot that opens with [device] and unwraps its vault key (one confirmation), which
         * [valid] checks. Slots with a seed ID tell without a confirmation whether this Trezor opens
         * them; older ones are tried.
         */
        private fun unlock(device: DeviceCipher, id: String, slots: List<KeySlot>, valid: (ByteArray) -> Boolean): Pair<Int, ByteArray> {
            val hint = device.deviceHint()
            val known = slots.flatMap { it.knownDevices }.distinctBy { it.id }
            val seed = if (slots.any { it.seed != null }) seedId(device) else null
            val candidates = slots.indices.filter { i ->
                val slot = slots[i]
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
                val slot = slots[i]
                when {
                    slot.seed != null -> 0
                    hint != null && slot.knownDevices.any { it.id == hint.id } -> 1
                    else -> 2
                }
            }
            for (index in order) {
                val key = unwrapKey(device, slots[index].key)
                if (valid(key)) return index to key
                key.fill(0)
            }
            throw VaultCryptoException(
                if (order.any { slots[it].seed != null }) "Cannot decrypt the vault: the file is damaged"
                else "Cannot decrypt the vault: a different Trezor, seed or passphrase, or a damaged file" + lastOpened(known),
            )
        }

        /**
         * [slots] with this Trezor remembered in slot [index] (another one with the same seed is
         * added), and the seed ID if the slot didn't have it yet.
         */
        private fun learned(device: DeviceCipher, slots: List<KeySlot>, index: Int): List<KeySlot> {
            val hint = device.deviceHint()
            val slot = slots[index]
            val updated = slot.copy(
                seed = slot.seed ?: seedId(device),
                devices = slot.knownDevices.let { devices -> if (hint == null) devices else devices.filter { it.id != hint.id } + hint },
                device = null,
            )
            return slots.mapIndexed { i, s -> if (i == index) updated else s }
        }

        /**
         * Converts a format 3 vault (one file holding everything) in place: its content becomes the
         * first snapshot, and the old file is kept as `vault.tpm2.format3`. One confirmation.
         */
        private fun migrateFormatThree(storage: VaultStorage, device: DeviceCipher, root: JsonObject): Vault {
            val file = decode(FormatThreeFile.serializer(), root)
            vaultLog.info { "vault ${file.id.take(8)}: converting from format 3 to $VERSION" }
            var content: VaultContent? = null
            val (index, key) = unlock(device, file.id, file.slots) { key ->
                try {
                    val plaintext = aesGcmDecrypt(key, Base64.decode(file.iv), Base64.decode(file.data), "$FORMAT:3:${file.id}".encodeToByteArray())
                    content = json.decodeFromString(VaultContent.serializer(), plaintext.decodeToString())
                    true
                } catch (e: VaultCryptoException) {
                    false
                }
            }
            val header = VaultHeader(FORMAT, VERSION, file.id, file.label, 0, file.slots, checkValue(key, file.id))
            val vault = Vault(storage, device, file.id, header, file.slots[index].fingerprintKey, key)
            val migrated = withIds(content!!).let { if (file.label.isEmpty()) it else it.copy(label = file.label) }
            // The snapshot first, the header last: until then the vault is still format 3.
            val name = "$SNAPSHOTS/${recordId()}$SNAPSHOT_SUFFIX"
            storage.write(name, vault.seal(name, migrated))
            storage.write("$HEADER.format3", storage.read(HEADER)!!)
            storage.write(HEADER, encodeHeader(header.copy(slots = learned(device, file.slots, index))))
            vault.header = decodeHeader(storage.read(HEADER)!!)
            vault.refresh()
            return vault
        }

        /**
         * Gives versions without an ID (from formats 2 and 3) one, derived from the version, so that
         * two copies of the same old vault, converted separately, still merge.
         */
        private fun withIds(content: VaultContent) = content.copy(
            entries = content.entries.map { entry ->
                entry.copy(
                    keyAt = entry.versions.lastOrNull()?.modified ?: entry.created,
                    versions = entry.versions.mapIndexed { i, v ->
                        if (v.id.isNotEmpty()) v
                        else v.copy(id = sha256("${entry.id}|$i|${v.modified}|${v.passwordFingerprint}|${v.noteFingerprint}".encodeToByteArray()).copyOf(8).toHexString())
                    },
                )
            },
            files = content.files.map { if (it.at == 0L) it.copy(at = it.added) else it },
        )

        private fun lastOpened(known: List<DeviceHint>) =
            if (known.isEmpty()) "." else ". It opens with ${known.joinToString(" or ") { describe(it) }}."

        /**
         * Converts a format 2 vault (from [legacy]) to the current format and writes it to the storage
         * [target] gives for the new vault's ID; [legacy] is left as it is. Keeps every entry, file and
         * fingerprint. The device asks the user to confirm once.
         */
        fun migrate(legacy: VaultStorage, device: DeviceCipher, target: (id: String) -> VaultStorage): Vault {
            vaultLog.info { "converting a format 2 vault" }
            val (version, root) = parseHeader(legacy)
            if (version != 2) throw VaultException("Not a format 2 vault")
            val file = decode(LegacyVaultFile.serializer(), root)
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
                return newVault(null, device, vaultKey.copyOf(), fingerprintKey, withIds(content), "", target)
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
                val now = currentTimeMillis()
                val name = label.trim()
                val header = VaultHeader(FORMAT, VERSION, id, name, now, listOf(slot), checkValue(vaultKey, id))
                val vault = Vault(storage ?: target!!(id), device, id, header, slot.fingerprintKey, vaultKey)
                vaultLog.info { "vault ${id.take(8)}: created (${device.deviceHint()?.let(::describe) ?: "a Trezor"})" }
                vault.fingerprintKey = fingerprintKey
                vault.clock = maxOf(now, content.latest())
                vault.commit(content.copy(label = name, labelAt = now))
                vault.storage.write(HEADER, encodeHeader(header))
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

        /** The header's version and its JSON. */
        private fun parseHeader(storage: VaultStorage): Pair<Int, JsonObject> =
            parseHeader(storage.read(HEADER) ?: throw VaultNotFoundException())

        private fun parseHeader(bytes: ByteArray): Pair<Int, JsonObject> {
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

        private fun decodeHeader(bytes: ByteArray): VaultHeader {
            val (version, root) = parseHeader(bytes)
            if (version != VERSION) throw VaultException("Unsupported vault version $version")
            return decode(VaultHeader.serializer(), root)
        }

        private fun encodeHeader(header: VaultHeader): ByteArray =
            json.encodeToString(VaultHeader.serializer(), header).encodeToByteArray()

        private fun <T> decode(serializer: kotlinx.serialization.KSerializer<T>, root: JsonObject): T = try {
            json.decodeFromJsonElement(serializer, root)
        } catch (e: SerializationException) {
            throw VaultException("Damaged vault file", e)
        } catch (e: IllegalArgumentException) {
            throw VaultException("Damaged vault file", e)
        }

        /** Tells whether a vault key is the right one, without anything else to decrypt. */
        private fun checkValue(key: ByteArray, id: String) =
            hmacSha256(key, "tpm2-vault-check:$id".encodeToByteArray()).copyOf(16).toHexString()

        /** A new record's name: the time first, so names sort by when they were written. */
        private fun recordId() = currentTimeMillis().toString(16).padStart(12, '0') + "-" + secureRandomBytes(8).toHexString()

        private fun newVersionId() = secureRandomBytes(8).toHexString()

        /** Binds a record to its vault and its name, so records can't be moved between vaults or renamed. */
        private fun recordAad(id: String, name: String) = "$FORMAT:$VERSION:$id:$name".encodeToByteArray()

        private fun decryptRecord(key: ByteArray, id: String, name: String, bytes: ByteArray): VaultContent {
            val header = RECORD_MAGIC.size + IV_SIZE
            if (bytes.size < header || !bytes.copyOf(RECORD_MAGIC.size).contentEquals(RECORD_MAGIC)) throw VaultException("Not a record")
            val plaintext = aesGcmDecrypt(key, bytes.copyOfRange(RECORD_MAGIC.size, header), bytes.copyOfRange(header, bytes.size), recordAad(id, name))
            return try {
                compactJson.decodeFromString(VaultContent.serializer(), plaintext.decodeToString())
            } catch (e: SerializationException) {
                throw VaultException("Damaged record", e)
            } catch (e: IllegalArgumentException) {
                throw VaultException("Damaged record", e)
            }
        }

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
