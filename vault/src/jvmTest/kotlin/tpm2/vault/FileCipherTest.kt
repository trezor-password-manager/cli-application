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
            val device = FakeDevice()
            val source = dir.resolve("passport.pdf").apply { writeBytes(Random(7).nextBytes(200_000)) }
            AppFolder(dir).createVault(device).use { vault ->
                val folder = AppFolder(dir).vault(vault.id)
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
    fun aFileKnowsWhereItCameFromAndWhetherItChanged() {
        val dir = Files.createTempDirectory("tpm2-test")
        try {
            val device = FakeDevice()
            val source = dir.resolve("work/.env").apply { parent.createDirectories(); writeText("KEY=1\n") }
            AppFolder(dir.resolve("data")).createVault(device).use { vault ->
                val folder = AppFolder(dir.resolve("data")).vault(vault.id)
                val file = vault.importFile(folder, source)
                assertEquals(source.toAbsolutePath().normalize().toString(), file.path)
                assertEquals(64, file.sha256!!.length, "hex")
                assertEquals(sha256Of(source), file.sha256)
                assertEquals(FileStatus.SAME, fileStatus(file))

                source.writeText("KEY=2\n")
                assertEquals(FileStatus.CHANGED, fileStatus(file), "by content")
                val before = device.confirmations
                val updated = vault.reimportFile(folder, file.id)
                assertEquals(before, device.confirmations, "importing again needs no confirmation")
                assertNotEquals(file.id, updated.id, "new content, new ID: synced contents are never rewritten")
                assertEquals(listOf(updated.id), vault.files.map { it.id })
                assertFalse(folder.encryptedFile(file.id).exists(), "the old content is deleted")
                assertEquals(FileStatus.SAME, fileStatus(updated))

                source.deleteExisting()
                assertEquals(FileStatus.MISSING, fileStatus(updated))
                assertEquals(source.toAbsolutePath().normalize(), vault.restoreFile(folder, updated.id))
                assertEquals("KEY=2\n", source.readText())
                assertEquals(before + 1, device.confirmations, "restoring decrypts: confirm once")

                val other = dir.resolve("other.env").apply { writeText("KEY=3\n") }
                val elsewhere = vault.reimportFile(folder, updated.id, other)
                assertEquals(other.toAbsolutePath().normalize().toString(), elsewhere.path, "imported from elsewhere: that's its place now")
                assertEquals(".env", elsewhere.name, "the name stays")
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun failedExportLeavesNothingBehind() {
        val dir = Files.createTempDirectory("tpm2-test")
        try {
            val source = dir.resolve("a.txt").apply { writeText("hello") }
            AppFolder(dir).createVault(FakeDevice()).use { vault ->
                val folder = AppFolder(dir).vault(vault.id)
                val file = vault.importFile(folder, source)
                folder.encryptedFile(file.id).writeBytes(byteArrayOf(1, 2, 3)) // damaged
                val target = dir.resolve("restored.txt")
                assertFailsWith<VaultCryptoException> { vault.exportFile(folder, file.id, target) }
                assertFalse(target.exists())
                assertEquals(listOf("changes", "files", "vault.tpm2"), folder.path.listDirectoryEntries().map { it.name }.sorted())
                assertEquals(listOf("a.txt", "vaults"), dir.listDirectoryEntries().map { it.name }.sorted())
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun aCancelledImportLeavesNothingBehind() {
        val dir = Files.createTempDirectory("tpm2-test")
        try {
            val source = dir.resolve("big.bin").apply { writeBytes(ByteArray(1_000_000)) }
            AppFolder(dir).createVault(FakeDevice()).use { vault ->
                val folder = AppFolder(dir).vault(vault.id)
                assertFailsWith<IllegalStateException> {
                    vault.importFile(folder, source) { done -> if (done > 200_000) error("cancelled") }
                }
                assertTrue(vault.files.isEmpty())
                assertEquals(emptyList(), folder.filesDir.listDirectoryEntries().map { it.name })
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
