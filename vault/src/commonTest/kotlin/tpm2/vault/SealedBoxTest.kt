package tpm2.vault

import kotlin.test.*

class SealedBoxTest {
    @Test
    fun x25519MatchesRfc7748() {
        val alicePrivate = "77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a".hexToByteArray()
        val bobPrivate = "5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb".hexToByteArray()
        val alicePublic = SealedBox.publicKey(alicePrivate)
        val bobPublic = SealedBox.publicKey(bobPrivate)
        assertEquals("8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a", alicePublic.toHexString())
        assertEquals("de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f", bobPublic.toHexString())
        val shared = "4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742"
        assertEquals(shared, x25519(alicePrivate, bobPublic).toHexString())
        assertEquals(shared, x25519(bobPrivate, alicePublic).toHexString())
    }

    @Test
    fun hkdfMatchesRfc5869() {
        // Test case 1, first 32 bytes of the output (info "f0..f9", one block).
        val okm = SealedBox.hkdf(
            ikm = "0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b".hexToByteArray(),
            salt = "000102030405060708090a0b0c".hexToByteArray(),
            info = "f0f1f2f3f4f5f6f7f8f9".hexToByteArray(),
        )
        assertEquals("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf", okm.toHexString())
    }

    @Test
    fun sealAndOpen() {
        val private = secureRandomBytes(32)
        val public = SealedBox.publicKey(private)
        val sealed = SealedBox.seal(public, "secret".encodeToByteArray(), "aad".encodeToByteArray())
        assertEquals("secret", SealedBox.open(private, public, sealed, "aad".encodeToByteArray()).decodeToString())
        assertFailsWith<VaultCryptoException> { SealedBox.open(private, public, sealed, "other".encodeToByteArray()) }
        assertFailsWith<VaultCryptoException> { SealedBox.open(secureRandomBytes(32), public, sealed, "aad".encodeToByteArray()) }
    }
}
