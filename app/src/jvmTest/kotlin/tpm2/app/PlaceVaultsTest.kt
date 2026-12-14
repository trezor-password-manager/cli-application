package tpm2.app

import kotlinx.coroutines.runBlocking
import tpm2.sync.syncVault
import tpm2.vault.AppConfigFile
import tpm2.vault.AppFolder
import tpm2.vault.DeviceCipher
import tpm2.vault.SyncTarget
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlaceVaultsTest {
    private val dir: Path = Files.createTempDirectory("tpm2-place")

    @AfterTest
    fun cleanUp() {
        dir.toFile().deleteRecursively()
    }

    private val device = object : DeviceCipher {
        override fun cipherKeyValue(path: String, label: String, value: ByteArray, encrypt: Boolean, askOnEncrypt: Boolean, askOnDecrypt: Boolean): ByteArray {
            val pad = "1|$path|$label|$askOnEncrypt|$askOnDecrypt".hashCode()
            return ByteArray(value.size) { i -> (value[i].toInt() xor (pad shr (i % 4 * 8)) xor i * 31).toByte() }
        }
    }

    private class Ports : Tasks, Progress, Notices {
        val said = mutableListOf<String>()
        var stop = false
        override suspend fun <T> run(message: String, task: () -> T) = task()
        override fun status(text: String, cancellable: Boolean, onCancel: (() -> Unit)?) {}
        override val isCancelled get() = stop
        override fun info(text: String) { said += text }
        override fun error(text: String) { said += text }
        override fun problem(error: Throwable) { said += "problem: ${error.message}" }
    }

    @Test
    fun aPlacesVaultIsListedCheckedOutAndRemoved() = runBlocking {
        // A vault on another computer, synced to a folder place.
        val other = AppFolder(dir.resolve("other"))
        val vault = other.createVault(device, "Family")
        val place = SyncTarget("usb", SyncTarget.FOLDER, path = dir.resolve("usb").toString())
        syncVault(other.vault(vault.id), listOf(place))
        vault.close()

        val workspace = Workspace(AppConfigFile(dir.resolve("config.json")))
        val ports = Ports()
        val vaults = PlaceVaults(workspace, ports, ports, ports)
        val here = dir.resolve("here")
        val listing = assertNotNull(vaults.list(place))
        assertEquals(listOf("Family"), listing.entries.map { it.label })
        assertEquals(listOf(vault.id), vaults.notHere(listing, here).map { it.id }, "not here yet")

        // Stopped: nothing is left of it.
        ports.stop = true
        assertFalse(vaults.checkOut(listing, vault.id, here))
        assertTrue("Check-out cancelled" in ports.said)
        assertNull(vaults.localCopy(vault.id, here))

        ports.stop = false
        assertTrue(vaults.checkOut(listing, vault.id, here))
        assertEquals(here, vaults.localCopy(vault.id, here))
        assertTrue(vaults.notHere(listing, here).isEmpty())
        assertTrue(workspace.syncOn(AppFolder(here).vault(vault.id)), "got from a place: synced")

        assertTrue(vaults.remove(listing, vault.id))
        assertEquals(emptyList(), assertNotNull(vaults.list(place)).vaults)
    }
}
