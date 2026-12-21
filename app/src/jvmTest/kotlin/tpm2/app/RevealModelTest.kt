package tpm2.app

import kotlinx.coroutines.runBlocking
import tpm2.vault.AppFolder
import tpm2.vault.DeviceHint
import tpm2.vault.ItemFields
import tpm2.vault.ItemKind
import tpm2.vault.Secret
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RevealModelTest {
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
        var copied: String? = null
        override suspend fun <T> run(message: String, task: () -> T) = task()
        override fun info(text: String) { said += text }
        override fun error(text: String) { said += text }
        override fun problem(error: Throwable) = throw AssertionError(error)
        override fun copy(text: String) = "Copied.".also { copied = text }
        override fun copySecret(text: String, what: String) = "$what copied.".also { copied = text }
        override fun paste(): String? = copied
        override fun status(text: String, cancellable: Boolean, onCancel: (() -> Unit)?) {}
        override val isCancelled = false
        override fun confirm(title: String, text: String) = true
        override fun post(block: () -> Unit) = block()
    }

    private val dir = Files.createTempDirectory("tpm2-reveal")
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

    @Test
    fun inTheTrashItIsDeletedForGoodAndNotEdited() = runBlocking {
        val id = session.add(NewItem(ItemKind.LOGIN, "GitHub", Secret("pw1")))!!
        assertTrue(session.trash(id))
        val entry = session.vault!!.entries.single { it.id == id }
        session.reveal(id)!!.use { revealed ->
            val model = RevealModel(session, entry, revealed, privacy = true)
            val keys = model.keys.map { "F${it.fKey} ${it.label}" }
            assertTrue("F8 Delete for good" in keys && keys.none { it.startsWith("F4") }, keys.toString())
            assertEquals("Delete “GitHub” for good, with its history?\nThis cannot be undone.", model.deleteQuestion)
            assertTrue(model.delete())
            assertTrue(session.vault!!.entries.none { it.id == id }, "gone for good")
        }
    }

    @Test
    fun versionsAreShownMaskedPagedAndCopied() = runBlocking {
        val id = session.add(NewItem(ItemKind.LOGIN, "GitHub", Secret("pw1"), username = "pavel"))!!
        session.edit(id, ItemChanges(password = "pw2", totp = "JBSWY3DPEHPK3PXP"))
        val entry = session.list.value.selected!!
        session.reveal(id)!!.use { revealed ->
            val model = RevealModel(session, entry, revealed, privacy = true)
            assertTrue(model.header { "T" }.startsWith("2 of 2 (latest) · T"))
            assertEquals("Changed: password, 2FA key", model.changes)
            val rows = model.rows.associate { it.name to it.value }
            assertEquals("•".repeat(12), rows["Password"], "masked")
            assertEquals(listOf("F2 Show", "F3 Copy password", "F4 Edit", "F5 Copy code", "F6 Copy user", "F8 Trash", "F10 Close"), model.keys.map { "F${it.fKey} ${it.label}" })
            model.toggleHidden()
            assertEquals("pw2", model.rows.single { it.name == "Password" }.value)
            model.page(-1)
            assertEquals("pw1", model.rows.single { it.name == "Password" }.value)
            assertEquals("none", model.rows.single { it.name == "2FA key" }.value, "the older version has no key")
            assertEquals("First version. PgDn: newer.", model.changes)
            model.copySecret()
            assertEquals("pw1", ports.copied)
            model.copySecond()
            assertEquals("This version has no 2FA key.", ports.said.last())
            model.copyUser()
            assertEquals("Username copied.", ports.said.last())
            model.then(RevealModel.Next.EDIT)
            assertEquals(RevealModel.Next.EDIT, model.state.value.next)
        }
    }

    @Test
    fun aSecretNoteIsHiddenUntilShownASecondNoteIsnt() = runBlocking {
        val id = session.add(NewItem(ItemKind.LOGIN, "Bank", Secret("pw", note = "PIN 1234")))!!
        session.reveal(id)!!.use { revealed ->
            val model = RevealModel(session, session.list.value.selected!!, revealed, privacy = true)
            assertEquals("Hidden: F2 shows the note.", model.rows.single { it.name == "Secret note" }.value)
            model.toggleHidden()
            assertEquals("PIN 1234", model.rows.single { it.name == "Secret note" }.value)
        }
        val open = session.add(NewItem(ItemKind.LOGIN, "Forum", Secret("pw", note = "hint"), protect = false))!!
        session.reveal(open)!!.use { revealed ->
            val model = RevealModel(session, session.list.value.selected!!, revealed, privacy = true)
            assertEquals("hint", model.rows.single { it.name == "Second note" }.value, "not secret: shown")
        }
    }

    @Test
    fun aCardShowsItsLastDigitsUntilShownAndASeedIsntCopied() = runBlocking {
        session.add(NewItem(ItemKind.CARD, "Visa", Secret("", fields = mapOf(ItemFields.NUMBER to "4111111111111111", ItemFields.CVV to "123")), fields = mapOf(ItemFields.LAST4 to "1111", ItemFields.BRAND to "VISA")))
        val card = session.list.value.selected!!
        session.reveal(card.id)!!.use { revealed ->
            val model = RevealModel(session, card, revealed, privacy = true)
            assertEquals("•••• •••• •••• 1111", model.rows.single { it.name == "Number" }.value)
            assertEquals("•••", model.rows.single { it.name == "CVC" }.value)
            assertTrue("F5 Copy CVC" in model.keys.map { "F${it.fKey} ${it.label}" })
        }
        session.add(NewItem(ItemKind.SEED, "Safe", Secret("", fields = mapOf(ItemFields.MNEMONIC to "abandon about"))))
        val seed = session.list.value.selected!!
        session.reveal(seed.id)!!.use { revealed ->
            val model = RevealModel(session, seed, revealed, privacy = true)
            assertEquals("Hidden: F2 shows the words.", model.rows.single { it.name == "Words" }.value)
            assertTrue(model.keys.none { it.action == RevealModel.Action.COPY_SECRET }, "seeds aren't copied")
            assertTrue(model.delete())
            assertEquals(RevealModel.Next.DELETED, model.state.value.next)
        }
    }
}
