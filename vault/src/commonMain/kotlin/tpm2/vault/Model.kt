package tpm2.vault

import kotlinx.serialization.Serializable

/** What an item is: an entry of one of the first three kinds, or an encrypted file. */
enum class ItemKind(val id: String, val title: String, val plural: String) {
    LOGIN("login", "Password", "Passwords"),
    CARD("card", "Card", "Cards"),
    SEED("seed", "Seed", "Seeds"),
    FILE("file", "File", "Files"),
    ;

    /** The words `type:` takes for it. */
    val names: List<String> get() = if (this == LOGIN) listOf("password", "login") else listOf(id)

    companion object {
        /** The kind stored as [id]; `null` (or one this version doesn't know) is a login. */
        fun of(id: String?): ItemKind = entries.find { it.id == id && it != FILE } ?: LOGIN
    }
}

/**
 * The names of the fields cards and seeds keep, public (readable once the vault is open) or secret
 * (sealed with the password).
 */
object ItemFields {
    // A card's public fields.
    const val BRAND = "brand"
    const val HOLDER = "holder"
    const val EXPIRY = "expiry"
    const val LAST4 = "last4"

    // A card's secret fields.
    const val NUMBER = "number"
    const val CVV = "cvv"
    const val PIN = "pin"

    // A seed's public fields.
    const val SCHEME = "scheme"
    const val WORDS = "words"
    const val SHARES = "shares"
    /** Which Trezor (or other wallet) the seed is of: a name for the user, not checked. */
    const val WALLET = "wallet"
    /** "true" if the seed was saved although it doesn't check out (a word or checksum wrong). */
    const val INVALID = "invalid"

    // A seed's secret fields.
    /** The words, one share per line. */
    const val MNEMONIC = "mnemonic"
    const val PASSPHRASE = "passphrase"
}

/**
 * A login's URLs: one per line in its URL field (the same account on several sites). [of] splits
 * them; [joined] is how they're stored: trimmed, blank lines and repeats dropped.
 */
object Urls {
    fun of(text: String): List<String> = text.lines().map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    fun joined(text: String): String = of(text).joinToString("\n")
}

/** An entry's public part (of its latest version), readable once the vault is unlocked. */
data class Entry(
    val id: String,
    val title: String,
    val username: String,
    /** Its URLs, one per line (see [Urls]); [urls] lists them. */
    val url: String,
    /** Free text that isn't secret, e.g. what the account is for; searchable. */
    val publicNote: String,
    val created: Long,
    /** When the latest version was made. */
    val modified: Long,
    /** How many versions the entry has (1 + the number of changes). */
    val versions: Int = 1,
    /** Where the entry was imported from, e.g. `bitwarden:<item id>`; used to match later imports. */
    val importId: String? = null,
    /**
     * Whether the latest version's secrets are sealed to the entry's key, so that revealing them
     * asks the device. Unprotected ones are encrypted only with the vault (readable once it's open).
     */
    val protected: Boolean = true,
    /** An unprotected entry's secret note (searchable); empty for a protected one. */
    val openNote: String = "",
    /**
     * When the entry was last revealed (shown, copied), on any computer; 0: not since read times
     * were recorded. To the nearest [Vault.READ_PRECISION].
     */
    val readAt: Long = 0,
    /** A password (login), a card or a seed; [ItemKind.FILE] only for files shown as entries. */
    val kind: ItemKind = ItemKind.LOGIN,
    /** A card's or seed's public fields (see [ItemFields]). */
    val fields: Map<String, String> = emptyMap(),
    /** In the trash: hidden from the list and search until restored, or deleted for good. */
    val trashed: Boolean = false,
    /** When it was moved to the trash (or out of it); 0: never. */
    val trashedAt: Long = 0,
) {
    /** Its URLs (one per line in [url]). */
    val urls: List<String> get() = Urls.of(url)

    /** Without the note: it may be secret. */
    override fun toString() =
        "Entry(id=$id, kind=$kind, title=$title, username=$username, url=$url, versions=$versions, protected=$protected)"
}

/** An entry to be added, e.g. from an import. */
data class NewEntry(
    val title: String,
    val username: String,
    val url: String,
    val secret: Secret,
    val publicNote: String = "",
    val importId: String? = null,
    /** Seal the secrets to the entry's key (see [Entry.protected]); `null`: as [Vault.protectNew] says. */
    val protected: Boolean? = null,
    val kind: ItemKind = ItemKind.LOGIN,
    /** A card's or seed's public fields (see [ItemFields]); its secret ones are in [Secret.fields]. */
    val fields: Map<String, String> = emptyMap(),
    /** When it was created and last changed where it came from (an import), in ms; `null`: now. */
    val created: Long? = null,
    val modified: Long? = null,
)

/** An entry's secret part. Each reveal must be confirmed on the device. */
data class Secret(
    val password: String,
    val note: String = "",
    /** The TOTP key (`otpauth://` address or base32 secret) for 2-step codes; empty: none. */
    val totp: String = "",
    /** A card's or seed's secret fields (see [ItemFields]). */
    val fields: Map<String, String> = emptyMap(),
) {
    override fun toString() = "Secret(***)"
}

/** An encrypted file's public part, readable once the vault is unlocked. Its content is stored separately. */
data class FileEntry(
    val id: String,
    val name: String,
    /** Size of the original (decrypted) file in bytes. */
    val size: Long,
    /** Free text that isn't secret; searchable. */
    val publicNote: String,
    val added: Long,
    /** The entry it's attached to; `null`: none. */
    val entryId: String? = null,
    /** Where it was imported from (absolute); `null`: not known (imported before this was kept). */
    val path: String? = null,
    /** The SHA-256 of its content, hex; `null`: not known. */
    val sha256: String? = null,
    /** In the trash: hidden until restored, or deleted for good. */
    val trashed: Boolean = false,
)

/** One state of an entry, as revealed. */
data class Version(
    val title: String,
    val username: String,
    val url: String,
    val publicNote: String,
    val modified: Long,
    val secret: Secret,
    /** Whether this version's secrets were sealed to the entry's key. */
    val protected: Boolean = true,
    /** A card's or seed's public fields. */
    val fields: Map<String, String> = emptyMap(),
)

/**
 * An entry's revealed history, oldest version first. Holds the entry's private key (if the device
 * unwrapped it) so that a rename right after the reveal needs no second confirmation; [close] it to
 * wipe the key.
 */
class Revealed internal constructor(
    val entryId: String,
    val versions: List<Version>,
    internal val privateKey: ByteArray?,
    /**
     * How many older, protected versions were left out: revealing only the unprotected versions
     * needs no confirmation (see [Vault.reveal]).
     */
    val protectedLeftOut: Int = 0,
) : AutoCloseable {
    val latest: Version get() = versions.last()

    override fun close() {
        privateKey?.fill(0)
    }
}

/**
 * Identifies a Trezor without asking it anything: its device ID (also its USB serial number) and the
 * label the user gave it. Stored as a hint of which device opens a vault; not secret.
 */
@Serializable
data class DeviceHint(val id: String, val label: String = "")

/**
 * What a vault file tells before it's unlocked: its [label], the Trezors known to open it and the
 * [seeds] (seed IDs, see [Vault.seedId]) whose Trezors can open it.
 */
data class VaultInfo(
    val id: String,
    val version: Int,
    val devices: List<DeviceHint>,
    val label: String = "",
    val seeds: List<String> = emptyList(),
)

/**
 * The vault's header (`vault.tpm2`), not encrypted: what's needed to unlock the vault. The content is
 * in the encrypted records next to it. Copies of the header are merged when syncing (see [merge]).
 */
@Serializable
internal data class VaultHeader(
    val format: String,
    val version: Int,
    /** Random, permanent; names the vault's folder and its sync location. Hex. */
    val id: String,
    /** A copy of the vault's name, shown before it's unlocked; not secret and not authenticated. */
    val label: String = "",
    val labelAt: Long = 0,
    /** The vault key, wrapped once per seed that opens the vault. */
    val slots: List<KeySlot>,
    /** Tells whether an unwrapped vault key is the right one: a keyed hash of the vault ID; hex. */
    val check: String = "",
) {
    /** Both copies' slots (and the Trezors they know), and the newer label. */
    fun merge(other: VaultHeader): VaultHeader {
        require(other.id == id) { "Different vaults" }
        val slots = (slots + other.slots).groupBy { it.seed ?: it.key.value }.map { (_, same) ->
            same.first().copy(devices = same.flatMap { it.knownDevices }.distinctBy { it.id }, device = null)
        }
        val newer = if (other.labelAt > labelAt || (other.labelAt == labelAt && other.label > label)) other else this
        return copy(version = maxOf(version, other.version), slots = slots, label = newer.label, labelAt = newer.labelAt)
    }
}

/**
 * One way of opening the vault: the vault key and the fingerprint key, both wrapped by one seed.
 * Every Trezor with that seed (and passphrase) opens it.
 */
@Serializable
internal data class KeySlot(
    /** The random AES-256 vault key; unwrapping it asks on the device. */
    val key: WrappedKey,
    /** The random HMAC key for secret fingerprints; unwrapping it doesn't ask. */
    val fingerprintKey: WrappedKey,
    /** The seed ID of the Trezors that open this slot (see [Vault.seedId]); `null` in older vaults. */
    val seed: String? = null,
    /** The Trezors that opened this slot, the most recent last. */
    val devices: List<DeviceHint> = emptyList(),
    /** Older vaults kept only the last device; read, never written. */
    val device: DeviceHint? = null,
) {
    val knownDevices: List<DeviceHint> get() = devices.ifEmpty { listOfNotNull(device) }
}

/**
 * A key stored wrapped by the device. [type] says how: [Vault.TREZOR_CKV] is CipherKeyValue on
 * [Vault.KEY_PATH] that asks on decryption; [Vault.TREZOR_CKV_SILENT] never asks. [label] is what the
 * device shows (and part of the derivation); [value] is hex.
 */
@Serializable
internal data class WrappedKey(val type: String, val label: String, val value: String)

/**
 * Decrypted vault content (first layer): the whole of it, or a change to it. Snapshots and change
 * records hold one each; the vault is all of them [merged][VaultContent.merge].
 */
@Serializable
internal data class VaultContent(
    val entries: List<StoredEntry> = emptyList(),
    val files: List<StoredFile> = emptyList(),
    /** The vault's name and when it was set; `null` if this doesn't set it. */
    val label: String? = null,
    val labelAt: Long = 0,
    /** Whether new entries are protected (see [Entry.protected]) and when that was set; `null`: not set here. */
    val protectNew: Boolean? = null,
    val protectNewAt: Long = 0,
)

/** An encrypted file: its content key is stored only wrapped by the device. */
@Serializable
internal data class StoredFile(
    val id: String,
    val name: String,
    val size: Long,
    val publicNote: String = "",
    val added: Long,
    /** The file's AES-256 content key; the label is e.g. "Decrypt passport.pdf?". */
    val key: WrappedKey,
    /** Device ID of the Trezor that added the file (or last renamed it). */
    val author: String? = null,
    /** When this state of the file was made; the latest state wins. */
    val at: Long = 0,
    /** Removed; a removal is final. */
    val removed: Boolean = false,
    /** The entry it's attached to; `null`: none. */
    val entryId: String? = null,
    /** Where it was imported from (absolute). */
    val path: String? = null,
    /** The SHA-256 of its content, hex. */
    val sha256: String? = null,
    /** In the trash (part of the file's state: the latest wins). */
    val trashed: Boolean = false,
) {
    fun toFileEntry() = FileEntry(id, name, size, publicNote, added, entryId, path, sha256, trashed)
}

/**
 * An entry with all its versions. Every version's password and note are sealed to [publicKey]; the
 * matching private key is stored only wrapped by the device, in [key].
 */
@Serializable
internal data class StoredEntry(
    val id: String,
    val created: Long,
    /** The X25519 private key; the label is e.g. "Unlock GitHub for pavel?". */
    val key: WrappedKey,
    /** When [key] was wrapped (under its label); the latest wins. */
    val keyAt: Long = 0,
    /** The X25519 public key; hex. */
    val publicKey: String,
    val importId: String? = null,
    val importIdAt: Long = 0,
    /** Oldest first; the last one is the current state. Empty once removed. */
    val versions: List<StoredVersion>,
    /** IDs of the versions a removal saw: they're gone, versions made meanwhile elsewhere stay. */
    val removed: Set<String> = emptySet(),
    /** When the entry was last revealed; the latest wins. 0: not recorded. */
    val readAt: Long = 0,
    /** [ItemKind.id]; `null`: a login. Set when the entry is made, never changed. */
    val kind: String? = null,
    /** In the trash; with [trashedAt], when it was moved there (or out): the latest wins. */
    val trashed: Boolean = false,
    val trashedAt: Long = 0,
) {
    val current: StoredVersion get() = versions.last()

    /** Whether the entry is there (not removed, or changed elsewhere since). */
    val visible: Boolean get() = versions.isNotEmpty()

    /** [filesAt]: when its attached files last changed (added, renamed, removed): that's a change of the entry too. */
    fun toEntry(filesAt: Long = 0) = Entry(
        id, current.title, current.username, current.url, current.publicNote, created, maxOf(current.modified, filesAt),
        versions.size, importId, protected = current.open == null, openNote = current.open?.note.orEmpty(),
        readAt = readAt, kind = ItemKind.of(kind), fields = current.fields,
        trashed = trashed, trashedAt = trashedAt,
    )
}

@Serializable
internal data class StoredVersion(
    /** Unique within the entry; random. */
    val id: String = "",
    val title: String,
    val username: String = "",
    val url: String = "",
    val publicNote: String = "",
    val modified: Long,
    /** Sealed to the entry's key; `null` in an unprotected version (see [open]). */
    val password: SealedValue? = null,
    val note: SealedValue? = null,
    /** Keyed fingerprints that tell whether a password or note changed without revealing it; hex. */
    val passwordFingerprint: String,
    val noteFingerprint: String,
    /** The TOTP key, sealed like the password; `null`: none (and in versions made before there were any). */
    val totp: SealedValue? = null,
    val totpFingerprint: String? = null,
    /** Device ID of the Trezor in use when the version was made. */
    val author: String? = null,
    /**
     * An unprotected version's secrets, encrypted only by the record (the vault key); `null` in a
     * protected one, whose secrets are sealed in [password], [note], [totp] and [secretFields].
     */
    val open: OpenSecret? = null,
    /** A card's or seed's public fields (see [ItemFields]). */
    val fields: Map<String, String> = emptyMap(),
    /** Its secret fields as JSON, sealed like the password; `null`: none. */
    val secretFields: SealedValue? = null,
    val secretFieldsFingerprint: String? = null,
)

/** An unprotected version's secrets; [totp] empty: none. */
@Serializable
internal data class OpenSecret(
    val password: String,
    val note: String = "",
    val totp: String = "",
    val fields: Map<String, String> = emptyMap(),
) {
    override fun toString() = "OpenSecret(***)"

    fun toSecret() = Secret(password, note, totp, fields)
}
