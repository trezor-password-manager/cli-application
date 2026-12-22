package tpm2.app

import kotlinx.coroutines.runBlocking
import tpm2.vault.AppFolder
import tpm2.vault.DeviceHint
import tpm2.vault.GeneratorSettings
import tpm2.vault.Secret
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import tpm2.app.EntryFormModel.Action
import tpm2.app.EntryFormModel.Field
import tpm2.app.EntryFormModel.Row

class EntryFormModelTest {
    private class FakeTrezor : SessionDevice {
        var confirmations = 0
        override fun cipherKeyValue(path: String, label: String, value: ByteArray, encrypt: Boolean, askOnEncrypt: Boolean, askOnDecrypt: Boolean): ByteArray {
            if (if (encrypt) askOnEncrypt else askOnDecrypt) confirmations++
            val pad = "$path|$label|$askOnEncrypt|$askOnDecrypt".hashCode()
            return ByteArray(value.size) { i -> (value[i].toInt() xor (pad shr (i % 4 * 8)) xor i * 31).toByte() }
        }
        override fun deviceHint() = DeviceHint("dev1", "Black belt")
        override fun current() = deviceHint()
        override fun disconnect() {}
        override fun close() {}
    }

    private class Ports : Tasks, Notices, Clipboard, Progress, Questions, UiThread {
        val said = mutableListOf<String>()
        var copied: String? = null
        override suspend fun <T> run(message: String, task: () -> T) = task()
        override fun info(text: String) { said += text }
        override fun error(text: String) { said += text }
        override fun problem(error: Throwable) { said += "problem: ${error.message}" }
        override fun copy(text: String) = "Copied.".also { copied = text }
        override fun copySecret(text: String, what: String) = "$what copied.".also { copied = text }
        override fun paste() = copied
        override fun status(text: String, cancellable: Boolean, onCancel: (() -> Unit)?) {}
        override val isCancelled = false
        override fun confirm(title: String, text: String) = true
        override fun post(block: () -> Unit) = block()
    }

    private val dir = Files.createTempDirectory("tpm2-form")
    private val trezor = FakeTrezor()
    private val ports = Ports()
    private val session = AppSession(AppPorts(ports, ports, ports, trezor, ports, ports, ports, DesktopFiles()))
    private val generator = GeneratorSettings(length = 20)

    init {
        runBlocking { session.create("One", null, FolderVault.maker(AppFolder(dir.resolve("data"))) { emptyList() }) }
    }

    @AfterTest
    fun cleanUp() {
        session.lock()
        dir.toFile().deleteRecursively()
    }

    private fun keys(form: EntryFormModel) = form.state.value.keys.map { "F${it.fKey} ${it.label}" }

    @Test
    fun aNewEntryIsCheckedThenSaved() = runBlocking {
        val form = EntryFormModel(session, null, privacy = true, generator)
        assertTrue(form.start())
        assertEquals(listOf("F1 Help", "F2 Save", "F3 Generate", "F5 Copy code", "F7 Attach", "F10 Cancel"), keys(form), "new: no reveal or delete")
        assertTrue(form.state.value.repeatShown, "privacy: typed twice")
        assertFalse(form.save())
        assertEquals("The title must not be empty.", form.state.value.error)
        form.set(Field.TITLE, "GitHub")
        assertFalse(form.save())
        assertEquals("Enter a password.", form.state.value.error)
        form.set(Field.PASSWORD, "pw1")
        form.set(Field.REPEAT, "pw2")
        assertFalse(form.save())
        assertEquals("The passwords don't match.", form.state.value.error)
        form.set(Field.REPEAT, "pw1")
        form.set(Field.TOTP, "not a key")
        assertFalse(form.save())
        assertTrue(form.state.value.error!!.startsWith("The 2FA key isn't one"))
        form.set(Field.TOTP, "")
        assertTrue(form.save())
        assertTrue(form.state.value.done)
        val saved = session.list.value.selected!!
        assertEquals("GitHub", saved.title)
        session.reveal(saved.id)!!.use { assertEquals("pw1", it.latest.secret.password) }
    }

    @Test
    fun aGeneratedPasswordIsSavedRightAway() = runBlocking {
        // New: saved as the entry at once, titled after its site; Save then saves the rest to it.
        val form = EntryFormModel(session, null, privacy = true, generator)
        form.set(Field.URL, "https://accounts.example.org/signup")
        assertTrue(form.generate())
        val s = form.state.value
        val generated = s.value(Field.PASSWORD)
        assertEquals(20, generated.length)
        assertEquals(generated, s.value(Field.REPEAT))
        assertEquals("accounts.example.org", s.value(Field.TITLE))
        assertEquals("Generated 20 characters and saved it as “accounts.example.org”: Cancel keeps it.", ports.said.last())
        val id = session.vault!!.entries.single { it.title == "accounts.example.org" }.id
        session.reveal(id)!!.use { assertEquals(generated, it.latest.secret.password) }
        form.set(Field.TITLE, "Example")
        form.set(Field.USERNAME, "pavel")
        assertTrue(form.save())
        val saved = session.vault!!.entries.filter { it.title == "Example" }
        assertEquals(listOf(id), saved.map { it.id }, "the same entry, not a second one")
        assertEquals("pavel", saved.single().username)

        // Editing: a new version at once, the old password in the history; Cancel doesn't undo it.
        val edit = EntryFormModel(session, saved.single(), privacy = false, generator)
        assertTrue(edit.generate())
        val again = edit.state.value.value(Field.PASSWORD)
        edit.close()
        session.reveal(id)!!.use {
            assertEquals(again, it.latest.secret.password)
            assertTrue(it.versions.any { v -> v.secret.password == generated })
        }

        val broken = EntryFormModel(session, null, privacy = false, GeneratorSettings(lowercase = false, uppercase = false, digits = false, symbols = false))
        assertFalse(broken.generate())
        assertTrue(broken.state.value.hints[Row.PASSWORD]!!.endsWith("Fix it in Tools › Password generator."))
    }

    @Test
    fun aCloneIsANewEntryFilledInWithoutTheHistory() = runBlocking {
        val id = session.add(NewItem(tpm2.vault.ItemKind.LOGIN, "Bank", Secret("old", "pin 1234"), "pavel", "bank.example", protect = true))!!
        assertTrue(session.edit(id, ItemChanges(password = "s3cret")))
        val form = EntryFormModel(session, session.list.value.items.single { it.id == id }, privacy = true, generator)
        assertTrue(form.start())
        form.set(Field.USERNAME, "pavel2") // typed, not saved: the copy has it, the original doesn't
        val before = trezor.confirmations
        val copy = form.clone()!!
        assertTrue(trezor.confirmations > before, "revealed for it")
        form.close()
        assertTrue(copy.start())
        val s = copy.state.value
        assertTrue(s.isNew)
        assertEquals("Bank", s.copyOf)
        assertEquals("Bank (copy)" to "pavel2", s.value(Field.TITLE) to s.value(Field.USERNAME))
        assertEquals("s3cret" to "s3cret", s.value(Field.PASSWORD) to s.value(Field.REPEAT))
        assertTrue(s.protect)
        assertEquals(0, ports.said.count { it.startsWith("problem") })
        assertTrue(copy.save())
        val saved = session.vault!!.entries.single { it.title == "Bank (copy)" }
        assertEquals(1, saved.versions, "no history")
        session.reveal(saved.id)!!.use { assertEquals("pin 1234", it.latest.secret.note) }
        assertEquals("pavel", session.vault!!.entries.single { it.id == id }.username, "the original as it was")
    }

    @Test
    fun editingKeepsTheSecretsClosedUntilRevealed() = runBlocking {
        val id = session.add(NewItem(tpm2.vault.ItemKind.LOGIN, "Bank", Secret("s3cret", "pin 1234")))!!
        val form = EntryFormModel(session, session.list.value.selected, privacy = true, generator)
        assertTrue(form.start())
        val closed = form.state.value
        assertEquals(emptySet(), closed.open)
        assertTrue(closed.hasNote && !closed.hasTotp, "the note is saved, a 2FA key isn't")
        assertEquals(listOf("F1 Help", "F2 Save", "F3 Generate", "F4 Reveal", "F7 Attach", "F8 Trash", "F9 Clone", "F10 Cancel"), keys(form))
        form.open(Row.NOTE)
        assertEquals("Leave empty to keep the current note.", form.state.value.hints[Row.NOTE])

        val before = trezor.confirmations
        assertTrue(form.reveal())
        assertEquals(before + 1, trezor.confirmations)
        val shown = form.state.value
        assertEquals("s3cret" to "pin 1234", shown.value(Field.PASSWORD) to shown.value(Field.NOTE))
        assertTrue(shown.revealed && !shown.masked && shown.open == Row.entries.toSet())
        assertTrue("F4 Hide" in keys(form))
        form.toggleMask()
        assertTrue("F4 Show" in keys(form))

        form.set(Field.NOTE, "") // revealed, then cleared: on purpose
        form.set(Field.TITLE, "My bank")
        assertTrue(form.save())
        form.close()
        session.reveal(id)!!.use { assertEquals("My bank" to "", it.latest.title to it.latest.secret.note) }

        // F8: to the trash, with its history (restored from there, or deleted for good); the form is done.
        val again = EntryFormModel(session, session.list.value.selected, privacy = true, generator)
        assertTrue(again.delete())
        assertTrue(again.state.value.done)
        assertTrue(session.vault!!.entries.single().trashed)
        assertTrue(session.list.value.items.isEmpty())
        assertFalse(EntryFormModel(session, null, privacy = true, generator).delete(), "a new one: nothing to delete")
    }

    @Test
    fun unprotectingRevealsFirstAndAnUnprotectedOneOpensRevealed() = runBlocking {
        session.add(NewItem(tpm2.vault.ItemKind.LOGIN, "Forum", Secret("pw")))
        val form = EntryFormModel(session, session.list.value.selected, privacy = false, generator)
        assertTrue(form.start())
        form.setProtect(false)
        val before = trezor.confirmations
        assertTrue(form.save())
        assertEquals(before + 1, trezor.confirmations, "revealed to unprotect")
        form.close()

        val again = EntryFormModel(session, session.list.value.selected, privacy = true, generator)
        val asked = trezor.confirmations
        assertTrue(again.start())
        assertEquals(asked, trezor.confirmations, "unprotected: revealed without asking")
        assertTrue(again.state.value.revealed && again.state.value.masked, "masked, in privacy mode")
        assertEquals("Second note", again.state.value.noteLabel)
        again.close()
    }

    @Test
    fun theTwoFactorCodeIsCopiedAndFilesAttached() = runBlocking {
        session.add(NewItem(tpm2.vault.ItemKind.LOGIN, "Mail", Secret("pw", totp = "JBSWY3DPEHPK3PXP"), protect = false))
        val form = EntryFormModel(session, session.list.value.selected, privacy = false, generator)
        form.start()
        form.copyCode()
        assertEquals(6, ports.copied!!.length)
        assertEquals("2FA code copied.", ports.said.last())
        val file = dir.resolve("api.key").also { it.toFile().writeText("KEY") }
        assertTrue(form.attach(file.toString()))
        val attached = form.state.value.files.single()
        assertEquals("api.key", attached.name)
        assertEquals("Attached “api.key”: it's saved already.", ports.said.last())
        form.fileDeleted(attached.id)
        assertTrue(form.state.value.files.isEmpty())
        assertNull(form.state.value.error)
        form.close()
    }

    @Test
    fun aNewEntrysFilesAreAttachedWhenItIsSaved() = runBlocking {
        val cert = dir.resolve("cert.pem").also { it.toFile().writeText("CERT") }
        val key = dir.resolve("server.key").also { it.toFile().writeText("KEY") }
        val form = EntryFormModel(session, null, privacy = false, generator)
        assertTrue(form.start())
        assertTrue(form.attach(cert.toString()))
        assertTrue(form.attach(key.toString()))
        assertTrue(form.attach(key.toString()))
        assertEquals("“server.key” is attached when you save.", ports.said.last())
        assertEquals(listOf("cert.pem", "server.key"), form.state.value.pendingNames, "once each, waiting for Save")
        assertTrue(session.vault!!.files.isEmpty(), "nothing encrypted yet")
        form.dropPending(key.toString())

        form.set(Field.TITLE, "Prod API")
        form.set(Field.PASSWORD, "pw")
        assertTrue(form.save())
        val entry = session.list.value.selected!!
        assertEquals("Prod API", entry.title, "the entry stays selected")
        assertEquals(listOf("cert.pem" to entry.id), session.vault!!.files.map { it.name to it.entryId })
    }

    @Test
    fun olderVersionsArePagedWithoutTheTrezorTheirSecretsOnceRevealed() = runBlocking {
        val id = session.add(NewItem(tpm2.vault.ItemKind.LOGIN, "Bank", Secret("first"), url = "a.com"))!!
        assertTrue(session.edit(id, ItemChanges(title = "My bank", password = "second"), null))
        val form = EntryFormModel(session, session.list.value.selected, privacy = false, generator)
        assertTrue(form.start())
        assertEquals(2, form.state.value.versions)
        assertTrue(form.generateQuestion()!!.startsWith("A new version of “My bank” will be saved right away, with a generated password (20 characters"))
        form.set(Field.USERNAME, "me")
        assertTrue(form.generateQuestion()!!.endsWith("What else you changed isn't in it: F2 Save saves that."))
        form.set(Field.USERNAME, "")
        assertNull(EntryFormModel(session, null, privacy = false, generator).generateQuestion(), "a new one: nothing asked")
        assertTrue(form.canPage(-1) && !form.canPage(+1))

        val before = trezor.confirmations
        form.page(-1)
        val older = form.state.value.older!!
        assertEquals("Bank" to "a.com", older.value(Field.TITLE) to older.value(Field.URL))
        assertFalse(older.secrets, "not revealed: its public fields only")
        assertEquals("", older.value(Field.PASSWORD))
        assertEquals(before, trezor.confirmations, "no Trezor to page")
        assertEquals(listOf("F1 Help", "F4 Reveal", "F6 Purge", "F10 Cancel"), keys(form))
        form.set(Field.TITLE, "typed") // read-only: nothing typed
        assertFalse(form.save(), "nothing saved from an older version")

        assertTrue(form.reveal())
        assertEquals(before + 1, trezor.confirmations)
        val revealed = form.state.value.older!!
        assertTrue(revealed.secrets)
        assertEquals("first", revealed.value(Field.PASSWORD))
        form.copyPassword()
        assertEquals("first", ports.copied)

        form.page(+1)
        val back = form.state.value
        assertNull(back.older, "the latest: the form again")
        assertEquals("My bank" to "second", back.value(Field.TITLE) to back.value(Field.PASSWORD))

        // Purged: a new item with the latest version, the old one (and its history) in the trash.
        assertTrue("F6 Purge" in keys(form))
        assertTrue(form.purgeQuestion()!!.startsWith("“My bank” starts afresh with only its latest version"), form.purgeQuestion())
        val confirmations = trezor.confirmations
        assertTrue(form.purge())
        assertEquals(confirmations, trezor.confirmations, "revealed already: no second confirmation")
        assertTrue(form.state.value.done)
        val fresh = session.list.value.selected!!
        assertTrue(fresh.id != id)
        assertEquals("My bank" to 1, fresh.title to fresh.versions)
        assertTrue(session.vault!!.entries.single { it.id == id }.trashed)
        assertEquals("second", session.vault!!.reveal(fresh.id).latest.secret.password)
        form.close()
    }
}
