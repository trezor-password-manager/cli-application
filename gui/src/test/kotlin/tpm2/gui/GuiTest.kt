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
        return gui
    }

    @Test
    fun opensTheVaultUsedLastAndShowsItsItems() = runComposeUiTest {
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
        val opening = asking.start()
        val deadline = System.currentTimeMillis() + 10_000
        while (asking.ask.value !is Ask.Passphrase && System.currentTimeMillis() < deadline) Thread.sleep(20)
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
