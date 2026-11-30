package tpm2.vault

import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

private val random = SecureRandom()

internal actual fun secureRandomBytes(size: Int): ByteArray = ByteArray(size).also(random::nextBytes)

internal actual fun aesGcmEncrypt(key: ByteArray, iv: ByteArray, plaintext: ByteArray, aad: ByteArray): ByteArray =
    gcm(Cipher.ENCRYPT_MODE, key, iv, aad).doFinal(plaintext)

internal actual fun aesGcmDecrypt(key: ByteArray, iv: ByteArray, ciphertext: ByteArray, aad: ByteArray): ByteArray =
    try {
        gcm(Cipher.DECRYPT_MODE, key, iv, aad).doFinal(ciphertext)
    } catch (e: GeneralSecurityException) {
        throw VaultCryptoException("Decryption failed", e)
    }

internal actual fun currentTimeMillis(): Long = System.currentTimeMillis()

private fun gcm(mode: Int, key: ByteArray, iv: ByteArray, aad: ByteArray): Cipher {
    require(key.size == KEY_SIZE) { "Key must be $KEY_SIZE bytes" }
    require(iv.size == IV_SIZE) { "IV must be $IV_SIZE bytes" }
    return Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        updateAAD(aad)
    }
}
