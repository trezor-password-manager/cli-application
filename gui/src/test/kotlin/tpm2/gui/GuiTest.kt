package tpm2.gui

import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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
        // Only Reveal reveals: commands not in the GUI yet (New, F7) say so instead.
        gui.revealAction(tpm2.app.RevealModel.Action.CLOSE)
        waitUntil(timeoutMillis = 5_000) { gui.reveal.value == null }
        for (id in listOf(tpm2.app.CommandId.NEW, tpm2.app.CommandId.NEW_PASSWORD, tpm2.app.CommandId.IMPORT)) {
            gui.command(id)
            Thread.sleep(300)
            assertEquals(null, gui.reveal.value, "$id")
        }
        gui.command(tpm2.app.CommandId.REVEAL)
        waitUntil(timeoutMillis = 5_000) { gui.reveal.value != null }
        waitForIdle()
        onNodeWithText("1 of 1 (latest)", substring = true).assertExists()
        onNodeWithText("pw").assertDoesNotExist() // privacy mode: hidden
        onNodeWithText("Show").performClick() // F2 Show
        waitForIdle()
        onNodeWithText("pw").assertExists()
        assertEquals("Hide", gui.reveal.value!!.keys.first().label)
        // Close: the window goes, the secrets are wiped.
        onNodeWithText("Close").performClick()
        waitUntil(timeoutMillis = 5_000) { gui.reveal.value == null }
        // Delete from the window: asks first.
        gui.command(tpm2.app.CommandId.REVEAL)
        waitUntil(timeoutMillis = 5_000) { gui.reveal.value != null }
        gui.revealAction(tpm2.app.RevealModel.Action.DELETE)
        waitUntil(timeoutMillis = 5_000) { gui.ask.value is Ask.Confirm }
        assertEquals("Delete “GitHub” (pavel)?\nThis cannot be undone.", (gui.ask.value as Ask.Confirm).text)
        (gui.ask.value as Ask.Confirm).answer.complete(true)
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
        // A type's chip shows that type only.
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
    fun picturesOfTheWindow() {
        val gui = started()
        fun picture(name: String) {
            val scene = ImageComposeScene(1100, 700) { MainContent(gui) }
            repeat(3) { scene.render(it * 16_000_000L) } // settle the layout
            val png = scene.render(100_000_000L).encodeToData()!!.bytes
            Path.of("screenshots").createDirectories().resolve("$name.png").writeBytes(png)
            scene.close()
        }
        picture("main")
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
}
