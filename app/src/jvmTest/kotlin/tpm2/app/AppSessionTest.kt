package tpm2.app

import kotlinx.coroutines.runBlocking
import tpm2.vault.AppFolder
import tpm2.vault.DeviceCipher
import tpm2.vault.DeviceHint
import tpm2.vault.ItemKind
import tpm2.vault.Secret
import tpm2.vault.Vault
import tpm2.vault.importFile
import java.nio.file.Files
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.io.path.deleteExisting
import tpm2.vault.FileStatus
import tpm2.vault.Settings
import tpm2.vault.SyncTarget
import tpm2.sync.syncVault
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppSessionTest {
    /** A Trezor stand-in: reversible, counts what it asks to confirm. */
    private class FakeTrezor : SessionDevice {
        var confirmations = 0
        var unplugged = false
        var cancels = false
        override fun disconnect() {}
        override fun close() {}
        override fun current() = deviceHint()
        override fun cipherKeyValue(path: String, label: String, value: ByteArray, encrypt: Boolean, askOnEncrypt: Boolean, askOnDecrypt: Boolean): ByteArray {
            if (unplugged) throw IllegalStateException("Lost the connection to the Trezor")
            if (cancels && !encrypt && askOnDecrypt) throw CancelledException()
            if (if (encrypt) askOnEncrypt else askOnDecrypt) confirmations++
            val pad = "$path|$label|$askOnEncrypt|$askOnDecrypt".hashCode()
            return ByteArray(value.size) { i -> (value[i].toInt() xor (pad shr (i % 4 * 8)) xor i * 31).toByte() }
        }
        override fun deviceHint() = DeviceHint("dev1", "Black belt")
    }

    /** The ports, recording what the session said and did. */
    private class FakePorts : Tasks, Notices, Clipboard, Progress, Questions, UiThread {
        val busy = mutableListOf<String>()
        val asked = mutableListOf<String>()
        var answer = false
        override fun status(text: String, cancellable: Boolean, onCancel: (() -> Unit)?) {}
        override val isCancelled = false
        override fun confirm(title: String, text: String) = answer.also { asked += text }
        override fun post(block: () -> Unit) = block()
        val said = mutableListOf<String>()
        val problems = mutableListOf<Throwable>()
        var copied: String? = null
        override suspend fun <T> run(message: String, task: () -> T): T { busy += message; return task() }
        override fun info(text: String) { said += text }
        override fun error(text: String) { said += "error: $text" }
        override fun problem(error: Throwable) { problems += error }
        override fun copy(text: String) = "Copied.".also { copied = text }
        override fun copySecret(text: String, what: String) = "$what copied.".also { copied = text }
        override fun paste() = copied
    }

    private val dir = Files.createTempDirectory("tpm2-session")
    private val trezor = FakeTrezor()
    private val ports = FakePorts()
    private val session = AppSession(AppPorts(ports, ports, ports, trezor, ports, ports, ports, DesktopFiles()))

    private val data = AppFolder(dir.resolve("data"))

    @AfterTest
    fun cleanUp() {
        session.lock()
        dir.toFile().deleteRecursively()
    }

    /** A vault with a protected password, a seed and a file, made and open in the session. */
    private fun opened(): Vault = runBlocking {
        assertTrue(session.create("One", null, FolderVault.maker(data) { emptyList() }))
        val vault = session.vault!!
        vault.add("GitHub", "pavel", "", Secret("pw1"))
        vault.add("Safe", "", "", Secret("", fields = mapOf("mnemonic" to "abandon")), kind = ItemKind.SEED)
        vault.importFile(data.vault(vault.id), dir.resolve("scan.pdf").also { it.writeText("x") })
        session.refresh()
        vault
    }

    private fun id(title: String) = session.list.value.items.single { it.title == title }.id

    @Test
    fun deletedItemsWaitInTheTrashUntilRestoredOrDeletedForGood() = runBlocking {
        val vault = opened()
        val gitHub = id("GitHub")
        // A file attached to GitHub: it stays where it is when GitHub goes to the trash.
        vault.importFile(data.vault(vault.id), dir.resolve("key.txt").also { it.writeText("k") }, entryId = gitHub)
        session.refresh()
        assertTrue(session.trash(gitHub))
        assertEquals(listOf("Safe", "key.txt", "scan.pdf").sorted(), session.list.value.items.map { it.title }.sorted(), "hidden from the list")
        session.search("github")
        assertTrue(session.list.value.items.isEmpty(), "and from search")
        session.search("")
        // The trash shows it, and only what's there.
        session.showTrash(true)
        assertEquals(listOf("GitHub"), session.list.value.items.map { it.title })
        assertTrue(session.restore(gitHub))
        assertTrue(session.list.value.items.isEmpty())
        assertEquals("The trash is empty. Deleted items wait here until deleted for good.", session.list.value.emptyText)
        session.showTrash(false)
        // Several at once to the trash, then all of it deleted for good.
        session.toggleMark(gitHub)
        session.toggleMark(id("scan.pdf"))
        assertEquals(2, session.trashMarked())
        session.showTrash(true)
        assertEquals(2, session.list.value.items.size)
        assertEquals(2, session.emptyTrash())
        assertTrue(session.list.value.items.isEmpty())
        session.showTrash(false)
        assertEquals(listOf("Safe", "key.txt"), session.list.value.items.map { it.title }.sorted())
    }

    @Test
    fun saveAsCopiesTheVaultNextToItAndKeepsItOpen() = runBlocking {
        val vault = opened()
        assertEquals("One copy", session.copyName)
        val before = trezor.confirmations
        val id = session.saveAs("Two")!!
        assertEquals(before, trezor.confirmations, "no Trezor")
        assertEquals("Two", data.vault(id).info().label)
        assertEquals(vault.id, session.opened.value.id, "the original stays open")
        assertEquals("Saved a copy as “Two”: Vault › Open or change vault opens it", ports.said.last())
        // In another folder (made if it isn't there): in its vaults/.
        val usb = dir.resolve("usb/tpm2")
        val there = session.saveAs("Three", usb.toString())!!
        assertEquals("Three", AppFolder(usb).vault(there).info().label)
        assertEquals("Saved a copy as “Three” in $usb: Vault › Open or change vault opens it", ports.said.last())
        assertEquals(data.path.toAbsolutePath().normalize().toString(), session.dataFolder)
    }

    @Test
    fun aCopyIsFoundAndMergedByTheGroupsTicked() = runBlocking {
        val vault = opened()
        val usb = dir.resolve("usb/tpm2")
        val copyId = session.saveAs("Laptop", usb.toString())!!
        // Changed on the laptop: a new password, GitHub's changed, the seed in its trash.
        Vault.open(AppFolder(usb).vault(copyId).storage(), trezor).use { copy ->
            copy.add("Shop", "", "", Secret("s"))
            copy.edit(id("GitHub"), password = "pw2")
            copy.setTrashed(id("Safe"), true)
        }
        // Not offered: the open vault itself. Another vault of the same seed is, as such.
        Vault.create(trezor, "Other") { AppFolder(usb).vault(it).storage() }.close()
        val before = trezor.confirmations
        val found = session.mergeCopies(listOf(usb.toString()))!!
        assertEquals(listOf("Laptop" to "copy", "Other" to "same seed"), found.map { it.label to it.kind }.sortedBy { it.first })
        val copies = found.filter { it.copy }
        // A vault's own folder, or its vaults/, chosen instead of the data folder: the same.
        assertEquals(found.toSet(), session.mergeCopies(listOf(usb.resolve("vaults").toString()), withOwn = false)!!.toSet())
        assertEquals(found.toSet(), session.mergeCopies(listOf(usb.resolve("vaults/$copyId").toString()), withOwn = false)!!.toSet())

        val plan = session.previewMerge(copies.single())!!
        val model = MergeModel(copies.single(), plan)
        assertEquals(
            listOf("New 1 added here: Shop", "Updated 1 the newer versions added: GitHub", "Deleted 1 moved to the trash here: Safe"),
            model.rows.map { "${it.group.title} ${it.count} ${it.does}: ${it.names}" },
        )
        assertEquals(setOf(tpm2.vault.MergeGroup.NEW, tpm2.vault.MergeGroup.UPDATED), model.chosen, "deleted isn't ticked to start with")
        // F3 Details: item by item, as a text to read.
        val report = model.report()
        assertEquals("a copy of this vault", report.info)
        assertTrue(report.text.contains("NEW (1): added here\n  Pass  Shop"), report.text)
        assertTrue(report.text.contains("DELETED (1): moved to the trash here\n  Seed  Safe"), report.text)
        report.find("safe")
        assertEquals("1 of 1", report.state.value.findText)
        model.toggle(tpm2.vault.MergeGroup.UPDATED)
        assertTrue(session.merge(copies.single(), plan, model.chosen))
        assertEquals(before, trezor.confirmations, "no Trezor")
        assertEquals("Merged from “Laptop”: 1 new", ports.said.last())
        assertTrue(session.list.value.items.any { it.title == "Shop" }, "shown")
        assertEquals(1, vault.entry(id("GitHub")).versions, "not ticked: not merged")
        assertFalse(vault.entry(id("Safe")).trashed)
    }

    @Test
    fun theSearchMatchesPartsOfWordsAndOlderVersionsWhenAsked() = runBlocking {
        val vault = opened()
        vault.edit(id("GitHub"), title = "Codeberg")
        session.refresh()
        session.search("git")
        assertTrue(session.list.value.items.isEmpty(), "whole words, the latest version: nothing")
        session.searchWith(SearchOptions(wholeWords = false))
        assertTrue(session.list.value.items.isEmpty(), "Codeberg has no git in it")
        session.searchWith(SearchOptions(wholeWords = false, history = true))
        assertEquals(listOf("Codeberg"), session.list.value.items.map { it.title }, "it was GitHub")
        session.search("github")
        session.searchWith(SearchOptions(history = true))
        assertEquals(listOf("Codeberg"), session.list.value.items.map { it.title })
        session.searchWith(SearchOptions())
        assertTrue(session.list.value.items.isEmpty())
    }

    @Test
    fun shiftMarksARangeThatGrowsAndShrinksAndSelectNoneClearsIt() = runBlocking {
        opened()
        val ids = session.list.value.items.map { it.id } // three, in the list's order
        session.toggleMark(ids[2]) // marked before: it stays
        session.select(ids[0])
        session.markRange(ids[0], ids[1])
        assertEquals(setOf(ids[0], ids[1], ids[2]), session.list.value.marked)
        session.toggleMark(ids[2]) // a new start
        session.select(ids[2])
        session.markRange(ids[2], ids[1])
        assertEquals(setOf(ids[0], ids[1], ids[2]), session.list.value.marked)
        // Shift+click further on, then back: from the same start, the range shrinks again.
        session.clearMarks()
        session.select(ids[0])
        session.markRange(ids[0], ids[2])
        assertEquals(ids.toSet(), session.list.value.marked)
        session.markRange(ids[2], ids[1]) // the start stays where it was (ids[0])
        assertEquals(setOf(ids[0], ids[1]), session.list.value.marked)
        // A move without Shift: the next range starts there.
        session.endRange()
        session.markRange(ids[2], ids[2])
        assertEquals(ids.toSet(), session.list.value.marked)
        // Select none.
        val none = Commands.menu(MenuId.ITEM, CommandState(vaultOpen = true, marked = 3)).filterIsInstance<MenuLine.Item>().single { it.command.id == CommandId.SELECT_NONE }
        assertTrue(none.enabled && none.label == "Select none")
        session.clearMarks()
        assertTrue(session.list.value.marked.isEmpty())
    }

    @Test
    fun copyingRevealsThroughTheTrezorAndRefusesSeeds() = runBlocking {
        opened()
        val before = trezor.confirmations
        assertTrue(session.copySecret(id("GitHub")))
        assertEquals("pw1", ports.copied)
        assertEquals(before + 1, trezor.confirmations, "protected: the Trezor confirms")
        assertEquals("Copying the password of “GitHub”…", ports.busy.last())
        assertEquals("Password copied.", ports.said.last())
        assertTrue(session.list.value.items.single { it.title == "GitHub" }.readAt > 0, "the read time, in the list")

        assertFalse(session.copySecret(id("Safe")))
        assertEquals("Seeds aren't copied: F2 shows the words to write down.", ports.said.last())
        assertEquals("pw1", ports.copied)
    }

    @Test
    fun theUsernameIsCopiedWithoutTheTrezor() = runBlocking {
        opened()
        val before = trezor.confirmations
        assertTrue(session.copyUsername(id("GitHub")))
        assertEquals(session.list.value.items.single { it.title == "GitHub" }.username, ports.copied)
        assertEquals("Username copied.", ports.said.last())
        assertEquals(before, trezor.confirmations, "not secret: no Trezor")
        assertFalse(session.copyUsername(id("Safe")), "a seed has none")
    }

    @Test
    fun revealingGivesTheVersionsToShow() = runBlocking {
        opened()
        session.reveal(id("GitHub"))!!.use { assertEquals("pw1", it.latest.secret.password) }
        assertEquals("Revealing “GitHub”…", ports.busy.last())
        assertNull(session.reveal("no such id"))
    }

    @Test
    fun deletingAnEntryOrAFile() {
        opened()
        assertEquals(3, session.list.value.items.size)
        assertTrue(session.delete(id("scan.pdf")))
        assertTrue(session.delete(id("GitHub")))
        assertEquals(listOf("Safe"), session.list.value.items.map { it.title })
        assertTrue(ports.problems.isEmpty())
    }

    @Test
    fun whatFailsIsReported() = runBlocking {
        opened()
        trezor.unplugged = true
        assertNull(session.reveal(id("GitHub")))
        assertFalse(session.copySecret(id("GitHub")))
        assertEquals(listOf("Lost the connection to the Trezor"), ports.problems.map { it.message }.distinct())
        assertEquals(2, ports.problems.size, "each reported, once")
    }

    @Test
    fun creatingLockingAndUnlocking() = runBlocking {
        val vault = opened()
        assertEquals(VaultState(open = true, id = vault.id, label = "One", trezor = "Trezor “Black belt”"), session.opened.value)
        assertEquals("Created the vault “One”", ports.said.first())
        session.lock()
        assertEquals(VaultState(), session.opened.value)
        assertTrue(!session.list.value.vaultOpen)

        val source = FolderVault(data.vault(vault.id), data) { emptyList() }
        assertTrue(session.unlock(source))
        assertEquals("Unlocking “One”…", ports.busy.last())
        assertEquals(3, session.list.value.items.size)
        assertEquals("", session.opened.value.sync, "synced nowhere")
    }

    @Test
    fun cancellingTheUnlockSaysNothingAndAsksNothing() = runBlocking {
        val vault = opened()
        session.lock()
        trezor.cancels = true
        assertFalse(session.unlock(FolderVault(data.vault(vault.id), data) { emptyList() }))
        assertTrue(ports.problems.isEmpty() && ports.asked.isEmpty())
    }

    @Test
    fun aFailedUnlockAsksToTryAgain() = runBlocking {
        val vault = opened()
        session.lock()
        trezor.unplugged = true
        ports.answer = false
        assertFalse(session.unlock(FolderVault(data.vault(vault.id), data) { emptyList() }))
        assertEquals(listOf("Try again?"), ports.asked)
        assertEquals(1, ports.problems.size)
    }

    @Test
    fun addingShowsTheNewItemAndEditingAddsAVersion() = runBlocking {
        opened()
        session.search("nothing matches this")
        session.showType(ItemKind.SEED)
        val id = session.add(NewItem(ItemKind.LOGIN, "Bank", Secret("s3cret", "pin 1234"), username = "me", protect = false))!!
        assertEquals(id, session.list.value.selectedId, "shown: the search and the type that hid it cleared")
        assertEquals("", session.list.value.search)
        assertEquals(null, session.list.value.typeFilter)
        assertEquals(LoginSecrets(hasNote = true, hasTotp = false), session.openLogin(id))

        val before = trezor.confirmations
        assertTrue(session.edit(id, ItemChanges(title = "My bank", password = "n3w")))
        assertEquals(before, trezor.confirmations, "unprotected: nothing to confirm")
        val edited = session.list.value.items.single { it.id == id }
        assertEquals("My bank" to 2, edited.title to edited.versions)
        assertEquals("Saving “My bank”…", ports.busy.last())
        session.reveal(id)!!.use { assertEquals("n3w", it.latest.secret.password) }
    }

    @Test
    fun filesAreEncryptedExportedImportedAgainAndRestored() = runBlocking {
        val vault = opened()
        val source = dir.resolve("work/.env").also { it.parent.toFile().mkdirs(); it.writeText("KEY=1") }
        val gitHub = id("GitHub")
        val attached = session.addFile(source.toString(), entryId = gitHub)!!
        assertEquals(gitHub, attached.entryId)
        assertEquals(FileStatus.SAME, session.fileStatus(attached))
        val own = session.addFile(source.toString())!!
        assertEquals(own.id, session.list.value.selectedId, "a file of its own: shown")
        assertTrue(ports.said.last().startsWith("Encrypted “.env”; the original is still at "), ports.said.last())
        assertTrue(ports.busy.contains("Encrypting “.env”…"))

        val before = trezor.confirmations
        val copy = dir.resolve("copy.env")
        assertTrue(session.exportFile(own, copy.toString()))
        assertEquals("KEY=1", copy.readText())
        assertEquals(before + 1, trezor.confirmations, "decrypting: the Trezor confirms")

        source.writeText("KEY=2")
        assertEquals(FileStatus.CHANGED, session.fileStatus(attached))
        val again = session.reimportFile(attached, null)!!
        assertEquals(FileStatus.SAME, session.fileStatus(again))
        source.deleteExisting()
        assertTrue(session.restoreFile(again, FileStatus.MISSING))
        assertEquals("KEY=2", source.readText())

        source.writeText("KEY=3")
        ports.answer = false
        assertFalse(session.restoreFile(again, FileStatus.CHANGED), "changed there: asks, and no is no")
        assertTrue(ports.asked.last().endsWith("differs from the vault’s (changed since imported, or edited here).\nReplace it with the vault's?"), ports.asked.last())
        assertEquals("KEY=3", source.readText())

        val renamed = session.editFile(again, "Prod env", "the API key")!!
        assertEquals("Prod env" to "the API key", renamed.name to renamed.publicNote)
        assertEquals(listOf(again.id, own.id).toSet(), vault.files.map { it.id }.toSet().minus(vault.files.single { it.name == "scan.pdf" }.id))
    }

    @Test
    fun importingFromBitwardenShowsThePlanThenOffersToDeleteTheExport() = runBlocking {
        opened()
        val export = dir.resolve("export.csv")
        export.writeText("folder,favorite,type,name,notes,fields,reprompt,login_uri,login_username,login_password,login_totp\n" +
            ",,login,Forum,,,,https://forum.example,me,pw2,\n,,login,GitHub,,,,,pavel,pw1,\n")
        val preview = session.previewImport(export.toString())!!
        assertEquals(1 to 0, preview.plan.added to preview.plan.updated)
        ports.answer = true
        assertTrue(session.applyImport(preview))
        assertEquals("Imported: 1 new, 0 updated, 1 unchanged", ports.said.last())
        assertTrue(session.list.value.items.any { it.title == "Forum" })
        assertTrue(ports.asked.last().startsWith("The export holds all your passwords unencrypted."))
        assertFalse(export.toFile().exists(), "deleted, as answered")
        assertNull(session.previewImport(dir.resolve("none.csv").toString()))
        assertEquals(1, ports.problems.size, "a file that isn't there: said")
    }
    @Test
    fun anUnprotectedEntryIsReadWithoutTheTrezorAndTheReadIsRecorded() = runBlocking {
        opened()
        val id = session.add(NewItem(ItemKind.LOGIN, "Forum", Secret("pw2"), protect = false))!!
        assertEquals(0L, session.list.value.items.single { it.id == id }.readAt, "not read yet")
        val before = trezor.confirmations
        assertTrue(session.copySecret(id))
        session.reveal(id)!!.close()
        assertEquals(before, trezor.confirmations, "nothing asked the Trezor")
        assertEquals("pw2", ports.copied)
        assertTrue(session.list.value.items.single { it.id == id }.readAt > 0, "the read time, recorded")
        // Just added or read: none is unused.
        session.search("unused:1")
        assertEquals(emptyList(), session.list.value.items.map { it.title })
    }

    /** This computer's settings, in memory. */
    private class FakeConfig : ComputerConfig {
        val synced = mutableSetOf<String>()
        override var settings = Settings()
        override fun saveSettings(settings: Settings) { this.settings = settings }
        override val places = listOf(SyncTarget("folder", SyncTarget.FOLDER, "Folder cloud", path = "/nowhere"))
        override fun savePlaces(places: List<SyncTarget>) {}
        override fun syncOn(vaultId: String) = vaultId in synced
        override fun setSync(vaultId: String, on: Boolean) { if (on) synced += vaultId else synced -= vaultId }
    }

    @Test
    fun theVaultSettingsSaveTheNameTheProtectionAndTheSync() = runBlocking {
        val vault = opened()
        val config = FakeConfig()
        val here = listOf(ConnectedTrezor(DeviceHint("dev1"), unlocked = true))
        val model = VaultSettingsModel(session, config, here, canImport = true, canChangeVault = true)
        val start = model.state.value
        assertEquals(Triple("One", true, false), Triple(start.label, start.protectNew, start.syncOn))
        assertEquals(listOf(VaultSettingsModel.TrezorRow("Trezor “Black belt”", VaultSettingsModel.TrezorState.ARMED)), start.trezors)
        assertEquals(listOf(1, 2, 5, 6, 10), model.keys.map { it.fKey })
        assertEquals(VaultSettingsModel.TrezorState.MISSING, VaultSettingsModel(session, config, emptyList()).state.value.trezors.single().state)

        model.setLabel("Two")
        model.setProtectNew(false)
        model.setSyncOn(true)
        assertTrue(model.save(VaultSettingsModel.Next.IMPORT))
        assertEquals(VaultSettingsModel.Next.IMPORT, model.state.value.next, "saved first, then the import")
        assertEquals("Two", session.opened.value.label)
        assertFalse(vault.protectNew)
        assertEquals(setOf(vault.id), config.synced)
    }

    @Test
    fun unlockingSyncsWhatChangedElsewhere() = runBlocking {
        val vault = opened()
        session.lock()
        val cloud = SyncTarget("cloud", SyncTarget.FOLDER, "Cloud", path = dir.resolve("cloud").toString(), vaults = listOf(vault.id))
        syncVault(data.vault(vault.id), listOf(cloud))
        // A laptop copies the vault, adds an entry and syncs it back.
        val laptop = AppFolder(dir.resolve("laptop"))
        syncVault(laptop.vault(vault.id), listOf(cloud))
        Vault.open(laptop.vault(vault.id).storage(), trezor).use { it.add("Bank", "", "", Secret("x")) }
        syncVault(laptop.vault(vault.id), listOf(cloud))

        assertTrue(session.unlock(FolderVault(data.vault(vault.id), data) { listOf(cloud) }))
        val deadline = System.currentTimeMillis() + 10_000
        while (session.list.value.items.none { it.title == "Bank" } && System.currentTimeMillis() < deadline) Thread.sleep(50)
        assertTrue(session.list.value.items.any { it.title == "Bank" }, "synced in, and shown")
    }
}
