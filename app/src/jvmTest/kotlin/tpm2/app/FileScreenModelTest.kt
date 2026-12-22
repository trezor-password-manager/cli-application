package tpm2.app

import kotlinx.coroutines.runBlocking
import tpm2.vault.AppFolder
import tpm2.vault.DeviceHint
import tpm2.vault.FileStatus
import tpm2.vault.ItemKind
import tpm2.vault.Secret
import java.nio.file.Files
import kotlin.io.path.deleteExisting
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class FileScreenModelTest {
    private class FakeTrezor : SessionDevice {
        override fun cipherKeyValue(path: String, label: String, value: ByteArray, encrypt: Boolean, askOnEncrypt: Boolean, askOnDecrypt: Boolean): ByteArray {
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
        override suspend fun <T> run(message: String, task: () -> T) = task()
        override fun info(text: String) { said += text }
        override fun error(text: String) { said += text }
        override fun problem(error: Throwable) = throw AssertionError(error)
        override fun copy(text: String) = "Copied."
        override fun copySecret(text: String, what: String) = "Copied."
        override fun paste(): String? = null
        override fun status(text: String, cancellable: Boolean, onCancel: (() -> Unit)?) {}
        override val isCancelled = false
        override fun confirm(title: String, text: String) = true
        override fun post(block: () -> Unit) = block()
    }

    private val dir = Files.createTempDirectory("tpm2-file")
    private val ports = Ports()
    private val session = AppSession(AppPorts(ports, ports, ports, FakeTrezor(), ports, ports, ports, DesktopFiles()))

    init {
        runBlocking { session.create("One", null, FolderVault.maker(AppFolder(dir.resolve("data"))) { emptyList() }) }
    }

    @AfterTest
    fun cleanUp() {
        session.lock()
        dir.toFile().deleteRecursively()
    }

    private fun keys(model: FileScreenModel) = model.keys.map { "F${it.fKey} ${it.label}" }

    @Test
    fun theKeysFollowWhatTheFileThereIs() = runBlocking {
        val owner = session.add(NewItem(ItemKind.LOGIN, "Prod API", Secret("pw")))!!
        val source = dir.resolve("api.key").also { it.writeText("KEY=1") }
        val file = session.addFile(source.toString(), owner)!!
        val model = FileScreenModel(session, file, canDetach = true)
        assertTrue(model.open())
        assertEquals(FileStatus.SAME, model.state.value.status)
        assertEquals("Prod API", model.state.value.owner)
        assertEquals("KEY=1", model.state.value.text)
        assertEquals(listOf("F1 Help", "F3 Export", "F4 Edit", "F5 Restore", "F6 Re-import", "F7 Find", "F8 Trash", "F9 To Window", "F10 Close"), keys(model))
        assertEquals(null, model.reimportQuestion, "the same there: another file to choose")
        assertFalse(model.restore())
        assertEquals("The file there is the same as in the vault.", ports.said.last())

        // Changed there: F6 asks to import that one; the text shown is the new one (not decrypted again).
        source.writeText("KEY=2")
        val again = FileScreenModel(session, file)
        assertTrue(again.open())
        assertEquals(FileStatus.CHANGED, again.state.value.status)
        assertTrue(again.reimportQuestion!!.contains("differs from the vault"))
        assertTrue(again.reimport(null))
        assertNotEquals(file.id, again.state.value.file.id, "a new content, a new ID")
        assertEquals(FileStatus.SAME, again.state.value.status)
        assertEquals("KEY=2", again.state.value.text)
        assertEquals("Imported: saved already.", ports.said.last())

        source.deleteExisting()
        val missing = FileScreenModel(session, again.state.value.file)
        assertTrue(missing.open())
        assertEquals(FileStatus.MISSING, missing.state.value.status)
        assertTrue(missing.restore())
        assertEquals("KEY=2", source.readText())
        assertEquals(FileStatus.SAME, missing.state.value.status)
    }

    @Test
    fun aTextFileIsShownEditedAndSavedInMemory() = runBlocking {
        val owner = session.add(NewItem(ItemKind.LOGIN, "Server", Secret("pw")))!!
        val source = dir.resolve("notes.txt").also { Files.write(it, "\uFEFFone\r\ntwo\r\n".toByteArray()) }
        val file = session.addFile(source.toString(), owner)!!
        val model = FileScreenModel(session, file)
        assertTrue(model.open())
        val s = model.state.value
        assertEquals("one\ntwo\n", s.text, "the mark and the CRs not shown")
        assertEquals("2 lines · 8 B · CR LF", s.info)

        model.setText("not yet") // reading: not editable
        assertEquals("one\ntwo\n", model.state.value.text)
        model.edit()
        assertEquals(listOf("F1 Help", "F2 Save", "F7 Find", "F10 Cancel"), keys(model))
        model.setText("one\nthree\n")
        model.setNote("for the server")
        assertEquals("Discard the changes to “notes.txt”?", model.cancelQuestion)
        model.cancel()
        assertEquals("one\ntwo\n" to "", model.state.value.let { it.text to it.note }, "cancelled: as it was")
        assertTrue(model.state.value.done, "cancelled: closed (back to the list)")

        model.edit()
        model.setText("one\nthree\n")
        model.setTitle("Server notes")
        model.setNote("for the server")
        assertTrue(model.save())
        val saved = model.state.value.file
        assertNotEquals(file.id, saved.id, "a new content, a new ID")
        assertEquals("Server notes" to "for the server", saved.name to saved.publicNote)
        assertEquals(owner, saved.entryId, "still attached")
        assertEquals(FileStatus.CHANGED, model.state.value.status, "the file there differs now")
        val expected = java.security.MessageDigest.getInstance("SHA-256").digest("\uFEFFone\r\nthree\r\n".toByteArray()).joinToString("") { "%02x".format(it) }
        assertEquals(expected, saved.sha256, "the new content's checksum")
        assertFalse(model.state.value.changed)
        assertFalse(model.state.value.editing)
        assertEquals("Saved “Server notes”.", ports.said.last())
        // As saved: the mark and the line ends kept; the original file untouched.
        val export = dir.resolve("out.txt")
        assertTrue(model.export(export.toString()))
        assertEquals("\uFEFFone\r\nthree\r\n", String(Files.readAllBytes(export)))
        assertEquals("\uFEFFone\r\ntwo\r\n", String(Files.readAllBytes(source)))
        assertFalse("F9 To Window" in keys(model), "no To Window where it can't")
        model.cancel()
        assertTrue(model.state.value.done)
    }

    @Test
    fun findLooksInTheText() = runBlocking {
        val source = dir.resolve("hosts.txt").also { it.writeText("Prod: 10.0.0.1\nTest: 10.0.0.2\nprod backup: 10.0.0.3\n") }
        val model = FileScreenModel(session, session.addFile(source.toString())!!)
        assertTrue(model.open())
        assertTrue("F7 Find" in keys(model))
        model.openFind()
        assertTrue(model.state.value.findOpen)
        model.find("prod")
        assertEquals("1 of 2", model.state.value.findText, "case ignored")
        assertEquals(0 until 4, model.state.value.found)
        model.findNext(+1)
        assertEquals("2 of 2", model.state.value.findText)
        assertEquals(30 until 34, model.state.value.found)
        model.findNext(+1)
        assertEquals("1 of 2", model.state.value.findText, "around the end")
        model.findNext(-1)
        assertEquals("2 of 2", model.state.value.findText)
        model.find("nothing")
        assertEquals("not found", model.state.value.findText)
        assertEquals(null, model.state.value.found)
        model.find("10.0")
        model.findNext(+1)
        // Editing: the matches follow the text, the one shown stays.
        model.edit()
        model.setText("x\n" + model.state.value.text)
        assertEquals("2 of 3", model.state.value.findText)
        model.closeFind()
        assertFalse(model.state.value.findOpen)
        assertEquals("10.0", model.state.value.findQuery, "kept for F7 again")
    }

    @Test
    fun aFileThatIsntTextShowsWhy() = runBlocking {
        val pdf = session.addFile(dir.resolve("scan.pdf").also { it.writeText("x") }.toString())!!
        val model = FileScreenModel(session, pdf)
        assertTrue(model.open(edit = true))
        assertEquals("Not shown: it isn't text. F3 Export saves a decrypted copy.", model.state.value.notShownText)
        assertEquals("1 B", model.state.value.info)
        model.setText("typed") // not shown: no text to change
        assertEquals("", model.state.value.text)
        model.cancel() // opened editable (F4 in the list): Cancel closes it
        assertTrue(model.state.value.done)
        val bin = session.addFile(dir.resolve("data.dat").also { Files.write(it, byteArrayOf(1, 0, 2)) }.toString())!!
        val decrypted = FileScreenModel(session, bin)
        assertTrue(decrypted.open())
        assertEquals("it isn't text", decrypted.state.value.notShown)
    }

    @Test
    fun savingTheTitleAndNoteAndDeleting() = runBlocking {
        val file = session.addFile(dir.resolve("scan.pdf").also { it.writeText("x") }.toString())!!
        val model = FileScreenModel(session, file)
        assertTrue(model.open(edit = true))
        assertEquals(null, model.state.value.owner, "a file of its own")
        model.setTitle(" ")
        assertFalse(model.save())
        assertEquals("The title must not be empty.", model.state.value.error)
        model.setTitle("Passport")
        model.setNote("scan, 2026")
        assertTrue(model.save())
        assertEquals(file.id, model.state.value.file.id, "the content unchanged: the same ID")
        model.edit()
        model.cancel()
        assertTrue(model.state.value.done, "edited after reading: Cancel closes it too")
        assertEquals("Passport" to "scan, 2026", session.vault!!.file(file.id).let { it.name to it.publicNote })

        assertTrue(model.delete())
        assertTrue(model.state.value.deleted && model.state.value.done)
        assertTrue(session.vault!!.files.single().trashed, "to the trash: kept, hidden")
        assertTrue(session.list.value.items.none { it.id == file.id })
    }
}
