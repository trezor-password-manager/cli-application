package tpm2.app

import tpm2.vault.DeviceHint
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VaultModelsTest {
    private val blackBelt = DeviceHint("a", "Black belt")
    private val spare = DeviceHint("b", "")
    private val folders = mapOf(
        "/home" to listOf(VaultEntry("v1", "Work", listOf(spare)), VaultEntry("v2", "Personal", listOf(blackBelt)), VaultEntry("v3", "", emptyList())),
        "/usb" to emptyList(),
    )

    private fun choice(connected: List<ConnectedTrezor>, highlight: String? = null) =
        VaultChoiceModel({ folders[it].orEmpty() }, "/home", listOf("/usb", "/home"), { highlight }, { connected })

    @Test
    fun vaultsATrezorHereOpensComeFirst() {
        val model = choice(listOf(ConnectedTrezor(DeviceHint("a"), unlocked = true), ConnectedTrezor(spare, unlocked = false)))
        val s = model.state.value
        assertEquals(listOf("Personal", "Unnamed v3", "Work").take(1), s.rows.take(1).map { it.name }, "known to open: first")
        assertTrue(s.rows.first().available)
        assertEquals("  1: Black belt", s.trezors[0].text, "no label of its own: the one the vaults remember")
        assertEquals(VaultChoiceModel.TrezorLook.LOCKED, s.trezors[1].look)
        assertTrue(s.trezors[1].text.endsWith("(locked: PIN not entered yet)"))
        assertEquals(listOf("/home", "/usb"), model.folders)
        model.open()
        assertEquals(VaultChoiceModel.Choice.Open("/home", "v2"), model.state.value.choice)
    }

    @Test
    fun clearHistoryForgetsTheRecentFolders() {
        val plain = choice(emptyList())
        assertFalse(plain.canClearHistory, "not offered by the front end")
        var cleared = 0
        val places = folders + ("/usb" to listOf(VaultEntry("v9", "Archive", emptyList(), created = 0, changed = 0)))
        val model = VaultChoiceModel({ places[it].orEmpty() }, "/home", listOf("/usb", "/home"), { null }, { emptyList() },
            clearRecent = { cleared++; listOf("/home") })
        assertTrue(model.canClearHistory)
        assertTrue("F6 Clear history" in model.keys.map { "F${it.fKey} ${it.label}" })
        val archive = model.state.value.rows.single { it.vault.id == "v9" }
        assertEquals("/usb", archive.folder, "a recent folder's vault, with its path")
        assertTrue(archive.created.isNotEmpty() && archive.changed.isNotEmpty())
        model.select(model.state.value.rows.indexOf(archive))
        model.open()
        assertEquals(VaultChoiceModel.Choice.Open("/usb", "v9"), model.state.value.choice, "opened where it is")
        model.clearHistory()
        assertEquals(1, cleared)
        assertEquals(listOf("/home"), model.folders)
        assertFalse(model.state.value.rows.any { it.vault.id == "v9" }, "the recent folder's vaults gone")
        assertFalse(model.canClearHistory, "nothing left to clear")
    }

    @Test
    fun hintsSayWhatToDo() {
        val none = choice(emptyList(), highlight = "v1")
        assertEquals(VaultChoiceModel.TrezorLook.NONE, none.state.value.trezors.single().look)
        assertEquals("v1", none.state.value.row!!.vault.id, "the one opened last, highlighted")
        val other = choice(listOf(ConnectedTrezor(DeviceHint("z", "Other"), unlocked = true)))
        assertTrue(other.state.value.hint.startsWith("None is known to open with the connected Trezor"))
        other.changeFolder("/usb")
        assertEquals("No vault in this folder: F7 creates one, F5 gets one from a sync place.", other.state.value.hint)
        other.create()
        assertEquals(VaultChoiceModel.Choice.Create("/usb"), other.state.value.choice)
    }

    @Test
    fun browsingAPlace() {
        val here = mutableMapOf("v1" to "/home")
        val model = BrowseModel("Google Drive", listOf(VaultEntry("v1", "Work", listOf(blackBelt), 2048), VaultEntry("v2", "", emptyList()), VaultEntry("v3", "Open", emptyList())), { here[it] }, openVault = "v3")
        assertEquals(listOf("F4 Open", "F8 Remove", "F10 Close"), model.keys.map { "F${it.fKey} ${it.label}" })
        assertEquals("Checked out in ~: F4 (or Enter) opens it.", model.hint { "~" })
        model.select(1)
        assertEquals(BrowseModel.Action.CHECK_OUT, model.enterAction)
        assertTrue(model.removeQuestion { it }!!.contains("isn't on this computer"))
        model.checkedOut("/usb") // a folder no list knows yet
        model.open()
        assertEquals("/usb" to "v2", model.state.value.open)
        model.select(2)
        assertEquals(listOf("F10 Close"), model.keys.map { "F${it.fKey} ${it.label}" }, "the open vault: nothing but close")
        assertNull(model.removeQuestion { it })
        model.select(0)
        assertEquals("Removed “Work” from Google Drive", model.removed())
        assertEquals(listOf("v2", "v3"), model.state.value.rows.map { it.vault.id })
    }

    @Test
    fun aNewVaultNeedsAName() {
        val model = NewVaultModel(listOf(blackBelt, spare))
        assertFalse(model.create())
        assertEquals("Give the vault a name.", model.state.value.error)
        model.setLabel(" Family ")
        model.setTrezor(1)
        assertTrue(model.create())
        assertEquals("Family" to "b", model.label to model.trezorId)
        assertEquals("Trezor “Black belt”  a", model.trezorNames[0])
    }
}
