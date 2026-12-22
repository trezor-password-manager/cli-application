package tpm2.gui

import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.rightClick
import androidx.compose.ui.test.click
import androidx.compose.ui.test.assert
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.size
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlinx.coroutines.runBlocking
import tpm2.app.ConnectedTrezor
import tpm2.app.SessionDevice
import tpm2.app.Workspace
import tpm2.vault.AppConfig
import tpm2.vault.AppConfigFile
import tpm2.vault.AppFolder
import tpm2.vault.DeviceHint
import tpm2.vault.ItemKind
import tpm2.vault.Secret
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeBytes
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class GuiTest {
    /** A Trezor stand-in: deterministic, as the other tests' ones. */
    private class FakeTrezor(private val hint: DeviceHint) : SessionDevice {
        override fun cipherKeyValue(path: String, label: String, value: ByteArray, encrypt: Boolean, askOnEncrypt: Boolean, askOnDecrypt: Boolean): ByteArray {
            val pad = "1|$path|$label|$askOnEncrypt|$askOnDecrypt".hashCode()
            return ByteArray(value.size) { i -> (value[i].toInt() xor (pad shr (i % 4 * 8)) xor i * 31).toByte() }
        }
        override fun deviceHint() = hint
        override fun current() = hint
        override fun connectedIds() = listOf(hint.id)
        override fun connectedTrezors() = listOf(ConnectedTrezor(hint, unlocked = true))
        override fun disconnect() {}
        override fun close() {}
    }

    private val dir: Path = Files.createTempDirectory("tpm2-gui")
    private val trezor = FakeTrezor(DeviceHint("dev1", "Black belt"))

    @AfterTest
    fun cleanUp() {
        dir.toFile().deleteRecursively()
    }

    /** A vault "Personal" with a password and a card, opened last on this (pretend) computer; the GUI on it, started. */
    private fun started(): Gui {
        val folder = AppFolder(dir.resolve("data"))
        val id = folder.createVault(trezor, "Personal").use { vault ->
            vault.add("GitHub", "pavel", "https://github.com", Secret("pw"))
            vault.add("Visa", "", "", Secret(""), kind = ItemKind.CARD, fields = mapOf("brand" to "Visa", "last4" to "1111", "expiry" to "08/29"))
            vault.id
        }
        val config = AppConfigFile(dir.resolve("config.json"))
        config.save(AppConfig().opened(folder.path.toAbsolutePath().normalize().toString(), id))
        val gui = Gui(Workspace(config)) { _, _ -> trezor }
        runBlocking { gui.start().join() }
        openChosen(gui)
        return gui
    }

    /** The vault window shows (at the start): opens the vault highlighted, as Enter does. */
    private fun openChosen(gui: Gui) = runBlocking {
        val model = gui.choose.value ?: error("the vault window isn't shown")
        gui.chooseAction(tpm2.app.VaultChoiceModel.Action.OPEN)
        gui.vaultChosen(model).join()
    }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "waited for $what" }
            Thread.sleep(20)
        }
    }

    @Test
    fun theVaultWindowShowsAtTheStartWithTheVaultUsedLast() = runComposeUiTest {
        val folder = AppFolder(dir.resolve("data"))
        val id = folder.createVault(trezor, "Personal").use { it.id }
        folder.createVault(trezor, "Work").close()
        val config = AppConfigFile(dir.resolve("config.json"))
        config.save(AppConfig().opened(folder.path.toAbsolutePath().normalize().toString(), id))
        val gui = Gui(Workspace(config)) { _, _ -> trezor }
        runBlocking { gui.start().join() }
        val model = gui.choose.value!!
        assertEquals(listOf("Personal", "Work"), model.state.value.rows.map { it.name })
        assertEquals("Personal", model.state.value.row?.name, "the one used last, highlighted")
        setContent { MainContent(gui) }
        onNodeWithText("Open a vault").assertExists()
        onNodeWithText("1: Black belt").assertExists() // the connected Trezor
        onNodeWithText("Work").performClick()
        waitForIdle()
        assertEquals("Work", model.state.value.row?.name)
        onNodeWithText("Open").performClick() // F2 Open
        waitUntil(timeoutMillis = 5_000) { gui.session.opened.value.label == "Work" }
        assertEquals(null, gui.choose.value, "closed")
        // Alt+V, O: the window again; Cancel keeps the open vault.
        gui.command(tpm2.app.CommandId.OPEN_VAULT)
        waitUntil(timeoutMillis = 5_000) { gui.choose.value != null }
        assertEquals("Work", gui.choose.value!!.state.value.row?.name, "the open one, highlighted")
        gui.chooseAction(tpm2.app.VaultChoiceModel.Action.CANCEL)
        waitUntil(timeoutMillis = 5_000) { gui.choose.value == null }
        assertEquals("Work", gui.session.opened.value.label)
        assertEquals(false, gui.quitting.value)
        gui.close()
    }

    @Test
    fun cancellingTheVaultWindowAtTheStartQuits() {
        // An empty folder, used last (not the real data folder).
        val empty = dir.resolve("empty").createDirectories().toAbsolutePath().normalize().toString()
        val config = AppConfigFile(dir.resolve("config.json")).apply { save(AppConfig().opened(empty, null)) }
        val gui = Gui(Workspace(config)) { _, _ -> trezor }
        runBlocking { gui.start().join() }
        val model = gui.choose.value!!
        assertEquals(empty, model.state.value.folder)
        assertEquals("Quit", model.keys.last().label)
        assertEquals("No vault in this folder: F7 creates one, F5 gets one from a sync place.", model.state.value.hint)
        runBlocking { gui.run {}.join() } // after what runs there
        gui.chooseAction(tpm2.app.VaultChoiceModel.Action.CANCEL)
        waitFor("quitting") { gui.quitting.value }
        gui.close()
    }

    @Test
    fun revealShowsTheItemAndItsKeysWork() = runComposeUiTest {
        val gui = started()
        val gitHub = gui.session.list.value.items.single { it.title == "GitHub" }
        runBlocking { gui.run { select(gitHub.id) }.join() }
        gui.command(tpm2.app.CommandId.REVEAL)
        waitUntil(timeoutMillis = 5_000) { gui.reveal.value != null }
        setContent { MainContent(gui) }
        // Only Reveal reveals: F7 opens the New menu.
        gui.revealAction(tpm2.app.RevealModel.Action.CLOSE)
        waitUntil(timeoutMillis = 5_000) { gui.reveal.value == null }
        gui.command(tpm2.app.CommandId.NEW)
        assertEquals(tpm2.app.MenuId.NEW, gui.openMenu.value)
        gui.openMenu(null)
        assertEquals(null, gui.reveal.value)
        gui.command(tpm2.app.CommandId.REVEAL)
        waitUntil(timeoutMillis = 5_000) { gui.reveal.value != null }
        waitForIdle()
        onNodeWithText("1 of 1 (latest)", substring = true).assertExists()
        // A right-click in it: its keys as a menu, Copy username among them.
        onNodeWithText("1 of 1 (latest)", substring = true).performMouseInput { rightClick() }
        waitForIdle()
        onNodeWithText("Copy username").assertExists()
        onNodeWithText("F6  Ctrl+B").assertExists()
        onNodeWithText("Copy username").performMouseInput { click() }
        waitForIdle()
        onNodeWithText("Copy username").assertDoesNotExist()
        onNodeWithText("pw").assertDoesNotExist() // privacy mode: hidden
        onNodeWithText("Show").performClick() // F2 Show
        waitForIdle()
        onNodeWithText("pw").assertExists()
        assertEquals("Hide", gui.reveal.value!!.keys.first().label)
        // Close: the window goes, the secrets are wiped.
        onNodeWithText("Close").performClick()
        waitUntil(timeoutMillis = 5_000) { gui.reveal.value == null }
        // Delete from the window: to the trash, no question.
        gui.command(tpm2.app.CommandId.REVEAL)
        waitUntil(timeoutMillis = 5_000) { gui.reveal.value != null }
        gui.revealAction(tpm2.app.RevealModel.Action.DELETE)
        waitUntil(timeoutMillis = 5_000) { gui.reveal.value == null }
        assertEquals(listOf("Visa"), gui.session.list.value.items.map { it.title })
        gui.close()
    }

    @Test
    fun showsTheVaultsItems() = runComposeUiTest {
        val gui = started()
        assertEquals("Personal", gui.session.opened.value.label)
        assertEquals(listOf("Visa", "GitHub"), gui.session.list.value.items.map { it.title }, "newest first")
        setContent { MainContent(gui) }
        onNodeWithText("GitHub").assertExists()
        onNodeWithText("2 of 2").assertExists()
        // The details: what's selected (the first, the newest), with its kind's rows.
        onNodeWithText("Holder").assertExists()
        // View › Passwords shows that type only (no row of types above the list).
        onNodeWithText("F6").assertDoesNotExist()
        onNodeWithText("View").performClick()
        onNodeWithText("Passwords").performClick()
        waitUntil(timeoutMillis = 5_000) { gui.session.list.value.typeFilter == ItemKind.LOGIN }
        waitForIdle()
        onNodeWithText("1 of 1").assertExists()
        onNodeWithText("Visa").assertDoesNotExist()
        gui.close()
    }

    @Test
    fun aClickSelectsAndTheMenusRunCommands() = runComposeUiTest {
        val gui = started()
        setContent { MainContent(gui) }
        val gitHub = gui.session.list.value.items.single { it.title == "GitHub" }.id
        onNodeWithText("pavel").performClick() // GitHub's row
        waitUntil(timeoutMillis = 5_000) { gui.session.list.value.selectedId == gitHub }
        // The menus: a click on the title opens one; its items show their keys; a click runs one.
        onNodeWithText("Item").performClick()
        onNodeWithText("F3  Ctrl+C").assertExists() // Copy password's keys (it's on the F-key bar too)
        onNodeWithText("Vault").performClick() // another title: that menu instead
        waitForIdle()
        onNodeWithText("F3  Ctrl+C").assertDoesNotExist()
        // The keys: opened by Alt+W (View), the first item highlighted; ↓ to Passwords, Enter shows them.
        gui.openMenu(tpm2.app.MenuId.VIEW, byKey = true)
        assertEquals(0, gui.highlight.value, "All items")
        gui.menuKey(MenuKey.DOWN)
        gui.menuKey(MenuKey.ENTER)
        waitUntil(timeoutMillis = 5_000) { gui.session.list.value.typeFilter == ItemKind.LOGIN }
        assertEquals(null, gui.openMenu.value)
        onNodeWithText("Vault").performClick()
        onNodeWithText("Lock").performClick()
        waitUntil(timeoutMillis = 5_000) { !gui.session.list.value.vaultOpen }
        assertEquals(null, gui.openMenu.value, "closed")
        gui.close()
    }

    /** Renders the window's content to gui/build/screenshots/ (the tests run in gui/build), to look at: as it starts, and with the Item menu open. */
    @Test
    fun aNewPasswordAndEditingItInTheForm() = runComposeUiTest {
        val gui = started()
        setContent { MainContent(gui) }
        // F7 showing all: the New menu asks which.
        gui.command(tpm2.app.CommandId.NEW)
        assertEquals(tpm2.app.MenuId.NEW, gui.openMenu.value)
        gui.openMenu(null)
        gui.command(tpm2.app.CommandId.NEW_PASSWORD)
        waitUntil(timeoutMillis = 5_000) { gui.form.value is tpm2.app.EntryFormModel }
        val model = gui.form.value as tpm2.app.EntryFormModel
        waitForIdle()
        onNodeWithText("New entry").assertExists()
        // Saving says what's missing; F3 generates the password.
        onNodeWithText("Save").performClick()
        waitUntil(timeoutMillis = 5_000) { model.state.value.error != null }
        waitForIdle()
        onNodeWithText("The title must not be empty.").assertExists()
        model.set(tpm2.app.EntryFormModel.Field.TITLE, "Mail")
        onNodeWithText("Generate").performClick()
        waitForIdle()
        assertTrue(model.state.value.value(tpm2.app.EntryFormModel.Field.PASSWORD).isNotEmpty(), "generated")
        onNodeWithText("Save").performClick()
        waitUntil(timeoutMillis = 5_000) { gui.form.value == null }
        val mail = gui.session.list.value.items.single { it.title == "Mail" }
        assertEquals(mail.id, gui.session.list.value.selectedId, "the new one, selected")

        // F4: editing, the secrets closed until Change (or Reveal).
        gui.command(tpm2.app.CommandId.EDIT)
        runCatching { waitUntil(timeoutMillis = 5_000) { gui.form.value is tpm2.app.EntryFormModel } }.onFailure {
            error("no form: problem ${gui.problem.value}, busy ${gui.busy.value}, ask ${gui.ask.value}, menu ${gui.openMenu.value}, text ${gui.text.value}")
        }
        waitForIdle()
        onNodeWithText("Edit entry").assertExists()
        onNodeWithText("Change").performClick()
        waitForIdle()
        onNodeWithText("Leave empty to keep the current password.").assertExists()
        // Nothing changed: Esc closes without asking.
        gui.entryAction(tpm2.app.EntryFormModel.Action.CANCEL)
        waitUntil(timeoutMillis = 5_000) { gui.form.value == null }
        // Changed: it asks first.
        gui.command(tpm2.app.CommandId.EDIT)
        waitUntil(timeoutMillis = 5_000) { gui.form.value is tpm2.app.EntryFormModel }
        val editing = gui.form.value as tpm2.app.EntryFormModel
        editing.set(tpm2.app.EntryFormModel.Field.TITLE, "Mail 2")
        gui.entryAction(tpm2.app.EntryFormModel.Action.CANCEL)
        waitUntil(timeoutMillis = 5_000) { gui.ask.value is Ask.Confirm }
        assertEquals("Discard changes?", (gui.ask.value as Ask.Confirm).title)
        (gui.ask.value as Ask.Confirm).answer.complete(false)
        waitForIdle()
        gui.entryAction(tpm2.app.EntryFormModel.Action.SAVE)
        waitUntil(timeoutMillis = 5_000) { gui.form.value == null }
        assertEquals("Mail 2", gui.session.list.value.items.single { it.id == mail.id }.title)

        // F9 Clone: a new entry's form in the edit form's place, filled in; Cancel asks (not saved yet), Save adds it.
        gui.command(tpm2.app.CommandId.EDIT)
        waitUntil(timeoutMillis = 5_000) { gui.form.value is tpm2.app.EntryFormModel }
        val original = gui.form.value as tpm2.app.EntryFormModel
        onNodeWithText("Clone").performClick()
        waitUntil(timeoutMillis = 5_000) { (gui.form.value as? tpm2.app.EntryFormModel)?.let { it !== original } == true }
        waitForIdle()
        val copy = gui.form.value as tpm2.app.EntryFormModel
        assertEquals("Mail 2 (copy)", copy.state.value.value(tpm2.app.EntryFormModel.Field.TITLE))
        onNodeWithText("New entry").assertExists()
        gui.entryAction(tpm2.app.EntryFormModel.Action.CANCEL)
        waitUntil(timeoutMillis = 5_000) { gui.ask.value is Ask.Confirm }
        (gui.ask.value as Ask.Confirm).answer.complete(false)
        waitForIdle()
        gui.entryAction(tpm2.app.EntryFormModel.Action.SAVE)
        waitUntil(timeoutMillis = 5_000) { gui.form.value == null }
        assertEquals(1, gui.session.list.value.items.count { it.title == "Mail 2 (copy)" })
        assertEquals(1, gui.session.list.value.items.count { it.title == "Mail 2" }, "the original kept")

        // F4 in the reveal window: the form opens with the secrets revealed.
        runBlocking { gui.run { select(list.value.items.single { it.title == "GitHub" }.id) }.join() }
        gui.command(tpm2.app.CommandId.REVEAL)
        waitUntil(timeoutMillis = 5_000) { gui.reveal.value != null }
        gui.revealAction(tpm2.app.RevealModel.Action.EDIT)
        waitUntil(timeoutMillis = 5_000) { gui.form.value is tpm2.app.EntryFormModel }
        val fromReveal = gui.form.value as tpm2.app.EntryFormModel
        assertEquals(null, gui.reveal.value)
        assertEquals("pw", fromReveal.state.value.value(tpm2.app.EntryFormModel.Field.PASSWORD))
        gui.entryAction(tpm2.app.EntryFormModel.Action.CANCEL)
        waitUntil(timeoutMillis = 5_000) { gui.form.value == null }
        gui.close()
    }

    @Test
    fun theFileScreenSavesReimportsDeletesAndShowsItsItem() = runComposeUiTest {
        val gui = started()
        setContent { MainContent(gui) }
        val source = dir.resolve("notes.txt").also { Files.writeString(it, "one") }
        val gitHub = gui.session.list.value.items.single { it.title == "GitHub" }
        runBlocking { gui.run { addFile(source.toString()) }.join() }
        val own = gui.session.list.value.items.single { it.kind == ItemKind.FILE }
        assertEquals(own.id, gui.session.list.value.selectedId, "the new file, selected")
        runBlocking { gui.run { addFile(source.toString(), gitHub.id) }.join() }
        runBlocking { gui.run { select(own.id) }.join() }
        // F4: its screen, editable at once. The file there is the same.
        gui.command(tpm2.app.CommandId.EDIT)
        waitUntil(timeoutMillis = 5_000) { gui.file.value != null }
        waitForIdle()
        val model = gui.file.value!!
        assertTrue(model.state.value.editing)
        onNodeWithText(tpm2.vault.FileStatus.SAME.text).assertExists()
        onNodeWithText("Belongs to").assertDoesNotExist()
        model.setTitle("Notes")
        onNodeWithText("Save").performClick()
        waitUntil(timeoutMillis = 5_000) { !model.state.value.editing }
        assertEquals("Notes", gui.session.vault!!.file(own.id).name)

        // Changed there: F6 asks to import it again (a new ID).
        Files.writeString(source, "two")
        gui.fileAction(tpm2.app.FileScreenModel.Action.CLOSE)
        waitUntil(timeoutMillis = 5_000) { gui.file.value == null }
        gui.command(tpm2.app.CommandId.REVEAL)
        waitUntil(timeoutMillis = 5_000) { gui.file.value != null }
        val changed = gui.file.value!!
        assertEquals(tpm2.vault.FileStatus.CHANGED, changed.state.value.status)
        gui.fileAction(tpm2.app.FileScreenModel.Action.REIMPORT)
        waitFor("the question") { gui.ask.value is Ask.Confirm }
        (gui.ask.value as Ask.Confirm).answer.complete(true)
        waitUntil(timeoutMillis = 5_000) { changed.state.value.status == tpm2.vault.FileStatus.SAME }
        assertEquals("two", changed.state.value.text)
        gui.fileAction(tpm2.app.FileScreenModel.Action.DELETE) // to the trash: no question
        waitUntil(timeoutMillis = 5_000) { gui.file.value == null }
        assertEquals(1, gui.session.list.value.items.count { it.kind == ItemKind.FILE }, "the attached one left")

        // An attached file from its item's reveal window: in a window of its own, no "Belongs to" button there.
        runBlocking { gui.run { select(gitHub.id) }.join() }
        gui.command(tpm2.app.CommandId.REVEAL)
        waitUntil(timeoutMillis = 5_000) { gui.reveal.value != null }
        val attached = gui.reveal.value!!.state.value.files.single()
        gui.revealedFile(attached)
        waitUntil(timeoutMillis = 5_000) { gui.file.value != null }
        assertTrue(gui.fileDetached.value)
        assertTrue(gui.fileFromOwner)
        assertEquals("GitHub", gui.file.value!!.state.value.owner)
        assertEquals("one", gui.file.value!!.state.value.text)
        gui.fileAction(tpm2.app.FileScreenModel.Action.CLOSE)
        waitUntil(timeoutMillis = 5_000) { gui.file.value == null }
        gui.revealAction(tpm2.app.RevealModel.Action.CLOSE)
        waitUntil(timeoutMillis = 5_000) { gui.reveal.value == null }
        gui.close()
    }

    @Test
    fun theSearchLineSaysWhatItSearches() = runComposeUiTest {
        val gui = started()
        setContent { MainContent(gui) }
        waitForIdle()
        onNodeWithText("all  ▾").performClick()
        waitForIdle()
        onNodeWithText("passwords").performClick()
        waitUntil(timeoutMillis = 5_000) { gui.session.list.value.typeFilter == ItemKind.LOGIN }
        waitForIdle()
        onNodeWithText("passwords  ▾").assertExists()
        onNodeWithText("Visa").assertDoesNotExist()
        gui.command(tpm2.app.CommandId.NEXT_TYPE) // F6
        waitUntil(timeoutMillis = 5_000) { gui.session.list.value.typeFilter == ItemKind.CARD }
        waitForIdle()
        onNodeWithText("cards  ▾").assertExists()
        gui.command(tpm2.app.CommandId.SHOW_TRASH)
        waitUntil(timeoutMillis = 5_000) { gui.session.list.value.trash }
        waitForIdle()
        onNodeWithText("trash").assertExists()
        gui.close()
    }

    @Test
    fun enterOpensAFileInPlaceOfTheList() = runComposeUiTest {
        val gui = started()
        setContent { MainContent(gui) }
        val source = dir.resolve("notes.txt").also { Files.writeString(it, "alpha\nbeta\n") }
        runBlocking { gui.run { addFile(source.toString()) }.join() }
        waitForIdle()
        onNodeWithText("Open").assertExists() // F2 on a file
        gui.command(tpm2.app.CommandId.REVEAL)
        waitUntil(timeoutMillis = 5_000) { gui.file.value != null }
        waitForIdle()
        assertFalse(gui.fileDetached.value)
        assertTrue(gui.fileInPlace())
        onNodeWithText("2 lines · 11 B").assertExists()
        onNodeWithText("Imported from").assertExists()
        onNodeWithText("SHA-256").assertExists()
        onNodeWithText("Search").assertDoesNotExist() // the search and the list give it their room
        onNodeWithText("GitHub").assertDoesNotExist()
        for (key in listOf("Export", "Edit", "Restore", "Re-import", "Trash", "To Window", "Close")) onNodeWithText(key).assertExists()
        // Reading: not editable; F4 edits, F2 saves.
        onNodeWithTag("text file").assert(androidx.compose.ui.test.SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.IsEditable, false))
        onNodeWithText("Edit").performClick()
        waitForIdle()
        onNodeWithText("editing", substring = true).assertExists()
        onNodeWithTag("text file").performTextInput("gamma\n")
        val model = gui.file.value!!
        waitUntil(timeoutMillis = 5_000) { model.state.value.changed }
        onNodeWithText("Save").performClick()
        waitUntil(timeoutMillis = 5_000) { !model.state.value.editing }
        assertTrue("gamma" in model.state.value.text, model.state.value.text)
        val saved = model.state.value.file
        // F7 Find: the count; Enter the next; Esc closes the bar, not the screen.
        gui.fileAction(tpm2.app.FileScreenModel.Action.FIND)
        waitForIdle()
        onNodeWithTag("find").performTextInput("A")
        waitForIdle()
        onNodeWithText("1 of 5").assertExists() // alpha (twice), beta, gamma (twice): case ignored
        onNodeWithTag("find").performKeyInput { pressKey(androidx.compose.ui.input.key.Key.Enter) }
        waitForIdle()
        onNodeWithText("2 of 5").assertExists()
        onNodeWithTag("find").performKeyInput { pressKey(androidx.compose.ui.input.key.Key.Escape) }
        waitForIdle()
        assertFalse(model.state.value.findOpen)
        assertTrue(gui.file.value != null, "the screen stays")
        // F9: in a window of its own, the list back here.
        gui.fileAction(tpm2.app.FileScreenModel.Action.DETACH)
        waitForIdle()
        onNodeWithText("GitHub").assertExists()
        gui.fileAction(tpm2.app.FileScreenModel.Action.CLOSE)
        waitUntil(timeoutMillis = 5_000) { gui.file.value == null }
        assertEquals(saved.id, gui.session.list.value.selectedId, "the file, saved (a new ID), selected")
        assertEquals(tpm2.vault.FileStatus.CHANGED, gui.session.fileStatus(saved), "the file there differs from the edited one")
        // F4 in the list: editable at once; one F10 closes it.
        gui.command(tpm2.app.CommandId.EDIT)
        waitUntil(timeoutMillis = 5_000) { gui.file.value?.state?.value?.editing == true }
        gui.fileAction(tpm2.app.FileScreenModel.Action.CLOSE)
        waitUntil(timeoutMillis = 5_000) { gui.file.value == null }
        assertEquals("alpha\nbeta\n", Files.readString(source), "the original untouched")
        waitForIdle()
        onNodeWithText("SHA-256").assertExists() // in the details under the list
        // Item › Export… for a file.
        onNodeWithText("Item").performClick()
        waitForIdle()
        onNodeWithText("Export…").assertExists()
        gui.openMenu(null)
        gui.close()
    }

    @Test
    fun theSettingsWindowsSaveAndApply() = runComposeUiTest {
        val gui = started()
        setContent { MainContent(gui) }
        // Vault › Vault settings: the name, saved in the vault (the title follows).
        gui.command(tpm2.app.CommandId.VAULT_SETTINGS)
        waitUntil(timeoutMillis = 5_000) { gui.settingsWindow.value is tpm2.app.VaultSettingsModel }
        waitForIdle()
        onNodeWithText("Protect new entries").assertExists()
        onNodeWithText("armed").assertExists() // the Trezor, connected and unlocked
        val vault = gui.settingsWindow.value as tpm2.app.VaultSettingsModel
        vault.setLabel("Home")
        onNodeWithText("Save").performClick()
        waitUntil(timeoutMillis = 5_000) { gui.settingsWindow.value == null }
        assertEquals("Home", gui.session.opened.value.label)

        // Tools › This computer (F9): privacy mode off, applied at once.
        assertTrue(gui.settings.value.privacyMode)
        gui.command(tpm2.app.CommandId.SETTINGS)
        waitUntil(timeoutMillis = 5_000) { gui.settingsWindow.value is tpm2.app.ComputerSettingsModel }
        val computer = gui.settingsWindow.value as tpm2.app.ComputerSettingsModel
        computer.set(tpm2.app.ComputerSettingsModel.Switch.PRIVACY, false)
        // Date to show: a drop-down.
        waitForIdle()
        onNodeWithText("last modified  ▾").performClick()
        waitForIdle()
        onNodeWithText("created").performClick()
        waitForIdle()
        onNodeWithText("created  ▾").assertExists()
        computer.setClipboardSeconds("2")
        gui.computerSettingsAction(tpm2.app.ComputerSettingsModel.Action.SAVE)
        waitUntil(timeoutMillis = 5_000) { computer.state.value.error != null }
        assertEquals(computer, gui.settingsWindow.value, "a wrong value: it stays, saying why")
        computer.setClipboardSeconds("30")
        gui.computerSettingsAction(tpm2.app.ComputerSettingsModel.Action.SAVE)
        waitUntil(timeoutMillis = 5_000) { gui.settingsWindow.value == null }
        assertEquals(false, gui.settings.value.privacyMode)
        assertEquals(tpm2.vault.ListDate.CREATED, gui.session.list.value.date, "the list by when created")

        // Tools › Password generator: changed, then Cancel asks first.
        gui.command(tpm2.app.CommandId.GENERATOR_SETTINGS)
        waitUntil(timeoutMillis = 5_000) { gui.settingsWindow.value is tpm2.app.GeneratorSettingsModel }
        val generator = gui.settingsWindow.value as tpm2.app.GeneratorSettingsModel
        generator.setLength("32")
        gui.generatorAction(tpm2.app.GeneratorSettingsModel.Action.CANCEL)
        waitUntil(timeoutMillis = 5_000) { gui.ask.value is Ask.Confirm }
        (gui.ask.value as Ask.Confirm).answer.complete(false)
        waitForIdle()
        gui.generatorAction(tpm2.app.GeneratorSettingsModel.Action.SAVE)
        waitUntil(timeoutMillis = 5_000) { gui.settingsWindow.value == null }
        assertEquals(32, gui.settings.value.generator.length)
        gui.close()
    }

    @Test
    fun aNewVaultAndAnImport() = runComposeUiTest {
        val gui = started()
        setContent { MainContent(gui) }
        // The vault window's F7 New vault: its name; Create makes it and opens it.
        gui.command(tpm2.app.CommandId.OPEN_VAULT)
        waitUntil(timeoutMillis = 5_000) { gui.choose.value != null }
        gui.chooseAction(tpm2.app.VaultChoiceModel.Action.CREATE)
        waitUntil(timeoutMillis = 5_000) { gui.newVault.value != null }
        waitForIdle()
        onNodeWithText("New vault").assertExists()
        val form = gui.newVault.value!!
        gui.newVaultAction(tpm2.app.NewVaultModel.Action.CREATE)
        waitUntil(timeoutMillis = 5_000) { form.state.value.error != null }
        assertEquals("Give the vault a name.", form.state.value.error)
        form.setLabel("Work")
        gui.newVaultAction(tpm2.app.NewVaultModel.Action.CREATE)
        waitUntil(timeoutMillis = 5_000) { gui.session.opened.value.label == "Work" }
        assertEquals(0, gui.session.list.value.items.size, "a new, empty vault")

        // Import: what it will do first; F2 imports.
        val export = dir.resolve("export.json")
        Files.writeString(export, """{"items": [{"id": "1", "type": 1, "name": "Google", "notes": "n", "login": {"username": "a", "password": "p"}}]}""")
        gui.importFrom(export.toString())
        waitUntil(timeoutMillis = 5_000) { gui.importPlan.value != null }
        waitForIdle()
        onNodeWithText("Changed entries get a new version; the old one stays in the history.").assertExists()
        assertEquals(1, gui.importPlan.value!!.plan.added)
        gui.importAnswer(true) // F2 Import
        waitUntil(timeoutMillis = 5_000) { gui.session.list.value.items.size == 1 }
        assertEquals("Google", gui.session.list.value.items.single().title)
        gui.close()
    }

    @Test
    fun theDateCanBeWhenLastUsed() = runComposeUiTest {
        val gui = started()
        setContent { MainContent(gui) }
        waitForIdle()
        onNodeWithText("Modified ▼").assertExists()
        gui.command(tpm2.app.CommandId.DATE_USED)
        waitUntil(timeoutMillis = 5_000) { gui.session.list.value.date == tpm2.vault.ListDate.USED }
        waitForIdle()
        onNodeWithText("Used ▼").assertExists()
        gui.command(tpm2.app.CommandId.DATE_CREATED)
        waitUntil(timeoutMillis = 5_000) { gui.session.list.value.date == tpm2.vault.ListDate.CREATED }
        waitForIdle()
        onNodeWithText("Created ▼").assertExists()
        gui.command(tpm2.app.CommandId.DATE_MODIFIED)
        waitUntil(timeoutMillis = 5_000) { gui.session.list.value.date == tpm2.vault.ListDate.MODIFIED }
    }

    @Test
    fun aRightClickOnARowShowsItsMenu() = runComposeUiTest {
        val gui = started()
        setContent { MainContent(gui) }
        val gitHub = gui.session.list.value.items.single { it.title == "GitHub" }.id
        onNodeWithText("pavel").performMouseInput { rightClick() } // GitHub's row
        waitUntil(timeoutMillis = 5_000) { gui.session.list.value.selectedId == gitHub }
        waitForIdle()
        // The Item menu: what acts on the row (not New, Lock, Quit), with the keys.
        onNodeWithText("Edit…").assertExists()
        onNodeWithText("Copy username").assertExists()
        onNodeWithText("F5  Ctrl+B").assertExists() // its keys
        onNodeWithText("Lock").assertDoesNotExist() // the Vault menu's
        onNodeWithText("Edit…").performClick()
        waitUntil(timeoutMillis = 5_000) { gui.form.value is tpm2.app.EntryFormModel }
        onNodeWithText("Edit…").assertDoesNotExist()
        gui.entryAction(tpm2.app.EntryFormModel.Action.CANCEL)
        waitUntil(timeoutMillis = 5_000) { gui.form.value == null }
        gui.close()
    }

    @Test
    fun aRowsMenuWorksWithTheKeys() = runComposeUiTest {
        val gui = started()
        setContent { MainContent(gui) }
        onNodeWithText("pavel").performMouseInput { rightClick() } // GitHub's row
        waitForIdle()
        // ↓ ↑ move (the first choice is where it starts), Enter chooses: Reveal.
        val key = { k: androidx.compose.ui.input.key.Key -> onNodeWithText("Edit…").performKeyInput { pressKey(k) }; waitForIdle() }
        key(androidx.compose.ui.input.key.Key.DirectionDown)
        key(androidx.compose.ui.input.key.Key.DirectionUp)
        key(androidx.compose.ui.input.key.Key.Enter)
        waitUntil(timeoutMillis = 5_000) { gui.reveal.value != null }
        onNodeWithText("Edit…").assertDoesNotExist()
        gui.revealAction(tpm2.app.RevealModel.Action.CLOSE)
        waitUntil(timeoutMillis = 5_000) { gui.reveal.value == null }
        // Esc closes it.
        onAllNodesWithText("pavel")[0].performMouseInput { rightClick() } // the row (the details show it too)
        waitForIdle()
        key(androidx.compose.ui.input.key.Key.Escape)
        onNodeWithText("Edit…").assertDoesNotExist()
        assertEquals(null, gui.reveal.value)
        gui.close()
    }

    @Test
    fun theWindowsPlaceIsKept() {
        val file = dir.resolve("window.properties")
        val place = WindowPlace(file)
        val state = place.load()
        assertEquals(androidx.compose.ui.unit.DpSize(1100.dp, 720.dp), state.size, "the first time: the default")
        state.size = androidx.compose.ui.unit.DpSize(900.dp, 600.dp)
        place.save(state)
        assertEquals(androidx.compose.ui.unit.DpSize(900.dp, 600.dp), WindowPlace(file).load().size)
        // Maximized: kept so, and the size before it too.
        state.placement = androidx.compose.ui.window.WindowPlacement.Maximized
        place.save(state)
        val again = WindowPlace(file).load()
        assertEquals(androidx.compose.ui.window.WindowPlacement.Maximized, again.placement)
        assertEquals(androidx.compose.ui.unit.DpSize(900.dp, 600.dp), again.size)
        // The list's column widths, kept with it (and through saving the place again).
        place.saveColumnWidths(mapOf(2 to 240f, 5 to 90f))
        place.save(state)
        assertEquals(mapOf(2 to 240f, 5 to 90f), WindowPlace(file).columnWidths())
        place.saveColumnWidths(emptyMap())
        assertEquals(emptyMap(), WindowPlace(file).columnWidths())
        // The file chooser's place, kept through saving the window's.
        place.saveChooserBounds(java.awt.Rectangle(40, 30, 800, 600))
        place.save(state, java.awt.Rectangle(0, 0, 1000, 700))
        if (!java.awt.GraphicsEnvironment.isHeadless()) assertEquals(java.awt.Rectangle(40, 30, 800, 600), WindowPlace(file).chooserBounds())
        assertTrue(Files.readString(file).contains("screenX=500"), "maximized: the screen it's on")
    }

    @Test
    fun theFileChooserShowsDetailsDateFirst() {
        if (java.awt.GraphicsEnvironment.isHeadless()) return
        val chooser = Chooser(dir.toFile())
        val dialog = chooser.createDialog(null)
        try {
            val table = assertNotNull(chooser.tableIn(chooser), "the details view")
            val headers = (0 until table.columnModel.columnCount).map { table.columnModel.getColumn(it).headerValue.toString() }
            assertEquals(javax.swing.UIManager.getString("FileChooser.fileDateHeaderText", chooser.locale), headers.first(), headers.toString())
            assertEquals(javax.swing.UIManager.getString("FileChooser.fileNameHeaderText", chooser.locale), headers.last(), headers.toString())
            // A picture of it, to look at.
            Files.writeString(dir.resolve("notes.txt"), "x")
            chooser.rescanCurrentDirectory()
            dialog.setSize(800, 500)
            dialog.validate()
            val image = java.awt.image.BufferedImage(800, 500, java.awt.image.BufferedImage.TYPE_INT_RGB)
            dialog.contentPane.size = java.awt.Dimension(800, 500)
            dialog.contentPane.doLayout()
            javax.swing.SwingUtilities.invokeAndWait { dialog.contentPane.validate(); dialog.contentPane.paint(image.graphics) }
            Path.of("screenshots").createDirectories().resolve("chooser.png").toFile().let { javax.imageio.ImageIO.write(image, "png", it) }
        } finally {
            dialog.dispose()
        }
    }

    @Test
    fun theSearchFieldsCrossClearsIt() = runComposeUiTest {
        val gui = started()
        setContent { MainContent(gui) }
        onNodeWithTag("clear search").assertDoesNotExist()
        onAllNodes(androidx.compose.ui.test.hasSetTextAction())[0].performTextInput("visa")
        waitUntil(timeoutMillis = 5_000) { gui.session.list.value.search == "visa" }
        waitForIdle()
        onNodeWithTag("clear search").performClick()
        waitUntil(timeoutMillis = 5_000) { gui.session.list.value.search == "" }
        waitForIdle()
        onNodeWithTag("clear search").assertDoesNotExist()
        gui.close()
    }

    @Test
    fun aCopyIsMergedByTheGroupsTicked() = runComposeUiTest {
        val gui = started()
        setContent { MainContent(gui) }
        // A copy, with an item of its own.
        gui.command(tpm2.app.CommandId.SAVE_AS)
        waitUntil(timeoutMillis = 5_000) { gui.ask.value is Ask.SaveAs }
        (gui.ask.value as Ask.SaveAs).let { it.answer.complete("Laptop" to it.folder) }
        waitUntil(timeoutMillis = 5_000) { gui.message.value?.text?.startsWith("Saved a copy as “Laptop”") == true }
        val data = AppFolder(dir.resolve("data"))
        val copy = data.vaults().single { it.info().label == "Laptop" }
        tpm2.vault.Vault.open(copy.storage(), trezor).use { it.add("Shop", "", "", tpm2.vault.Secret("s")) }

        gui.command(tpm2.app.CommandId.MERGE)
        waitUntil(timeoutMillis = 5_000) { gui.ask.value is Ask.MergeFrom }
        val from = gui.ask.value as Ask.MergeFrom
        assertEquals(listOf("Laptop"), from.copies.map { it.label })
        waitForIdle()
        onNodeWithText("Another folder…").assertExists()
        from.answer.complete(MergePick.Copy(from.copies.single()))
        waitUntil(timeoutMillis = 5_000) { gui.ask.value is Ask.Merge }
        waitForIdle()
        onNodeWithText("Merge with “Laptop”").assertExists()
        onNodeWithText("added here: Shop").assertExists()
        // F3 Details: item by item, in a window of its own.
        onNodeWithText("Details").performClick()
        waitUntil(timeoutMillis = 5_000) { gui.texts.value.size == 1 }
        assertTrue("NEW (1): added here" in gui.texts.value.single().text)
        gui.textAction(gui.texts.value.single(), tpm2.app.TextViewModel.Action.CLOSE)
        (gui.ask.value as Ask.Merge).answer.complete(true)
        waitUntil(timeoutMillis = 5_000) { gui.session.list.value.items.any { it.title == "Shop" } }
        assertEquals("Merged from “Laptop”: 1 new", gui.message.value?.text)
        gui.close()
    }

    @Test
    fun importIsASubmenuAndTheLogCanBeRead() = runComposeUiTest {
        val gui = started()
        setContent { MainContent(gui) }
        gui.command(tpm2.app.CommandId.IMPORT)
        waitForIdle()
        onNodeWithText("Firefox…").assertExists()
        onNodeWithText("Chrome, Edge, Brave…").assertExists()
        onNodeWithText("Bitwarden…").performKeyInput { pressKey(androidx.compose.ui.input.key.Key.Escape) }
        waitForIdle()
        onNodeWithText("Firefox…").assertDoesNotExist()
        gui.command(tpm2.app.CommandId.SHOW_LOG)
        waitUntil(timeoutMillis = 5_000) { gui.texts.value.size == 1 }
        assertEquals("Log", gui.texts.value.single().title)
        assertTrue(gui.texts.value.single().fromEnd)
        gui.close()
    }

    @Test
    fun saveAsAsksForTheCopysName() = runComposeUiTest {
        val gui = started()
        setContent { MainContent(gui) }
        gui.command(tpm2.app.CommandId.SAVE_AS)
        waitUntil(timeoutMillis = 5_000) { gui.ask.value is Ask.SaveAs }
        val ask = gui.ask.value as Ask.SaveAs
        assertEquals("Personal copy", ask.name)
        assertEquals(dir.resolve("data").toAbsolutePath().normalize().toString(), ask.folder, "next to it, to start with")
        waitForIdle()
        onNodeWithText("A copy of the whole vault, opened by the same Trezors.").assertExists()
        onNodeWithText("Choose…").assertExists()
        // Another folder: the copy goes in its vaults/, and the folder among the recent ones.
        val elsewhere = dir.resolve("usb stick")
        ask.answer.complete("Archive" to elsewhere.toString())
        waitUntil(timeoutMillis = 5_000) { gui.message.value?.text?.startsWith("Saved a copy as “Archive” in ") == true }
        assertEquals(listOf("Archive"), AppFolder(elsewhere).vaults().map { it.info().label })
        assertEquals(listOf("Personal"), AppFolder(dir.resolve("data")).vaults().map { it.info().label })
        assertTrue(gui.workspace.config.recent.any { it.path == elsewhere.toAbsolutePath().normalize().toString() })
        assertEquals(dir.resolve("data").toAbsolutePath().normalize().toString(), gui.workspace.config.recent.first().path, "the next start: as before")
        gui.close()
    }

    @OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
    @Test
    fun aColumnsEdgeDraggedMakesItWiderADoubleClickAsItWas() = runComposeUiTest {
        val gui = started()
        setContent { MainContent(gui) }
        waitForIdle()
        val title = onAllNodesWithText("Title")[0].fetchSemanticsNode().boundsInRoot.width
        onNodeWithTag("edge 2").performMouseInput {
            moveTo(center); press()
            repeat(10) { moveBy(androidx.compose.ui.geometry.Offset(8f, 0f)) }
            release()
        }
        waitForIdle()
        val dragged = assertNotNull(gui.columnWidths.value[2], "the title column dragged")
        assertTrue(onAllNodesWithText("Title")[0].fetchSemanticsNode().boundsInRoot.width > title + 40, "wider")
        assertTrue(dragged > 0)
        onNodeWithTag("edge 2").performMouseInput { doubleClick() }
        waitForIdle()
        assertEquals(null, gui.columnWidths.value[2], "as it was")
        gui.close()
    }

    @Test
    fun syncPlacesAddsSavesAndRemovesAFolder() = runComposeUiTest {
        val gui = started()
        setContent { MainContent(gui) }
        gui.command(tpm2.app.CommandId.SYNC_PLACES)
        waitUntil(timeoutMillis = 5_000) { gui.settingsWindow.value is tpm2.app.SyncPlacesModel }
        waitForIdle()
        onNodeWithText("Nothing yet: F5 adds Google Drive, F6 a folder.").assertExists()
        val model = gui.settingsWindow.value as tpm2.app.SyncPlacesModel
        val place = dir.resolve("synced").createDirectories().toAbsolutePath().normalize().toString()
        runBlocking { gui.run { model.addFolder(place) }.join() }
        waitForIdle()
        onNodeWithText("ok").assertExists()
        gui.syncPlacesAction(tpm2.app.SyncPlacesModel.Action.SAVE)
        waitUntil(timeoutMillis = 5_000) { gui.settingsWindow.value == null }
        assertEquals(listOf(place), gui.workspace.config.sync.map { it.path })

        // Removed, then cancelled: it asks first, and the place stays.
        gui.command(tpm2.app.CommandId.SYNC_PLACES)
        waitUntil(timeoutMillis = 5_000) { gui.settingsWindow.value is tpm2.app.SyncPlacesModel }
        gui.syncPlacesAction(tpm2.app.SyncPlacesModel.Action.REMOVE)
        waitUntil(timeoutMillis = 5_000) { gui.ask.value is Ask.Confirm }
        (gui.ask.value as Ask.Confirm).answer.complete(true)
        waitUntil(timeoutMillis = 5_000) { (gui.settingsWindow.value as tpm2.app.SyncPlacesModel).state.value.rows.isEmpty() }
        gui.syncPlacesAction(tpm2.app.SyncPlacesModel.Action.CANCEL)
        waitUntil(timeoutMillis = 5_000) { (gui.ask.value as? Ask.Confirm)?.title == "Discard changes?" }
        (gui.ask.value as Ask.Confirm).answer.complete(true)
        waitUntil(timeoutMillis = 5_000) { gui.settingsWindow.value == null }
        assertEquals(1, gui.workspace.config.sync.size)
        gui.close()
    }

    @Test
    fun theSignInWindowTellsAWrongAddressPasted() {
        val auth = tpm2.sync.GoogleAuth("client", null, dir.resolve("token.json"))
        val session = auth.startSignIn()
        val signIn = GoogleSignIn(session)
        signIn.paste("")
        assertTrue(signIn.error.value!!.startsWith("Paste the address"))
        signIn.paste("http://example.com/?code=1&state=nope")
        assertTrue(signIn.error.value!!.startsWith("That's not the address"))
        session.close()
    }

    @Test
    fun aVaultIsGotFromASyncPlace() = runComposeUiTest {
        val gui = started()
        setContent { MainContent(gui) }
        // Another computer's vault, synced to a folder (a USB stick); the place set up here.
        val other = AppFolder(dir.resolve("other"))
        val family = other.createVault(trezor, "Family").use { it.id }
        val place = tpm2.vault.SyncTarget("usb", tpm2.vault.SyncTarget.FOLDER, name = "USB stick", path = dir.resolve("usb").toString())
        tpm2.sync.syncVault(other.vault(family), listOf(place))
        gui.workspace.saveSyncTargets(listOf(place))
        // The vault window's F5 Get from sync: the place's vaults (one place: straight there).
        gui.command(tpm2.app.CommandId.OPEN_VAULT)
        waitUntil(timeoutMillis = 5_000) { gui.choose.value != null }
        gui.chooseAction(tpm2.app.VaultChoiceModel.Action.GET)
        waitUntil(timeoutMillis = 5_000) { gui.browsing.value != null }
        waitForIdle()
        onNodeWithText("Vaults in USB stick").assertExists()
        onNodeWithText("Family").assertExists()
        onNodeWithText("not here").assertExists()
        // F2 Check out: where to keep it; then it asks to open it.
        val here = dir.resolve("here").toString()
        gui.pickFolder = { _, _ -> here }
        gui.browseAction(tpm2.app.BrowseModel.Action.CHECK_OUT)
        waitUntil(timeoutMillis = 5_000) { (gui.ask.value as? Ask.Confirm)?.title == "Checked out" }
        (gui.ask.value as Ask.Confirm).answer.complete(true)
        waitUntil(timeoutMillis = 5_000) { gui.session.opened.value.label == "Family" }
        assertEquals(null, gui.browsing.value)
        assertTrue(AppFolder(java.nio.file.Path.of(here)).vaults().any { it.id == family }, "checked out there")
        gui.close()
    }

    @Test
    fun orAddsASecondSearch() = runComposeUiTest {
        val gui = started()
        setContent { MainContent(gui) }
        runBlocking { gui.run { search("github") }.join() }
        assertEquals(listOf("GitHub"), gui.session.list.value.items.map { it.title })
        // "or": a second field beside the first; what either matches shows.
        onNodeWithText("or").performClick()
        waitUntil(timeoutMillis = 5_000) { gui.session.list.value.orSearch == "" }
        waitForIdle()
        onNodeWithText("✕").assertExists()
        runBlocking { gui.run { searchOr("visa") }.join() }
        assertEquals(listOf("Visa", "GitHub"), gui.session.list.value.items.map { it.title })
        onNodeWithText("2 of 2").assertExists()
        // ✕: the second one goes, and its matches.
        onNodeWithText("✕").performClick()
        waitUntil(timeoutMillis = 5_000) { gui.session.list.value.orSearch == null }
        assertEquals(listOf("GitHub"), gui.session.list.value.items.map { it.title })
        gui.close()
    }

    @Test
    fun aClickOnAHeadingSortsTheList() = runComposeUiTest {
        val gui = started()
        setContent { MainContent(gui) }
        onNodeWithText("Modified ▼").assertExists() // newest first, as at the start
        // The heading (the details below have a "Title" too, not clickable).
        onNode(androidx.compose.ui.test.hasText("Title") and androidx.compose.ui.test.hasClickAction()).performClick()
        waitUntil(timeoutMillis = 5_000) { gui.session.list.value.sort.column == 2 }
        assertEquals(listOf("GitHub", "Visa"), gui.session.list.value.items.map { it.title }, "A to Z")
        waitForIdle()
        onNodeWithText("Title ▲").performClick()
        waitUntil(timeoutMillis = 5_000) { gui.session.list.value.sort.descending }
        assertEquals(listOf("Visa", "GitHub"), gui.session.list.value.items.map { it.title }, "Z to A")
        onNodeWithText("Title ▼").assertExists()
        gui.close()
    }

    @Test
    fun aSecretNoteIsHiddenUntilShown() = runComposeUiTest {
        val gui = started()
        setContent { MainContent(gui) }
        val id = runBlocking {
            var added: String? = null
            gui.run { added = add(tpm2.app.NewItem(ItemKind.LOGIN, "Bank", Secret("pw", note = "PIN 1234"))) }.join()
            added!!
        }
        runBlocking { gui.run { select(id) }.join() }
        gui.command(tpm2.app.CommandId.REVEAL)
        waitUntil(timeoutMillis = 5_000) { gui.reveal.value != null }
        waitForIdle()
        onNodeWithText("Hidden: F2 shows the note.").assertExists()
        onNodeWithText("PIN 1234").assertDoesNotExist()
        gui.revealAction(tpm2.app.RevealModel.Action.SHOW)
        waitForIdle()
        onNodeWithText("PIN 1234").assertExists()
        gui.close()
    }

    @Test
    fun aLongListHasAScrollBar() {
        val gui = started()
        runBlocking { gui.run { repeat(40) { i -> add(tpm2.app.NewItem(ItemKind.LOGIN, "Site $i", Secret("pw"), username = "user$i")) } }.join() }
        val scene = ImageComposeScene(1100, 700) { MainContent(gui) }
        repeat(3) { scene.render(it * 16_000_000L) }
        Path.of("screenshots").createDirectories().resolve("long.png").writeBytes(scene.render(1_000_000_000L).encodeToData()!!.bytes)
        scene.close()
        gui.close()
    }

    @Test
    fun helpShows() = runComposeUiTest {
        val gui = started()
        setContent { MainContent(gui) }
        onNodeWithText("Help").performClick()
        waitForIdle()
        onNodeWithText("Keys and search").performClick()
        waitForIdle()
        onNodeWithText("Alt+V, O", substring = true).assertExists()
        onNodeWithText("Close").performClick()
        waitForIdle()
        onNodeWithText("Help").performClick()
        waitForIdle()
        onNodeWithText("About").performClick()
        waitForIdle()
        onNodeWithText("Free software", substring = true).assertExists()
        gui.close()
    }

    @Test
    fun aVaultIsRemovedFromASyncPlace() = runComposeUiTest {
        val gui = started()
        setContent { MainContent(gui) }
        // The place holds the open vault and another one.
        val place = tpm2.vault.SyncTarget("usb", tpm2.vault.SyncTarget.FOLDER, name = "USB stick", path = dir.resolve("usb").toString())
        val data = AppFolder(dir.resolve("data"))
        tpm2.sync.syncVault(data.vault(gui.session.vault!!.id), listOf(place))
        val other = AppFolder(dir.resolve("other"))
        val family = other.createVault(trezor, "Family").use { it.id }
        tpm2.sync.syncVault(other.vault(family), listOf(place))
        gui.workspace.saveSyncTargets(listOf(place))
        gui.command(tpm2.app.CommandId.SYNC_PLACES)
        waitUntil(timeoutMillis = 5_000) { gui.settingsWindow.value is tpm2.app.SyncPlacesModel }
        gui.syncPlacesAction(tpm2.app.SyncPlacesModel.Action.BROWSE)
        waitUntil(timeoutMillis = 5_000) { gui.browsing.value != null }
        waitForIdle()
        val model = gui.browsing.value!!.model
        // The open vault's row: nothing to check out or remove there; the keys follow at once.
        onNodeWithText("Personal").performClick()
        waitForIdle()
        assertEquals("Personal", model.state.value.row?.name)
        assertEquals(1, onAllNodesWithText("Remove").fetchSemanticsNodes().size, "only Sync places' (under it)")
        onAllNodes(androidx.compose.ui.test.isFocused())[0].performKeyInput { pressKey(androidx.compose.ui.input.key.Key.F8) }
        waitForIdle()
        assertEquals(null, gui.ask.value, "F8 on the open vault: nothing")
        // A click on Family's row: its keys at once; then F8 Remove (the browse window's).
        onNodeWithText("Family").performClick()
        waitForIdle()
        assertEquals(2, onAllNodesWithText("Remove").fetchSemanticsNodes().size)
        onNodeWithText("Check out").assertExists()
        assertEquals("Family", model.state.value.row?.name)
        // F8, as pressed: the browse window has the keys (not Sync places under it).
        onAllNodes(androidx.compose.ui.test.isFocused())[0].performKeyInput { pressKey(androidx.compose.ui.input.key.Key.F8) }
        waitForIdle()
        waitUntil(timeoutMillis = 5_000) { gui.ask.value is Ask.Confirm }
        assertEquals("Delete “Family” from USB stick, for good?", (gui.ask.value as Ask.Confirm).text.lines().first())
        (gui.ask.value as Ask.Confirm).answer.complete(true)
        waitUntil(timeoutMillis = 5_000) { model.state.value.rows.size == 1 }
        assertEquals(listOf(gui.session.vault!!.id), tpm2.sync.FolderProvider(dir.resolve("usb")).vaults())
        gui.close()
    }

    @Test
    fun theSelectionStaysInSight() = runComposeUiTest {
        val gui = started()
        runBlocking { gui.run { repeat(40) { i -> add(tpm2.app.NewItem(ItemKind.LOGIN, "Site $i", Secret("pw"), username = "user$i")) } }.join() }
        setContent { MainContent(gui) }
        waitForIdle()
        onNodeWithText("user0").assertDoesNotExist() // far down: not laid out
        // The oldest selected (End): the list scrolls to it.
        runBlocking { gui.run { select(list.value.items.last().id) }.join() }
        waitForIdle()
        // GitHub, the last row: laid out (scrolled to), and its username in the details too.
        assertEquals(2, onAllNodesWithText("pavel").fetchSemanticsNodes().size)
        gui.close()
    }

    @Test
    fun markedItemsAreDeletedAtOnce() = runComposeUiTest {
        val gui = started()
        setContent { MainContent(gui) }
        // Ins on the first row (Visa): marked, and on to GitHub; Ins again: both.
        gui.key(tpm2.app.Key.Insert, inList = true)
        waitUntil(timeoutMillis = 5_000) { gui.session.list.value.marked.size == 1 }
        gui.key(tpm2.app.Key.Insert, inList = true)
        waitUntil(timeoutMillis = 5_000) { gui.session.list.value.marked.size == 2 }
        waitForIdle()
        onNodeWithText("▶ Visa").assertExists()
        onNodeWithText("▶ GitHub").assertExists()
        onNodeWithText("Trash 2 items").assertExists() // the key bar: only that
        onNodeWithText("Reveal").assertDoesNotExist()
        gui.command(tpm2.app.CommandId.DELETE) // to the trash: no question
        waitUntil(timeoutMillis = 5_000) { gui.session.list.value.items.isEmpty() }
        assertEquals(null, gui.ask.value)
        // The trash: both there; F5 restores the marked ones, F8 deletes for good (asking first).
        gui.command(tpm2.app.CommandId.SHOW_TRASH)
        waitUntil(timeoutMillis = 5_000) { gui.session.list.value.trash && gui.session.list.value.items.size == 2 }
        waitForIdle()
        onNodeWithText("Trash ✕").assertExists()
        gui.key(tpm2.app.Key.Insert, inList = true)
        waitUntil(timeoutMillis = 5_000) { gui.session.list.value.marked.size == 1 }
        gui.key(tpm2.app.Key.F(5), inList = true)
        waitUntil(timeoutMillis = 5_000) { gui.session.list.value.items.size == 1 }
        gui.key(tpm2.app.Key.F(8), inList = true)
        waitUntil(timeoutMillis = 5_000) { gui.ask.value is Ask.Confirm }
        assertTrue((gui.ask.value as Ask.Confirm).text.endsWith("for good?\nThis cannot be undone."))
        (gui.ask.value as Ask.Confirm).answer.complete(true)
        waitUntil(timeoutMillis = 5_000) { gui.session.list.value.items.isEmpty() }
        gui.command(tpm2.app.CommandId.SHOW_TRASH)
        waitUntil(timeoutMillis = 5_000) { !gui.session.list.value.trash }
        assertEquals(1, gui.session.list.value.items.size, "the one restored")
        runBlocking { gui.run { trash(list.value.items.single().id) }.join() }
        // Ctrl+A with nothing shown: nothing marked.
        gui.key(tpm2.app.Key.Ctrl('a'), inList = true)
        assertEquals(emptySet(), gui.session.list.value.marked)
        gui.close()
    }

    @Test
    fun aBrowserExtensionPairsOnceAllowedAndIsListed() = runComposeUiTest {
        val gui = started()
        gui.browserSocketPath = dir.resolve("run").resolve("browser.sock")
        setContent { MainContent(gui) }
        // Tools › This computer › Browser extensions: on, saved: the socket's there.
        gui.command(tpm2.app.CommandId.SETTINGS)
        waitUntil(timeoutMillis = 5_000) { gui.settingsWindow.value is tpm2.app.ComputerSettingsModel }
        val computer = gui.settingsWindow.value as tpm2.app.ComputerSettingsModel
        computer.set(tpm2.app.ComputerSettingsModel.Switch.BROWSER, true)
        gui.computerSettingsAction(tpm2.app.ComputerSettingsModel.Action.SAVE)
        waitUntil(timeoutMillis = 5_000) { java.nio.file.Files.exists(gui.browserSocketPath) }
        // An extension: hello, then asks to pair; tpm2 asks the user.
        val channel = java.nio.channels.SocketChannel.open(java.net.UnixDomainSocketAddress.of(gui.browserSocketPath))
        val keys = tpm2.vault.SecureChannel.keyPair()
        tpm2.app.BrowserSocket.writeFrame(channel, """{"type":"hello","key":"${java.util.Base64.getEncoder().encodeToString(keys.publicKey)}"}""")
        val hello = kotlinx.serialization.json.Json.parseToJsonElement(tpm2.app.BrowserSocket.readFrame(channel)!!).jsonObject
        val theirs = java.util.Base64.getDecoder().decode(hello["key"]!!.jsonPrimitive.content)
        val key = tpm2.vault.SecureChannel.sharedKey(keys, theirs, keys.publicKey + theirs, tpm2.app.BrowserProtocol.INFO)
        val (iv, data) = tpm2.vault.SecureChannel.encrypt(key, """{"action":"associate","name":"Firefox on test"}""".encodeToByteArray(), "tpm2-browser/1 request 0".encodeToByteArray())
        val enc = java.util.Base64.getEncoder()
        val answer = java.util.concurrent.CompletableFuture.supplyAsync {
            tpm2.app.BrowserSocket.writeFrame(channel, """{"type":"message","iv":"${enc.encodeToString(iv)}","data":"${enc.encodeToString(data)}"}""")
            tpm2.app.BrowserSocket.readFrame(channel)!!
        }
        waitUntil(timeoutMillis = 5_000) { (gui.ask.value as? Ask.Confirm)?.title == "Browser extension" }
        assertTrue("“Firefox on test”" in (gui.ask.value as Ask.Confirm).text)
        (gui.ask.value as Ask.Confirm).answer.complete(true)
        assertTrue("\"type\":\"message\"" in answer.get(5, java.util.concurrent.TimeUnit.SECONDS))
        channel.close()
        assertEquals(listOf("Firefox on test"), gui.workspace.browsers.map { it.name })
        // Listed in This computer, with Remove.
        gui.command(tpm2.app.CommandId.SETTINGS)
        waitUntil(timeoutMillis = 5_000) { gui.settingsWindow.value is tpm2.app.ComputerSettingsModel }
        waitForIdle()
        onNodeWithText("Firefox on test").assertExists()
        onNodeWithText("paired " + tpm2.app.formatDate(System.currentTimeMillis())).assertExists() // today
        onNodeWithText("Ask for the passphrase").assertExists()
        onNodeWithText("Remove").performClick()
        waitUntil(timeoutMillis = 5_000) { gui.workspace.browsers.isEmpty() }
        gui.computerSettingsAction(tpm2.app.ComputerSettingsModel.Action.CANCEL)
        gui.close()
        assertFalse(java.nio.file.Files.exists(gui.browserSocketPath), "closed with the app")
    }

    @Test
    fun aNewCardAndSeedInTheirForms() = runComposeUiTest {
        val gui = started()
        setContent { MainContent(gui) }
        gui.command(tpm2.app.CommandId.NEW_CARD)
        waitUntil(timeoutMillis = 5_000) { gui.form.value is tpm2.app.CardFormModel }
        val card = gui.form.value as tpm2.app.CardFormModel
        card.set(tpm2.vault.ItemFields.NUMBER, cardNumber("4111111111111111"))
        assertEquals("4111 1111 1111 1111", card.state.value.value(tpm2.vault.ItemFields.NUMBER))
        card.set(tpm2.vault.ItemFields.EXPIRY, expiry("829"))
        assertEquals("08/29", card.state.value.value(tpm2.vault.ItemFields.EXPIRY))
        waitForIdle()
        onNodeWithText("New card").assertExists()
        onNodeWithText("✓ Visa").assertExists()
        onNodeWithText("Save").performClick()
        waitUntil(timeoutMillis = 5_000) { gui.form.value == null }
        assertEquals(2, gui.session.list.value.items.count { it.kind == ItemKind.CARD })
        // Editing: the public fields at once, the secrets hidden until Reveal.
        gui.command(tpm2.app.CommandId.EDIT)
        waitUntil(timeoutMillis = 5_000) { gui.form.value is tpm2.app.CardFormModel }
        waitForIdle()
        onNodeWithText("Edit card").assertExists()
        // The number's row (its brand and last digits, Reveal) and F4 Reveal (and the main window's F2 Reveal).
        assertEquals(3, onAllNodesWithText("Reveal").fetchSemanticsNodes().size)
        gui.itemAction(tpm2.app.ItemFormModel.Action.REVEAL)
        waitUntil(timeoutMillis = 5_000) { (gui.form.value as tpm2.app.CardFormModel).state.value.revealed }
        waitForIdle()
        assertEquals(1, onAllNodesWithText("Reveal").fetchSemanticsNodes().size)
        gui.itemAction(tpm2.app.ItemFormModel.Action.CANCEL) // revealed, not changed: no question
        waitUntil(timeoutMillis = 5_000) { gui.form.value == null }

        gui.command(tpm2.app.CommandId.NEW_SEED)
        waitUntil(timeoutMillis = 5_000) { gui.form.value is tpm2.app.SeedFormModel }
        val seed = gui.form.value as tpm2.app.SeedFormModel
        seed.set(tpm2.vault.ItemFields.MNEMONIC, (List(11) { "abandon" } + "about").joinToString(" "))
        waitForIdle()
        onNodeWithText("✓ BIP39", substring = true).assertExists()
        // Delete from the form: asks first (editing only: a new one has no Delete).
        assertEquals(null, seed.state.value.keys.firstOrNull { it.action == tpm2.app.ItemFormModel.Action.DELETE })
        gui.itemAction(tpm2.app.ItemFormModel.Action.SAVE)
        waitUntil(timeoutMillis = 5_000) { gui.form.value == null }
        assertEquals(listOf("Seed"), gui.session.list.value.items.filter { it.kind == ItemKind.SEED }.map { it.title })
        gui.command(tpm2.app.CommandId.EDIT)
        waitUntil(timeoutMillis = 5_000) { gui.form.value is tpm2.app.SeedFormModel }
        gui.itemAction(tpm2.app.ItemFormModel.Action.DELETE) // to the trash: no question
        waitUntil(timeoutMillis = 5_000) { gui.form.value == null }
        assertEquals(0, gui.session.list.value.items.count { it.kind == ItemKind.SEED })
        gui.close()
    }

    @Test
    fun seedWordsArePickedFromTheirList() {
        val words = androidx.compose.foundation.text.input.TextFieldState("abandon aba")
        val (start, prefix, candidates) = wordCandidates(words)!!
        assertEquals(8, start)
        assertEquals("abandon", candidates.first())
        assertTrue(wordSuggestion(words)!!.startsWith("↑ ↓"))
        pickWord(words, start, prefix.length, candidates.first())
        assertEquals("abandon abandon ", words.text.toString(), "the word, and a space: the next one follows")
        assertEquals(null, wordCandidates(words), "no word typed after the space")
        val typo = androidx.compose.foundation.text.input.TextFieldState("xq")
        assertEquals("No seed word starts with “xq”.", wordSuggestion(typo))
    }

    @Test
    fun theSeedWordsListShowsWhileAWordIsTyped() = runComposeUiTest {
        val gui = started()
        setContent { MainContent(gui) }
        gui.command(tpm2.app.CommandId.NEW_SEED)
        waitUntil(timeoutMillis = 5_000) { gui.form.value is tpm2.app.SeedFormModel }
        val seed = gui.form.value as tpm2.app.SeedFormModel
        seed.set(tpm2.vault.ItemFields.MNEMONIC, "abandon zo")
        waitForIdle()
        onNodeWithText("zoo").assertExists()
        onNodeWithText("zone").performClick()
        waitForIdle()
        assertEquals("abandon zone ", seed.state.value.value(tpm2.vault.ItemFields.MNEMONIC))
        onNodeWithText("zoo").assertDoesNotExist()
        gui.close()
    }

    @Test
    fun picturesOfTheWindow() {
        val gui = started()
        fun picture(name: String) {
            val scene = ImageComposeScene(1100, 700) { MainContent(gui) }
            repeat(3) { scene.render(it * 16_000_000L) } // settle the layout
            val png = scene.render(1_000_000_000L).encodeToData()!!.bytes
            Path.of("screenshots").createDirectories().resolve("$name.png").writeBytes(png)
            scene.close()
        }
        picture("main")
        run {
            val text = tpm2.app.TextViewModel("Merge with “belt2”", "“belt2” is another vault of the same seed …\n\nNEW (2): added here\n  Pass  Shop · me   there 2026-12-20 10:00\n  Pass  Bank · me   there 2026-12-21 11:00\n\nALREADY HERE (1): the same title, username and kind (or import): left out\n  Pass  GitHub · pavel   there 2026-12-01 09:00, here 2026-12-10 08:00   URLs, password? (?: protected there, not told without the Trezor)\n", "another vault of the same seed")
            text.openFind(); text.find("bank")
            val scene = ImageComposeScene(1100, 500) { androidx.compose.material3.MaterialTheme(colorScheme = androidx.compose.material3.darkColorScheme()) { androidx.compose.material3.Surface { TextScreen(gui, text, androidx.compose.ui.Modifier) } } }
            repeat(3) { scene.render(it * 16_000_000L) }
            Path.of("screenshots").createDirectories().resolve("text-view.png").writeBytes(scene.render(1_000_000_000L).encodeToData()!!.bytes)
            scene.close()
        }
        runBlocking { gui.run { showType(ItemKind.LOGIN) }.join() }
        picture("type-passwords")
        runBlocking { gui.run { showType(null) }.join() }
        val notes = dir.resolve("server-notes.txt").also { Files.writeString(it, "# Prod server\nhost: 10.0.0.12\nuser: deploy\n\nRotate the key every 90 days.\n") }
        runBlocking { gui.run { addFile(notes.toString()) }.join() }
        gui.command(tpm2.app.CommandId.REVEAL)
        runBlocking { while (gui.file.value == null) kotlinx.coroutines.delay(20) }
        picture("text-file")
        gui.fileAction(tpm2.app.FileScreenModel.Action.FIND)
        gui.file.value!!.find("key")
        picture("text-file-find")
        gui.file.value!!.closeFind()
        gui.fileAction(tpm2.app.FileScreenModel.Action.EDIT)
        picture("text-file-editing")
        gui.fileAction(tpm2.app.FileScreenModel.Action.CLOSE) // editing: back to reading
        gui.fileAction(tpm2.app.FileScreenModel.Action.CLOSE)
        runBlocking { while (gui.file.value != null) kotlinx.coroutines.delay(20) }
        runBlocking { gui.run { val id = list.value.items.single { it.kind == ItemKind.FILE }.id; trash(id); delete(id) }.join() }
        runBlocking { gui.run { search("github"); searchOr("type:card") }.join() }
        picture("search-or")
        runBlocking { gui.run { search(""); searchOr(null) }.join() }
        runBlocking { gui.run { toggleMark(list.value.items.single { it.title == "GitHub" }.id) }.join() }
        picture("marked")
        runBlocking { gui.run { clearMarks(); trash(list.value.items.single { it.title == "GitHub" }.id); showTrash(true) }.join() }
        picture("trash")
        runBlocking { gui.run { restore(list.value.items.single().id); showTrash(false) }.join() }
        gui.openMenu(tpm2.app.MenuId.ITEM)
        picture("menu")
        gui.openMenu(null)
        runBlocking { gui.run { select(list.value.items.single { it.title == "GitHub" }.id) }.join() }
        gui.command(tpm2.app.CommandId.REVEAL)
        waitFor("the reveal window") { gui.reveal.value != null }
        gui.revealAction(tpm2.app.RevealModel.Action.SHOW)
        picture("reveal")
        gui.revealAction(tpm2.app.RevealModel.Action.CLOSE)
        waitFor("it closed") { gui.reveal.value == null }
        gui.command(tpm2.app.CommandId.OPEN_VAULT)
        waitFor("the vault window") { gui.choose.value != null }
        picture("vault")
        gui.chooseAction(tpm2.app.VaultChoiceModel.Action.CANCEL)
        waitFor("it closed") { gui.choose.value == null }
        gui.command(tpm2.app.CommandId.EDIT)
        waitFor("the form") { gui.form.value != null }
        // All its keys: F5 Copy code too.
        (gui.form.value as tpm2.app.EntryFormModel).open(tpm2.app.EntryFormModel.Row.TOTP)
        (gui.form.value as tpm2.app.EntryFormModel).set(tpm2.app.EntryFormModel.Field.TOTP, "JBSWY3DPEHPK3PXP")
        picture("edit")
        gui.entryAction(tpm2.app.EntryFormModel.Action.CANCEL)
        waitFor("the question") { gui.ask.value is Ask.Confirm }
        (gui.ask.value as Ask.Confirm).answer.complete(true)
        waitFor("it closed") { gui.form.value == null }
        gui.command(tpm2.app.CommandId.NEW_CARD)
        waitFor("the card form") { gui.form.value != null }
        (gui.form.value as tpm2.app.CardFormModel).set(tpm2.vault.ItemFields.NUMBER, "4111 1111 1111 1111")
        picture("card")
        gui.itemAction(tpm2.app.ItemFormModel.Action.CANCEL)
        waitFor("the question") { gui.ask.value is Ask.Confirm }
        (gui.ask.value as Ask.Confirm).answer.complete(true)
        waitFor("it closed") { gui.form.value == null }
        gui.command(tpm2.app.CommandId.NEW_SEED)
        waitFor("the seed form") { gui.form.value != null }
        (gui.form.value as tpm2.app.SeedFormModel).set(tpm2.vault.ItemFields.MNEMONIC, "abandon ab")
        picture("seed")
        gui.itemAction(tpm2.app.ItemFormModel.Action.CANCEL)
        waitFor("the question") { gui.ask.value is Ask.Confirm }
        (gui.ask.value as Ask.Confirm).answer.complete(true)
        waitFor("it closed") { gui.form.value == null }
        val source = dir.resolve("server-certificate.pem").also { Files.writeString(it, "cert") }
        val gitHub = gui.session.list.value.items.single { it.title == "GitHub" }.id
        runBlocking { gui.run { addFile(source.toString(), gitHub); select(list.value.items.single { it.kind == ItemKind.FILE }.id) }.join() }
        gui.command(tpm2.app.CommandId.EDIT)
        waitFor("the file's screen") { gui.file.value != null }
        picture("file")
        gui.fileAction(tpm2.app.FileScreenModel.Action.CLOSE) // editing: back to reading
        gui.fileAction(tpm2.app.FileScreenModel.Action.CLOSE)
        waitFor("it closed") { gui.file.value == null }
        gui.command(tpm2.app.CommandId.SETTINGS)
        waitFor("the settings") { gui.settingsWindow.value != null }
        picture("settings")
        gui.computerSettingsAction(tpm2.app.ComputerSettingsModel.Action.CANCEL)
        waitFor("it closed") { gui.settingsWindow.value == null }
        gui.command(tpm2.app.CommandId.SYNC_PLACES)
        waitFor("sync places") { gui.settingsWindow.value != null }
        val places = gui.settingsWindow.value as tpm2.app.SyncPlacesModel
        runBlocking { gui.run { places.addFolder(dir.toAbsolutePath().toString()) }.join() }
        picture("sync")
        val other = AppFolder(dir.resolve("other"))
        other.createVault(trezor, "Family").use { v -> tpm2.sync.syncVault(other.vault(v.id), listOf(places.state.value.rows.single().place)) }
        gui.syncPlacesAction(tpm2.app.SyncPlacesModel.Action.BROWSE)
        waitFor("the place's vaults") { gui.browsing.value != null }
        picture("browse")
        gui.browseAction(tpm2.app.BrowseModel.Action.CLOSE)
        waitFor("it closed") { gui.browsing.value == null }
        gui.syncPlacesAction(tpm2.app.SyncPlacesModel.Action.CANCEL)
        waitFor("the question") { gui.ask.value is Ask.Confirm }
        (gui.ask.value as Ask.Confirm).answer.complete(true)
        waitFor("it closed") { gui.settingsWindow.value == null }
        // Editing from the reveal window (revealed): the secret note masked as the password.
        runBlocking { gui.run { select(list.value.items.single { it.title == "GitHub" }.id) }.join() }
        gui.command(tpm2.app.CommandId.REVEAL)
        waitFor("the reveal window") { gui.reveal.value != null }
        val revealing = gui.reveal.value!!
        gui.revealAction(tpm2.app.RevealModel.Action.EDIT)
        gui.revealClosed(revealing) // what its window does once it closed itself
        waitFor("the form") { gui.form.value != null }
        (gui.form.value as tpm2.app.EntryFormModel).set(tpm2.app.EntryFormModel.Field.NOTE, "recovery codes\n1234 5678")
        (gui.form.value as tpm2.app.EntryFormModel).toggleMask() // F4 Hide
        picture("edit-note")
        gui.close()

        // The passphrase, as the Trezor asks for it on opening the vault.
        val asking = Gui(Workspace(AppConfigFile(dir.resolve("config.json")))) { prompts, _ ->
            object : SessionDevice by trezor {
                var asked = false
                override fun cipherKeyValue(path: String, label: String, value: ByteArray, encrypt: Boolean, askOnEncrypt: Boolean, askOnDecrypt: Boolean): ByteArray {
                    if (!asked) asked = prompts.passphrase() != null
                    return trezor.cipherKeyValue(path, label, value, encrypt, askOnEncrypt, askOnDecrypt)
                }
            }
        }
        runBlocking { asking.start().join() }
        val chooser = asking.choose.value!!
        asking.chooseAction(tpm2.app.VaultChoiceModel.Action.OPEN)
        val opening = asking.vaultChosen(chooser)
        waitFor("the passphrase") { asking.ask.value is Ask.Passphrase }
        val shown = asking.ask.value as Ask.Passphrase
        val scene = ImageComposeScene(1100, 700) { MainContent(asking) }
        repeat(3) { scene.render(it * 16_000_000L) }
        Path.of("screenshots").resolve("passphrase.png").writeBytes(scene.render(100_000_000L).encodeToData()!!.bytes)
        scene.close()
        shown.answer.complete(tpm2.app.PassphraseAnswer.Typed(""))
        runBlocking { opening.join() }
        assertEquals("Personal", asking.session.opened.value.label, "opened after the passphrase")
        asking.close()
    }

    @Test
    fun theTextSizeReachesIntoDialogs() = runComposeUiTest {
        var outside = 0
        var inDialog = 0
        setContent {
            androidx.compose.runtime.CompositionLocalProvider(LocalTextScale provides 2f) {
                Scaled {
                    androidx.compose.foundation.layout.Box(
                        androidx.compose.ui.Modifier.size(100.dp).onSizeChanged { outside = it.width },
                    )
                    LookDialog("Sized", onDismiss = {}, keys = emptyList()) {
                        androidx.compose.foundation.layout.Box(
                            androidx.compose.ui.Modifier.size(100.dp).onSizeChanged { inDialog = it.width },
                        )
                    }
                }
            }
        }
        waitForIdle()
        val plain = (100 * density.density).toInt()
        assertEquals(2 * plain, outside, "the window's content: twice as large")
        assertEquals(2 * plain, inDialog, "a dialog's too, once (not twice)")
    }
}
