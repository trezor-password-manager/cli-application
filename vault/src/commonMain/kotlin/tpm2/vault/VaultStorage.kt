package tpm2.vault

/** Where the encrypted vault file lives. */
interface VaultStorage {
    /** The stored vault, or `null` if none exists yet. */
    fun read(): ByteArray?

    /** Replaces the stored vault. Must be atomic: a crash leaves either the old or the new vault. */
    fun write(data: ByteArray)
}
