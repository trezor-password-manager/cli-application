package tpm2.vault

/**
 * Encryption between tpm2 and another program on this computer (the browser extension): an X25519
 * key agreement, HKDF-SHA256, AES-256-GCM, all of which a browser's WebCrypto has. Nothing here
 * touches the vault or the Trezor.
 */
object SecureChannel {
    private val BASE_POINT = ByteArray(32).also { it[0] = 9 }

    /** A key pair: [privateKey] stays here; [publicKey] (32 bytes) is sent. */
    class KeyPair(val privateKey: ByteArray, val publicKey: ByteArray) : AutoCloseable {
        override fun close() = privateKey.fill(0)
    }

    fun keyPair(): KeyPair {
        val private = secureRandomBytes(32)
        return KeyPair(private, x25519(private, BASE_POINT))
    }

    /** The key both sides get: [own] and the other's [peerPublic], bound to [salt] and [info]. */
    fun sharedKey(own: KeyPair, peerPublic: ByteArray, salt: ByteArray, info: String): ByteArray {
        require(peerPublic.size == 32) { "A public key has 32 bytes" }
        val shared = x25519(own.privateKey, peerPublic)
        try {
            require(shared.any { it != 0.toByte() }) { "Not a usable public key" }
            return SealedBox.hkdf(shared, salt, info.encodeToByteArray())
        } finally {
            shared.fill(0)
        }
    }

    /** [plaintext] encrypted with [key]: a fresh IV, and the data with its tag; [aad] is checked too. */
    fun encrypt(key: ByteArray, plaintext: ByteArray, aad: ByteArray): Pair<ByteArray, ByteArray> {
        val iv = secureRandomBytes(IV_SIZE)
        return iv to aesGcmEncrypt(key, iv, plaintext, aad)
    }

    /** @throws VaultCryptoException if the key is wrong, or the data or [aad] were changed */
    fun decrypt(key: ByteArray, iv: ByteArray, data: ByteArray, aad: ByteArray): ByteArray = aesGcmDecrypt(key, iv, data, aad)

    fun randomBytes(size: Int): ByteArray = secureRandomBytes(size)

    fun sha256(data: ByteArray): ByteArray = tpm2.vault.sha256(data)
}
