package tpm2.vault

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.*
import kotlin.test.*

class AppFolderTest {
    private val dir: Path = Files.createTempDirectory("tpm2-test")
    private val folder = AppFolder(dir)
    private val device = FakeDevice()

    @AfterTest
    fun cleanUp() {
        dir.toFile().deleteRecursively()
    }

    @Test
    fun vaultsLiveInFoldersNamedByTheirId() {
        assertEquals(VaultLocation.None, folder.locate())
        val id = folder.createVault(device).use { it.id }
        assertTrue(dir.resolve("vaults/$id/vault.tpm2").exists())
        val found = folder.locate() as VaultLocation.Found
        assertEquals(id, found.folder.id)
        assertEquals(listOf(DeviceHint("dev1", "Trezor 1")), found.folder.info().devices)
        assertEquals(id, folder.open(found, device).use { it.id })
    }

    @Test
    fun severalVaultsNeedASelector() {
        val a = folder.createVault(device).use { it.id }
        val b = folder.createVault(device).use { it.id }
        val e = assertFailsWith<VaultException> { folder.locate() }
        assertTrue(a in e.message!! && b in e.message!!)
        assertEquals(a, (folder.locate(a.take(6)) as VaultLocation.Found).folder.id)
        assertFailsWith<VaultException> { folder.locate("xyz") }
    }

    @Test
    fun formatTwoFolderIsConverted() {
        dir.resolve("vault.tpm2").writeBytes(formatTwoVault(device))
        dir.resolve("files").createDirectories().resolve("cd.tpm2f").writeText("encrypted")
        assertEquals(VaultLocation.Legacy, folder.locate())

        val id = folder.open(VaultLocation.Legacy, device).use { vault ->
            assertEquals(listOf("GitHub"), vault.entries.map { it.title })
            vault.id
        }
        assertEquals("encrypted", dir.resolve("vaults/$id/files/cd.tpm2f").readText(), "files moved along")
        assertFalse(dir.resolve("vault.tpm2").exists())
        assertFalse(dir.resolve("files").exists())
        assertTrue(dir.resolve("vault.tpm2.format2").exists(), "the old file is kept")
        assertEquals(id, (folder.locate() as VaultLocation.Found).folder.id)
    }
}
