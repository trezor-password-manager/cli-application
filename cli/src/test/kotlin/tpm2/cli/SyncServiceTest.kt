package tpm2.cli

import tpm2.sync.FolderProvider
import tpm2.sync.TargetResult
import tpm2.vault.*
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SyncServiceTest {
    private val dir: Path = Files.createTempDirectory("tpm2-service")

    @AfterTest
    fun cleanUp() {
        dir.toFile().deleteRecursively()
    }

    /** Stands in for a Trezor. */
    private val device = object : DeviceCipher {
        override fun cipherKeyValue(path: String, label: String, value: ByteArray, encrypt: Boolean, askOnEncrypt: Boolean, askOnDecrypt: Boolean): ByteArray {
            val pad = "1|$path|$label|$askOnEncrypt|$askOnDecrypt".hashCode()
            return ByteArray(value.size) { i -> (value[i].toInt() xor (pad shr (i % 4 * 8)) xor i * 31).toByte() }
        }
    }

    @Test
    fun aChangeIsSyncedRightAfterItIsSaved() {
        val folder = AppFolder(dir.resolve("data"))
        val vault = folder.createVault(device, "V")
        val cloud = SyncTarget("cloud", SyncTarget.FOLDER, path = dir.resolve("cloud").toString(), vaults = listOf(vault.id))
        val results = LinkedBlockingQueue<List<TargetResult>>()
        // A long interval: only the first sync and the requested ones run.
        SyncService(folder.vault(vault.id), { listOf(cloud) }, Duration.ofHours(1)) { results.put(it) }.start().use { service ->
            assertNotNull(results.poll(10, TimeUnit.SECONDS), "the first sync")
            vault.onCommit = { service.request() }
            vault.add("GitHub", "pavel", "", Secret("pw"))
            val after = results.poll(10, TimeUnit.SECONDS)
            assertNotNull(after)
            assertEquals(1, after.single().result?.uploaded, after.toString())
        }
        val remote = FolderProvider(dir.resolve("cloud")).store(vault.id).list().keys
        assertEquals(2, remote.count { it.startsWith("changes/") }, remote.toString())
        assertTrue(Vault.HEADER in remote)
        vault.close()
    }

    @Test
    fun aSyncSaysWhenItStartsAndWhenItsDone() {
        val folder = AppFolder(dir.resolve("data"))
        val vault = folder.createVault(device, "V")
        val cloud = SyncTarget("cloud", SyncTarget.FOLDER, path = dir.resolve("cloud").toString())
        val events = LinkedBlockingQueue<String>()
        SyncService(folder.vault(vault.id), { listOf(cloud) }, Duration.ofHours(1), onStart = { events.put("started") }) {
            events.put("done")
        }.start().use {
            assertEquals("started", events.poll(10, TimeUnit.SECONDS))
            assertEquals("done", events.poll(10, TimeUnit.SECONDS))
        }
        vault.close()
    }
}
