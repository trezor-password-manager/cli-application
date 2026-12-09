package tpm2.vault

internal const val KEY_SIZE = 32
internal const val IV_SIZE = 12

internal expect fun secureRandomBytes(size: Int): ByteArray

/** AES-256-GCM with a 128-bit tag appended to the ciphertext. */
internal expect fun aesGcmEncrypt(key: ByteArray, iv: ByteArray, plaintext: ByteArray, aad: ByteArray): ByteArray

/** @throws VaultCryptoException if the key is wrong or the data or [aad] were modified */
internal expect fun aesGcmDecrypt(key: ByteArray, iv: ByteArray, ciphertext: ByteArray, aad: ByteArray): ByteArray

internal expect fun currentTimeMillis(): Long

internal expect fun sha256(data: ByteArray): ByteArray

internal expect fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray

/** X25519 (RFC 7748): the 32-byte little-endian [scalar] times the point with u-coordinate [u]. */
internal expect fun x25519(scalar: ByteArray, u: ByteArray): ByteArray

/** HMAC with [algorithm]: SHA1, SHA256 or SHA512. */
internal expect fun hmac(algorithm: String, key: ByteArray, data: ByteArray): ByteArray
