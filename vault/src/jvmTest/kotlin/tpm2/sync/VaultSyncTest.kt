package tpm2.sync

import tpm2.vault.*
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.*
import kotlin.test.*

/** Two computers ("home" and "work") syncing one vault through a shared folder. */
class VaultSyncTest {
    private val dir: Path = Files.createTempDirectory("tpm2-sync")
    private val device = FakeDevice()
    private val home = AppFolder(dir.resolve("home"))
    private val work = AppFolder(dir.resolve("work"))
    private val cloud = FolderProvider(dir.resolve("cloud"))

    @AfterTest
    fun cleanUp() {
        dir.toFile().deleteRecursively()
    }

    private fun sync(folder: AppFolder, id: String) = VaultSync(folder.vault(id), "cloud", cloud.store(id)).run()

    private fun open(folder: AppFolder, id: String) = Vault.open(folder.vault(id).storage(), device)

    private fun records(path: Path) = listOf(Vault.CHANGES, Vault.SNAPSHOTS).flatMap { d ->
        path.resolve(d).takeIf { it.isDirectory() }?.listDirectoryEntries()?.map { "$d/${it.name}" } ?: emptyList()
    }.toSet()

    /** A vault made at home, synced, and copied to work by syncing there. */
    private fun shared(): Pair<String, String> {
        val (id, entry) = home.createVault(device, "Shared").use { it.id to it.add("GitHub", "pavel", "", Secret("one")).id }
        sync(home, id)
        assertEquals(listOf(id), cloud.vaults())
        val first = sync(work, id)
        assertTrue(first.downloaded > 0)
        return id to entry
    }

    @Test
    fun aVaultIsCopiedToAnotherComputerBySyncing() {
        val (id, entry) = shared()
        assertTrue(sync(work, id).nothing, "nothing more to do")
        open(work, id).use { vault ->
            assertEquals("Shared", vault.label)
            assertEquals("one", vault.reveal(entry).latest.secret.password)
        }
        assertEquals(1, sync(work, id).uploaded, "the reveal recorded the read time")
    }

    @Test
    fun aCheckOutTellsHowFarItIsAndCanBeStopped() {
        val id = home.createVault(device, "Big").use { v -> repeat(3) { i -> v.add("Site $i", "u", "", Secret("p$i")) }; v.id }
        sync(home, id)
        val listed = remoteVaults(cloud, "cloud").single()
        assertEquals(cloud.store(id).list().values.sum(), listed.size, "the size there")
        assertEquals("Big", listed.label)

        // Stopped after the first file: an exception, and the next try starts over.
        val seen = mutableListOf<SyncProgress>()
        assertFailsWith<SyncCancelledException> {
            cloneVault(work, "cloud", cloud, id, progress = { seen += it }, cancelled = { seen.size > 1 })
        }
        assertEquals(SyncProgress(0, seen[0].totalFiles, 0, seen[0].totalBytes), seen[0])
        assertEquals(1, seen[1].files)

        seen.clear()
        cloneVault(work, "cloud", cloud, id, progress = { seen += it })
        val last = seen.last()
        assertEquals(last.totalFiles, last.files)
        assertEquals(last.totalBytes, last.bytes)
        open(work, id).use { assertEquals(3, it.entries.size) }
    }

    @Test
    fun aVaultIsRemovedFromAPlace() {
        val (id, _) = shared()
        cloud.remove(id)
        assertEquals(emptyList(), cloud.vaults())
        assertTrue(home.vault(id).path.exists(), "the copies on computers stay")
    }

    @Test
    fun changesOnBothSidesMeet() {
        val (id, entry) = shared()
        open(home, id).use { it.edit(entry, password = "home") }
        open(work, id).use { it.add("Bank", "", "", Secret("work")) }
        assertEquals(1, sync(home, id).uploaded)
        val atWork = sync(work, id)
        assertEquals(SyncResult(downloaded = 1, uploaded = 1), atWork)
        sync(home, id)
        val a = open(home, id).use { v -> v.entries.sortedBy { it.id } }
        val b = open(work, id).use { v -> v.entries.sortedBy { it.id } }
        assertEquals(a, b)
        assertEquals(setOf("GitHub", "Bank"), a.map { it.title }.toSet())
        assertEquals(records(home.vault(id).path), records(work.vault(id).path), "the same records on both")
    }

    @Test
    fun aSquashIsFollowedEverywhere() {
        val (id, entry) = shared()
        open(work, id).use { vault -> repeat(3) { vault.edit(entry, password = "w$it") } }
        sync(work, id)
        sync(home, id)
        open(home, id).use { assertTrue(it.squash()) }
        val squashed = sync(home, id)
        assertTrue(squashed.deletedThere > 0 && squashed.uploaded == 1, squashed.toString())
        assertEquals(1, records(dir.resolve("cloud").resolve(id)).size, "only the snapshot is left there")

        // Work still has the old records; it takes the snapshot and drops them.
        open(work, id).use { it.add("Made at work meanwhile", "", "", Secret("x")) }
        val atWork = sync(work, id)
        assertTrue(atWork.deletedHere > 0, atWork.toString())
        assertEquals(2, records(work.vault(id).path).size, "the snapshot and the new record")
        sync(home, id)
        val a = open(home, id).use { v -> v.entries.sortedBy { it.id } }
        val b = open(work, id).use { v -> v.entries.sortedBy { it.id } }
        assertEquals(a, b)
        assertEquals(4, a.single { it.title == "GitHub" }.versions, "the first and three edits")
    }

    @Test
    fun aRemovedFileIsDeletedEverywhere() {
        val (id, _) = shared()
        val source = dir.resolve("passport.pdf").apply { writeText("scan") }
        val fileId = open(home, id).use { it.importFile(home.vault(id), source).id }
        sync(home, id)
        sync(work, id)
        assertTrue(work.vault(id).encryptedFile(fileId).exists())
        open(work, id).use { it.deleteFile(work.vault(id), fileId) }
        sync(work, id)
        assertFalse(dir.resolve("cloud/$id/files/$fileId.tpm2f").exists())
        sync(home, id)
        assertFalse(home.vault(id).encryptedFile(fileId).exists())
        open(home, id).use { assertTrue(it.files.isEmpty()) }
    }

    @Test
    fun anEmptiedRemoteIsFilledAgain() {
        val (id, _) = shared()
        dir.resolve("cloud").toFile().deleteRecursively()
        val again = sync(home, id)
        assertEquals(records(home.vault(id).path).size, again.uploaded, "everything again, nothing deleted here")
        assertEquals(0, again.deletedHere)
    }

    @Test
    fun theHeadersAreMerged() {
        val (id, _) = shared()
        val spare = FakeDevice(seed = 1, hint = DeviceHint("dev9", "Spare"))
        Vault.open(work.vault(id).storage(), spare).close()
        sync(work, id)
        sync(home, id)
        assertEquals(setOf("dev1", "dev9"), home.vault(id).info().devices.map { it.id }.toSet())
    }

    @Test
    fun anotherVaultInTheSameFolderIsRefused() {
        val (id, _) = shared()
        val other = AppFolder(dir.resolve("other"))
        val otherId = other.createVault(device).use { it.id }
        other.vault(otherId).path.moveTo(other.vaultsDir.resolve(id)) // pretend it has the same ID
        val e = assertFailsWith<SyncException> { sync(other, id) }
        assertTrue("different vault" in e.message!!)
    }

    @Test
    fun oneTargetFailingDoesntStopTheOthers() {
        val (id, _) = shared()
        val broken = SyncTarget("broken", SyncTarget.FOLDER, path = null, vaults = listOf(id))
        val ok = SyncTarget("cloud", SyncTarget.FOLDER, path = dir.resolve("cloud").toString(), vaults = listOf(id))
        val results = syncVault(home.vault(id), listOf(broken, ok))
        assertNotNull(results[0].error)
        assertNull(results[1].error)
    }

    @Test
    fun aPlaceListsItsVaultsByNameAndOneCanBeGot() {
        val personal = home.createVault(device, "Personal").use { it.add("Mail", "u", "", Secret("p")); it.id }
        val family = home.createVault(device, "Family").use { it.id }
        sync(home, personal)
        sync(home, family)
        val listed = remoteVaults(cloud)
        assertEquals(listOf("Family", "Personal"), listed.map { it.label })
        assertEquals(listOf("dev1"), listed.first().info!!.devices.map { it.id })
        // Only the chosen one comes to the other computer.
        val (folder, result) = cloneVault(work, "cloud", cloud, personal)
        assertEquals(work.vault(personal).path, folder.path)
        assertTrue(result.downloaded > 0)
        assertEquals(listOf(personal), work.vaults().map { it.id })
        open(work, personal).use { assertEquals(listOf("Mail"), it.entries.map { e -> e.title }) }
    }
}
