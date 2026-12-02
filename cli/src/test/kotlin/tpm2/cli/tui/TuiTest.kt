package tpm2.cli.tui

import com.googlecode.lanterna.TerminalPosition
import com.googlecode.lanterna.TerminalSize
import com.googlecode.lanterna.input.KeyStroke
import com.googlecode.lanterna.input.KeyType
import com.googlecode.lanterna.screen.TerminalScreen
import com.googlecode.lanterna.terminal.virtual.DefaultVirtualTerminal
import tpm2.cli.Target
import tpm2.cli.Workspace
import tpm2.vault.AppConfig
import tpm2.vault.AppConfigFile
import tpm2.vault.AppFolder
import tpm2.vault.DeviceHint
import tpm2.vault.Secret
import tpm2.vault.SyncTarget
import tpm2.vault.Vault
import tpm2.sync.syncVault
import java.nio.file.Files
import java.nio.file.Path
import kotlin.concurrent.thread
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TuiTest {
    /** A Trezor stand-in like the vault tests' one: deterministic, keyed by its "seed". */
    private class FakeTrezor(private val seed: Int, private val hint: DeviceHint) : SessionDevice {
        override fun cipherKeyValue(
            path: String, label: String, value: ByteArray,
            encrypt: Boolean, askOnEncrypt: Boolean, askOnDecrypt: Boolean,
        ): ByteArray {
            val pad = "$seed|$path|$label|$askOnEncrypt|$askOnDecrypt".hashCode()
            return ByteArray(value.size) { i -> (value[i].toInt() xor (pad shr (i % 4 * 8)) xor i * 31).toByte() }
        }

        override fun deviceHint() = hint
        override fun current() = hint
        override fun connectedIds() = listOf(hint.id)
        override fun disconnect() {}
        override fun close() {}
    }

    private val dir: Path = Files.createTempDirectory("tpm2-tui")

    @AfterTest
    fun cleanUp() {
        dir.toFile().deleteRecursively()
    }

    @Test
    fun opensTheLastVaultAndListsTheOthers() {
        val trezor = FakeTrezor(1, DeviceHint("dev1", "Black belt"))
        val folder = AppFolder(dir.resolve("data"))
        val personal = folder.createVault(trezor, "Personal").use { it.add("GitHub", "pavel", "https://github.com", Secret("pw")); it.id }
        folder.createVault(FakeTrezor(2, DeviceHint("dev2", "Other")), "Work").close()

        val configFile = AppConfigFile(dir.resolve("config.json"))
        configFile.save(AppConfig().opened(folder.path.toAbsolutePath().normalize().toString(), personal))
        val workspace = Workspace(configFile)

        val terminal = DefaultVirtualTerminal(TerminalSize(100, 24))
        val ui = thread { runTui(TerminalScreen(terminal), Target(folder, null, workspace)) { trezor } }

        val main = waitFor(terminal) { "GitHub" in it }
        println(main)
        assertTrue("Personal" in main && "Black belt" in main, main)
        assertEquals(Colors.fieldBackground, cellAt(terminal, main, "Personal").backgroundColor, "the field looks editable")
        assertEquals(Colors.fieldBackground, cellAt(terminal, main, "▼").backgroundColor)

        terminal.addInput(KeyStroke('v', false, true)) // Alt+V
        val list = waitFor(terminal) { "New vault" in it }
        println(list)
        assertTrue("● Personal" in list, "the connected Trezor opens Personal")
        assertTrue("  Work" in list && "● Work" !in list, list)
        assertTrue(list.indexOf("● Personal") < list.indexOf("  Work"), "available vaults come first")
        assertEquals(Colors.unavailable, cellAt(terminal, list, "  Work", offset = 2).foregroundColor, "its Trezor isn't connected")
        terminal.addInput(KeyStroke(KeyType.ArrowDown)) // the open vault is highlighted; moving on shows its own color
        val moved = waitFor(terminal) { cellAt(terminal, it, "● Personal", last = true).foregroundColor == Colors.available }
        assertEquals(Colors.available, cellAt(terminal, moved, "● Personal", last = true).foregroundColor, "a connected Trezor opens it")

        terminal.addInput(KeyStroke(KeyType.Escape))
        terminal.addInput(KeyStroke(KeyType.F10))
        ui.join(5000)
        assertEquals(personal, workspace.config.lastVault(folder.path.toAbsolutePath().normalize().toString()))
    }

    /** The cell where [text] starts on the screen ([last]: its last occurrence), moved by [offset] columns. */
    private fun cellAt(terminal: DefaultVirtualTerminal, screen: String, text: String, last: Boolean = false, offset: Int = 0): com.googlecode.lanterna.TextCharacter {
        val lines = screen.lines()
        val row = if (last) lines.indexOfLast { text in it } else lines.indexOfFirst { text in it }
        val col = (if (last) lines[row].lastIndexOf(text) else lines[row].indexOf(text)) + offset
        return terminal.getBufferCharacter(TerminalPosition(col, row))
    }

    @Test
    fun switchingToAFolderWithSeveralVaultsOpensTheVaultList() {
        val trezor = FakeTrezor(1, DeviceHint("dev1", "Black belt"))
        val home = AppFolder(dir.resolve("home"))
        val homeVault = home.createVault(trezor, "Home").use { it.id }
        val other = AppFolder(dir.resolve("other"))
        val first = other.createVault(trezor, "First").use { it.id }
        other.createVault(trezor, "Second").close()

        // The other folder remembers a vault: switching there still asks which one.
        val configFile = AppConfigFile(dir.resolve("config.json"))
        fun key(f: AppFolder) = f.path.toAbsolutePath().normalize().toString()
        configFile.save(AppConfig().opened(key(other), first).opened(key(home), homeVault))
        val workspace = Workspace(configFile)

        val terminal = DefaultVirtualTerminal(TerminalSize(100, 24))
        val ui = thread { runTui(TerminalScreen(terminal), Target(home, null, workspace)) { trezor } }
        waitFor(terminal) { "Vault: Home" in it }

        terminal.addInput(KeyStroke('f', false, true)) // Alt+F
        waitFor(terminal) { "Open another folder" in it }
        terminal.addInput(KeyStroke(KeyType.ArrowDown)) // the other folder
        terminal.addInput(KeyStroke(KeyType.Enter))
        val list = waitFor(terminal) { "First" in it && "Second" in it && "New vault" in it }
        println(list)
        assertTrue("(choose a vault)" in list, "no vault opened: $list")
        assertTrue("First" in list && "Second" in list && "New vault" in list, "the vault list is open")

        terminal.addInput(KeyStroke(KeyType.Escape))
        terminal.addInput(KeyStroke(KeyType.Escape))
        terminal.addInput(KeyStroke(KeyType.F10))
        ui.join(5000)
    }

    @Test
    fun opensWithWhatWasSyncedFromElsewhere() {
        val trezor = FakeTrezor(1, DeviceHint("dev1", "Black belt"))
        val home = AppFolder(dir.resolve("home"))
        val id = home.createVault(trezor, "Synced").use { it.add("GitHub", "pavel", "", Secret("pw")); it.id }
        val cloud = SyncTarget("cloud", SyncTarget.FOLDER, "Cloud", path = dir.resolve("cloud").toString(), vaults = listOf(id))
        syncVault(home.vault(id), listOf(cloud))
        // A laptop copies the vault, adds an entry and syncs it back.
        val laptop = AppFolder(dir.resolve("laptop"))
        syncVault(laptop.vault(id), listOf(cloud))
        Vault.open(laptop.vault(id).storage(), trezor).use { it.add("Bank", "", "", Secret("x")) }
        syncVault(laptop.vault(id), listOf(cloud))

        val configFile = AppConfigFile(dir.resolve("config.json"))
        configFile.save(AppConfig(sync = listOf(cloud)).opened(home.path.toAbsolutePath().normalize().toString(), id))
        val terminal = DefaultVirtualTerminal(TerminalSize(100, 24))
        val ui = thread { runTui(TerminalScreen(terminal), Target(home, null, Workspace(configFile))) { trezor } }
        val screen = waitFor(terminal) { "Bank" in it && "⇅" in it }
        println(screen)
        assertTrue("GitHub" in screen && "Bank" in screen, screen)
        terminal.addInput(KeyStroke(KeyType.F10))
        ui.join(5000)
    }

    private fun waitFor(terminal: DefaultVirtualTerminal, condition: (String) -> Boolean): String {
        val deadline = System.currentTimeMillis() + 10_000
        while (true) {
            val text = screenText(terminal)
            if (condition(text) || System.currentTimeMillis() > deadline) return text
            Thread.sleep(100)
        }
    }

    private fun screenText(terminal: DefaultVirtualTerminal): String {
        val size = terminal.terminalSize
        return (0 until size.rows).joinToString("\n") { row ->
            (0 until size.columns).joinToString("") { col ->
                terminal.getBufferCharacter(TerminalPosition(col, row)).characterString
            }.trimEnd()
        }
    }
}
