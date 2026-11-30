package tpm2.vault

import kotlinx.serialization.Serializable

/** An entry's public part, readable once the vault is unlocked. */
data class Entry(
    val id: String,
    val title: String,
    val username: String,
    val url: String,
    /** Free text that isn't secret, e.g. what the account is for; searchable. */
    val publicNote: String,
    val created: Long,
    val modified: Long,
)

/** An entry's secret part. Each reveal must be confirmed on the device. */
@Serializable
data class Secret(val password: String, val note: String = "") {
    override fun toString() = "Secret(***)"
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
internal data class VaultContent(val entries: List<StoredEntry> = emptyList())

@Serializable
internal data class StoredEntry(
    val id: String,
    val title: String,
    val username: String = "",
    val url: String = "",
    val publicNote: String = "",
    val created: Long,
    val modified: Long,
    val secret: SealedSecret,
) {
    fun toEntry() = Entry(id, title, username, url, publicNote, created, modified)
}

/** A [Secret] encrypted with the entry key; the entry key is stored wrapped by the device. */
@Serializable
internal data class SealedSecret(
    val wrappedKey: String,
    val iv: String,
    val data: String,
)
