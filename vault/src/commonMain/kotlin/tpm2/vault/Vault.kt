package tpm2.vault

import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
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

    /**
     * Whether new entries are protected (see [Entry.protected]): kept in the vault, the same on every
     * computer. On unless set otherwise.
     */
    val protectNew: Boolean get() = content.protectNew ?: true

    /** Sets [protectNew]. Needs no confirmation on the device. */
    fun setProtectNew(on: Boolean) {
        if (on == protectNew && content.protectNew != null) return
        commit(VaultContent(protectNew = on, protectNewAt = now()))
    }

    val entries: List<Entry>
        get() {
            val filesAt = content.files.filter { it.entryId != null }.groupBy { it.entryId }.mapValues { (_, f) -> f.maxOf { it.at } }
            return liveEntries().map { it.toEntry(filesAt[it.id] ?: 0) }
        }

    fun entry(id: String): Entry = stored(id).let { it.toEntry(filesAt(it.id)) }

    /** When the files attached to an entry last changed (removed ones too); 0 if it has none. */
    private fun filesAt(entryId: String): Long = content.files.filter { it.entryId == entryId }.maxOfOrNull { it.at } ?: 0

    /** Entries matching [query]; see [EntryQuery] for the syntax. */
    fun search(query: EntryQuery): List<Entry> = entries.filter(query::matches)

    /**
     * Decrypts the versions of an entry. If any is protected, the device asks the user to confirm,
     * once, and every version is decrypted. Except when the latest version is unprotected and [all]
     * is false: then only the unprotected versions are, with no confirmation, and
     * [Revealed.protectedLeftOut] tells how many were left out.
     *
     * Records when the entry was read (see [Entry.readAt]), unless it was within [READ_PRECISION].
     */
    fun reveal(id: String, all: Boolean = true): Revealed {
        val entry = stored(id)
        val sealed = entry.versions.count { it.open == null }
        if (sealed == 0 || (!all && entry.current.open != null)) {
            val open = entry.versions.filter { it.open != null }
            vaultLog.info {
                "vault ${this.id.take(8)}: showing unprotected entry ${Changes.ref(id, entry.current.title)} (${open.size} versions" +
                    (if (sealed > 0) ", $sealed protected left out)" else ")")
            }
            markRead(entry, entry)
            return Revealed(id, open.map { it.toVersion(it.open!!.toSecret()) }, null, protectedLeftOut = sealed)
        }
        vaultLog.info { "vault ${this.id.take(8)}: revealing entry ${Changes.ref(id, entry.current.title)} (${entry.versions.size} versions; confirm on the Trezor)" }
        val privateKey = unwrap(entry)
        try {
            val publicKey = entry.publicKey.hexToByteArray()
            val versions = entry.versions.map { v ->
                v.toVersion(
                    v.open?.toSecret() ?: Secret(
                        SealedBox.open(privateKey, publicKey, v.password!!, aad(id, PASSWORD)).decodeToString(),
                        SealedBox.open(privateKey, publicKey, v.note!!, aad(id, NOTE)).decodeToString(),
                        v.totp?.let { SealedBox.open(privateKey, publicKey, it, aad(id, TOTP)).decodeToString() }.orEmpty(),
                        v.secretFields?.let { decodeFields(SealedBox.open(privateKey, publicKey, it, aad(id, FIELDS)).decodeToString()) }.orEmpty(),
                    ),
                )
            }
            // Renamed since the key was wrapped: re-wrapped under the new name now (no extra confirmation).
            val relabeled = if (entry.key.label != entryLabel(entry.current.title, entry.current.username)) {
                runCatching { relabeled(entry, Revealed(id, versions, privateKey)) }
                    .onFailure { vaultLog.warn { "vault ${this.id.take(8)}: couldn't re-wrap the key of ${Changes.ref(id, entry.current.title)}: ${it.message}" } }
                    .getOrDefault(entry)
            } else {
                entry
            }
            markRead(entry, relabeled)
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

    /**
     * The entry's versions, oldest first, with what's public in them only (title, username, URLs,
     * notes, a card's or seed's public fields; each [Version.secret] empty): no confirmation, not
     * recorded as read.
     */
    fun publicHistory(id: String): List<Version> = stored(id).versions.map { it.toVersion(Secret("")) }

    /** Whether the entry's latest version has a TOTP key (2-step codes), without revealing it. */
    fun hasTotp(id: String): Boolean = stored(id).current.totpFingerprint.let { it != null && it != fingerprint(id, TOTP, "") }

    /**
     * Adds an entry, protected unless [protected] is false: a login, or a card or seed with its
     * public [fields] (the secret ones in [Secret.fields]). Needs no confirmation on the device.
     */
    fun add(
        title: String, username: String, url: String, secret: Secret, publicNote: String = "", protected: Boolean = protectNew,
        kind: ItemKind = ItemKind.LOGIN, fields: Map<String, String> = emptyMap(),
    ): Entry {
        require(kind != ItemKind.FILE) { "Files are added with addFile" }
        return addAll(listOf(NewEntry(title, username, url, secret, publicNote, protected = protected, kind = kind, fields = fields))).single()
    }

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
     * actually changes no version is added. The secrets not given are kept sealed as they are: no
     * confirmation on the device. A new title or username is what the device shows from then on:
     * the key is re-wrapped under it right away if [revealed] holds it, otherwise at the next reveal
     * (which unwraps it anyway, so it costs no extra confirmation).
     *
     * [protected] changes whether the new version's secrets are sealed (see [Entry.protected]).
     * Protecting needs no confirmation. Unprotecting needs the current secrets: those not given are
     * taken from [revealed], so reveal the entry first (older versions stay as they were stored).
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
        totp: String? = null,
        protected: Boolean? = null,
        /** A card's or seed's public fields, all of them; `null` keeps them. */
        fields: Map<String, String>? = null,
        /** Its secret fields, all of them; `null` keeps them. */
        secretFields: Map<String, String>? = null,
    ): Entry {
        totp?.let { require(Totp.isValid(it)) { "That's not a TOTP key (an otpauth:// address or a base32 secret)" } }
        val old = stored(id)
        val updated = changed(old, title, username, url, publicNote, password, note, now(), totp?.trim(), protected, revealed, fields, secretFields)
            ?.let { relabeled(it, revealed) }
            ?: return entry(id)
        commit(VaultContent(entries = listOf(updated.delta())))
        return entry(id)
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

    /** The files attached to an entry, in the order they were added. */
    fun attachedFiles(entryId: String): List<FileEntry> = files.filter { it.entryId == entryId && !it.trashed }

    /**
     * Adds an encrypted file. Generates the file's content key and calls [encrypt] with the new ID
     * and that key to write the encrypted content; the vault is only updated if that succeeds.
     * Needs no confirmation on the device. [entryId]: the entry it's attached to; [path]: where it
     * was imported from; [sha256]: its content's SHA-256 (hex).
     */
    fun addFile(
        name: String, size: Long, publicNote: String = "", entryId: String? = null, path: String? = null, sha256: String? = null,
        encrypt: (id: String, key: ByteArray) -> Unit,
    ): FileEntry {
        require(name.isNotBlank()) { "The file name must not be empty" }
        entryId?.let { stored(it) } // it must exist
        val now = now()
        val stored = newFileContent(name, encrypt) { id, wrapped ->
            StoredFile(id, name, size, publicNote, now, wrapped, author, at = now, entryId = entryId, path = path, sha256 = sha256)
        }
        commit(VaultContent(files = listOf(stored)))
        return stored.toFileEntry()
    }

    /**
     * Replaces a file's content (it was imported again): the new content gets a new ID, as encrypted
     * contents are never rewritten (copies of the vault would keep the old one); the old one is
     * removed. Name, note and attachment stay. Needs no confirmation on the device. Deleting the old
     * content is up to the caller.
     */
    fun replaceFile(
        id: String, size: Long, path: String?, sha256: String?, encrypt: (id: String, key: ByteArray) -> Unit,
    ): FileEntry {
        val old = storedFile(id)
        val now = now()
        val stored = newFileContent(old.name, encrypt) { newId, wrapped ->
            old.copy(id = newId, size = size, key = wrapped, author = author, at = now, removed = false, path = path, sha256 = sha256)
        }
        commit(VaultContent(files = listOf(old.copy(removed = true, at = now), stored)))
        return stored.toFileEntry()
    }

    /** A new content key and ID; [encrypt] writes the content with them, then [make] the record. */
    private fun newFileContent(name: String, encrypt: (String, ByteArray) -> Unit, make: (String, WrappedKey) -> StoredFile): StoredFile {
        val id = secureRandomBytes(16).toHexString()
        val key = secureRandomBytes(KEY_SIZE)
        try {
            val wrapped = wrap(key, fileLabel(name))
            encrypt(id, key)
            return make(id, wrapped)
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

    /**
     * Moves entry [id] to the trash ([trash] `false`: out of it again). It's kept whole (its
     * versions, its files); the list and search leave it out while it's there. No Trezor needed.
     */
    fun setTrashed(id: String, trash: Boolean) {
        val old = stored(id)
        if (old.trashed == trash) return
        commit(VaultContent(entries = listOf(old.copy(versions = emptyList(), removed = emptySet(), trashed = trash, trashedAt = now()))))
    }

    /**
     * A fresh start for entry [id], its history purged: a new entry holding only its latest version
     * (its secrets from [revealed], so no confirmation: they're sealed to the new entry's own key),
     * its attached files moved over, and the old entry, history and all, to the trash (where it can
     * be restored, or deleted for good). The new entry.
     */
    fun purgeHistory(id: String, revealed: Revealed): Entry {
        val old = stored(id)
        val current = old.current
        require(revealed.entryId == id && revealed.versions.lastOrNull()?.modified == current.modified) { "Reveal the entry first" }
        val now = now()
        val new = newEntry(
            NewEntry(
                current.title, current.username, current.url, revealed.latest.secret, current.publicNote, old.importId,
                protected = current.open == null, kind = ItemKind.of(old.kind), fields = current.fields,
                created = old.created, modified = current.modified,
            ),
            now,
        ).copy(readAt = old.readAt)
        val files = content.files.filter { it.entryId == id && !it.removed }.map { it.copy(entryId = new.id, at = now) }
        val trashed = old.copy(versions = emptyList(), removed = emptySet(), trashed = true, trashedAt = now)
        commit(VaultContent(entries = listOf(new, trashed), files = files))
        vaultLog.info { "vault ${this.id.take(8)}: entry ${id.take(8)}'s history purged: now ${new.id.take(8)}, the old one in the trash" }
        return entry(new.id)
    }

    /**
     * Saves a copy of the whole vault as a new one named [label], in the storage [target] gives for
     * its new ID: every entry with its history, the trash, the files' records. It has the same vault
     * key and key slots (the same Trezors open it), so nothing is encrypted again by a Trezor: no
     * confirmation. The records are sealed for the new ID. The files' encrypted content is the
     * caller's to copy. The copy, open (close it when done).
     */
    fun copyTo(label: String, target: (id: String) -> VaultStorage): Vault {
        refresh()
        val newId = secureRandomBytes(ID_SIZE).toHexString()
        val now = maxOf(now(), content.latest() + 1)
        val name = label.trim()
        val copyHeader = header.copy(id = newId, label = name, labelAt = now, check = checkValue(vaultKey, newId))
        val copy = Vault(target(newId), device, newId, copyHeader, fingerprintSlot, vaultKey.copyOf())
        copy.fingerprintKey = fingerprintKey?.copyOf()
        copy.clock = now
        val snapshot = "$SNAPSHOTS/${recordId()}$SNAPSHOT_SUFFIX"
        copy.storage.write(snapshot, copy.seal(snapshot, content.copy(label = name, labelAt = now)))
        copy.loaded += snapshot
        copy.content = content.copy(label = name, labelAt = now)
        copy.storage.write(HEADER, encodeHeader(copyHeader))
        vaultLog.info { "vault ${id.take(8)}: saved as ${newId.take(8)} “$name” (${content.entries.count { it.visible }} entries, ${content.files.count { !it.removed }} files)" }
        return copy
    }

    /**
     * Opens the vault in [storage] to read it, if it's a copy of this one (see [copyTo]): it has the
     * same vault key, so no confirmation on the Trezor. `null` if it isn't (another vault, opened by
     * its own key). Nothing is written to it. Close it when done.
     */
    fun openCopy(storage: VaultStorage): Vault? {
        val other = copyHeader(storage) ?: return null
        val copy = Vault(storage, device, other.id, other, fingerprintSlot, vaultKey.copyOf())
        copy.fingerprintKey = fingerprintKey?.copyOf()
        copy.refresh()
        return copy
    }

    /** Whether the vault in [storage] is a copy of this one (see [openCopy]), told by its header alone. */
    fun isCopy(storage: VaultStorage): Boolean = copyHeader(storage) != null

    /** The header in [storage] if it's a copy's: it has this vault key (its check value says so). */
    private fun copyHeader(storage: VaultStorage): VaultHeader? = runCatching {
        val (version, root) = parseHeader(storage)
        if (version != VERSION) return null
        decode(VaultHeader.serializer(), root).takeIf { it.check == checkValue(vaultKey, it.id) }
    }.getOrNull()

    /**
     * What merging [other] (a copy of this vault: [openCopy]) into this one would do: its new,
     * updated and deleted items (see VaultMerge.kt). Changes nothing; no confirmation.
     *
     * Another vault of the same seed ([sameSeed], opened with [openOther]) merges too: its items'
     * keys are the seed's, so they carry over as they are; only their fingerprints are made this
     * vault's ([translated]). Its new items already here by title, username and kind are left out
     * ([MergePlan.alreadyHere]); merged, they keep their IDs, so merging it again matches them.
     */
    fun planMerge(other: Vault): MergePlan {
        refresh()
        other.refresh()
        if (other.vaultKey.contentEquals(vaultKey)) return planMerge(content, other.content, other.id, other.label)
        val there = other.content.copy(entries = other.content.entries.map { translated(it, other) })
        return planMerge(content, there, other.id, other.label, byName = true)
    }

    /**
     * Whether the vault in [storage] (not this one, nor a copy) opens with this vault's seed: its
     * header names the seed (see [seedId]). No confirmation.
     */
    fun sameSeed(storage: VaultStorage): Boolean = runCatching {
        val info = info(storage)
        info.id != id && !isCopy(storage) && seedId(device) in info.seeds
    }.getOrDefault(false)

    /**
     * Opens another vault of the same seed (see [sameSeed]) to read it: its own key, so the Trezor
     * confirms. Nothing is written to it. Close it when done.
     */
    fun openOther(storage: VaultStorage): Vault = openToRead(storage, device)

    /**
     * [entry] of [other] (another vault of the same seed) with this vault's fingerprints: computed
     * again from unprotected versions' secrets; a protected version's empty secrets are known (the
     * other vault's fingerprint of nothing), the rest stay as they are (they never match one made
     * here: a change is seen as one, which it may not be).
     */
    private fun translated(entry: StoredEntry, other: Vault): StoredEntry = entry.copy(
        versions = entry.versions.map { v ->
            val open = v.open
            if (open != null) {
                v.copy(
                    passwordFingerprint = fingerprint(entry.id, PASSWORD, open.password),
                    noteFingerprint = fingerprint(entry.id, NOTE, open.note),
                    totpFingerprint = open.totp.takeIf { it.isNotEmpty() }?.let { fingerprint(entry.id, TOTP, it) },
                    secretFieldsFingerprint = open.fields.takeIf { it.isNotEmpty() }?.let { fingerprint(entry.id, FIELDS, encodeFields(it)) },
                )
            } else {
                fun mapped(part: String, print: String?) =
                    if (print != null && print == other.fingerprint(entry.id, part, "")) fingerprint(entry.id, part, "") else print
                v.copy(
                    passwordFingerprint = mapped(PASSWORD, v.passwordFingerprint)!!,
                    noteFingerprint = mapped(NOTE, v.noteFingerprint)!!,
                    totpFingerprint = mapped(TOTP, v.totpFingerprint),
                    secretFieldsFingerprint = mapped(FIELDS, v.secretFieldsFingerprint),
                )
            }
        },
    )

    /**
     * Merges the [groups] of [plan] into this vault, written once: new items as they are there,
     * updated ones' versions (the latest is the current one), deleted ones to the trash here. The
     * encrypted content of new files ([MergePlan.filesToCopy]) must be here first. No confirmation.
     * How many items were merged.
     */
    fun applyMerge(plan: MergePlan, groups: Set<MergeGroup>): Int {
        clock = maxOf(clock, plan.latest)
        val now = now()
        fun entries(g: MergeGroup) = if (g in groups) plan.entries[g].orEmpty() else emptyList()
        fun files(g: MergeGroup) = if (g in groups) plan.files[g].orEmpty() else emptyList()
        val trashed = entries(MergeGroup.DELETED).map { it.copy(versions = emptyList(), removed = emptySet(), trashed = true, trashedAt = now) }
        val delta = VaultContent(
            entries = entries(MergeGroup.NEW) + entries(MergeGroup.UPDATED) + trashed,
            files = files(MergeGroup.NEW) + files(MergeGroup.UPDATED) + files(MergeGroup.DELETED).map { it.copy(trashed = true, at = now) },
        )
        val count = delta.entries.size + delta.files.size
        if (count == 0) return 0
        commit(delta)
        clock = maxOf(clock, content.latest())
        vaultLog.info {
            "vault ${id.take(8)}: merged from ${plan.fromId.take(8)}: " +
                groups.sorted().joinToString { "${plan.count(it)} ${it.name.lowercase()}" }
        }
        return count
    }

    /** Moves file [id] to the trash ([trash] `false`: out of it again); its content stays. */
    fun setFileTrashed(id: String, trash: Boolean) {
        val old = storedFile(id)
        if (old.trashed == trash) return
        commit(VaultContent(files = listOf(old.copy(trashed = trash, at = now()))))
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
                val differs = changed(match, new.title, new.username, new.url, new.publicNote, s.password, s.note, 0, s.totp.trim(), fields = new.fields, secretFields = s.fields) != null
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
                    val version = changed(old, new.title, new.username, new.url, new.publicNote, s.password, s.note, now, s.totp.trim(), fields = new.fields, secretFields = s.fields)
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

    /**
     * Records that entry [id] was used now (see [Entry.readAt]) without revealing it: its username
     * filled in or copied. Always written, even within [READ_PRECISION], so the one used last is
     * first in the browser's list (a login page in two steps). Never fails: only logged.
     */
    fun markUsed(id: String) {
        val entry = stored(id)
        runCatching { commit(VaultContent(entries = listOf(entry.copy(versions = emptyList(), removed = emptySet(), readAt = now())))) }
            .onFailure { vaultLog.warn { "vault ${this.id.take(8)}: couldn't record that ${Changes.ref(entry.id, entry.current.title)} was used: ${it.message}" } }
    }

    /**
     * Writes that [entry] was read now, with [updated]'s key (re-wrapped under a new name, if it
     * was), unless it was read within [READ_PRECISION] and there's no new key. Never fails the
     * reveal: a write that fails is only logged.
     */
    private fun markRead(entry: StoredEntry, updated: StoredEntry) {
        val relabeled = updated.keyAt != entry.keyAt
        if (!relabeled && currentTimeMillis() - entry.readAt < READ_PRECISION) return
        runCatching { commit(VaultContent(entries = listOf(updated.copy(versions = emptyList(), removed = emptySet(), readAt = now())))) }
            .onFailure { vaultLog.warn { "vault ${id.take(8)}: couldn't record that ${Changes.ref(entry.id, entry.current.title)} was read: ${it.message}" } }
    }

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
        // An import's own dates, if it has them: never later than now, nor created after changed.
        val modified = new.modified?.coerceIn(1, now) ?: now
        val created = new.created?.coerceIn(1, modified) ?: modified
        val id = secureRandomBytes(16).toHexString()
        val privateKey = secureRandomBytes(32)
        try {
            val publicKey = SealedBox.publicKey(privateKey)
            val label = entryLabel(new.title, new.username)
            val version = StoredVersion(
                id = newVersionId(),
                title = new.title,
                username = new.username,
                url = Urls.joined(new.url),
                publicNote = new.publicNote,
                modified = modified,
                passwordFingerprint = "",
                noteFingerprint = "",
                author = author,
                fields = new.fields,
            ).withSecrets(id, publicKey, new.secret, new.protected ?: protectNew)
            return StoredEntry(
                id = id,
                created = created,
                key = wrap(privateKey, label),
                keyAt = now,
                publicKey = publicKey.toHexString(),
                importId = new.importId,
                versions = listOf(version),
                kind = new.kind.takeIf { it != ItemKind.LOGIN }?.id,
            )
        } finally {
            privateKey.fill(0)
        }
    }

    /**
     * [old] with a new version holding the changes, or `null` if nothing differs. [protect] `null`
     * keeps the protection; [revealed] gives the current secrets when unprotecting.
     */
    private fun changed(
        old: StoredEntry, title: String?, username: String?, url: String?, publicNote: String?,
        password: String?, note: String?, now: Long, totp: String? = null,
        protect: Boolean? = null, revealed: Revealed? = null,
        fields: Map<String, String>? = null, secretFields: Map<String, String>? = null,
    ): StoredEntry? {
        val current = old.current
        val newTitle = title ?: current.title
        require(newTitle.isNotBlank()) { "Title must not be empty" }
        val passwordPrint = password?.let { fingerprint(old.id, PASSWORD, it) }?.takeIf { it != current.passwordFingerprint }
        val notePrint = note?.let { fingerprint(old.id, NOTE, it) }?.takeIf { it != current.noteFingerprint }
        val version = current.copy(
            title = newTitle,
            username = username ?: current.username,
            url = url?.let(Urls::joined) ?: current.url,
            publicNote = publicNote ?: current.publicNote,
            fields = fields ?: current.fields,
        )
        val currentFieldsPrint = current.secretFieldsFingerprint ?: fingerprint(old.id, FIELDS, "")
        val fieldsPrint = secretFields?.let { fingerprint(old.id, FIELDS, encodeFields(it)) }?.takeIf { it != currentFieldsPrint }
        val currentTotpPrint = current.totpFingerprint ?: fingerprint(old.id, TOTP, "")
        val totpPrint = totp?.let { fingerprint(old.id, TOTP, it) }?.takeIf { it != currentTotpPrint }
        val wasProtected = current.open == null
        val protected = protect ?: wasProtected
        if (version == current && passwordPrint == null && notePrint == null && totpPrint == null && fieldsPrint == null && protected == wasProtected) return null

        val publicKey = old.publicKey.hexToByteArray()
        if (!protected || !wasProtected) {
            // In the clear before or after: all three secrets are needed, given or the current ones.
            val known = current.open?.toSecret() ?: revealed?.takeIf { it.entryId == old.id && it.latest.protected }?.latest?.secret
            fun <T> value(given: T?, of: (Secret) -> T) =
                given ?: known?.let(of) ?: throw IllegalStateException("Reveal the entry first: unprotecting it needs its secrets")
            val secret = Secret(value(password) { it.password }, value(note) { it.note }, value(totp) { it.totp }, value(secretFields) { it.fields })
            return old.copy(
                versions = old.versions + version.copy(id = newVersionId(), modified = now, author = author)
                    .withSecrets(old.id, publicKey, secret, protected),
            )
        }
        return old.copy(
            versions = old.versions + version.copy(
                id = newVersionId(),
                modified = now,
                author = author,
                password = if (passwordPrint != null) SealedBox.seal(publicKey, password!!.encodeToByteArray(), aad(old.id, PASSWORD)) else current.password,
                passwordFingerprint = passwordPrint ?: current.passwordFingerprint,
                note = if (notePrint != null) SealedBox.seal(publicKey, note!!.encodeToByteArray(), aad(old.id, NOTE)) else current.note,
                noteFingerprint = notePrint ?: current.noteFingerprint,
                totp = if (totpPrint == null) current.totp else totp!!.takeIf { it.isNotEmpty() }?.let { SealedBox.seal(publicKey, it.encodeToByteArray(), aad(old.id, TOTP)) },
                totpFingerprint = if (totpPrint == null) current.totpFingerprint else totp!!.takeIf { it.isNotEmpty() }?.let { totpPrint },
                secretFields = if (fieldsPrint == null) current.secretFields else sealFields(old.id, publicKey, secretFields!!),
                secretFieldsFingerprint = if (fieldsPrint == null) current.secretFieldsFingerprint else secretFields!!.takeIf { it.isNotEmpty() }?.let { fieldsPrint },
            ),
        )
    }

    /** [fields] sealed to the entry's key; `null` if there are none. */
    private fun sealFields(entryId: String, publicKey: ByteArray, fields: Map<String, String>): SealedValue? =
        fields.takeIf { it.isNotEmpty() }?.let { SealedBox.seal(publicKey, encodeFields(it).encodeToByteArray(), aad(entryId, FIELDS)) }

    /** This version as revealed, with [secret]. */
    private fun StoredVersion.toVersion(secret: Secret) =
        Version(title, username, url, publicNote, modified, secret, protected = open == null, fields = fields)

    /**
     * This version with [secret] stored: sealed to [publicKey] if [protected], otherwise in the clear
     * (the record's encryption only); with its fingerprints.
     */
    private fun StoredVersion.withSecrets(entryId: String, publicKey: ByteArray, secret: Secret, protected: Boolean): StoredVersion {
        val totp = secret.totp.trim()
        val prints = copy(
            passwordFingerprint = fingerprint(entryId, PASSWORD, secret.password),
            noteFingerprint = fingerprint(entryId, NOTE, secret.note),
            totpFingerprint = totp.takeIf { it.isNotEmpty() }?.let { fingerprint(entryId, TOTP, it) },
            secretFieldsFingerprint = secret.fields.takeIf { it.isNotEmpty() }?.let { fingerprint(entryId, FIELDS, encodeFields(it)) },
        )
        return if (protected) {
            prints.copy(
                password = SealedBox.seal(publicKey, secret.password.encodeToByteArray(), aad(entryId, PASSWORD)),
                note = SealedBox.seal(publicKey, secret.note.encodeToByteArray(), aad(entryId, NOTE)),
                totp = totp.takeIf { it.isNotEmpty() }?.let { SealedBox.seal(publicKey, it.encodeToByteArray(), aad(entryId, TOTP)) },
                secretFields = sealFields(entryId, publicKey, secret.fields),
                open = null,
            )
        } else {
            prints.copy(
                password = null, note = null, totp = null, secretFields = null,
                open = OpenSecret(secret.password, secret.note, totp, secret.fields),
            )
        }
    }

    /** Re-wraps the private key if the device label (title or username) changed and [revealed] holds the key. */
    private fun relabeled(entry: StoredEntry, revealed: Revealed?): StoredEntry {
        val label = entryLabel(entry.current.title, entry.current.username)
        if (label == entry.key.label) return entry
        val privateKey = revealed?.takeIf { it.entryId == entry.id }?.privateKey?.copyOf() ?: return entry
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
        /** Reading an entry again within this long (ms) isn't recorded again: no record per copy. */
        const val READ_PRECISION = 10 * 60 * 1000L

        /** CipherKeyValue on [KEY_PATH]: no confirmation to wrap, one to unwrap. */
        internal const val TREZOR_CKV = "trezor-ckv"
        /** CipherKeyValue on [KEY_PATH] that never asks. */
        internal const val TREZOR_CKV_SILENT = "trezor-ckv-silent"
        internal const val FINGERPRINT_LABEL = "tpm2 fingerprints"
        internal const val SEED_ID_LABEL = "tpm2 seed id"
        private const val ID_SIZE = 16
        private const val PASSWORD = "password"
        private const val NOTE = "note"
        private const val TOTP = "totp"
        private const val FIELDS = "fields"

        /** Fields as JSON, sorted by name so equal fields give equal fingerprints; "" if none. */
        private fun encodeFields(fields: Map<String, String>): String =
            if (fields.isEmpty()) "" else compactJson.encodeToString(fieldsSerializer, fields.toSortedMap())

        private fun decodeFields(text: String): Map<String, String> =
            if (text.isEmpty()) emptyMap() else compactJson.decodeFromString(fieldsSerializer, text)

        private val fieldsSerializer = MapSerializer(String.serializer(), String.serializer())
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
            if (version != VERSION) return VaultInfo("", version, emptyList())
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

        /** Unlocks a vault to read it: nothing is written (its header, a squash). The device asks the user to confirm. */
        internal fun openToRead(storage: VaultStorage, device: DeviceCipher): Vault {
            val (version, root) = parseHeader(storage)
            if (version != VERSION) throw VaultException("That vault was made by another version of tpm2 (format $version).")
            val header = decode(VaultHeader.serializer(), root)
            val (index, key) = unlock(device, header.id, header.slots) { key -> checkValue(key, header.id) == header.check }
            val vault = Vault(storage, device, header.id, header, header.slots[index].fingerprintKey, key)
            vault.refresh()
            vaultLog.info { "vault ${header.id.take(8)}: opened to read (key slot $index)" }
            return vault
        }

        /** Unlocks the vault's entry list. The device asks the user to confirm. */
        fun open(storage: VaultStorage, device: DeviceCipher): Vault {
            val (version, root) = parseHeader(storage)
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

        private fun lastOpened(known: List<DeviceHint>) =
            if (known.isEmpty()) "." else ". It opens with ${known.joinToString(" or ") { describe(it) }}."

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
            if (version < VERSION) {
                throw VaultException("This vault was made by an early development version (format $version), which can't be opened any more. Create a new vault.")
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
