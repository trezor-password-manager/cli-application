package tpm2.vault

import kotlinx.serialization.Serializable

/** An entry's public part (of its latest version), readable once the vault is unlocked. */
data class Entry(
    val id: String,
    val title: String,
    val username: String,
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
)

/** An entry to be added, e.g. from an import. */
data class NewEntry(
    val title: String,
    val username: String,
    val url: String,
    val secret: Secret,
    val publicNote: String = "",
    val importId: String? = null,
)

/** An entry's secret part. Each reveal must be confirmed on the device. */
data class Secret(val password: String, val note: String = "") {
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
)

/** One state of an entry, as revealed. */
data class Version(
    val title: String,
    val username: String,
    val url: String,
    val publicNote: String,
    val modified: Long,
    val secret: Secret,
)

/**
 * An entry's revealed history, oldest version first. Holds the entry's private key so that a rename
 * right after the reveal needs no second confirmation; [close] it to wipe the key.
 */
class Revealed internal constructor(
    val entryId: String,
    val versions: List<Version>,
    internal val privateKey: ByteArray,
) : AutoCloseable {
    val latest: Version get() = versions.last()

    override fun close() = privateKey.fill(0)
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

/** The outer, unencrypted file envelope. */
@Serializable
internal data class VaultFile(
    val format: String,
    val version: Int,
    /** Random, permanent; names the vault's folder and (later) its sync location. Hex. */
    val id: String,
    /** A name for the vault, shown before it's unlocked; not secret and not authenticated. */
    val label: String = "",
    /** The vault key, wrapped once per way of opening the vault (one per Trezor, later). */
    val slots: List<KeySlot>,
    val iv: String,
    val data: String,
)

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

/** Format 2's envelope: the vault key came straight from the device and a nonce. */
@Serializable
internal data class LegacyVaultFile(
    val format: String,
    val version: Int,
    val nonce: String,
    val iv: String,
    val data: String,
)

/** The decrypted vault (first layer). */
@Serializable
internal data class VaultContent(
    val entries: List<StoredEntry> = emptyList(),
    val files: List<StoredFile> = emptyList(),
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
) {
    fun toFileEntry() = FileEntry(id, name, size, publicNote, added)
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
    /** The X25519 public key; hex. */
    val publicKey: String,
    val importId: String? = null,
    /** Oldest first; the last one is the current state. */
    val versions: List<StoredVersion>,
) {
    val current: StoredVersion get() = versions.last()

    fun toEntry() = Entry(
        id, current.title, current.username, current.url, current.publicNote, created, current.modified,
        versions.size, importId,
    )
}

@Serializable
internal data class StoredVersion(
    val title: String,
    val username: String = "",
    val url: String = "",
    val publicNote: String = "",
    val modified: Long,
    val password: SealedValue,
    val note: SealedValue,
    /** Keyed fingerprints that tell whether a password or note changed without revealing it; hex. */
    val passwordFingerprint: String,
    val noteFingerprint: String,
    /** Device ID of the Trezor in use when the version was made. */
    val author: String? = null,
)
