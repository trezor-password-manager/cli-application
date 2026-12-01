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

/** The outer, unencrypted file envelope. */
@Serializable
internal data class VaultFile(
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

/** An encrypted file: its content key is stored only wrapped by the device under [keyLabel]. */
@Serializable
internal data class StoredFile(
    val id: String,
    val name: String,
    val size: Long,
    val publicNote: String = "",
    val added: Long,
    /** What the device shows when the file is decrypted, e.g. "Decrypt passport.pdf?". */
    val keyLabel: String,
    /** The file's AES-256 content key, wrapped by the device; hex. */
    val wrappedKey: String,
) {
    fun toFileEntry() = FileEntry(id, name, size, publicNote, added)
}

/**
 * An entry with all its versions. Every version's password and note are sealed to [publicKey]; the
 * matching private key is stored only wrapped by the device under [keyLabel].
 */
@Serializable
internal data class StoredEntry(
    val id: String,
    val created: Long,
    /** What the device shows when the private key is unwrapped, e.g. "Unlock GitHub for pavel?". */
    val keyLabel: String,
    /** The X25519 private key, wrapped by the device; hex. */
    val wrappedKey: String,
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
)
