package tpm2.app

import tpm2.vault.AppConfigFile
import tpm2.vault.SyncTarget
import tpm2.vault.VaultFolder
import java.nio.file.Files
import kotlin.io.path.createDirectories
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WorkspaceTest {
    private val dir = Files.createTempDirectory("tpm2-workspace")

    @AfterTest
    fun cleanUp() {
        dir.toFile().deleteRecursively()
    }

    @Test
    fun aVaultIsSyncedOnlyWhenItsSyncIsOn() {
        val file = AppConfigFile(dir.resolve("config.json"))
        val workspace = Workspace(file)
        val place = SyncTarget("folder", SyncTarget.FOLDER, path = dir.resolve("place").toString())
        workspace.saveSyncTarget(place)
        val fresh = VaultFolder(dir.resolve("vaults/aaaa").createDirectories())
        val old = VaultFolder(dir.resolve("vaults/bbbb").createDirectories()).also { it.path.resolve(".sync").createDirectories() }

        assertFalse(workspace.syncOn(fresh), "a new vault isn't synced")
        assertEquals(emptyList(), workspace.syncTargets(fresh))
        assertTrue(workspace.syncOn(old), "one synced before stays synced")
        assertEquals(listOf(place), workspace.syncTargets(old))

        workspace.setSync(fresh.id, true)
        workspace.setSync(old.id, false)
        assertEquals(listOf(place), workspace.syncTargets(fresh))
        assertEquals(emptyList(), workspace.syncTargets(old), "the choice wins")
        // Kept on this computer.
        val again = Workspace(file)
        assertTrue(again.syncOn(fresh) && !again.syncOn(old))
    }
}
