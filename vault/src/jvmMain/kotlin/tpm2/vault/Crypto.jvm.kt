package tpm2.vault

import java.math.BigInteger
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.NamedParameterSpec
import java.security.spec.XECPrivateKeySpec
import java.security.spec.XECPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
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

internal actual fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

internal actual fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray =
    Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256"))
        doFinal(data)
    }

internal actual fun x25519(scalar: ByteArray, u: ByteArray): ByteArray {
    require(scalar.size == 32 && u.size == 32) { "X25519 needs 32-byte inputs" }
    val keys = KeyFactory.getInstance("XDH")
    val private = keys.generatePrivate(XECPrivateKeySpec(NamedParameterSpec.X25519, scalar))
    // u is little-endian; RFC 7748 ignores its top bit.
    val coordinate = u.reversedArray().also { it[0] = (it[0].toInt() and 0x7F).toByte() }
    val public = keys.generatePublic(XECPublicKeySpec(NamedParameterSpec.X25519, BigInteger(1, coordinate)))
    return try {
        KeyAgreement.getInstance("XDH").run {
            init(private)
            doPhase(public, true)
            generateSecret()
        }
    } catch (e: GeneralSecurityException) {
        throw VaultCryptoException("Invalid public key", e)
    }
}

private fun gcm(mode: Int, key: ByteArray, iv: ByteArray, aad: ByteArray): Cipher {
    require(key.size == KEY_SIZE) { "Key must be $KEY_SIZE bytes" }
    require(iv.size == IV_SIZE) { "IV must be $IV_SIZE bytes" }
    return Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        updateAAD(aad)
    }
}

internal actual fun hmac(algorithm: String, key: ByteArray, data: ByteArray): ByteArray =
    Mac.getInstance("Hmac$algorithm").run {
        init(SecretKeySpec(key, "Hmac$algorithm"))
        doFinal(data)
    }
