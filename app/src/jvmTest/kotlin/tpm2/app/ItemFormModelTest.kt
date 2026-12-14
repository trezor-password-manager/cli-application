package tpm2.app

import kotlinx.coroutines.runBlocking
import tpm2.vault.AppFolder
import tpm2.vault.DeviceHint
import tpm2.vault.ItemFields
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ItemFormModelTest {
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
        override suspend fun <T> run(message: String, task: () -> T) = task()
        override fun info(text: String) {}
        override fun error(text: String) {}
        override fun problem(error: Throwable) = throw AssertionError(error)
        override fun copy(text: String) = "Copied."
        override fun copySecret(text: String, what: String) = "Copied."
        override fun paste(): String? = null
        override fun status(text: String, cancellable: Boolean, onCancel: (() -> Unit)?) {}
        override val isCancelled = false
        override fun confirm(title: String, text: String) = true
        override fun post(block: () -> Unit) = block()
    }

    private val dir = Files.createTempDirectory("tpm2-items")
    private val trezor = FakeTrezor()
    private val ports = Ports()
    private val session = AppSession(AppPorts(ports, ports, ports, trezor, ports, ports, ports, DesktopFiles()))

    init {
        runBlocking { session.create("One", null, FolderVault.maker(AppFolder(dir.resolve("data"))) { emptyList() }) }
    }

    @AfterTest
    fun cleanUp() {
        session.lock()
        dir.toFile().deleteRecursively()
    }

    @Test
    fun aCardIsCheckedAsTypedAndNamedByItsBrand() = runBlocking {
        val form = CardFormModel(session, null, privacy = true, protectNew = true, year = 2026, month = 12)
        assertTrue(form.start())
        assertEquals(listOf("F1 Help", "F2 Save", "F4 Show", "F10 Cancel"), form.state.value.keys.map { "F${it.fKey} ${it.label}" })
        assertEquals("MM/YY", form.expiryHint())
        form.set(ItemFields.NUMBER, "4111 1111 1111 1112")
        assertFalse(form.numberCheck().ok, "the check digit")
        form.set(ItemFields.NUMBER, "4111 1111 1111 1111")
        assertEquals(CardFormModel.NumberCheck("✓ Visa", true), form.numberCheck())
        form.set(ItemFields.EXPIRY, "08/25")
        assertEquals("expired", form.expiryHint())
        form.set(ItemFields.CVV, "12")
        assertFalse(form.save(), "a CVC of 2 digits")
        assertTrue(!form.state.value.error.isNullOrEmpty())
        form.set(ItemFields.CVV, "123")
        assertTrue(form.save())
        val card = session.list.value.selected!!
        assertEquals("Visa •••• 1111", card.title)
        assertEquals("08/25", card.fields[ItemFields.EXPIRY])

        // Editing starts from its revealed secrets.
        val edit = CardFormModel(session, card, privacy = false, protectNew = true, year = 2026, month = 12)
        assertTrue(edit.start())
        assertEquals("4111 1111 1111 1111" to "123", edit.state.value.value(ItemFields.NUMBER) to edit.state.value.value(ItemFields.CVV))
        assertTrue("F8 Delete" in edit.state.value.keys.map { "F${it.fKey} ${it.label}" })
        edit.close()
    }

    @Test
    fun aSeedIsCheckedAndOneThatDoesntCheckOutIsSavedMarked() = runBlocking {
        val form = SeedFormModel(session, null, privacy = false)
        form.start()
        assertTrue(form.state.value.protect, "seeds start protected")
        assertTrue(form.seedCheck().empty)
        assertFalse(form.save())
        assertEquals("Enter the seed's words.", form.state.value.error)
        form.set(ItemFields.MNEMONIC, "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about")
        assertEquals(SeedFormModel.SeedCheck("✓ BIP39 · 12 words", valid = true, empty = false), form.seedCheck())
        form.set(ItemFields.WALLET, "Safe 5")
        assertTrue(form.save())
        assertEquals("Safe 5", session.list.value.selected!!.title, "no title: the wallet's")

        val typo = SeedFormModel(session, null, privacy = false)
        typo.start()
        typo.set(ItemFields.MNEMONIC, "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon")
        assertFalse(typo.seedCheck().valid)
        assertTrue(typo.save())
        assertEquals("true", session.list.value.selected!!.fields[ItemFields.INVALID])
    }
}
