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
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppSessionTest {
    /** A Trezor stand-in: reversible, counts what it asks to confirm. */
    private class FakeTrezor : DeviceCipher {
        var confirmations = 0
        var unplugged = false
        override fun cipherKeyValue(path: String, label: String, value: ByteArray, encrypt: Boolean, askOnEncrypt: Boolean, askOnDecrypt: Boolean): ByteArray {
            if (unplugged) throw IllegalStateException("Lost the connection to the Trezor")
            if (if (encrypt) askOnEncrypt else askOnDecrypt) confirmations++
            val pad = "$path|$label|$askOnEncrypt|$askOnDecrypt".hashCode()
            return ByteArray(value.size) { i -> (value[i].toInt() xor (pad shr (i % 4 * 8)) xor i * 31).toByte() }
        }
        override fun deviceHint() = DeviceHint("dev1", "Black belt")
    }

    /** The ports, recording what the session said and did. */
    private class FakePorts : Tasks, Notices, Clipboard {
        val busy = mutableListOf<String>()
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
    private val session = AppSession(AppPorts(ports, ports, ports))

    @AfterTest
    fun cleanUp() {
        session.vault?.close()
        dir.toFile().deleteRecursively()
    }

    /** A vault with a protected password, a seed and a file, open in the session. */
    private fun opened(): Vault {
        val folder = AppFolder(dir.resolve("data"))
        val vault = folder.createVault(trezor, "One")
        vault.add("GitHub", "pavel", "", Secret("pw1"))
        vault.add("Safe", "", "", Secret("", fields = mapOf("mnemonic" to "abandon")), kind = ItemKind.SEED)
        vault.importFile(folder.vault(vault.id), dir.resolve("scan.pdf").also { it.writeText("x") })
        session.open(vault, FolderFiles(vault, folder.vault(vault.id)))
        return vault
    }

    private fun id(title: String) = session.list.value.items.single { it.title == title }.id

    @Test
    fun copyingRevealsThroughTheTrezorAndRefusesSeeds() = runBlocking {
        opened()
        val before = trezor.confirmations
        assertTrue(session.copySecret(id("GitHub")))
        assertEquals("pw1", ports.copied)
        assertEquals(before + 1, trezor.confirmations, "protected: the Trezor confirms")
        assertEquals(listOf("Copying the password of “GitHub”…"), ports.busy)
        assertEquals("Password copied.", ports.said.last())
        assertTrue(session.list.value.items.single { it.title == "GitHub" }.readAt > 0, "the read time, in the list")

        assertFalse(session.copySecret(id("Safe")))
        assertEquals("Seeds aren't copied: F2 shows the words to write down.", ports.said.last())
        assertEquals("pw1", ports.copied)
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
}
