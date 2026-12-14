package tpm2.vault

import kotlin.random.Random
import kotlin.test.*

/** Copies of one vault changed independently (as on two computers) and then synced. */
class MergeTest {
    private val device = FakeDevice()
    private val home = MemoryStorage()

    /** A vault with one entry, and a second copy of it ("work"). */
    private fun twoCopies(): Triple<String, MemoryStorage, String> {
        val id = Vault.create(home, device, "Shared").use { it.add("GitHub", "pavel", "", Secret("one")).id }
        return Triple(id, home.copy(), id)
    }

    private fun open(storage: MemoryStorage) = Vault.open(storage, device)

    /** What a user sees, to compare copies. */
    private fun Vault.view() = Triple(label, entries.sortedBy { it.id }, files.sortedBy { it.id })

    @Test
    fun concurrentEditsBothBecomeVersions() {
        val (id, work) = twoCopies()
        open(home).use { it.edit(id, password = "home") }
        open(work).use { it.edit(id, url = "https://github.com") }
        home.exchange(work)
        val a = open(home).use { v -> v.view().also { assertEquals(3, v.entry(id).versions) } }
        val b = open(work).use { v ->
            val view = v.view() // before the reveal, which records the read time here only
            val history = v.reveal(id).versions
            assertEquals(listOf("one", "one", "home").sorted(), history.map { it.secret.password }.sorted())
            view
        }
        assertEquals(a, b, "both copies agree")
    }

    @Test
    fun anEditMadeWhileRemovedElsewhereBringsTheEntryBack() {
        val (id, work) = twoCopies()
        open(home).use { it.remove(id) }
        open(work).use { it.edit(id, password = "changed at work") }
        home.exchange(work)
        open(home).use { vault ->
            val entry = vault.entry(id)
            assertEquals(1, entry.versions, "only the version the removal didn't see")
            assertEquals("changed at work", vault.reveal(id).latest.secret.password)
        }
    }

    @Test
    fun theTrashIsKeptAndTheLatestMoveWinsAcrossCopies() {
        val (id, work) = twoCopies()
        open(home).use { vault ->
            vault.setTrashed(id, true)
            val entry = vault.entry(id)
            assertTrue(entry.trashed)
            assertEquals(1, entry.versions, "kept whole")
            assertEquals("one", vault.reveal(id).latest.secret.password)
        }
        open(home).use { assertTrue(it.entry(id).trashed, "after opening again too") }
        // Meanwhile, at work, it was edited: still in the trash once synced (the edit kept).
        open(work).use { it.edit(id, password = "two") }
        home.exchange(work)
        open(work).use { vault ->
            assertTrue(vault.entry(id).trashed)
            assertEquals(2, vault.entry(id).versions)
            vault.setTrashed(id, false) // restored at work, later
        }
        home.exchange(work)
        open(home).use { assertFalse(it.entry(id).trashed, "the later move wins") }
    }

    @Test
    fun aFileInTheTrashSyncs() {
        val (_, work) = twoCopies()
        val fileId = open(home).use { vault ->
            val file = vault.addFile("scan.pdf", 3) { _, _ -> }
            vault.setFileTrashed(file.id, true)
            assertTrue(vault.file(file.id).trashed)
            file.id
        }
        home.exchange(work)
        open(work).use { assertTrue(it.file(fileId).trashed) }
    }

    @Test
    fun aRemovalThatSawEverythingStays() {
        val (id, work) = twoCopies()
        open(home).use { it.remove(id) }
        home.exchange(work)
        open(work).use { assertTrue(it.entries.isEmpty()) }
    }

    @Test
    fun theLaterNameWins() {
        val (_, work) = twoCopies()
        open(home).use { it.rename("Home name") }
        open(work).use { it.rename("Work name") } // later
        home.exchange(work)
        assertEquals("Work name", open(home).use { it.label })
        assertEquals("Work name", open(work).use { it.label })
    }

    @Test
    fun aRunningVaultPicksUpSyncedRecords() {
        val (id, work) = twoCopies()
        open(home).use { vault ->
            open(work).use { it.edit(id, title = "GitHub (work)") }
            assertFalse(vault.refresh(), "nothing synced yet")
            home.exchange(work)
            assertTrue(vault.refresh())
            assertEquals("GitHub (work)", vault.entry(id).title)
            vault.edit(id, username = "pn") // after what it saw
            assertEquals("GitHub (work)", vault.entry(id).title)
        }
    }

    @Test
    fun squashFoldsRecordsIntoOneSnapshot() {
        val (id, work) = twoCopies()
        open(home).use { vault ->
            repeat(5) { vault.edit(id, password = "pw$it") }
            assertTrue(vault.squash())
        }
        assertEquals(1, home.list(Vault.SNAPSHOTS).size)
        assertEquals(0, home.list(Vault.CHANGES).size)
        open(home).use { assertEquals(6, it.entry(id).versions) }

        // The other copy still has the old records, and one of its own: all merge into the same.
        open(work).use { it.add("Bank", "", "", Secret("x")) }
        home.exchange(work)
        val a = open(home).use { it.view() }
        val b = open(work).use { it.view() }
        assertEquals(a, b)
        assertEquals(setOf("GitHub", "Bank"), a.second.map { it.title }.toSet())
    }

    @Test
    fun squashIsDueAfterManyChangesAndDropsRemovedHistory() {
        Vault.create(home, device).use { vault ->
            val gone = vault.add("Old", "", "", Secret("secret history")).id
            vault.remove(gone)
            repeat(Vault.SQUASH_AFTER) { vault.add("Site $it", "", "", Secret("pw")) }
            assertTrue(vault.squashDue)
        }
        open(home).use { assertEquals(Vault.SQUASH_AFTER, it.entries.size) } // squashed on open
        assertEquals(0, home.list(Vault.CHANGES).size)
        val key = vaultKey(home)
        val snapshot = home.list(Vault.SNAPSHOTS).single().let { "${Vault.SNAPSHOTS}/$it" }
        val content = readRecord(key, Vault.info(home).id, snapshot, home.blobs.getValue(snapshot))
        val removed = content.entries.single { !it.visible }
        assertTrue(removed.versions.isEmpty(), "the removed entry's secrets aren't kept")
    }

    @Test
    fun copiesAgreeWhateverTheOrderTheyMeet() {
        val random = Random(42)
        val ids = mutableListOf<String>()
        Vault.create(home, device).use { v -> repeat(3) { ids += v.add("E$it", "", "", Secret("0")).id } }
        val copies = listOf(home, home.copy(), home.copy())
        repeat(30) { step ->
            open(copies[random.nextInt(copies.size)]).use { v ->
                val live = v.entries.map { it.id }
                when (random.nextInt(5)) {
                    0 -> ids += v.add("New $step", "", "", Secret("$step")).id
                    1, 2 -> live.randomOrNull(random)?.let { v.edit(it, password = "p$step", url = "u$step") }
                    3 -> live.randomOrNull(random)?.let { v.remove(it) }
                    else -> v.rename("Name $step")
                }
            }
            if (random.nextInt(4) == 0) copies[random.nextInt(3)].exchange(copies[random.nextInt(3)])
        }
        copies[0].exchange(copies[1]); copies[1].exchange(copies[2]); copies[0].exchange(copies[2])
        val views = copies.map { s -> open(s).use { it.view() } }
        assertEquals(views[0], views[1])
        assertEquals(views[0], views[2])
    }


    @Test
    fun damagedRecordsAreSkippedAndReported() {
        val (id, _) = twoCopies()
        home.blobs["${Vault.CHANGES}/000000000000-junk${Vault.CHANGE_SUFFIX}"] = byteArrayOf(1, 2, 3)
        open(home).use { vault ->
            assertEquals("GitHub", vault.entry(id).title)
            assertEquals(listOf("${Vault.CHANGES}/000000000000-junk${Vault.CHANGE_SUFFIX}"), vault.damaged)
        }
    }

    @Test
    fun recordsCantBeMovedToAnotherName() {
        val (id, _) = twoCopies()
        open(home).use { it.edit(id, title = "Renamed") }
        val name = home.list(Vault.CHANGES).last()
        home.blobs["${Vault.CHANGES}/zz$name"] = home.blobs.getValue("${Vault.CHANGES}/$name")
        open(home).use { assertEquals(listOf("${Vault.CHANGES}/zz$name"), it.damaged) }
    }

    @Test
    fun headersMergeTheirSlotsAndTheNewerLabel() {
        twoCopies()
        val other = FakeDevice(seed = 1, hint = DeviceHint("dev9", "Spare"))
        val work = home.copy()
        open(work).close()
        Vault.open(work, other).close() // learns the spare Trezor
        Vault.open(home, device).use { it.rename("Renamed") }
        val merged = Vault.mergeHeaders(home.header!!, work.header!!)!!
        home.blobs[Vault.HEADER] = merged
        val info = Vault.info(home)
        assertEquals(setOf("dev1", "dev9"), info.devices.map { it.id }.toSet())
        assertEquals("Renamed", info.label)
        assertNull(Vault.mergeHeaders(home.header!!, MemoryStorage().also { Vault.create(it, device) }.header!!), "another vault")
    }

    private fun vaultKey(storage: MemoryStorage): ByteArray {
        val header = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
            .decodeFromString(VaultHeader.serializer(), storage.header!!.decodeToString())
        val slot = header.slots.single().key
        return device.cipherKeyValue(Vault.KEY_PATH, slot.label, slot.value.hexToByteArray(), false, false, true)
    }
}
