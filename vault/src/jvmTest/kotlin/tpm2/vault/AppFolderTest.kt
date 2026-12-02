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
    fun vaultsCanBeChosenByLabel() {
        val a = folder.createVault(device, "Personal").use { it.id }
        folder.createVault(device, "Work").close()
        assertEquals(a, (folder.locate("personal") as VaultLocation.Found).folder.id)
        assertEquals("Personal", folder.vault(a).info().label)
    }

    @Test
    fun configRemembersRecentFoldersAndMovesOldSettings() {
        dir.resolve("settings.json").writeText(Settings(privacyMode = false).encode())
        val file = AppConfigFile(dir.resolve("config/config.json"))
        val config = file.load(legacy = folder)
        assertFalse(config.settings.privacyMode, "settings of the data folder are taken over")

        val updated = config.opened("/a", "1").opened("/b", null).opened("/a", null)
        assertEquals(listOf("/a", "/b"), updated.recent.map { it.path })
        assertEquals("1", updated.lastVault("/a"), "a folder keeps its vault until another one is opened")
        file.save(updated)
        assertEquals(updated, file.load())
        assertEquals(AppConfig.MAX_RECENT, (1..20).fold(AppConfig()) { c, i -> c.opened("/$i", null) }.recent.size)

        file.path.writeText("{ broken")
        assertFailsWith<SettingsException> { file.load() }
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
