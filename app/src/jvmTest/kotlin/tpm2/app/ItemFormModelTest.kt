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

        // Editing a protected card: its public fields at once, without the Trezor; the secrets hidden.
        val before = trezor.confirmations
        val edit = CardFormModel(session, card, privacy = false, protectNew = true, year = 2026, month = 12)
        assertTrue(edit.start())
        assertEquals(before, trezor.confirmations, "nothing revealed")
        assertFalse(edit.state.value.revealed)
        assertEquals("", edit.state.value.value(ItemFields.NUMBER))
        assertEquals("Visa •••• 1111", edit.hiddenText(ItemFields.NUMBER))
        assertEquals(listOf("F1 Help", "F2 Save", "F4 Reveal", "F8 Trash", "F9 Clone", "F10 Cancel"), edit.state.value.keys.map { "F${it.fKey} ${it.label}" })
        edit.set(ItemFields.HOLDER, "PAVEL")
        edit.set(ItemFields.EXPIRY, "09/31")
        assertTrue(edit.save())
        val saved = session.list.value.items.single { it.id == card.id }
        assertEquals(mapOf(ItemFields.HOLDER to "PAVEL", ItemFields.EXPIRY to "09/31", ItemFields.LAST4 to "1111", ItemFields.BRAND to "VISA"), saved.fields)
        edit.close()

        // Reveal: the secrets filled in, what was typed meanwhile kept.
        val again = CardFormModel(session, saved, privacy = false, protectNew = true, year = 2026, month = 12)
        assertTrue(again.start())
        again.set(ItemFields.HOLDER, "P. N.")
        assertTrue(again.reveal())
        assertEquals("4111 1111 1111 1111" to "123", again.state.value.value(ItemFields.NUMBER) to again.state.value.value(ItemFields.CVV))
        assertEquals("P. N.", again.state.value.value(ItemFields.HOLDER))
        assertTrue(again.save())
        again.close()
        val revealed = session.reveal(card.id)!!
        assertEquals("123", revealed.latest.secret.fields[ItemFields.CVV], "the secrets kept")
        revealed.close()

        // Clone: a new card filled in (the secrets revealed for it), saved as a second one.
        val cloning = CardFormModel(session, session.list.value.items.single { it.id == card.id }, privacy = false, protectNew = true, year = 2026, month = 12)
        assertTrue(cloning.start())
        val copy = cloning.clone()!!
        cloning.close()
        assertTrue(copy.start())
        assertTrue(copy.state.value.isNew && copy.state.value.revealed)
        assertEquals("Visa •••• 1111 (copy)" to "4111 1111 1111 1111", copy.state.value.value(ItemFormModel.TITLE) to copy.state.value.value(ItemFields.NUMBER))
        assertEquals("P. N.", copy.state.value.value(ItemFields.HOLDER))
        assertTrue(copy.save())
        val cloned = session.list.value.selected!!
        assertTrue(cloned.id != card.id)
        assertEquals(1, cloned.versions)
        session.reveal(cloned.id)!!.use { assertEquals("123", it.latest.secret.fields[ItemFields.CVV]) }
    }

    @Test
    fun aSeedsWalletIsChangedWithoutRevealingAndUnprotectingRevealsFirst() = runBlocking {
        val form = SeedFormModel(session, null, privacy = false)
        form.start()
        form.set(ItemFields.MNEMONIC, "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about")
        assertTrue(form.save())
        val seed = session.list.value.selected!!
        val before = trezor.confirmations
        val edit = SeedFormModel(session, seed, privacy = false)
        assertTrue(edit.start())
        assertEquals("12 words, hidden", edit.hiddenText(ItemFields.MNEMONIC))
        edit.set(ItemFields.WALLET, "Model T")
        assertTrue(edit.save())
        assertEquals(before, trezor.confirmations, "no confirmation")
        val saved = session.list.value.items.single { it.id == seed.id }
        assertEquals("Model T", saved.fields[ItemFields.WALLET])
        assertEquals("12", saved.fields[ItemFields.WORDS], "the rest kept")
        edit.close()
        // Unprotecting needs the secrets: saving reveals them first.
        val open = SeedFormModel(session, saved, privacy = false)
        assertTrue(open.start())
        open.setProtect(false)
        assertTrue(open.save())
        assertTrue(open.state.value.revealed)
        assertFalse(session.list.value.items.single { it.id == seed.id }.protected)
        open.close()
        // Unprotected: it opens revealed.
        val plain = SeedFormModel(session, session.list.value.items.single { it.id == seed.id }, privacy = false)
        assertTrue(plain.start())
        assertTrue(plain.state.value.revealed)
        assertTrue(plain.state.value.value(ItemFields.MNEMONIC).startsWith("abandon"))
        plain.close()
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
