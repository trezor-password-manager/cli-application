package tpm2.vault

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import kotlin.io.path.*
import kotlin.random.Random
import kotlin.test.*

class FileCipherTest {
    private val key = secureRandomBytes(32)

    private fun encrypt(data: ByteArray, id: String = "ab") =
        ByteArrayOutputStream().also { FileCipher.encrypt(ByteArrayInputStream(data), it, key, id) }.toByteArray()

    private fun decrypt(data: ByteArray, id: String = "ab", key: ByteArray = this.key) =
        ByteArrayOutputStream().also { FileCipher.decrypt(ByteArrayInputStream(data), it, key, id) }.toByteArray()

    @Test
    fun roundTripsAtChunkBoundaries() {
        val chunk = FileCipher.CHUNK_SIZE
        for (size in listOf(0, 1, chunk - 1, chunk, chunk + 1, 3 * chunk, 3 * chunk + 17)) {
            val data = Random(size).nextBytes(size)
            assertContentEquals(data, decrypt(encrypt(data)), "size $size")
        }
    }

    @Test
    fun truncationIsDetected() {
        val encrypted = encrypt(Random(1).nextBytes(3 * FileCipher.CHUNK_SIZE))
        // Dropping whole trailing chunks leaves a valid-looking prefix: the "last chunk" flag catches it.
        val oneChunk = 8 + 7 + FileCipher.CHUNK_SIZE + 16
        assertFailsWith<VaultCryptoException> { decrypt(encrypted.copyOf(oneChunk)) }
        assertFailsWith<VaultCryptoException> { decrypt(encrypted.copyOf(encrypted.size - 1)) }
        assertFailsWith<VaultCryptoException> { decrypt(encrypted.copyOf(10)) }
    }

    @Test
    fun tamperingWrongKeyAndWrongIdAreDetected() {
        val encrypted = encrypt("secret".encodeToByteArray())
        assertFailsWith<VaultCryptoException> { decrypt(encrypted.copyOf().also { it[20] = (it[20] + 1).toByte() }) }
        assertFailsWith<VaultCryptoException> { decrypt(encrypted, key = secureRandomBytes(32)) }
        assertFailsWith<VaultCryptoException> { decrypt(encrypted, id = "cd") }
        assertFailsWith<VaultCryptoException> { decrypt("not encrypted at all".encodeToByteArray()) }
    }

    @Test
    fun importExportAndDeleteThroughTheFolder() {
        val dir = Files.createTempDirectory("tpm2-test")
        try {
            val folder = AppFolder(dir)
            val device = TestDevice()
            val source = dir.resolve("passport.pdf").apply { writeBytes(Random(7).nextBytes(200_000)) }
            Vault.create(folder.vaultStorage(), device).use { vault ->
                val before = device.confirmations
                val file = vault.importFile(folder, source)
                assertEquals(before, device.confirmations, "adding needs no confirmation")
                assertEquals(listOf("passport.pdf"), vault.files.map { it.name })
                assertEquals(200_000, file.size)
                val encrypted = folder.encryptedFile(file.id)
                assertTrue(encrypted.exists())
                assertFalse(encrypted.readBytes().contentEquals(source.readBytes()))
                assertEquals(listOf("${file.id}.tpm2f"), folder.filesDir.listDirectoryEntries().map { it.name }, "only the ID shows")

                val target = dir.resolve("out/copy.pdf")
                vault.exportFile(folder, file.id, target)
                assertEquals(before + 1, device.confirmations, "exporting confirms once")
                assertContentEquals(source.readBytes(), target.readBytes())

                vault.deleteFile(folder, file.id)
                assertTrue(vault.files.isEmpty())
                assertFalse(encrypted.exists())
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun failedExportLeavesNothingBehind() {
        val dir = Files.createTempDirectory("tpm2-test")
        try {
            val folder = AppFolder(dir)
            val source = dir.resolve("a.txt").apply { writeText("hello") }
            Vault.create(folder.vaultStorage(), TestDevice()).use { vault ->
                val file = vault.importFile(folder, source)
                folder.encryptedFile(file.id).writeBytes(byteArrayOf(1, 2, 3)) // damaged
                val target = dir.resolve("restored.txt")
                assertFailsWith<VaultCryptoException> { vault.exportFile(folder, file.id, target) }
                assertFalse(target.exists())
                assertEquals(listOf("a.txt", "files", "vault.tpm2"), dir.listDirectoryEntries().map { it.name }.sorted())
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    /** Like VaultTest's fake Trezor: an invertible transform keyed by label and flags. */
    private class TestDevice : DeviceCipher {
        var confirmations = 0
        override fun cipherKeyValue(path: String, label: String, value: ByteArray, encrypt: Boolean, askOnEncrypt: Boolean, askOnDecrypt: Boolean): ByteArray {
            if (if (encrypt) askOnEncrypt else askOnDecrypt) confirmations++
            val pad = "$path|$label|$askOnEncrypt|$askOnDecrypt".hashCode()
            return ByteArray(value.size) { i -> (value[i].toInt() xor (pad shr (i % 4 * 8)) xor i * 31).toByte() }
        }
    }
}
