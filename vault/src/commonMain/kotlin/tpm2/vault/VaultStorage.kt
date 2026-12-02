package tpm2.vault

/**
 * Where a vault's blobs live, by name: the header [Vault.HEADER] and the encrypted records in
 * [Vault.CHANGES] and [Vault.SNAPSHOTS] (`changes/<id>.tpm2c`, …). Every blob but the header is
 * written once and never changed, which is what lets copies of a vault be synced by copying blobs.
 */
interface VaultStorage {
    /** The blob called [name], or `null` if there's none. */
    fun read(name: String): ByteArray?

    /** Writes a blob. Must be atomic: a crash leaves either the old blob (or none) or the new one. */
    fun write(name: String, data: ByteArray)

    /** Deletes a blob if it exists. */
    fun delete(name: String)

    /** The names of the blobs in directory [dir] (e.g. `changes`), without the directory. */
    fun list(dir: String): List<String>
}
