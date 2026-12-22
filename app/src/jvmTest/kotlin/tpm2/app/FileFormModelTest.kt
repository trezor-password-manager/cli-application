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

class FileFormModelTest {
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

    private fun keys(model: FileFormModel) = model.state.value.keys.map { "F${it.fKey} ${it.label}" }

    @Test
    fun theKeysFollowWhatTheFileThereIs() = runBlocking {
        val owner = session.add(NewItem(ItemKind.LOGIN, "Prod API", Secret("pw")))!!
        val source = dir.resolve("api.key").also { it.writeText("KEY=1") }
        val file = session.addFile(source.toString(), owner)!!
        val model = FileFormModel(session, file)
        model.start()
        assertEquals(FileStatus.SAME, model.state.value.status)
        assertEquals("Prod API", model.state.value.owner)
        assertEquals(listOf("F1 Help", "F2 Save", "F3 Export", "F4 Re-import", "F5 Restore", "F7 View", "F8 Trash", "F10 Cancel"), keys(model))
        assertFalse(model.restore())
        assertEquals("The file there is the same as in the vault.", ports.said.last())

        source.writeText("KEY=2")
        model.start()
        assertTrue("F6 Update" in keys(model), "changed there: Update")
        assertTrue(model.reimport(null))
        assertNotEquals(file.id, model.state.value.file.id, "a new content, a new ID")
        assertEquals(FileStatus.SAME, model.state.value.status)
        assertEquals("Imported: saved already.", ports.said.last())

        source.deleteExisting()
        model.start()
        assertEquals(FileStatus.MISSING, model.state.value.status)
        assertTrue(model.restore())
        assertEquals("KEY=2", source.readText())
        assertEquals(FileStatus.SAME, model.state.value.status)
    }

    @Test
    fun aTextFileIsShownEditedAndSavedInMemory() = runBlocking {
        val owner = session.add(NewItem(ItemKind.LOGIN, "Server", Secret("pw")))!!
        val source = dir.resolve("notes.txt").also { Files.write(it, "\uFEFFone\r\ntwo\r\n".toByteArray()) }
        val file = session.addFile(source.toString(), owner)!!
        val model = TextFileModel(session, file, canDetach = true)
        assertEquals(TextFileModel.Opened.TEXT, model.open())
        val s = model.state.value
        assertEquals("one\ntwo\n", s.text, "the mark and the CRs not shown")
        assertEquals("2 lines · 8 B · CR LF", s.info.replace("\u00a0", " "))
        assertEquals(listOf("F1 Help", "F4 Edit", "F6 Detach", "F7 File", "F10 Close"), model.keys.map { "F${it.fKey} ${it.label}" })

        model.setText("not yet") // reading: not editable
        assertEquals("one\ntwo\n", model.state.value.text)
        model.edit()
        assertEquals(listOf("F1 Help", "F2 Save", "F10 Cancel"), model.keys.map { "F${it.fKey} ${it.label}" })
        model.setText("one\nthree\n")
        assertEquals("Discard the changes to “notes.txt”?", model.cancelQuestion)
        model.cancel()
        assertEquals("one\ntwo\n", model.state.value.text, "cancelled: as it was")
        assertFalse(model.state.value.editing)

        model.edit()
        model.setText("one\nthree\n")
        assertTrue(model.save())
        val saved = model.state.value.file
        assertNotEquals(file.id, saved.id, "a new content, a new ID")
        assertEquals(owner, saved.entryId, "still attached")
        assertEquals(FileStatus.UNKNOWN, session.fileStatus(saved), "the file there isn't offered to replace it")
        assertFalse(model.state.value.changed)
        assertEquals("Saved “notes.txt”.", ports.said.last())
        // As saved: the mark and the line ends kept; the original file untouched.
        val again = TextFileModel(session, saved)
        assertEquals(TextFileModel.Opened.TEXT, again.open())
        assertEquals("one\nthree\n", again.state.value.text)
        val export = dir.resolve("out.txt")
        assertTrue(session.exportFile(saved, export.toString()))
        assertEquals("\uFEFFone\r\nthree\r\n", String(Files.readAllBytes(export)))
        assertEquals("\uFEFFone\r\ntwo\r\n", String(Files.readAllBytes(source)))
        assertEquals(listOf("F1 Help", "F4 Edit", "F7 File", "F10 Close"), again.keys.map { "F${it.fKey} ${it.label}" }, "no Detach where it can't")
        again.cancel()
        assertTrue(again.state.value.done)
    }

    @Test
    fun aFileThatIsntTextIsOfferedForExport() = runBlocking {
        val pdf = session.addFile(dir.resolve("scan.pdf").also { it.writeText("x") }.toString())!!
        assertEquals(TextFileModel.Opened.EXPORT, TextFileModel(session, pdf).open(), "by its name: not decrypted")
        val bin = session.addFile(dir.resolve("data.dat").also { Files.write(it, byteArrayOf(1, 0, 2)) }.toString())!!
        assertEquals(TextFileModel.Opened.EXPORT, TextFileModel(session, bin).open(), "decrypted: not text")
    }

    @Test
    fun savingAndDeleting() = runBlocking {
        val file = session.addFile(dir.resolve("scan.pdf").also { it.writeText("x") }.toString())!!
        val model = FileFormModel(session, file)
        model.start()
        assertEquals(null, model.state.value.owner, "a file of its own")
        model.set(FileFormModel.Field.TITLE, " ")
        assertFalse(model.save())
        assertEquals("The title must not be empty.", model.state.value.error)
        model.set(FileFormModel.Field.TITLE, "Passport")
        model.set(FileFormModel.Field.NOTE, "scan, 2026")
        assertTrue(model.save())
        assertTrue(model.state.value.done)
        assertEquals("Passport" to "scan, 2026", session.vault!!.file(file.id).let { it.name to it.publicNote })

        val other = FileFormModel(session, session.vault!!.file(file.id))
        assertTrue(other.delete())
        assertTrue(other.state.value.deleted)
        assertTrue(session.vault!!.files.single().trashed, "to the trash: kept, hidden")
        assertTrue(session.list.value.items.none { it.id == file.id })
    }
}
