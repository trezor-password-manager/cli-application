package tpm2.vault

internal const val KEY_SIZE = 32
internal const val IV_SIZE = 12

internal expect fun secureRandomBytes(size: Int): ByteArray

/** AES-256-GCM with a 128-bit tag appended to the ciphertext. */
internal expect fun aesGcmEncrypt(key: ByteArray, iv: ByteArray, plaintext: ByteArray, aad: ByteArray): ByteArray

/** @throws VaultCryptoException if the key is wrong or the data or [aad] were modified */
internal expect fun aesGcmDecrypt(key: ByteArray, iv: ByteArray, ciphertext: ByteArray, aad: ByteArray): ByteArray

internal expect fun currentTimeMillis(): Long
