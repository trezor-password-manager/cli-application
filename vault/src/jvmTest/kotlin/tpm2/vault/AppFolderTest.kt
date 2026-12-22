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
    fun saveAsCopiesTheWholeVaultWithoutTheTrezor() {
        val source = dir.resolve("scan.pdf").also { it.writeText("scanned") }
        val (originalId, copyId, entryId) = folder.createVault(device, "Personal").use { v ->
            val e = v.add("GitHub", "pavel", "https://github.com", Secret("pw1"))
            v.edit(e.id, password = "pw2")
            v.importFile(folder.vault(v.id), source, entryId = e.id)
            v.add("Old", "", "", Secret("x")).also { v.setTrashed(it.id, true) }
            val before = device.confirmations
            val copyId = v.saveAs(folder, folder.vault(v.id), "Personal copy").use { c ->
                assertEquals("Personal copy", c.label)
                c.id
            }
            assertEquals(before, device.confirmations, "no confirmation on the Trezor")
            Triple(v.id, copyId, e.id)
        }
        assertNotEquals(originalId, copyId)
        assertEquals("Personal copy", folder.vault(copyId).info().label)
        assertEquals("Personal", folder.vault(originalId).info().label, "the original as it was")
        folder.open(VaultLocation.Found(folder.vault(copyId)), device).use { c ->
            assertEquals(listOf("GitHub", "Old"), c.entries.map { it.title }.sorted(), "the trash too")
            assertEquals(listOf("pw1", "pw2"), c.reveal(entryId).versions.map { it.secret.password }, "with its history")
            val file = c.files.single()
            val out = dir.resolve("out.pdf")
            c.exportFile(folder.vault(copyId), file.id, out)
            assertEquals("scanned", out.readText(), "the file's content copied")
            c.edit(entryId, title = "GitHub 2")
        }
        folder.open(VaultLocation.Found(folder.vault(originalId)), device).use { v ->
            assertEquals("GitHub", v.entry(entryId).title, "a change to the copy isn't in the original")
        }
    }

    @Test
    fun aCopyIsMergedBackByGroupsHonouringWhenThingsChanged() {
        folder.createVault(device, "Main").use { main ->
            val here = folder.vault(main.id)
            val a = main.add("Bank", "", "", Secret("pw1")).id
            val b = main.add("Old shop", "", "", Secret("x")).id
            val c = main.add("Mail", "", "", Secret("m1")).id
            val d = main.add("Forum", "", "", Secret("f1")).id
            val copyId = main.saveAs(folder, here, "Laptop").use { copy ->
                copy.edit(a, password = "pw2") // updated there
                copy.add("New site", "", "", Secret("n"))
                copy.importFile(folder.vault(copy.id), dir.resolve("scan.pdf").also { it.writeText("scanned") })
                copy.setTrashed(b, true) // deleted there
                copy.edit(c, password = "m2") // changed there, then here later: kept
                copy.setTrashed(d, true) // trashed there, then changed here later: kept
                copy.id
            }
            Thread.sleep(5)
            main.edit(c, password = "m3")
            main.edit(d, password = "f2")
            val there = folder.vault(copyId)
            val before = device.confirmations
            val plan = main.planMerge(there)!!
            assertEquals("Laptop", plan.fromLabel)
            assertEquals(listOf("New site", "scan.pdf"), plan.items.getValue(MergeGroup.NEW).map { it.title })
            assertEquals(listOf("Bank"), plan.items.getValue(MergeGroup.UPDATED).map { it.title })
            assertEquals(listOf("Old shop"), plan.items.getValue(MergeGroup.DELETED).map { it.title })
            assertEquals(1, plan.kept, "Mail: changed here later")

            assertEquals(3, main.merge(plan, setOf(MergeGroup.NEW, MergeGroup.UPDATED), there, here))
            assertEquals(before, device.confirmations, "no Trezor to plan or merge")
            assertEquals(listOf("pw1", "pw2"), main.reveal(a).versions.map { it.secret.password }, "the history too")
            assertEquals("n", main.reveal(main.entries.single { it.title == "New site" }.id).latest.secret.password)
            val out = dir.resolve("out.pdf")
            main.exportFile(here, main.files.single().id, out)
            assertEquals("scanned", out.readText(), "the file's content copied")
            assertFalse(main.entry(b).trashed, "deleted: not chosen")
            assertEquals("m3", main.reveal(c).latest.secret.password, "the later change stays current")
            assertFalse(main.entry(d).trashed, "changed here after it was trashed there")

            val rest = main.planMerge(there)!!
            assertEquals(listOf(0, 0, 1), MergeGroup.entries.map { rest.count(it) }, "what was merged isn't offered again")
            assertEquals(1, main.merge(rest, setOf(MergeGroup.DELETED), there, here))
            assertTrue(main.entry(b).trashed, "to the trash here")
            assertTrue(main.planMerge(there)!!.empty)
        }
        // Not a copy, and another seed's: it can't be merged.
        val other = folder.createVault(FakeDevice(seed = 2), "Other").use { it.id }
        folder.open(VaultLocation.Found(folder.vaults().first { it.id != other }), device).use { main ->
            assertFalse(main.sameSeed(folder.vault(other).storage()))
            assertNull(main.planMerge(folder.vault(other)))
        }
    }

    @Test
    fun anotherVaultOfTheSameSeedMergesItsItemsAsTheyAre() {
        // Made by another Trezor with the same seed: its own vault key, the same seed's item keys.
        val spare = FakeDevice(seed = 1, hint = DeviceHint("dev2", "Spare"))
        val (otherId, bank, wifi) = folder.createVault(spare, "Spare's").use { o ->
            val there = folder.vault(o.id)
            val gitHub = o.add("GitHub", "pavel", "", Secret("gh-there"))
            val bank = o.add("Bank", "me", "", Secret("pin", note = "codes"), protected = true)
            val wifi = o.add("Wifi", "", "", Secret("wpa"), protected = false)
            o.importFile(there, dir.resolve("gh.txt").also { it.writeText("gh file") }, entryId = gitHub.id)
            o.importFile(there, dir.resolve("bank.txt").also { it.writeText("bank file") }, entryId = bank.id)
            Triple(o.id, bank.id, wifi.id)
        }
        folder.createVault(device, "Main").use { main ->
            val here = folder.vault(main.id)
            val gitHub = main.add("github", "pavel", "", Secret("gh-here")) // the same item, by name
            val other = folder.vault(otherId)
            assertTrue(main.sameSeed(other.storage()))
            assertFalse(main.isCopy(other.storage()))
            val before = device.confirmations
            val plan = main.planMerge(other)!!
            assertEquals(before + 1, device.confirmations, "opening it: its own key")
            assertEquals(listOf("Bank", "bank.txt", "gh.txt", "Wifi"), plan.items.getValue(MergeGroup.NEW).map { it.title })
            assertEquals(1, plan.alreadyHere, "GitHub: already here")
            assertEquals("GitHub", plan.alreadyHereItems.single().title)
            assertTrue("password" in plan.alreadyHereItems.single().differs, plan.alreadyHereItems.single().differs)
            assertEquals(0, plan.onlyHere, "nothing only here: GitHub is there too")
            assertTrue(plan.otherVault)
            assertEquals(4, main.merge(plan, setOf(MergeGroup.NEW), other, here))

            assertEquals(Secret("pin", note = "codes"), main.reveal(bank).latest.secret, "its key is the seed's")
            assertTrue(main.hasSecretNote(bank))
            assertFalse(main.hasSecretNote(wifi), "fingerprints of this vault")
            assertFalse(main.hasTotp(bank))
            main.edit(wifi, password = "wpa") // the same: no new version
            assertEquals(1, main.entry(wifi).versions)
            val ghFile = main.files.single { it.name == "gh.txt" }
            assertEquals(gitHub.id, ghFile.entryId, "attached to the one here")
            val out = dir.resolve("out.txt")
            main.exportFile(here, main.files.single { it.name == "bank.txt" }.id, out)
            assertEquals("bank file", out.readText(), "the file's content copied, its key the seed's")
            assertEquals("gh-here", main.reveal(gitHub.id).latest.secret.password, "the one here as it was")

            // Merged, they keep their IDs: merging again matches them.
            assertTrue(main.planMerge(other)!!.empty)
        }
        folder.open(VaultLocation.Found(folder.vault(otherId)), spare).use { o ->
            assertEquals(3, o.entries.size, "the other vault as it was")
        }
    }

    @Test
    fun purgingAnEntrysHistoryKeepsItsLatestVersionAndFiles() {
        folder.createVault(device).use { v ->
            val e = v.add("GitHub", "pavel", "https://github.com", Secret("pw1", note = "codes"), publicNote = "work")
            v.edit(e.id, password = "pw2")
            v.importFile(folder.vault(v.id), dir.resolve("key.txt").also { it.writeText("k") }, entryId = e.id)
            val fresh = v.purgeHistory(e.id, v.reveal(e.id))
            assertEquals(1, fresh.versions)
            assertEquals("GitHub" to "work", fresh.title to fresh.publicNote)
            assertEquals(Secret("pw2", note = "codes"), v.reveal(fresh.id).latest.secret)
            assertEquals(listOf("key.txt"), v.attachedFiles(fresh.id).map { it.name }, "its files moved over")
            assertTrue(v.entries.single { it.id == e.id }.trashed, "the old one in the trash")
            assertEquals(2, v.entries.single { it.id == e.id }.versions, "with its history")
            assertFailsWith<IllegalArgumentException> { v.purgeHistory(fresh.id, v.reveal(e.id)) }
        }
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

}
