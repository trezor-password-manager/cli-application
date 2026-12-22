package tpm2.cli.tui

import tpm2.app.SessionDevice
import tpm2.app.ConnectedTrezor
import tpm2.vault.Totp
import com.googlecode.lanterna.TerminalPosition
import com.googlecode.lanterna.TextColor
import com.googlecode.lanterna.TerminalSize
import com.googlecode.lanterna.input.KeyStroke
import com.googlecode.lanterna.input.KeyType
import com.googlecode.lanterna.input.MouseAction
import com.googlecode.lanterna.input.MouseActionType
import com.googlecode.lanterna.screen.TerminalScreen
import com.googlecode.lanterna.terminal.virtual.DefaultVirtualTerminal
import tpm2.cli.Target
import tpm2.app.Workspace
import tpm2.vault.AppConfig
import tpm2.vault.AppConfigFile
import tpm2.vault.AppFolder
import tpm2.vault.DeviceHint
import tpm2.vault.Secret
import tpm2.vault.SyncTarget
import tpm2.vault.Vault
import tpm2.vault.importFile
import tpm2.vault.readFile
import tpm2.vault.saveAs
import tpm2.sync.syncVault
import java.nio.file.Files
import java.nio.file.Path
import kotlin.concurrent.thread
import kotlin.io.path.writeText
import kotlin.io.path.deleteExisting
import kotlin.io.path.readText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TuiTest {
    /** A Trezor stand-in like the vault tests' one: deterministic, keyed by its "seed". */
    private class FakeTrezor(private val seed: Int, private val hint: DeviceHint) : SessionDevice {
        /** How many times it would have asked to confirm. */
        @Volatile var confirmations = 0

        override fun cipherKeyValue(
            path: String, label: String, value: ByteArray,
            encrypt: Boolean, askOnEncrypt: Boolean, askOnDecrypt: Boolean,
        ): ByteArray {
            if (if (encrypt) askOnEncrypt else askOnDecrypt) confirmations++
            val pad = "$seed|$path|$label|$askOnEncrypt|$askOnDecrypt".hashCode()
            return ByteArray(value.size) { i -> (value[i].toInt() xor (pad shr (i % 4 * 8)) xor i * 31).toByte() }
        }

        override fun deviceHint() = hint
        override fun current() = hint
        override fun connectedIds() = listOf(hint.id)
        override fun connectedTrezors() = listOf(ConnectedTrezor(DeviceHint(hint.id), unlocked = true)) // no label: the vaults know it
        override fun disconnect() {}
        override fun close() {}
    }

    private val dir: Path = Files.createTempDirectory("tpm2-tui")

    @AfterTest
    fun cleanUp() {
        dir.toFile().deleteRecursively()
    }

    @Test
    fun startsWithTheVaultDialogAndShowsTheVaultInTheTitle() {
        val trezor = FakeTrezor(1, DeviceHint("dev1", "Black belt"))
        val folder = AppFolder(dir.resolve("data"))
        val personal = folder.createVault(trezor, "Personal").use { it.add("GitHub", "pavel", "https://github.com", Secret("pw")); it.id }
        folder.createVault(FakeTrezor(2, DeviceHint("dev2", "Other")), "Work").close()

        val configFile = AppConfigFile(dir.resolve("config.json"))
        configFile.save(AppConfig().opened(folder.path.toAbsolutePath().normalize().toString(), personal))
        val workspace = Workspace(configFile)

        val terminal = DefaultVirtualTerminal(TerminalSize(100, 34))
        val ui = thread { runTui(TerminalScreen(terminal), Target(folder, null, workspace)) { trezor } }

        // At the start: the vault dialog, the one opened last highlighted, those the Trezor opens first.
        val dialog = waitFor(terminal) { "Open a vault" in it && "Work" in it }
        assertTrue(dialog.indexOf("Personal") < dialog.lastIndexOf("Work"), "available vaults come first")
        assertTrue("●" !in dialog && "opens it" !in dialog, dialog)
        // The connected Trezors first, then the folder, then the vaults.
        val lines = dialog.lines()
        val heading = lines.indexOfFirst { it.trim('│', ' ') == "Trezors" }
        assertTrue(heading >= 0 && "1: Black belt" in lines[heading + 1], "Trezors, then one per line:\n$dialog")
        assertEquals(Colors.available, cellAt(terminal, dialog, "1: Black belt").foregroundColor, "unlocked: green")
        val folderRow = lines.indexOfFirst { "Folder" in it && "▼" in it }
        assertTrue(lines[heading + 2].trim('│', ' ').isEmpty() && folderRow == heading + 3, dialog)
        assertTrue(folderRow < lines.indexOfLast { "Personal" in it }, dialog)
        assertTrue("F10 Quit" in dialog && "F1 Help" in dialog, dialog)
        // The vault's name in green: the connected Trezor opens it (highlighted now: move to see its own color).
        terminal.addInput(KeyStroke(KeyType.ArrowDown))
        val moved = waitFor(terminal) { cellAt(terminal, it, "Personal", last = true).foregroundColor == Colors.available }
        assertEquals(Colors.available, cellAt(terminal, moved, "Personal", last = true).foregroundColor)
        assertTrue(cellAt(terminal, moved, "Work", last = true).foregroundColor != Colors.available)
        terminal.addInput(KeyStroke(KeyType.ArrowUp))
        terminal.addInput(KeyStroke(KeyType.F1))
        val help = waitFor(terminal) { "same seed" in it }
        assertTrue("same seed" in help && "passphrase" in help, help)
        terminal.addInput(KeyStroke(KeyType.Escape))
        waitFor(terminal) { "same seed" !in it }
        terminal.addInput(KeyStroke(KeyType.Enter))

        val main = waitFor(terminal) { "GitHub" in it }
        // No folder and vault line any more: the vault and its Trezor are in the title.
        assertTrue("Folder:" !in main, main)
        val title = main.lines().first { "Trezor Password Manager" in it }
        assertTrue("Personal" in title && "Black belt" in title, title)
        // The menus on top; the key bar at the bottom: compact keys in the menu colors, F10 at the right edge after a gap.
        assertTrue(main.lines().first().trimStart().startsWith("Vault  New  Item  View  Tools") && main.lines().first().trimEnd().endsWith("Help"), main)
        val bar = main.lines().last()
        assertTrue(bar.trimEnd().endsWith("F10 Quit"), bar)
        assertTrue("  F9 Setup" !in bar || bar.indexOf("F10") - bar.indexOf("F9 Settings") > 12, "a gap before F10: $bar")
        assertEquals(Colors.menuBackground, cellAt(terminal, main, "F1").backgroundColor)
        assertEquals(Colors.menuBackground, cellAt(terminal, main, "Help").backgroundColor, "the same background for key and label")
        // The number of versions.
        val header = main.lines().first { "Modified" in it }
        assertTrue("Ver" in header, header)
        // Without the focus, the selected row has one background, the gaps between the columns too.
        terminal.addInput(KeyStroke(KeyType.Tab))
        Thread.sleep(300)
        val rows = waitFor(terminal) { true }.lines()
        val row = rows.indexOfFirst { "GitHub" in it }
        if (row >= 0) {
            val line = rows[row]
            val backgrounds = (line.indexOf("GitHub") until line.lastIndexOf('│') - 1) // the last column is kept for the scroll bar
                .map { terminal.getBufferCharacter(TerminalPosition(it, row)).backgroundColor }.toSet()
            assertTrue(backgrounds.size == 1, "one background across the row: $backgrounds\n$line")
        }
        terminal.addInput(KeyStroke(KeyType.ReverseTab))
        // Settings: the check box looks like a field.
        terminal.addInput(KeyStroke('v', false, true)); terminal.addInput(KeyStroke('v', false, false)) // Vault › Vault settings
        waitFor(terminal) { "F6 Change vault" in it }
        terminal.addInput(KeyStroke(KeyType.Escape))
        waitFor(terminal) { "F6 Change vault" !in it }
        terminal.addInput(KeyStroke(KeyType.F9)) // Tools › This computer
        val settings = waitFor(terminal) { "Privacy mode" in it }
        val box = settings.lines().indexOfFirst { "[" in it && ("rivacy" in it) }
        if (box >= 0) {
            val col = settings.lines()[box].indexOf("[")
            val bg = terminal.getBufferCharacter(TerminalPosition(col, box)).backgroundColor
            assertTrue(bg == Colors.fieldBackground || bg == Colors.focusedBackground, "check box color $bg")
            val gap = terminal.getBufferCharacter(TerminalPosition(col + 3, box)).backgroundColor
            assertTrue(gap != Colors.fieldBackground && gap != Colors.focusedBackground, "the space after [x] is plain: $gap")
        }
        terminal.addInput(KeyStroke(KeyType.Escape))
        waitFor(terminal) { "rivacy" !in it }

        terminal.addInput(KeyStroke('v', false, true)); terminal.addInput(KeyStroke('o', false, false)) // Vault › Open or change vault
        val again = waitFor(terminal) { "Open a vault" in it }
        assertTrue("F10 Cancel" in again, "a vault is open: cancelling keeps it\n$again")
        terminal.addInput(KeyStroke(KeyType.Escape))
        waitFor(terminal) { "Open a vault" !in it }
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
    fun aCopyIsMergedFromTheVaultMenu() {
        val trezor = FakeTrezor(1, DeviceHint("dev1", "Black belt"))
        val folder = AppFolder(dir.resolve("data"))
        val personal = folder.createVault(trezor, "Personal").use { v ->
            v.add("GitHub", "pavel", "", Secret("pw"))
            v.saveAs(folder, folder.vault(v.id), "Laptop").use { copy -> copy.add("Shop", "", "", Secret("s")) }
            v.id
        }
        val workspace = Workspace(AppConfigFile(dir.resolve("config.json")))
        val terminal = DefaultVirtualTerminal(TerminalSize(100, 30))
        val ui = thread { runTui(TerminalScreen(terminal), Target(folder, personal, workspace)) { trezor } }
        waitFor(terminal) { "GitHub" in it }
        terminal.addInput(KeyStroke('v', false, true)); terminal.addInput(KeyStroke('m', false, false)) // Vault › Merge with vault
        waitFor(terminal) { "Merge which vault" in it && "Laptop" in it && "Another folder…" in it }
        terminal.addInput(KeyStroke(KeyType.Enter))
        val dialog = waitFor(terminal) { "Merge with “Laptop”" in it }
        assertTrue("added here: Shop" in dialog && "F2 Merge" in dialog, dialog)
        // F3 Details: item by item, to read; Esc back.
        terminal.addInput(KeyStroke(KeyType.F3))
        val details = waitFor(terminal) { "NEW (1): added here" in it }
        assertTrue(details.lines().any { "Pass" in it && "Shop" in it }, details)
        terminal.addInput(KeyStroke(KeyType.Escape))
        waitFor(terminal) { "NEW (1)" !in it && "F2 Merge" in it }
        terminal.addInput(KeyStroke(KeyType.F2))
        waitFor(terminal) { "Shop" in it && "Merge with" !in it }
        terminal.addInput(KeyStroke(KeyType.F10))
        ui.join(5000)
    }

    @Test
    fun importIsASubmenuAndTheLogCanBeRead() {
        val (terminal, ui) = start(rows = 40)
        waitFor(terminal) { "GitHub" in it && "Black belt" in it }
        terminal.addInput(KeyStroke('v', false, true)); terminal.addInput(KeyStroke('i', false, false)) // Vault › Import ▸
        val sub = waitFor(terminal) { "Firefox…" in it && "Chrome, Edge, Brave…" in it }
        assertTrue("Bitwarden…" in sub, sub)
        terminal.addInput(KeyStroke(KeyType.ArrowDown))
        terminal.addInput(KeyStroke(KeyType.Enter))
        waitFor(terminal) { "Import from Firefox" in it && "about:logins" in it }
        terminal.addInput(KeyStroke(KeyType.Escape))
        waitFor(terminal) { "Import from Firefox" !in it }
        // Tools › Show the log: read-only, F7 finds in it.
        terminal.addInput(KeyStroke('t', false, true))
        waitFor(terminal) { "Show the log" in it }
        repeat(2) { terminal.addInput(KeyStroke('s', false, false)) } // Sync places…, then Show the log
        terminal.addInput(KeyStroke(KeyType.Enter))
        val log = waitFor(terminal) { "F7 Find" in it && "tpm2.log" in it }
        assertTrue("F10 Close" in log, log)
        terminal.addInput(KeyStroke(KeyType.Escape))
        waitFor(terminal) { "F7 Find" !in it && "GitHub" in it }
        terminal.addInput(KeyStroke(KeyType.F10))
        ui.join(5000)
    }

    @Test
    fun theDialogSwitchesFoldersAndOpensTheChosenVault() {
        val trezor = FakeTrezor(1, DeviceHint("dev1", "Black belt"))
        val home = AppFolder(dir.resolve("home"))
        val homeVault = home.createVault(trezor, "Home").use { it.id }
        val other = AppFolder(dir.resolve("other"))
        other.createVault(trezor, "First").close()
        other.createVault(trezor, "Second").use { it.add("Netflix", "", "", Secret("pw")) }

        val configFile = AppConfigFile(dir.resolve("config.json"))
        fun key(f: AppFolder) = f.path.toAbsolutePath().normalize().toString()
        configFile.save(AppConfig().opened(key(other), null).opened(key(home), homeVault))
        val workspace = Workspace(configFile)

        val terminal = DefaultVirtualTerminal(TerminalSize(100, 24))
        val ui = thread { runTui(TerminalScreen(terminal), Target(home, null, workspace)) { trezor } }
        waitFor(terminal) { "Open a vault" in it && "Home" in it }
        terminal.addInput(KeyStroke(KeyType.ReverseTab)) // the folder
        terminal.addInput(KeyStroke(KeyType.Enter))
        waitFor(terminal) { "Open another folder" in it }
        terminal.addInput(KeyStroke(KeyType.ArrowDown)) // the other folder
        terminal.addInput(KeyStroke(KeyType.Enter))
        waitFor(terminal) { "First" in it && "Second" in it }
        terminal.addInput(KeyStroke(KeyType.ArrowDown)) // the focus moved on to the vaults
        // Back to the folder: the list opens, Esc closes it, ↓ moves on to the vaults (not open it again).
        terminal.addInput(KeyStroke(KeyType.ReverseTab))
        terminal.addInput(KeyStroke(KeyType.Enter))
        waitFor(terminal) { "Open another folder" in it }
        terminal.addInput(KeyStroke(KeyType.Escape))
        waitFor(terminal) { "Open another folder" !in it }
        terminal.addInput(KeyStroke(KeyType.ArrowDown))
        Thread.sleep(300)
        assertTrue("Open another folder" !in waitFor(terminal) { true }, "↓ didn't open the list again")
        // The recent folder's vault is listed too, with its path: First, Home, Second.
        assertTrue(waitFor(terminal) { true }.lines().any { "Home" in it && "home" in it.substringAfter("Home") })
        terminal.addInput(KeyStroke(KeyType.ArrowDown))
        terminal.addInput(KeyStroke(KeyType.F2))
        val main = waitFor(terminal) { "Netflix" in it }
        assertTrue(main.lines().first { "Trezor Password Manager" in it }.contains("Second"), main)
        terminal.addInput(KeyStroke(KeyType.F10))
        ui.join(5000)
        assertEquals(key(other), workspace.recentFolders.first().toAbsolutePath().normalize().toString())
    }

    @Test
    fun aFolderPickedWithTheMouseKeepsTheDialogOpen() {
        val trezor = FakeTrezor(1, DeviceHint("dev1", "Black belt"))
        val home = AppFolder(dir.resolve("home"))
        val homeVault = home.createVault(trezor, "Home").use { it.id }
        val other = AppFolder(dir.resolve("other"))
        other.createVault(trezor, "First").close()
        other.createVault(trezor, "Second").close()
        val configFile = AppConfigFile(dir.resolve("config.json"))
        fun key(f: AppFolder) = f.path.toAbsolutePath().normalize().toString()
        // Enough recent folders that "other", the oldest, is listed below the dialog's bottom edge.
        val extras = (1..8).map { AppFolder(dir.resolve("extra$it").also { d -> Files.createDirectories(d) }) }
        var config = AppConfig().opened(key(other), null)
        for (e in extras) config = config.opened(key(e), null)
        configFile.save(config.opened(key(home), homeVault))
        val terminal = DefaultVirtualTerminal(TerminalSize(100, 34))
        val ui = thread { runTui(TerminalScreen(terminal), Target(home, null, Workspace(configFile))) { trezor } }
        val dialog = waitFor(terminal) { "Open a vault" in it && "Home" in it }
        fun click(screen: String, text: String, last: Boolean = false, double: Boolean = false) {
            val lines = screen.lines()
            val row = if (last) lines.indexOfLast { text in it } else lines.indexOfFirst { text in it }
            val at = TerminalPosition(lines[row].indexOf(text) + text.length / 2, row)
            repeat(if (double) 2 else 1) {
                terminal.addInput(MouseAction(MouseActionType.CLICK_DOWN, 1, at))
                terminal.addInput(MouseAction(MouseActionType.CLICK_RELEASE, 0, at))
            }
        }
        click(dialog, "▼", last = true) // the folder's (the list's sorted heading has one too)
        val popup = waitFor(terminal) { "Open another folder" in it }
        val bottom = dialog.lines().indexOfLast { "F10 Quit" in it } + 1
        assertTrue(popup.lines().indexOfLast { "/other" in it } > bottom, "the item hangs out of the dialog:\n$popup")
        click(popup, "/other", last = true)
        val list = waitFor(terminal) { "First" in it && "Second" in it }
        Thread.sleep(500)
        val after = waitFor(terminal) { true }
        assertTrue("Open a vault" in after && "First" in after, "still open, to choose the vault:\n$after")
        terminal.addInput(KeyStroke(KeyType.F10))
        ui.join(5000)
    }

    @Test
    fun changeVaultFromTheSettingsLetsTheFolderAndThenTheVaultBeChosen() {
        val trezor = FakeTrezor(1, DeviceHint("dev1", "Black belt"))
        val home = AppFolder(dir.resolve("home"))
        val homeVault = home.createVault(trezor, "Home").use { it.id }
        val other = AppFolder(dir.resolve("other"))
        other.createVault(trezor, "First").close()
        val configFile = AppConfigFile(dir.resolve("config.json"))
        fun key(f: AppFolder) = f.path.toAbsolutePath().normalize().toString()
        configFile.save(AppConfig().opened(key(other), null).opened(key(home), homeVault))
        val terminal = DefaultVirtualTerminal(TerminalSize(110, 34))
        val ui = thread { runTui(TerminalScreen(terminal), Target(home, null, Workspace(configFile))) { trezor } }
        openFromDialog(terminal)
        waitFor(terminal) { "Home" in it && "Open a vault" !in it }
        fun click(screen: String, text: String, last: Boolean = false) {
            val lines = screen.lines()
            val row = if (last) lines.indexOfLast { text in it } else lines.indexOfFirst { text in it }
            assertTrue(row >= 0, "no “$text” on:\n$screen")
            val at = TerminalPosition(lines[row].indexOf(text) + text.length / 2, row)
            terminal.addInput(MouseAction(MouseActionType.CLICK_DOWN, 1, at))
            terminal.addInput(MouseAction(MouseActionType.CLICK_RELEASE, 0, at))
        }
        terminal.addInput(KeyStroke('v', false, true)); terminal.addInput(KeyStroke('v', false, false)) // Vault › Vault settings
        click(waitFor(terminal) { "F6 Change vault" in it }, "F6 Change vault")
        click(waitFor(terminal) { "Open a vault" in it && "▼" in it }, "▼", last = true) // the folder's
        click(waitFor(terminal) { "Open another folder" in it }, "/other", last = true)
        waitFor(terminal) { "First" in it }
        Thread.sleep(4000) // past the "Settings saved" message fading away
        val after = waitFor(terminal) { true }
        assertTrue("Open a vault" in after && "First" in after, "still open, to choose the vault:\n$after")
        terminal.addInput(KeyStroke(KeyType.F10))
        terminal.addInput(KeyStroke(KeyType.F10))
        ui.join(5000)
    }

    @Test
    fun anotherFolderChosenWithTheKeyboardKeepsTheDialogOpen() {
        val trezor = FakeTrezor(1, DeviceHint("dev1", "Black belt"))
        val home = AppFolder(dir.resolve("home"))
        val homeVault = home.createVault(trezor, "Home").use { it.id }
        val other = AppFolder(dir.resolve("other"))
        other.createVault(trezor, "First").close()
        val configFile = AppConfigFile(dir.resolve("config.json"))
        configFile.save(AppConfig().opened(home.path.toAbsolutePath().normalize().toString(), homeVault))
        val terminal = DefaultVirtualTerminal(TerminalSize(100, 30))
        val ui = thread { runTui(TerminalScreen(terminal), Target(home, null, Workspace(configFile))) { trezor } }
        waitFor(terminal) { "Open a vault" in it && "Home" in it }
        terminal.addInput(KeyStroke(KeyType.ReverseTab)) // the folder
        terminal.addInput(KeyStroke(KeyType.Enter))
        waitFor(terminal) { "Open another folder" in it }
        terminal.addInput(KeyStroke(KeyType.ArrowDown)) // "Open another folder…"
        terminal.addInput(KeyStroke(KeyType.Enter))
        waitFor(terminal) { "Open a folder with vaults" in it }
        terminal.addInput(KeyStroke(KeyType.ReverseTab)) // the field
        terminal.addInput(KeyStroke('a', true, false))
        dir.resolve("other").toString().forEach { terminal.addInput(KeyStroke(it, false, false)) }
        terminal.addInput(KeyStroke(KeyType.Enter)) // go there
        waitFor(terminal) { "vaults/" in it }
        terminal.addInput(KeyStroke(KeyType.F2)) // choose it
        waitFor(terminal) { "First" in it && "Open a folder with vaults" !in it }
        Thread.sleep(500)
        val after = waitFor(terminal) { true }
        assertTrue("Open a vault" in after && "First" in after, "still open, to choose the vault:\n$after")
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
        openFromDialog(terminal)
        val screen = waitFor(terminal) { "Bank" in it && "⇅" in it }
        println(screen)
        assertTrue("GitHub" in screen && "Bank" in screen, screen)
        terminal.addInput(KeyStroke(KeyType.F10))
        ui.join(5000)
    }

    @Test
    fun insMarksRowsAndF8DeletesThemAtOnce() {
        val trezor = FakeTrezor(1, DeviceHint("dev1", "Black belt"))
        val folder = AppFolder(dir.resolve("data"))
        val id = folder.createVault(trezor, "Marks").use {
            for (name in listOf("Alpha", "Beta", "Gamma")) it.add(name, "u", "", Secret("pw"))
            it.id
        }
        val configFile = AppConfigFile(dir.resolve("config.json"))
        configFile.save(AppConfig().opened(folder.path.toAbsolutePath().normalize().toString(), id))
        val terminal = DefaultVirtualTerminal(TerminalSize(100, 30))
        val ui = thread { runTui(TerminalScreen(terminal), Target(folder, null, Workspace(configFile))) { trezor } }
        openFromDialog(terminal)
        waitFor(terminal) { "Alpha" in it && "Gamma" in it }
        // Ins: the row marked (▶), and on to the next; twice: two rows.
        terminal.addInput(KeyStroke(KeyType.Insert))
        terminal.addInput(KeyStroke(KeyType.Insert))
        val marked = waitFor(terminal) { it.lines().count { l -> "▶ " in l } == 2 }
        assertTrue("F8 Trash 2 items" in marked, marked)
        assertTrue("F2 Reveal" !in marked, "only Delete, for marked items\n$marked")
        terminal.addInput(KeyStroke(KeyType.F8)) // to the trash: no question
        val left = waitFor(terminal) { "Moved 2 items to the trash" in it }
        assertEquals(1, listOf("Alpha", "Beta", "Gamma").count { name -> left.lines().any { name in it && "Pass" in it } }, left)
        // Ctrl+A: all shown marked; again: none.
        terminal.addInput(KeyStroke('a', true, false))
        waitFor(terminal) { it.lines().count { l -> "▶ " in l } == 1 }
        terminal.addInput(KeyStroke('a', true, false))
        waitFor(terminal) { it.lines().none { l -> "▶ " in l } }
        terminal.addInput(KeyStroke(KeyType.F10))
        ui.join(5000)
    }

    @Test
    fun worksWithTheMouse() {
        val trezor = FakeTrezor(1, DeviceHint("dev1", "Black belt"))
        val folder = AppFolder(dir.resolve("data"))
        val id = folder.createVault(trezor, "Mouse").use {
            it.add("Alpha", "a", "", Secret("pw-a"))
            it.add("Beta", "b", "", Secret("pw-b"))
            it.id
        }
        val configFile = AppConfigFile(dir.resolve("config.json"))
        configFile.save(AppConfig().opened(folder.path.toAbsolutePath().normalize().toString(), id))
        val terminal = DefaultVirtualTerminal(TerminalSize(100, 24))
        val ui = thread { runTui(TerminalScreen(terminal), Target(folder, null, Workspace(configFile))) { trezor } }
        openFromDialog(terminal)
        fun click(screen: String, text: String, offset: Int = 0) {
            val lines = screen.lines()
            val row = lines.indexOfFirst { text in it }
            assertTrue(row >= 0, "“$text” on screen:\n$screen")
            val position = TerminalPosition(lines[row].indexOf(text) + offset, row)
            terminal.addInput(MouseAction(MouseActionType.CLICK_DOWN, 1, position))
            terminal.addInput(MouseAction(MouseActionType.CLICK_RELEASE, 1, position))
        }
        val unsorted = waitFor(terminal) { "Alpha" in it && "Beta" in it }
        assertTrue("Modified▼" in unsorted, "newest first, said on its heading:\n$unsorted")

        // A click on a heading sorts by it (A to Z); another, the other way round.
        fun order(screen: String) = screen.lines().filter { "Alpha" in it || "Beta" in it }.take(2).map { if ("Alpha" in it) "Alpha" else "Beta" }
        click(unsorted, "Title ")
        val byTitle = waitFor(terminal) { "Title▲" in it }
        assertEquals(listOf("Alpha", "Beta"), order(byTitle), byTitle)
        click(byTitle, "Title▲")
        val reversed = waitFor(terminal) { "Title▼" in it }
        assertEquals(listOf("Beta", "Alpha"), order(reversed), reversed)
        val main = reversed

        // A click selects the row: its details show; nothing is revealed.
        fun details(screen: String) = screen.lines().dropWhile { "├Password─" !in it }.drop(1).joinToString("\n")
        val first = if (main.indexOf("Alpha") < main.indexOf("Beta")) "Alpha" else "Beta"
        val other = if (first == "Alpha") "Beta" else "Alpha"
        assertTrue(first in details(main) && other !in details(main), "the first row is selected at start:\n$main")
        click(main, "$other ")
        val selected = waitFor(terminal) { other in details(it) }
        println(selected)
        assertTrue(other in details(selected) && first !in details(selected), selected)
        assertTrue("pw-" !in selected, "a click doesn't reveal")

        // A click on the key bar runs the key.
        click(selected, "F2 Reveal", 3)
        waitFor(terminal) { revealed(it) }
        terminal.addInput(KeyStroke(KeyType.Escape))
        waitFor(terminal) { !revealed(it) }
        terminal.addInput(KeyStroke(KeyType.F1))
        val help = waitFor(terminal) { "Alt+V" in it }
        assertTrue("Alt+V" in help, help)
        // A click outside the dialog does nothing; F10 then closes the dialog, not the app.
        click(help, "Alt+V")
        terminal.addInput(MouseAction(MouseActionType.CLICK_DOWN, 1, TerminalPosition(1, 22)))
        terminal.addInput(MouseAction(MouseActionType.CLICK_RELEASE, 1, TerminalPosition(1, 22)))
        terminal.addInput(KeyStroke(KeyType.F10))
        waitFor(terminal) { "Alt+V" !in it }
        Thread.sleep(300)
        assertTrue(ui.isAlive, "the app is still running")

        // A double click in the vault dialog opens the vault.
        terminal.addInput(KeyStroke('v', false, true)); terminal.addInput(KeyStroke('o', false, false)) // Vault › Open or change vault
        val dialog = waitFor(terminal) { "Open a vault" in it }
        assertTrue("Mouse" in dialog, dialog)
        terminal.addInput(KeyStroke(KeyType.Escape))
        terminal.addInput(KeyStroke(KeyType.F10))
        ui.join(5000)
    }

    /** Opens the TUI on a vault with one entry ("GitHub"); returns the terminal and the UI thread. */
    private fun start(
        trezor: SessionDevice = FakeTrezor(1, DeviceHint("dev1", "Black belt")), rows: Int = 24,
        settings: tpm2.vault.Settings = tpm2.vault.Settings(),
    ): Pair<DefaultVirtualTerminal, Thread> {
        val folder = AppFolder(dir.resolve("data"))
        val id = folder.createVault(FakeTrezor(1, DeviceHint("dev1", "Black belt")), "One").use { it.add("GitHub", "pavel", "", Secret("pw")); it.id }
        val configFile = AppConfigFile(dir.resolve("config.json"))
        configFile.save(AppConfig(settings = settings).opened(folder.path.toAbsolutePath().normalize().toString(), id))
        val terminal = DefaultVirtualTerminal(TerminalSize(100, rows))
        val ui = thread { runTui(TerminalScreen(terminal), Target(folder, null, Workspace(configFile))) { trezor } }
        openFromDialog(terminal)
        return terminal to ui
    }

    @Test
    fun aTwoFactorKeyAddedInTheEditDialogShowsItsLiveCode() {
        val key = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ"
        val (terminal, ui) = start(rows = 40)
        waitFor(terminal) { "GitHub" in it && "Black belt" in it }
        terminal.addInput(KeyStroke(KeyType.F4))
        val closed = waitFor(terminal) { "Edit entry" in it }
        assertTrue(closed.lines().any { "2FA key" in it && "none" in it && "Add" in it }, closed)
        terminal.addInput(KeyStroke(KeyType.F4)) // reveal: everything opens
        val open = waitFor(terminal) { "F5 Copy code" in it }
        assertTrue("F5 Copy code" in open, open)
        assertTrue("revealed" !in open, open)
        assertTrue("Repeat" !in open, "shown in plain sight: typed once\n$open")
        terminal.addInput(KeyStroke(KeyType.Tab)) // from the password to the key
        key.forEach { terminal.addInput(KeyStroke(it, false, false)) }
        val coded = waitFor(terminal) { Regex("""\d{3} \d{3} · \d+ s""").containsMatchIn(it) }
        // On the key's line: the code, right-aligned; F5 copies it, said on the bottom line.
        val line = coded.lines().single { "2FA key" in it }
        assertTrue(Regex("""$key +\d{3} \d{3} · \d+ s +│""").containsMatchIn(line), line)
        assertTrue("F5 Copy code" in coded, coded)
        terminal.addInput(KeyStroke(KeyType.F5))
        val toast = waitFor(terminal) { "2FA code copied" in it }
        assertTrue("2FA code copied" in toast.lines().dropLast(1).last(), "on the frame's bottom line, above the key bar\n$toast")
        val code = Regex("""(\d{3}) (\d{3}) · \d+ s""").find(coded)!!.groupValues.let { it[1] + it[2] }
        assertTrue(code == Totp.parse(key)!!.code() || code == Totp.parse(key)!!.code(System.currentTimeMillis() - 30_000), coded)
        terminal.addInput(KeyStroke(KeyType.F2))
        waitFor(terminal) { "Edit entry" !in it }
        // Revealed: the version is a row like the others, and the code shows.
        terminal.addInput(KeyStroke(KeyType.F2))
        val shown = waitFor(terminal) { "2FA code" in it && revealed(it) }
        val lines = shown.lines()
        val versionAt = lines.indexOfFirst { "Version " in it && "of 2" in it }
        val versionLine = lines[versionAt]
        val titleLine = lines.drop(versionAt).first { Regex("""Title +GitHub""").containsMatchIn(it) }
        assertEquals(titleLine.indexOf("Title"), versionLine.indexOf("Version"), "labels aligned")
        assertEquals(titleLine.indexOf("GitHub"), versionLine.indexOf("2 of 2"), "values aligned")
        // Secrets on show: a red frame.
        assertEquals(TextColor.ANSI.RED_BRIGHT, cellAt(terminal, shown, "┌──GitHub").foregroundColor, shown)
        // The key too, hidden like the password until F2 shows them.
        assertTrue(lines.any { "2FA key" in it && "••••" in it }, shown)
        terminal.addInput(KeyStroke(KeyType.F2))
        assertTrue(waitFor(terminal) { key in it }.lines().any { "2FA key" in it && key in it })
        // F4: edit, the secrets open already (no Reveal step).
        terminal.addInput(KeyStroke(KeyType.F4))
        val editing = waitFor(terminal) { "Edit entry" in it }
        assertTrue("F4 Reveal" !in editing && "F5 Copy code" in editing, editing)
        assertTrue(editing.lines().any { "2FA key" in it && Regex("""\d{3} \d{3}""").containsMatchIn(it) }, editing)
        terminal.addInput(KeyStroke(KeyType.Escape))
        waitFor(terminal) { "Edit entry" !in it }
        terminal.addInput(KeyStroke(KeyType.F10))
        ui.join(5000)
        val folder = AppFolder(dir.resolve("data"))
        Vault.open(folder.vaults().single().storage(), FakeTrezor(1, DeviceHint("dev1", "Black belt"))).use { vault ->
            val entry = vault.entries.single()
            assertEquals(Secret("pw", "", key), vault.reveal(entry.id).latest.secret)
        }
    }

    @Test
    fun unprotectedEntriesAreShownWithoutTheTrezor() {
        val trezor = FakeTrezor(1, DeviceHint("dev1", "Black belt"))
        val (terminal, ui) = start(trezor, rows = 40)
        waitFor(terminal) { "GitHub" in it && "Black belt" in it }
        val protectedRow = Regex("""Protected +yes""")
        assertTrue(protectedRow.containsMatchIn(waitFor(terminal) { protectedRow.containsMatchIn(it) }))

        // The vault's setting: new entries unprotected.
        terminal.addInput(KeyStroke('v', false, true)); terminal.addInput(KeyStroke('v', false, false)) // Vault › Vault settings
        val settings = waitFor(terminal) { "Protect new entries" in it }
        assertTrue(settings.lines().any { "Protect new entries" in it && "[x]" in it }, settings)
        // Tab to the box (it has the focus colors then), Space unchecks it.
        fun boxFocused(): Boolean {
            val text = screenText(terminal)
            val row = text.lines().indexOfFirst { "Protect new entries" in it }
            val col = text.lines()[row].indexOf("[x]")
            return col >= 0 && terminal.getBufferCharacter(TerminalPosition(col, row)).backgroundColor == Colors.focusedBackground
        }
        repeat(6) {
            if (!boxFocused()) {
                terminal.addInput(KeyStroke(KeyType.Tab))
                Thread.sleep(150)
            }
        }
        assertTrue(boxFocused(), screenText(terminal))
        terminal.addInput(KeyStroke(' ', false, false))
        val unchecked = waitFor(terminal) { it.lines().any { l -> "Protect new entries" in l && "[ ]" in l } }
        assertTrue(unchecked.lines().any { "Protect new entries" in it && "[ ]" in it }, unchecked)
        terminal.addInput(KeyStroke(KeyType.F2))
        waitFor(terminal) { "Protect new entries" !in it }

        // F7: Protect on the password's line, as the vault says; F1 explains (the 2FA key too).
        terminal.addInput(KeyStroke(KeyType.F7))
        waitFor(terminal) { "Seed…" in it && "File…" in it } // the New menu
        terminal.addInput(KeyStroke(KeyType.Enter)) // a password, the first
        val form = waitFor(terminal) { "New entry" in it }
        assertTrue(form.lines().any { "Protect" in it && "[ ]" in it }, form)
        assertTrue(form.lines().any { "Second note" in it }, "not protected: the note isn't secret\n$form")
        assertTrue("authenticator app" !in form, "the hint is in the help now\n$form")
        terminal.addInput(KeyStroke(KeyType.F1))
        val help = waitFor(terminal) { "authenticator app" in it }
        assertTrue("Protect" in help && "without asking" in help && "Fields" in help, "all of it fits\n$help")
        terminal.addInput(KeyStroke(KeyType.Escape))
        waitFor(terminal) { "authenticator app" !in it }
        "Forum".forEach { terminal.addInput(KeyStroke(it, false, false)) }
        terminal.addInput(KeyStroke(KeyType.F3)) // generate: saved right away
        waitFor(terminal) { "Pass Forum" in it && "Saving" !in it }
        terminal.addInput(KeyStroke(KeyType.F2))
        val unprotectedRow = Regex("""Protected +no""")
        val saved = waitFor(terminal) { "New entry" !in it && unprotectedRow.containsMatchIn(it) }
        assertTrue(unprotectedRow.containsMatchIn(saved), saved)

        // Reading it without the Trezor, and the read time: AppSessionTest.
        terminal.addInput(KeyStroke(KeyType.Enter))
        val shown = waitFor(terminal) { "unprotected" in it && revealed(it) }
        assertTrue(shown.lines().any { revealed(it) && "unprotected" in it }, shown)
        terminal.addInput(KeyStroke(KeyType.Escape))
        terminal.addInput(KeyStroke(KeyType.F10))
        ui.join(5000)
    }

    @Test
    fun showsThePublicNoteWithAScrollBar() {
        val folder = AppFolder(dir.resolve("data"))
        val id = folder.createVault(FakeTrezor(1, DeviceHint("dev1", "Black belt")), "Many").use { vault ->
            repeat(40) { vault.add("Site $it", "user$it", "https://site$it.example", Secret("pw"), "Folder$it") }
            vault.id
        }
        val configFile = AppConfigFile(dir.resolve("config.json"))
        configFile.save(AppConfig().opened(folder.path.toAbsolutePath().normalize().toString(), id))
        val terminal = DefaultVirtualTerminal(TerminalSize(120, 30))
        val ui = thread { runTui(TerminalScreen(terminal), Target(folder, null, Workspace(configFile))) { FakeTrezor(1, DeviceHint("dev1", "Black belt")) } }
        openFromDialog(terminal)
        val screen = waitFor(terminal) { "Site 39" in it }
        val header = screen.lines().first { "Modified" in it && "Title" in it }
        assertTrue("Note" in header, header)
        assertTrue("Folder39" in screen.lines().first { "Site 39" in it && "user39" in it }, screen)
        terminal.addInput(KeyStroke(KeyType.F10))
        ui.join(5000)
    }

    @Test
    fun getsAVaultFromASyncPlaceIntoAChosenFolder() {
        val trezor = FakeTrezor(1, DeviceHint("dev1", "Black belt"))
        // On another computer: a vault "Family", synced to a folder ("the cloud").
        val elsewhere = AppFolder(dir.resolve("elsewhere"))
        val cloud = tpm2.sync.FolderProvider(dir.resolve("cloud"))
        val family = elsewhere.createVault(trezor, "Family").use { it.add("Netflix", "fam", "", Secret("pw")); it.id }
        tpm2.sync.VaultSync(elsewhere.vault(family), "cloud", cloud.store(family)).run()
        val old = elsewhere.createVault(trezor, "Old").use { it.id }
        tpm2.sync.VaultSync(elsewhere.vault(old), "cloud", cloud.store(old)).run()
        // Here: a vault of its own, and the same place set up.
        val folder = AppFolder(dir.resolve("data"))
        val own = folder.createVault(trezor, "One").use { it.add("GitHub", "pavel", "", Secret("pw")); it.id }
        val configFile = AppConfigFile(dir.resolve("config.json"))
        val place = tpm2.vault.SyncTarget("folder", tpm2.vault.SyncTarget.FOLDER, "Folder cloud", path = dir.resolve("cloud").toString())
        configFile.save(AppConfig(sync = listOf(place)).opened(folder.path.toAbsolutePath().normalize().toString(), own))
        val terminal = DefaultVirtualTerminal(TerminalSize(110, 30))
        val ui = thread { runTui(TerminalScreen(terminal), Target(folder, null, Workspace(configFile))) { trezor } }
        openFromDialog(terminal)
        waitFor(terminal) { "GitHub" in it }

        terminal.addInput(KeyStroke('v', false, true)); terminal.addInput(KeyStroke('o', false, false)) // Vault › Open or change vault
        waitFor(terminal) { "Get from sync" in it }
        terminal.addInput(KeyStroke(KeyType.F5))
        val list = waitFor(terminal) { "Vaults in Folder cloud" in it }
        assertTrue(list.lines().any { "Family" in it && family.take(8) in it && "Black belt" in it }, list)
        assertTrue("F2 Check out" in list && "F4 Open" !in list && "F8 Remove" in list, "not on this computer yet: $list")
        assertTrue(list.lines().any { "Size" in it } && list.lines().any { "Family" in it && Regex("[0-9.]+ kB").containsMatchIn(it) }, "the size there: $list")
        terminal.addInput(KeyStroke(KeyType.Enter)) // the first: checks it out
        waitFor(terminal) { "Where to keep “Family”" in it }
        // Another folder, typed into the field (it doesn't exist yet: created).
        terminal.addInput(KeyStroke(KeyType.ReverseTab))
        terminal.addInput(KeyStroke('a', true, false))
        dir.resolve("second").toString().forEach { terminal.addInput(KeyStroke(it, false, false)) }
        terminal.addInput(KeyStroke(KeyType.F2))
        waitFor(terminal) { "Create the folder" in it }
        terminal.addInput(KeyStroke(KeyType.F2))
        // Copied; opened from there when asked to.
        waitFor(terminal) { "Open it?" in it }
        assertEquals(listOf(family), AppFolder(dir.resolve("second")).vaults().map { it.id })
        terminal.addInput(KeyStroke(KeyType.F2))
        waitFor(terminal) { "Netflix" in it }
        // Synced with every place, like every vault.
        assertEquals(listOf("folder"), AppConfigFile(dir.resolve("config.json")).load().syncTargets(family).map { it.id })

        // Browsing again: checked out already, so it opens instead; and it can be removed from there.
        terminal.addInput(KeyStroke('v', false, true)); terminal.addInput(KeyStroke('o', false, false)) // Vault › Open or change vault
        waitFor(terminal) { "Get from sync" in it }
        terminal.addInput(KeyStroke(KeyType.F5))
        val again = waitFor(terminal) { "Vaults in Folder cloud" in it && "The open vault" in it }
        assertTrue("F2 Check out" !in again && "F8 Remove" !in again, "the open vault: nothing to do: $again")
        terminal.addInput(KeyStroke(KeyType.ArrowDown)) // "Old"
        waitFor(terminal) { "F8 Remove" in it }
        terminal.addInput(KeyStroke(KeyType.F8))
        waitFor(terminal) { "for good?" in it }
        terminal.addInput(KeyStroke(KeyType.F8)) // deleting is F8, the confirmation too
        waitFor(terminal) { "for good?" !in it && old.take(8) !in it }
        assertTrue(old !in cloud.vaults() && family in cloud.vaults(), cloud.vaults().toString())
        terminal.addInput(KeyStroke(KeyType.F10)) // closes the list
        waitFor(terminal) { "Vaults in Folder cloud" !in it }
        terminal.addInput(KeyStroke(KeyType.F10))
        ui.join(5000)
    }

    @Test
    fun deletingMovesToTheTrashWhereDeletingForGoodAsksInRed() {
        val (terminal, ui) = start()
        val main = waitFor(terminal) { "GitHub" in it && "Black belt" in it }
        assertEquals(TextColor.ANSI.RED, cellAt(terminal, main, "F8 Trash", offset = 3).backgroundColor, "a red key")
        // F8: to the trash, no question (it can be restored).
        terminal.addInput(KeyStroke(KeyType.F8))
        waitFor(terminal) { "moved to the trash" in it && "0 of 0" in it }
        // View › Show trash: there it is; F5 restores, F8 deletes for good (asking, in red).
        terminal.addInput(KeyStroke('w', false, true))
        waitFor(terminal) { "Show trash" in it }
        repeat(5) { terminal.addInput(KeyStroke(KeyType.ArrowDown)) } // All, Passwords, Cards, Seeds, Files, Show trash
        terminal.addInput(KeyStroke(KeyType.Enter))
        val trash = waitFor(terminal) { it.lines().any { l -> "Trash" in l && "F6" in l } && "GitHub" in it }
        assertTrue("F5 Restore" in trash && "F8 Delete for good" in trash, trash)
        terminal.addInput(KeyStroke(KeyType.F5))
        waitFor(terminal) { "restored" in it && "0 of 0" in it }
        terminal.addInput(KeyStroke('w', false, true))
        waitFor(terminal) { "Show trash" in it }
        repeat(5) { terminal.addInput(KeyStroke(KeyType.ArrowDown)) }
        terminal.addInput(KeyStroke(KeyType.Enter))
        waitFor(terminal) { "GitHub" in it && "1 of 1" in it }
        terminal.addInput(KeyStroke(KeyType.F8))
        waitFor(terminal) { "moved to the trash" in it }
        terminal.addInput(KeyStroke('w', false, true))
        waitFor(terminal) { "Show trash" in it }
        repeat(5) { terminal.addInput(KeyStroke(KeyType.ArrowDown)) }
        terminal.addInput(KeyStroke(KeyType.Enter))
        waitFor(terminal) { it.lines().any { l -> "Trash" in l && "F6" in l } && "GitHub" in it }
        terminal.addInput(KeyStroke(KeyType.F8))
        val asked = waitFor(terminal) { "Delete “GitHub” for good" in it }
        assertEquals(TextColor.ANSI.RED_BRIGHT, cellAt(terminal, asked, "Delete “GitHub”").foregroundColor, asked)
        terminal.addInput(KeyStroke(KeyType.Enter)) // not enough to delete
        Thread.sleep(300)
        assertTrue("Delete “GitHub” for good" in waitFor(terminal) { true })
        terminal.addInput(KeyStroke(KeyType.F8))
        waitFor(terminal) { "for good" in it && "Deleted" in it && "0 of 0" in it }
        terminal.addInput(KeyStroke(KeyType.F10))
        ui.join(5000)
    }

    private fun type(terminal: DefaultVirtualTerminal, text: String) = text.forEach { terminal.addInput(KeyStroke(it, false, false)) }

    private fun tab(terminal: DefaultVirtualTerminal, times: Int = 1) = repeat(times) { terminal.addInput(KeyStroke(KeyType.Tab)) }

    @Test
    fun aCardIsCheckedAddedShownAndFiltered() {
        val (terminal, ui) = start(rows = 40)
        waitFor(terminal) { "GitHub" in it && "Black belt" in it }
        terminal.addInput(KeyStroke(KeyType.F7))
        waitFor(terminal) { "Seed…" in it && "File…" in it } // the New menu
        terminal.addInput(KeyStroke(KeyType.ArrowDown))
        terminal.addInput(KeyStroke(KeyType.Enter))
        val form = waitFor(terminal) { "New card" in it }
        assertTrue(form.lines().any { "Protect" in it && "[x]" in it }, "Protect on its own row\n$form")
        tab(terminal, 2) // title, Protect, number
        terminal.addInput(KeyStroke(KeyType.F4)) // shown, to see the grouping
        type(terminal, "4111111111111112")
        val warned = waitFor(terminal) { "check digit" in it }
        assertTrue(warned.lines().any { "4111 1111 1111 1112" in it && "check digit" in it }, "grouped, and warned only\n$warned")
        terminal.addInput(KeyStroke(KeyType.Backspace))
        type(terminal, "1")
        assertTrue("✓ Visa" in waitFor(terminal) { "✓ Visa" in it })
        tab(terminal)
        type(terminal, "829")
        assertTrue("08/29" in waitFor(terminal) { "08/29" in it }, "MM/YY as it's typed")
        terminal.addInput(KeyStroke(KeyType.F2))
        val saved = waitFor(terminal) { "New card" !in it && "Visa •••• 1111 · 08/29" in it }
        val row = saved.lines().first { "Visa •••• 1111" in it && "Card" in it }
        assertTrue(Regex("""Card +Visa •••• 1111""").containsMatchIn(row), "the title defaults to the brand and last digits: $row")
        assertTrue("F3 Copy number" in saved, saved)

        // Revealed: the number masked until F2.
        terminal.addInput(KeyStroke(KeyType.Enter))
        val shown = waitFor(terminal) { "Number" in it && revealed(it) }
        assertTrue(shown.lines().any { "Number" in it && "•••• •••• •••• 1111" in it }, shown)
        terminal.addInput(KeyStroke(KeyType.F2))
        assertTrue("4111 1111 1111 1111" in waitFor(terminal) { "4111 1111 1111 1111" in it })
        terminal.addInput(KeyStroke(KeyType.Escape))
        waitFor(terminal) { !revealed(it) }

        // F4: the public fields at once, the secrets hidden until Reveal.
        terminal.addInput(KeyStroke(KeyType.F4))
        val editing = waitFor(terminal) { "Edit card" in it }
        assertTrue(editing.lines().any { "Number" in it && "Visa •••• 1111" in it && "Reveal" in it } && "F4 Reveal" in editing, editing)
        terminal.addInput(KeyStroke(KeyType.F4))
        val opened = waitFor(terminal) { "Edit card" in it && "F4 Reveal" !in it }
        assertTrue(opened.lines().any { "CVC" in it }, opened)
        terminal.addInput(KeyStroke(KeyType.Escape))
        waitFor(terminal) { "Edit card" !in it }

        // F6: one type at a time, on the line under the search (not in the key bar); the one shown highlighted.
        val types = waitFor(terminal) { it.lines().any { l -> "F6 type: all | passwords | cards | seeds | files" in l } }
        assertTrue("F6 Type" !in types.lines().last(), types)
        val typesRow = types.lines().indexOfFirst { "F6 type:" in it }
        assertTrue(types.lines()[typesRow].startsWith("├ F6 type:"), "where Items was\n$types")
        fun highlighted(screen: String, name: String): Boolean {
            val line = screen.lines()[typesRow]
            return terminal.getBufferCharacter(TerminalPosition(line.indexOf(" $name ") + 1, typesRow)).backgroundColor == Colors.focusedBackground
        }
        assertTrue(highlighted(types, "all"), types)
        terminal.addInput(KeyStroke(KeyType.F6))
        val passwords = waitFor(terminal) { highlighted(it, "passwords") }
        assertTrue("GitHub" in passwords && "Visa •••• 1111" !in passwords, passwords)
        // A click on a type shows it.
        val at = TerminalPosition(passwords.lines()[typesRow].indexOf(" cards ") + 2, typesRow)
        terminal.addInput(MouseAction(MouseActionType.CLICK_DOWN, 1, at))
        terminal.addInput(MouseAction(MouseActionType.CLICK_RELEASE, 0, at))
        val cards = waitFor(terminal) { highlighted(it, "cards") }
        assertTrue(highlighted(cards, "cards") && !highlighted(cards, "passwords"), cards)
        assertTrue("GitHub" !in cards.lines().filter { "│" in it }.joinToString() && "Visa •••• 1111" in cards, cards)
        terminal.addInput(KeyStroke(KeyType.F10))
        ui.join(5000)
    }

    @Test
    fun aSeedIsCheckedAsTypedAndNeverCopied() {
        val (terminal, ui) = start(rows = 44)
        waitFor(terminal) { "GitHub" in it && "Black belt" in it }
        terminal.addInput(KeyStroke(KeyType.F7))
        waitFor(terminal) { "Seed…" in it && "File…" in it } // the New menu
        repeat(2) { terminal.addInput(KeyStroke(KeyType.ArrowDown)) }
        terminal.addInput(KeyStroke(KeyType.Enter))
        val form = waitFor(terminal) { "New seed" in it }
        assertTrue("two or more Trezors" in form && "PLACEHOLDER" in form, "the backup advice\n$form")
        tab(terminal, 2) // Protect, wallet
        type(terminal, "Black belt")
        tab(terminal) // words
        // The words it may be show as it's typed; Space expands a prefix only one word fits.
        type(terminal, "zo")
        val both = waitFor(terminal) { "Tab: zone · zoo" in it }
        assertTrue("Tab: zone · zoo" in both, both)
        // Tab stays in the field while a word is typed: it cycles through what fits.
        terminal.addInput(KeyStroke(KeyType.Tab))
        val first = waitFor(terminal) { "Tab: [zone] · zoo" in it }
        assertTrue(first.lines().any { "Words" in it && "zone" in it } && "Tab: [zone] · zoo" in first, first)
        terminal.addInput(KeyStroke(KeyType.Tab))
        val second = waitFor(terminal) { "Tab: zone · [zoo]" in it }
        assertTrue(second.lines().any { "Words" in it && "zoo" in it }, second)
        repeat(3) { terminal.addInput(KeyStroke(KeyType.Backspace)) } // still in the field
        type(terminal, "lega winn than year wave saus wort usef lega winn than yell")
        val expanded = waitFor(terminal) { "Tab: yellow" in it }
        val field = expanded.lines().dropWhile { "Words" !in it }.take(4).joinToString(" ").replace(Regex("[│ ]+"), " ")
        assertTrue("legal winner thank year wave sausage worth useful" in field, "expanded, and wrapped in sight\n$expanded")
        assertTrue("Tab: yellow" in expanded, expanded)
        terminal.addInput(KeyStroke(KeyType.Tab)) // completes the last word
        val checked = waitFor(terminal) { "✓ BIP39 · 12 words" in it }
        assertTrue("✓ BIP39 · 12 words" in checked && "yellow" in checked, checked)
        terminal.addInput(KeyStroke(KeyType.F2))
        val saved = waitFor(terminal) { "New seed" !in it && "BIP39 · 12 words" in it }
        assertTrue(saved.lines().any { "Seed" in it && "Black belt" in it && "BIP39 · 12 words" in it }, saved)
        assertTrue("F3 Copy" !in saved.lines().last(), "nothing to copy: ${saved.lines().last()}")

        terminal.addInput(KeyStroke(KeyType.Enter))
        val hidden = waitFor(terminal) { "Words" in it && revealed(it) }
        assertTrue("F2 shows the words" in hidden && "sausage" !in hidden, hidden)
        terminal.addInput(KeyStroke(KeyType.F2))
        val words = waitFor(terminal) { "sausage" in it }
        assertTrue(Regex(""" 1 legal +2 winner +3 thank +4 year""").containsMatchIn(words), words)
        terminal.addInput(KeyStroke(KeyType.Escape))
        waitFor(terminal) { !revealed(it) }

        terminal.addInput(KeyStroke(KeyType.F10))
        ui.join(5000)
    }

    @Test
    fun f8MovesToTheTrashFromTheRevealWindow() {
        val (terminal, ui) = start()
        waitFor(terminal) { "GitHub" in it && "Black belt" in it }
        terminal.addInput(KeyStroke(KeyType.Enter))
        val shown = waitFor(terminal) { "F8 Trash" in it && revealed(it) }
        assertEquals(TextColor.ANSI.RED, cellAt(terminal, shown, "F8 Trash", offset = 3).backgroundColor, shown)
        assertTrue("Older" !in shown && "Newer" !in shown, shown)
        terminal.addInput(KeyStroke(KeyType.F8)) // to the trash: no question
        val gone = waitFor(terminal) { !revealed(it) && "0 of 0" in it }
        assertTrue("GitHub" !in gone.lines().filter { "│" in it }.joinToString(), gone)
        terminal.addInput(KeyStroke(KeyType.F10))
        ui.join(5000)
    }

    @Test
    fun f7InTheEditFormAttachesAFileAndItsNameOpensIt() {
        val source = dir.resolve("prod-api-gateway-client-certificate.pem").also { it.writeText("KEY") }
        val (terminal, ui) = start(rows = 40)
        waitFor(terminal) { "GitHub" in it && "Black belt" in it }
        terminal.addInput(KeyStroke(KeyType.F4))
        val edit = waitFor(terminal) { "Edit entry" in it && "F7 Attach" in it }
        assertTrue(edit.lines().any { "Attached files" in it && "none" in it }, edit)
        // Buttons look like the keys in the bar.
        assertEquals(Colors.menuBackground, cellAt(terminal, edit, " Attach ", offset = 1).backgroundColor, edit)
        assertTrue("<Attach>" !in edit, edit)
        terminal.addInput(KeyStroke(KeyType.F7))
        waitFor(terminal) { "Attach a file to “GitHub”" in it }
        terminal.addInput(KeyStroke(KeyType.ReverseTab)) // the path field, replacing what's there
        terminal.addInput(KeyStroke('a', true, false))
        type(terminal, source.toAbsolutePath().toString())
        terminal.addInput(KeyStroke(KeyType.Enter))
        // A long name is cut in the middle, keeping its end.
        val attached = waitFor(terminal) { it.lines().any { l -> "Attached files" in l && "prod-api-gateway-…te.pem" in l } }
        assertTrue("Edit entry" in attached, attached)
        assertEquals(Colors.focusedBackground, cellAt(terminal, attached, "prod-api-gateway").backgroundColor, "it has the focus\n$attached")
        terminal.addInput(KeyStroke(KeyType.Enter)) // its button has the focus
        val opened = waitFor(terminal) { "F3 Export" in it && "F4 Edit" in it }
        assertTrue(opened.lines().any { it.startsWith("│ KEY ") } && "1 line · 3 B" in opened, "its text\n$opened")
        terminal.addInput(KeyStroke(KeyType.F4))
        waitFor(terminal) { "F2 Save" in it && "(editing)" in it }
        terminal.addInput(KeyStroke(KeyType.ReverseTab)) // from the text, the note
        type(terminal, "prod")
        terminal.addInput(KeyStroke(KeyType.F2))
        val saved = waitFor(terminal) { "F3 Export" in it && "(editing)" !in it }
        assertTrue(saved.lines().any { "Note" in it && "prod" in it }, saved)
        terminal.addInput(KeyStroke(KeyType.Escape))
        waitFor(terminal) { "F3 Export" !in it && "Edit entry" in it }
        terminal.addInput(KeyStroke(KeyType.Escape)) // attaching saved already: nothing to discard
        val main = waitFor(terminal) { "Edit entry" !in it && "prod-api" in it }
        assertTrue("prod-api" in main, "an attached file is in the list too\n$main")
        // The view shows it too, and a click there opens it as well.
        terminal.addInput(KeyStroke(KeyType.Home))
        terminal.addInput(KeyStroke(KeyType.Enter))
        val shown = waitFor(terminal) { revealed(it) && "prod-api-gateway-…te.pem" in it }
        assertTrue(shown.lines().any { "Attached files" in it && "prod-api-gateway-…te.pem" in it }, shown)
        terminal.addInput(KeyStroke(KeyType.Tab)) // the only button: it takes the focus
        waitFor(terminal) { s -> cellAt(terminal, s, "prod-api-gateway-…", last = true).backgroundColor == Colors.focusedBackground }
        terminal.addInput(KeyStroke(KeyType.Enter))
        val text = waitFor(terminal) { "F3 Export" in it }
        assertTrue(text.lines().any { "Note" in it && "prod" in it }, text)
        terminal.addInput(KeyStroke(KeyType.Escape))
        waitFor(terminal) { "F3 Export" !in it && revealed(it) }
        terminal.addInput(KeyStroke(KeyType.Escape))
        terminal.addInput(KeyStroke(KeyType.F10))
        ui.join(5000)
    }

    @Test
    fun aNewPasswordsFilesWaitForSave() {
        val source = dir.resolve("cert.pem").also { it.writeText("CERT") }
        val (terminal, ui) = start(rows = 40)
        waitFor(terminal) { "GitHub" in it && "Black belt" in it }
        fun newPassword() {
            terminal.addInput(KeyStroke(KeyType.F7))
            waitFor(terminal) { "Seed…" in it && "File…" in it } // the New menu
            terminal.addInput(KeyStroke(KeyType.Enter))
            waitFor(terminal) { "New entry" in it && "F7 Attach" in it }
        }
        fun attach() {
            terminal.addInput(KeyStroke(KeyType.F7))
            waitFor(terminal) { "Attach a file to the new entry" in it }
            terminal.addInput(KeyStroke(KeyType.ReverseTab)) // the path field, replacing what's there
            terminal.addInput(KeyStroke('a', true, false))
            type(terminal, source.toAbsolutePath().toString())
            terminal.addInput(KeyStroke(KeyType.Enter))
            waitFor(terminal) { it.lines().any { l -> "Attached files" in l && "cert.pem · on Save" in l } }
        }
        // Attached, then cancelled: it was a change; discarded, nothing is encrypted.
        newPassword()
        attach()
        terminal.addInput(KeyStroke(KeyType.Escape))
        waitFor(terminal) { "Discard changes?" in it }
        terminal.addInput(KeyStroke(KeyType.F2)) // yes, discard
        waitFor(terminal) { "New entry" !in it && "Discard" !in it }
        // Saved: the file is encrypted then, and in the list.
        newPassword()
        type(terminal, "Prod API")
        terminal.addInput(KeyStroke(KeyType.F3)) // a password: saved right away
        waitFor(terminal) { "Pass Prod API" in it && "Saving" !in it }
        attach()
        terminal.addInput(KeyStroke(KeyType.F2))
        val saved = waitFor(terminal) { "New entry" !in it && "cert.pem" in it && "Prod API" in it }
        assertTrue(saved.lines().count { "cert.pem" in it && "│" in it } == 1, "one file\n$saved")
        terminal.addInput(KeyStroke(KeyType.F10))
        ui.join(5000)
    }

    @Test
    fun theViewsFileButtonsWorkByKeyboard() {
        val trezor = FakeTrezor(1, DeviceHint("dev1", "Black belt"))
        val folder = AppFolder(dir.resolve("data"))
        val id = folder.createVault(trezor, "One").use { vault ->
            val entry = vault.add("Prod API", "svc", "", Secret("pw", "line one\nline two"))
            for (name in listOf("cert.pem", "server.key")) {
                vault.importFile(folder.vault(vault.id), dir.resolve(name).also { it.writeText(name) }, entryId = entry.id)
            }
            vault.id
        }
        val configFile = AppConfigFile(dir.resolve("config.json"))
        configFile.save(AppConfig().opened(folder.path.toAbsolutePath().normalize().toString(), id))
        val terminal = DefaultVirtualTerminal(TerminalSize(100, 40))
        val ui = thread { runTui(TerminalScreen(terminal), Target(folder, null, Workspace(configFile))) { trezor } }
        openFromDialog(terminal)
        waitFor(terminal) { "Prod API" in it && "Black belt" in it }
        terminal.addInput(KeyStroke(KeyType.Enter))
        waitFor(terminal) { revealed(it) && it.lines().any { l -> "Attached files" in l && "server.key" in l } }
        // Down (past the secret note, hidden: one line in its rows) to the first file, right to the second.
        val focused = { s: String, name: String -> cellAt(terminal, s, " $name ", last = true, offset = 1).backgroundColor == Colors.focusedBackground }
        repeat(5) {
            if (!focused(screenText(terminal), "cert.pem")) terminal.addInput(KeyStroke(KeyType.ArrowDown))
            Thread.sleep(300)
        }
        val first = waitFor(terminal) { focused(it, "cert.pem") }
        assertTrue(focused(first, "cert.pem"), "down reaches the files\n$first")
        terminal.addInput(KeyStroke(KeyType.ArrowRight))
        val second = waitFor(terminal) { focused(it, "server.key") }
        assertTrue(focused(second, "server.key") && "1 of 1" in second, "right moves to the next file, not a version\n$second")
        terminal.addInput(KeyStroke(KeyType.Enter))
        val edit = waitFor(terminal) { "F3 Export" in it && "server.key" in it }
        assertTrue(edit.lines().any { "server.key" in it && "Title" in it }, "Enter opens the focused file\n$edit")
        terminal.addInput(KeyStroke(KeyType.Escape))
        waitFor(terminal) { "F3 Export" !in it && revealed(it) }
        terminal.addInput(KeyStroke(KeyType.Escape))
        terminal.addInput(KeyStroke(KeyType.F10))
        ui.join(5000)
    }

    @Test
    fun theFileWindowShowsWhereItCameFromAndUpdatesAndRestoresIt() {
        val trezor = FakeTrezor(1, DeviceHint("dev1", "Black belt"))
        val folder = AppFolder(dir.resolve("data"))
        val cert = dir.resolve("cert.pem").also { it.writeText("CERT 1") }
        val key = dir.resolve("server.key").also { it.writeText("KEY") }
        val id = folder.createVault(trezor, "One").use { vault ->
            val entry = vault.add("Prod API", "svc", "", Secret("pw"))
            for (f in listOf(cert, key)) vault.importFile(folder.vault(vault.id), f, entryId = entry.id)
            vault.id
        }
        cert.writeText("CERT 2")
        key.deleteExisting()
        val configFile = AppConfigFile(dir.resolve("config.json"))
        configFile.save(AppConfig().opened(folder.path.toAbsolutePath().normalize().toString(), id))
        val terminal = DefaultVirtualTerminal(TerminalSize(110, 40))
        val ui = thread { runTui(TerminalScreen(terminal), Target(folder, null, Workspace(configFile))) { trezor } }
        openFromDialog(terminal)
        waitFor(terminal) { "Prod API" in it && "Black belt" in it }
        terminal.addInput(KeyStroke(KeyType.F4))
        waitFor(terminal) { "Edit entry" in it && it.lines().any { l -> "Attached files" in l && "server.key" in l } }
        val focused = { s: String, name: String -> cellAt(terminal, s, " $name ", last = true, offset = 1).backgroundColor == Colors.focusedBackground }
        repeat(12) {
            if (!focused(screenText(terminal), "cert.pem")) terminal.addInput(KeyStroke(KeyType.ArrowDown))
            Thread.sleep(200)
        }
        terminal.addInput(KeyStroke(KeyType.Enter))
        val changed = waitFor(terminal) { "F3 Export" in it && "differs from the vault" in it }
        assertTrue(changed.lines().any { "Belongs to" in it && "Prod API" in it } && "<Prod API>" !in changed, "opened from the item: just its title\n$changed")
        assertTrue(changed.lines().any { "Imported from" in it && "cert.pem" in it }, changed)
        assertTrue(changed.lines().any { it.startsWith("│ CERT 1 ") }, "the vault's text\n$changed")
        assertTrue(changed.lines().any { "SHA-256" in it && Regex("[0-9a-f]{32}").containsMatchIn(it) }, "the checksum\n$changed")
        for (k in listOf("F1 Help", "F3 Export", "F4 Edit", "F5 Restore", "F6 Re-import", "F8 Trash", "F10 Close")) assertTrue(k in changed, "$k\n$changed")
        terminal.addInput(KeyStroke(KeyType.F1))
        val help = waitFor(terminal) { "Help: File" in it }
        assertTrue("re-import" in help && "restore" in help, help)
        terminal.addInput(KeyStroke(KeyType.Escape))
        waitFor(terminal) { "Help: File" !in it && "F3 Export" in it }
        // F6, changed there: that one again, asked first.
        terminal.addInput(KeyStroke(KeyType.F6))
        waitFor(terminal) { "Import it again?" in it }
        terminal.addInput(KeyStroke(KeyType.F2)) // yes
        val updated = waitFor(terminal) { "same as in the vault" in it && "Import it again?" !in it }
        assertTrue(updated.lines().any { it.startsWith("│ CERT 2 ") }, "the new text\n$updated")
        terminal.addInput(KeyStroke(KeyType.Escape))
        waitFor(terminal) { "F3 Export" !in it && "Edit entry" in it }

        terminal.addInput(KeyStroke(KeyType.ArrowRight))
        waitFor(terminal) { focused(it, "server.key") }
        terminal.addInput(KeyStroke(KeyType.Enter))
        waitFor(terminal) { "F3 Export" in it && "missing" in it }
        terminal.addInput(KeyStroke(KeyType.F5))
        waitFor(terminal) { "same as in the vault" in it }
        assertEquals("KEY", key.readText())
        val window = waitFor(terminal) { "F8 Trash" in it }
        assertEquals(TextColor.ANSI.RED, cellAt(terminal, window, "F8 Trash", offset = 3).backgroundColor, window)
        terminal.addInput(KeyStroke(KeyType.F8)) // to the trash: no question
        val gone = waitFor(terminal) { "F3 Export" !in it && "Edit entry" in it && it.lines().none { l -> "Attached files" in l && "server.key" in l } }
        assertTrue(gone.lines().any { "Attached files" in it && "cert.pem" in it }, "its button goes, the other stays\n$gone")
        terminal.addInput(KeyStroke(KeyType.Escape))
        waitFor(terminal) { "Edit entry" !in it }
        terminal.addInput(KeyStroke(KeyType.F10))
        ui.join(5000)
    }

    @Test
    fun enterShowsAFileAsTextToEditAndSave() {
        val trezor = FakeTrezor(1, DeviceHint("dev1", "Black belt"))
        val folder = AppFolder(dir.resolve("data"))
        val notes = dir.resolve("notes.txt").also { it.writeText("alpha\nbeta\n") }
        val id = folder.createVault(trezor, "One").use { vault ->
            vault.importFile(folder.vault(vault.id), notes)
            vault.id
        }
        val configFile = AppConfigFile(dir.resolve("config.json"))
        configFile.save(AppConfig().opened(folder.path.toAbsolutePath().normalize().toString(), id))
        val terminal = DefaultVirtualTerminal(TerminalSize(110, 40))
        val ui = thread { runTui(TerminalScreen(terminal), Target(folder, null, Workspace(configFile))) { trezor } }
        openFromDialog(terminal)
        val list = waitFor(terminal) { "notes.txt" in it && "F2 Open" in it }
        assertTrue("F2 Open" in list, list)
        assertTrue(list.lines().any { "SHA-256" in it && Regex("[0-9a-f]{20}").containsMatchIn(it) }, "the details: its checksum\n$list")
        terminal.addInput(KeyStroke(KeyType.Enter))
        val shown = waitFor(terminal) { "F4 Edit" in it && "alpha" in it }
        assertTrue(shown.lines().any { it.startsWith("│ beta ") } && "2 lines · 11 B" in shown, shown)
        // Reading: typing changes nothing.
        terminal.addInput(KeyStroke('x', false, false))
        terminal.addInput(KeyStroke(KeyType.F4))
        waitFor(terminal) { "F2 Save" in it && "(editing)" in it }
        "gamma ".forEach { terminal.addInput(KeyStroke(it, false, false)) }
        waitFor(terminal) { "gamma alpha" in it && "changed" in it }
        terminal.addInput(KeyStroke(KeyType.F2))
        val saved = waitFor(terminal) { "F4 Edit" in it && "gamma alpha" in it && "(editing)" !in it }
        assertTrue("xgamma" !in saved, saved)
        // F7 Find: the count, the match selected; Esc closes the bar, not the screen.
        terminal.addInput(KeyStroke(KeyType.F7))
        waitFor(terminal) { it.lines().any { l -> "Find" in l && "Enter: next" in l } }
        "BETA".forEach { terminal.addInput(KeyStroke(it, false, false)) }
        val found = waitFor(terminal) { "1 of 1" in it }
        assertEquals(Colors.textSelectionBackground, cellAt(terminal, found, "beta").backgroundColor, "the match selected\n$found")
        terminal.addInput(KeyStroke(KeyType.Escape))
        waitFor(terminal) { "1 of 1" !in it && "F3 Export" in it }
        terminal.addInput(KeyStroke(KeyType.F10))
        waitFor(terminal) { "F10 Quit" in it && "notes.txt" in it }
        // F4 in the list: the same screen, editable at once.
        terminal.addInput(KeyStroke(KeyType.F4))
        waitFor(terminal) { "(editing)" in it && "gamma alpha" in it && "F2 Save" in it }
        terminal.addInput(KeyStroke(KeyType.F10)) // opened editable: one F10 closes it
        waitFor(terminal) { "F10 Quit" in it && "notes.txt" in it }
        terminal.addInput(KeyStroke(KeyType.F10))
        ui.join(5000)
        // In the vault: the new text; the original file untouched.
        folder.open(tpm2.vault.VaultLocation.Found(folder.vault(id)), trezor).use { vault ->
            val file = vault.files.single()
            assertEquals("gamma alpha\nbeta\n", String(vault.readFile(folder.vault(id), file.id, 1000)))
        }
        assertEquals("alpha\nbeta\n", notes.readText())
    }

    @Test
    fun aFileShowsTheItemItBelongsTo() {
        val trezor = FakeTrezor(1, DeviceHint("dev1", "Black belt"))
        val folder = AppFolder(dir.resolve("data"))
        val id = folder.createVault(trezor, "One").use { vault ->
            val entry = vault.add("Prod API", "svc", "", Secret("pw"))
            vault.importFile(folder.vault(vault.id), dir.resolve("cert.pem").also { it.writeText("CERT") }, entryId = entry.id)
            vault.importFile(folder.vault(vault.id), dir.resolve("loose.txt").also { it.writeText("x") })
            vault.id
        }
        val configFile = AppConfigFile(dir.resolve("config.json"))
        configFile.save(AppConfig().opened(folder.path.toAbsolutePath().normalize().toString(), id))
        val terminal = DefaultVirtualTerminal(TerminalSize(80, 24))
        val ui = thread { runTui(TerminalScreen(terminal), Target(folder, null, Workspace(configFile))) { trezor } }
        openFromDialog(terminal)
        waitFor(terminal) { "Prod API" in it && "Black belt" in it }
        type(terminal, "loose")
        waitFor(terminal) { "1 of 3" in it }
        terminal.addInput(KeyStroke(KeyType.F4)) // its screen, editable at once
        val loose = waitFor(terminal) { "loose.txt (editing)" in it }
        assertTrue("Belongs to" !in loose, "a file of its own\n$loose")
        terminal.addInput(KeyStroke(KeyType.Escape)) // opened editable: closed at once
        waitFor(terminal) { "F3 Export" !in it && "F10 Cancel" !in it }
        repeat(5) { terminal.addInput(KeyStroke(KeyType.Backspace)) }
        type(terminal, "cert")
        waitFor(terminal) { "1 of 3" in it && "cert.pem" in it }
        terminal.addInput(KeyStroke(KeyType.F2)) // Open
        val edit = waitFor(terminal) { "F3 Export" in it && "Belongs to" in it }
        assertTrue(edit.lines().any { "Belongs to" in it && "Prod API" in it }, edit)
        assertTrue(edit.lines().any { "Imported from" in it && "same as in the vault" in it }, edit)
        // The help fits 80×24 whole.
        terminal.addInput(KeyStroke(KeyType.F1))
        val help = waitFor(terminal) { "Help: File" in it }
        for (key in listOf("F3", "F4", "F5", "F6", "F8", "F10, Esc")) assertTrue(help.lines().any { l -> l.contains(" $key ") }, "$key\n$help")
        for (field in listOf("Title", "Note", "Imported from", "Belongs to")) assertTrue(field in help, "$field\n$help")
        terminal.addInput(KeyStroke(KeyType.Escape))
        waitFor(terminal) { "Help: File" !in it }
        val focused = { s: String -> cellAt(terminal, s, " Prod API ", last = true, offset = 1).backgroundColor == Colors.focusedBackground }
        repeat(8) {
            if (!focused(screenText(terminal))) terminal.addInput(KeyStroke(KeyType.Tab))
            Thread.sleep(200)
        }
        terminal.addInput(KeyStroke(KeyType.Enter))
        val shown = waitFor(terminal) { revealed(it) && "svc" in it }
        assertTrue(revealed(shown), "the item's window\n$shown")
        terminal.addInput(KeyStroke(KeyType.Escape))
        val back = waitFor(terminal) { !revealed(it) && "F3 Export" in it }
        assertTrue("Belongs to" in back, back)
        terminal.addInput(KeyStroke(KeyType.Escape))
        waitFor(terminal) { "F3 Export" !in it }
        terminal.addInput(KeyStroke(KeyType.F10))
        ui.join(5000)
    }

    @Test
    fun theListTicksProtectedItems() {
        val trezor = FakeTrezor(1, DeviceHint("dev1", "Black belt"))
        val folder = AppFolder(dir.resolve("data"))
        val id = folder.createVault(trezor, "One").use { vault ->
            vault.add("Bank", "me", "", Secret("pw"), protected = true)
            vault.add("Forum", "me", "", Secret("pw"), protected = false)
            vault.importFile(folder.vault(vault.id), dir.resolve("scan.pdf").also { it.writeText("x") })
            vault.id
        }
        val configFile = AppConfigFile(dir.resolve("config.json"))
        configFile.save(AppConfig().opened(folder.path.toAbsolutePath().normalize().toString(), id))
        val terminal = DefaultVirtualTerminal(TerminalSize(100, 24))
        val ui = thread { runTui(TerminalScreen(terminal), Target(folder, null, Workspace(configFile))) { trezor } }
        openFromDialog(terminal)
        val main = waitFor(terminal) { "Bank" in it && "Forum" in it && "scan.pdf" in it }
        val lines = main.lines()
        val header = lines.first { "Modified" in it }
        val p = header.indexOf(" P ") + 1
        assertTrue(p > header.indexOf("Ver") && p < header.indexOf("Username"), "P after Ver\n$header")
        fun at(title: String) = lines.first { title in it }[p]
        assertEquals('✓', at("Bank"), main)
        assertEquals(' ', at("Forum"), main)
        assertEquals(' ', at("scan.pdf"), "files: nothing\n$main")
        // In green; on the selected row the color is the background.
        val tick = terminal.getBufferCharacter(TerminalPosition(p, lines.indexOfFirst { "Bank" in it }))
        assertTrue(Colors.available == tick.foregroundColor || Colors.available == tick.backgroundColor, "$tick")
        terminal.addInput(KeyStroke(KeyType.F10))
        ui.join(5000)
    }

    @Test
    fun theDetailsAreNamedByTypeAndCanBeHidden() {
        val trezor = FakeTrezor(1, DeviceHint("dev1", "Black belt"))
        val folder = AppFolder(dir.resolve("data"))
        val id = folder.createVault(trezor, "One").use { vault ->
            vault.add("Bank", "me", "", Secret("pw"))
            vault.importFile(folder.vault(vault.id), dir.resolve("scan.pdf").also { it.writeText("x") })
            vault.id
        }
        val configFile = AppConfigFile(dir.resolve("config.json"))
        configFile.save(AppConfig().opened(folder.path.toAbsolutePath().normalize().toString(), id))
        val terminal = DefaultVirtualTerminal(TerminalSize(100, 24))
        val ui = thread { runTui(TerminalScreen(terminal), Target(folder, null, Workspace(configFile))) { trezor } }
        openFromDialog(terminal)
        waitFor(terminal) { "Bank" in it && "scan.pdf" in it }
        // The first row is the newest: the file.
        val file = waitFor(terminal) { it.lines().any { l -> l.startsWith("├File─") } }
        assertTrue(file.lines().any { it.startsWith("├File─") }, file)
        terminal.addInput(KeyStroke(KeyType.ArrowDown))
        val password = waitFor(terminal) { it.lines().any { l -> l.startsWith("├Password─") } }
        assertTrue(password.lines().any { it.startsWith("├Password─") }, password)
        val listRows = password.lines().count { it.startsWith("│") }

        // Settings › This computer: details off; the list takes their room.
        terminal.addInput(KeyStroke(KeyType.F9)) // Tools › This computer
        val page = waitFor(terminal) { "Show details under the list" in it }
        fun boxFocused(screen: String): Boolean {
            val row = screen.lines().indexOfFirst { "Show details under the list" in it }
            val col = screen.lines()[row].indexOf("[x]")
            return col >= 0 && terminal.getBufferCharacter(TerminalPosition(col, row)).backgroundColor == Colors.focusedBackground
        }
        assertTrue(page.lines().any { "Show details under the list" in it && "[x]" in it }, page)
        repeat(8) {
            if (!boxFocused(screenText(terminal))) terminal.addInput(KeyStroke(KeyType.Tab))
            Thread.sleep(150)
        }
        assertTrue(boxFocused(screenText(terminal)), screenText(terminal))
        terminal.addInput(KeyStroke(' ', false, false))
        waitFor(terminal) { it.lines().any { l -> "Show details under the list" in l && "[ ]" in l } }
        terminal.addInput(KeyStroke(KeyType.F2))
        val hidden = waitFor(terminal) { "Show details" !in it && it.lines().none { l -> l.startsWith("├Password") } }
        assertTrue(hidden.lines().none { it.startsWith("├Password") || it.startsWith("├Item") }, hidden)
        assertTrue("Username  me" !in hidden && hidden.lines().dropLast(1).last().startsWith("└"), hidden)
        assertTrue(hidden.lines().count { it.startsWith("│") } > listRows, "the list is taller\n$hidden")
        terminal.addInput(KeyStroke(KeyType.F10))
        ui.join(5000)
        assertEquals(false, AppConfigFile(dir.resolve("config.json")).load().settings.showDetails, "kept on this computer")
    }

    @Test
    fun theMenusRunCommandsAndTheKeyBarCanBeHidden() {
        val (terminal, ui) = start(rows = 30)
        val main = waitFor(terminal) { "GitHub" in it && "Black belt" in it }
        val top = main.lines().first()
        assertTrue("Tools  Help" in top, "Help next to the others: $top")

        // Alt+I: the selected item's menu, its shortcuts on the right; disabled ones aren't run.
        terminal.addInput(KeyStroke('i', false, true))
        val item = waitFor(terminal) { "Copy password" in it && "Ctrl+C" in it }
        assertTrue(item.lines().any { "Reveal" in it && "F2  Enter" in it }, item)
        assertTrue(item.lines().any { "Trash" in it && "F8  Del" in it }, item)
        assertTrue("Settings" !in item.lines().drop(1).take(10).joinToString(), "only item commands: $item")
        // Right: the next menu (View), its ticks; Left back.
        terminal.addInput(KeyStroke(KeyType.ArrowRight))
        val view = waitFor(terminal) { "Show the F-key bar" in it }
        assertTrue(view.lines().any { "✓" in it && "All items" in it } && view.lines().any { "✓" in it && "Show the F-key bar" in it }, view)
        // End, Up: the line between groups is skipped; Enter runs the one chosen.
        terminal.addInput(KeyStroke(KeyType.End))
        // Privacy is last; up (past the lines) over the three dates to Show the F-key bar
        repeat(4) { terminal.addInput(KeyStroke(KeyType.ArrowUp)) }
        terminal.addInput(KeyStroke(KeyType.Enter))
        val hidden = waitFor(terminal) { "Show the F-key bar" !in it && it.lines().last().startsWith("└") }
        assertTrue(hidden.lines().last().startsWith("└"), "no key bar: the frame reaches the bottom\n$hidden")
        // The keys still work: F1 is help.
        terminal.addInput(KeyStroke(KeyType.F1))
        waitFor(terminal) { "Alt+V N I W T H" in it }
        terminal.addInput(KeyStroke(KeyType.Escape))
        waitFor(terminal) { "Alt+V N I W T H" !in it }

        // A click on View, then on Show the F-key bar: back.
        fun click(screen: String, text: String) {
            val lines = screen.lines()
            val row = lines.indexOfFirst { text in it }
            assertTrue(row >= 0, "no “$text” on:\n$screen")
            val at = TerminalPosition(lines[row].indexOf(text) + 1, row)
            terminal.addInput(MouseAction(MouseActionType.CLICK_DOWN, 1, at))
            terminal.addInput(MouseAction(MouseActionType.CLICK_RELEASE, 0, at))
        }
        click(hidden, "View")
        click(waitFor(terminal) { "Show the F-key bar" in it }, "Show the F-key bar")
        val shown = waitFor(terminal) { "F10 Quit" in it }
        assertTrue("F10 Quit" in shown.lines().last(), shown)

        // The mouse closes a menu too: its title again, another title (that one opens), or anywhere else.
        click(shown, "Vault")
        val vaultMenu = waitFor(terminal) { "Open or change vault" in it }
        click(vaultMenu, "Vault")
        val afterTitle = waitFor(terminal) { "Open or change vault" !in it && "F10 Quit" in it }
        assertTrue("Open or change vault" !in afterTitle, "closed by its title\n$afterTitle")
        click(waitFor(terminal) { "F10 Quit" in it }, "Vault")
        click(waitFor(terminal) { "Open or change vault" in it }, "Item")
        val itemMenu = waitFor(terminal) { "Copy password" in it && "Open or change vault" !in it }
        assertTrue("Copy password" in itemMenu, "another title: its menu instead\n$itemMenu")
        click(itemMenu, "1 of 1")
        val elsewhere = waitFor(terminal) { "Ctrl+C" !in it && "F10 Quit" in it }
        assertTrue("Ctrl+C" !in elsewhere, "closed by a click elsewhere (Ctrl+C is the menu's)\n$elsewhere")

        // Alt+H, A: About.
        terminal.addInput(KeyStroke('h', false, true))
        waitFor(terminal) { "Keys and search" in it }
        terminal.addInput(KeyStroke('a', false, false))
        waitFor(terminal) { "Free software" in it }
        terminal.addInput(KeyStroke(KeyType.Escape))
        waitFor(terminal) { "Free software" !in it }
        terminal.addInput(KeyStroke(KeyType.F10))
        ui.join(5000)
        assertTrue(AppConfigFile(dir.resolve("config.json")).load().settings.showKeyBar, "saved on")
    }

    @Test
    fun aRowsContextMenuHasOnlyItsCommands() {
        val (terminal, ui) = start(rows = 30)
        val main = waitFor(terminal) { "GitHub" in it && "Black belt" in it }
        // A right-click on the row: the Item menu there, nothing global in it.
        val lines = main.lines()
        val row = lines.indexOfFirst { "GitHub" in it && "pavel" in it }
        val at = TerminalPosition(lines[row].indexOf("pavel"), row)
        terminal.addInput(MouseAction(MouseActionType.CLICK_DOWN, RIGHT_BUTTON, at))
        terminal.addInput(MouseAction(MouseActionType.CLICK_RELEASE, 0, at))
        val menu = waitFor(terminal) { "Ctrl+C" in it }
        val menuRows = menu.lines().filter { "│" in it && ("F2" in it || "F3" in it || "F4" in it || "F8" in it) }
        assertEquals(4, menuRows.size, menu)
        assertTrue(menu.lines().indexOfFirst { "Reveal" in it && "F2  Enter" in it } > row, "under the click\n$menu")
        assertTrue("Password…" !in menu && "This computer…" !in menu && "Quit" !in menu, "only the item's commands\n$menu")
        // E: Edit.
        terminal.addInput(KeyStroke('e', false, false))
        waitFor(terminal) { "Edit entry" in it }
        terminal.addInput(KeyStroke(KeyType.Escape))
        waitFor(terminal) { "Edit entry" !in it }
        // Shift+F10 in the list: the same menu; Esc closes it (not F10's quit).
        terminal.addInput(KeyStroke(KeyType.F10, false, false, true))
        waitFor(terminal) { "Ctrl+C" in it }
        terminal.addInput(KeyStroke(KeyType.Escape))
        waitFor(terminal) { "Ctrl+C" !in it }
        assertTrue(ui.isAlive, "still running")
        terminal.addInput(KeyStroke(KeyType.F10))
        ui.join(5000)
    }

    @Test
    fun f8DeletesFromTheEditForm() {
        val (terminal, ui) = start()
        waitFor(terminal) { "GitHub" in it && "Black belt" in it }
        terminal.addInput(KeyStroke(KeyType.F7))
        waitFor(terminal) { "Seed…" in it && "File…" in it } // the New menu
        terminal.addInput(KeyStroke(KeyType.Enter))
        val new = waitFor(terminal) { "New entry" in it }
        assertTrue("New entry" in new && "F8 Trash" !in new, "nothing to delete yet\n$new")
        terminal.addInput(KeyStroke(KeyType.Escape))
        waitFor(terminal) { "New entry" !in it }
        terminal.addInput(KeyStroke(KeyType.F4))
        waitFor(terminal) { "Edit entry" in it && "F8 Trash" in it }
        terminal.addInput(KeyStroke(KeyType.F8)) // to the trash: no question
        val gone = waitFor(terminal) { "Edit entry" !in it && "0 of 0" in it }
        assertTrue("0 of 0" in gone, gone)
        terminal.addInput(KeyStroke(KeyType.F10))
        ui.join(5000)
    }

    @Test
    fun theListShowsTheTimeWhenSetTo() {
        val (terminal, ui) = start(settings = tpm2.vault.Settings(showTime = true))
        val main = waitFor(terminal) { "GitHub" in it && "Black belt" in it }
        val row = main.lines().first { "GitHub" in it && "pavel" in it }
        assertTrue(Regex("""\d{4}-\d{2}-\d{2} \d{2}:\d{2} +Pass +GitHub""").containsMatchIn(row), row)
        // The selected row keeps the column colors, as its background.
        assertEquals(Colors.username, cellAt(terminal, main, "pavel").backgroundColor, main)
        assertEquals(Colors.selectionBackground, cellAt(terminal, main, "GitHub").backgroundColor, main)
        // The new header: the app's name on top, what the list shows under the search.
        assertTrue(main.lines().first { it.startsWith("┌") }.startsWith("┌Trezor Password Manager · One"), main)
        assertTrue(main.lines().any { it.startsWith("├ F6 type: all | passwords") }, main)
        terminal.addInput(KeyStroke(KeyType.F10))
        ui.join(5000)
    }

    @Test
    fun cancellingAnEditWithChangesAsksFirst() {
        val (terminal, ui) = start()
        waitFor(terminal) { "GitHub" in it && "Black belt" in it }
        terminal.addInput(KeyStroke(KeyType.F4))
        waitFor(terminal) { "Edit entry" in it }
        terminal.addInput(KeyStroke(KeyType.Escape)) // nothing changed: just closes
        assertTrue("Discard" !in waitFor(terminal) { "Edit entry" !in it })

        terminal.addInput(KeyStroke(KeyType.F4))
        waitFor(terminal) { "Edit entry" in it }
        terminal.addInput(KeyStroke('X', false, false))
        terminal.addInput(KeyStroke(KeyType.Escape))
        waitFor(terminal) { "Discard changes?" in it }
        terminal.addInput(KeyStroke(KeyType.Escape)) // no: back to editing
        val still = waitFor(terminal) { "Discard changes?" !in it }
        assertTrue("Edit entry" in still, still)
        terminal.addInput(KeyStroke(KeyType.F10)) // cancel again
        waitFor(terminal) { "Discard changes?" in it }
        terminal.addInput(KeyStroke(KeyType.F2)) // yes, discard
        val main = waitFor(terminal) { "Edit entry" !in it && "Discard" !in it }
        assertTrue("GitHubX" !in main && "XGitHub" !in main, main)
        terminal.addInput(KeyStroke(KeyType.F10))
        ui.join(5000)
    }

    @Test
    fun ctrlCCopiesThePasswordAndDoesNotQuit() {
        val (terminal, ui) = start()
        waitFor(terminal) { "GitHub" in it && "Black belt" in it }
        terminal.addInput(KeyStroke('c', true, false)) // in the table
        val after = waitFor(terminal) { "copied" in it.lowercase() || "clipboard" in it.lowercase() }
        assertTrue(ui.isAlive, after)
        // Said over the frame's bottom border (above the key bar), then gone.
        val bottom = after.lines().dropLast(1).last()
        assertTrue(bottom.startsWith("└─") && ("copied" in bottom.lowercase() || "clipboard" in bottom.lowercase()), bottom)
        assertTrue("F10 Quit" in after.lines().last(), "the key bar stays readable: ${after.lines().last()}")
        val faded = waitFor(terminal) { "copied" !in it.lowercase() && "clipboard" !in it.lowercase() }
        assertTrue(faded.lines().dropLast(1).last().trim('└', '─', '┘').isEmpty(), faded.lines().dropLast(1).last())
        terminal.addInput(KeyStroke('/', false, false)) // to the search field
        terminal.addInput(KeyStroke('c', true, false))
        Thread.sleep(300)
        assertTrue(ui.isAlive, "Ctrl+C in a field doesn't quit")
        terminal.addInput(KeyStroke('q', true, false))
        ui.join(5000)
        assertTrue(!ui.isAlive, "Ctrl+Q quits")
    }

    @Test
    fun cancellingTheUnlockShowsNoError() {
        val real = FakeTrezor(1, DeviceHint("dev1", "Black belt"))
        val cancelling = object : SessionDevice by real {
            override fun cipherKeyValue(path: String, label: String, value: ByteArray, encrypt: Boolean, askOnEncrypt: Boolean, askOnDecrypt: Boolean): ByteArray {
                if (!encrypt && askOnDecrypt) throw tpm2.app.CancelledException() // as UsbDevice reports a cancel on the Trezor
                return real.cipherKeyValue(path, label, value, encrypt, askOnEncrypt, askOnDecrypt)
            }
        }
        val (terminal, ui) = start(cancelling)
        Thread.sleep(500)
        val after = waitFor(terminal) { "Open a vault" in it }
        assertTrue("Open a vault" in after, "back in the vault dialog\n$after")
        assertTrue("Error" !in after && "Cancelled" !in after && "Try again" !in after, after)
        terminal.addInput(KeyStroke(KeyType.F10)) // Quit
        ui.join(5000)
        assertTrue(!ui.isAlive, "quitting the dialog at the start ends the app")
    }

    /** At the start the vault dialog asks: Enter opens the highlighted vault (the one opened last). */
    private fun openFromDialog(terminal: DefaultVirtualTerminal) {
        waitFor(terminal) { "Open a vault" in it }
        terminal.addInput(KeyStroke(KeyType.Enter))
    }

    /** The reveal window is open: its "Version  1 of 1" row (the details say "Versions"). */
    private fun revealed(screen: String) = Regex("""Version +\d+ of \d+""").containsMatchIn(screen)

    @Test
    fun theEditFormPagesThroughOlderVersionsAndGenerateAsksFirst() {
        val trezor = FakeTrezor(1, DeviceHint("dev1", "Black belt"))
        val folder = AppFolder(dir.resolve("data"))
        val vaultId = folder.createVault(trezor, "Personal").use { v ->
            val e = v.add("GitHub", "old-name", "https://github.com", Secret("first-pw"))
            v.edit(e.id, username = "new-name", password = "second-pw")
            v.id
        }
        val configFile = AppConfigFile(dir.resolve("config.json"))
        configFile.save(AppConfig().opened(folder.path.toAbsolutePath().normalize().toString(), vaultId))
        val terminal = DefaultVirtualTerminal(TerminalSize(110, 40))
        thread(isDaemon = true) { runTui(TerminalScreen(terminal), Target(folder, null, Workspace(configFile))) { trezor } }
        waitFor(terminal) { "Open a vault" in it }
        terminal.addInput(KeyStroke(KeyType.Enter))
        waitFor(terminal) { "GitHub" in it && "Open a vault" !in it }
        terminal.addInput(KeyStroke(KeyType.F4)) // Edit

        val form = waitFor(terminal) { "Edit entry" in it && "Version 2 of 2" in it }
        assertTrue("PgUp/PgDn" in form && "new-name" in form, form)
        terminal.addInput(KeyStroke(KeyType.PageUp))
        val older = waitFor(terminal) { "Version 1 of 2" in it }
        assertTrue("read-only" in older && "old-name" in older && "hidden · F4 Reveal" in older, older)
        assertTrue("F2 Save" !in older && "F4 Reveal" in older, older)
        terminal.addInput(KeyStroke(KeyType.F4)) // reveals: the older version's secrets
        val revealed = waitFor(terminal) { "Version 1 of 2" in it && "hidden · F4 Reveal" !in it }
        assertTrue("F3 Copy password" in revealed, revealed)
        assertTrue("first-pw" in revealed || "************" in revealed, revealed)
        terminal.addInput(KeyStroke(KeyType.PageDown))
        val latest = waitFor(terminal) { "Version 2 of 2" in it && "F2 Save" in it }
        assertTrue("old-name" !in latest, latest)

        // Generate asks first: a new version is saved right away.
        terminal.addInput(KeyStroke(KeyType.F3))
        val asked = waitFor(terminal) { "Generate a password" in it }
        assertTrue("A new version of “GitHub”" in asked, asked)
        terminal.addInput(KeyStroke(KeyType.Escape))
        waitFor(terminal) { "Generate a password" !in it && "Version 2 of 2" in it }
        Thread.sleep(300)
        assertTrue("Generated" !in waitFor(terminal) { true }, "nothing saved")
    }

    private fun waitFor(terminal: DefaultVirtualTerminal, condition: (String) -> Boolean): String {
        val deadline = System.currentTimeMillis() + 10_000
        while (true) {
            val text = screenText(terminal)
            if (condition(text)) return text
            if (System.currentTimeMillis() > deadline) {
                val at = Throwable().stackTrace.first { it.methodName != "waitFor" }
                val threads = Thread.getAllStackTraces().filter { it.key.name.startsWith("Thread-") }
                    .map { (t, st) -> t.name + "\n" + st.take(40).joinToString("\n") }.joinToString("\n\n")
                throw AssertionError("Waited in vain (${at.methodName}:${at.lineNumber}) on:\n$text\n$threads")
            }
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
