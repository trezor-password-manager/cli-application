package tpm2.vault

import kotlinx.serialization.Serializable
import kotlin.io.encoding.Base64

/**
 * Public-key encryption of a value to an entry's X25519 key (ECIES): an ephemeral key agreement,
 * HKDF-SHA256, then AES-256-GCM. Anyone can seal to the public key (no device needed); opening needs
 * the entry's private key, which only the Trezor can unwrap.
 */
@Serializable
internal data class SealedValue(
    /** The ephemeral public key, base64. */
    val epk: String,
    val iv: String,
    val data: String,
)

internal object SealedBox {
    private val BASE_POINT = ByteArray(32).also { it[0] = 9 }
    private val INFO = "tpm2 sealed value v2".encodeToByteArray()

    fun publicKey(privateKey: ByteArray): ByteArray = x25519(privateKey, BASE_POINT)

    fun seal(publicKey: ByteArray, plaintext: ByteArray, aad: ByteArray): SealedValue {
        val ephemeral = secureRandomBytes(32)
        try {
            val epk = publicKey(ephemeral)
            val key = key(x25519(ephemeral, publicKey), epk, publicKey)
            val iv = secureRandomBytes(IV_SIZE)
            val data = try {
                aesGcmEncrypt(key, iv, plaintext, aad)
            } finally {
                key.fill(0)
            }
            return SealedValue(Base64.encode(epk), Base64.encode(iv), Base64.encode(data))
        } finally {
            ephemeral.fill(0)
        }
    }

    /** @throws VaultCryptoException if the key is wrong or the data or [aad] were modified */
    fun open(privateKey: ByteArray, publicKey: ByteArray, sealed: SealedValue, aad: ByteArray): ByteArray {
        val epk = Base64.decode(sealed.epk)
        val key = key(x25519(privateKey, epk), epk, publicKey)
        try {
            return aesGcmDecrypt(key, Base64.decode(sealed.iv), Base64.decode(sealed.data), aad)
        } finally {
            key.fill(0)
        }
    }

    private fun key(shared: ByteArray, epk: ByteArray, publicKey: ByteArray): ByteArray =
        try {
            hkdf(shared, salt = epk + publicKey, info = INFO)
        } finally {
            shared.fill(0)
        }

    /** HKDF-SHA256 (RFC 5869) with a single 32-byte output block. */
    internal fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray): ByteArray {
        val prk = hmacSha256(salt, ikm)
        try {
            return hmacSha256(prk, info + byteArrayOf(1))
        } finally {
            prk.fill(0)
        }
    }
}
