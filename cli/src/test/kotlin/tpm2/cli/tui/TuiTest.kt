package tpm2.cli.tui

import tpm2.vault.Totp
import com.googlecode.lanterna.TerminalPosition
import com.googlecode.lanterna.TerminalSize
import com.googlecode.lanterna.input.KeyStroke
import com.googlecode.lanterna.input.KeyType
import com.googlecode.lanterna.input.MouseAction
import com.googlecode.lanterna.input.MouseActionType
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
        // The key bar: compact keys in the menu colors, F10 at the right edge after a gap.
        val bar = main.lines().first()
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
        terminal.addInput(KeyStroke(KeyType.F9))
        val settings = waitFor(terminal) { "Privacy" in it || "privacy" in it }
        println(settings)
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
        fun click(screen: String, text: String, offset: Int = 0) {
            val lines = screen.lines()
            val row = lines.indexOfFirst { text in it }
            assertTrue(row >= 0, "“$text” on screen:\n$screen")
            val position = TerminalPosition(lines[row].indexOf(text) + offset, row)
            terminal.addInput(MouseAction(MouseActionType.CLICK_DOWN, 1, position))
            terminal.addInput(MouseAction(MouseActionType.CLICK_RELEASE, 1, position))
        }
        val main = waitFor(terminal) { "Alpha" in it && "Beta" in it }

        // A click selects the row: its details show; nothing is revealed.
        fun details(screen: String) = screen.lines().dropWhile { "Entry" !in it }.drop(1).joinToString("\n")
        val first = if (main.indexOf("Alpha") < main.indexOf("Beta")) "Alpha" else "Beta"
        val other = if (first == "Alpha") "Beta" else "Alpha"
        assertTrue(first in details(main) && other !in details(main), "the first row is selected at start:\n$main")
        click(main, "$other ")
        val selected = waitFor(terminal) { other in details(it) }
        println(selected)
        assertTrue(other in details(selected) && first !in details(selected), selected)
        assertTrue("pw-" !in selected, "a click doesn't reveal")

        // A click on the key bar runs the key.
        click(selected, "F1 Help", 3)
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

        // A click on the vault field opens its list.
        val back = waitFor(terminal) { "Alt+V" !in it }
        click(back, "Vault:", 8)
        val list = waitFor(terminal) { "New vault" in it }
        assertTrue("● Mouse" in list, list)
        terminal.addInput(KeyStroke(KeyType.Escape))
        terminal.addInput(KeyStroke(KeyType.F10))
        ui.join(5000)
    }

    /** Opens the TUI on a vault with one entry ("GitHub"); returns the terminal and the UI thread. */
    private fun start(trezor: SessionDevice = FakeTrezor(1, DeviceHint("dev1", "Black belt")), rows: Int = 24): Pair<DefaultVirtualTerminal, Thread> {
        val folder = AppFolder(dir.resolve("data"))
        val id = folder.createVault(FakeTrezor(1, DeviceHint("dev1", "Black belt")), "One").use { it.add("GitHub", "pavel", "", Secret("pw")); it.id }
        val configFile = AppConfigFile(dir.resolve("config.json"))
        configFile.save(AppConfig().opened(folder.path.toAbsolutePath().normalize().toString(), id))
        val terminal = DefaultVirtualTerminal(TerminalSize(100, rows))
        val ui = thread { runTui(TerminalScreen(terminal), Target(folder, null, Workspace(configFile))) { trezor } }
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
        val open = waitFor(terminal) { "authenticator app" in it }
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
        assertTrue("2FA code copied" in toast.lines().last(), toast)
        val code = Regex("""(\d{3}) (\d{3}) · \d+ s""").find(coded)!!.groupValues.let { it[1] + it[2] }
        assertTrue(code == Totp.parse(key)!!.code() || code == Totp.parse(key)!!.code(System.currentTimeMillis() - 30_000), coded)
        terminal.addInput(KeyStroke(KeyType.F2))
        waitFor(terminal) { "Edit entry" !in it }
        // Revealed: the version is a row like the others, and the code shows.
        terminal.addInput(KeyStroke(KeyType.F2))
        val shown = waitFor(terminal) { "2FA code" in it && "Version" in it }
        val lines = shown.lines()
        val versionAt = lines.indexOfFirst { "Version " in it && "of 2" in it }
        val versionLine = lines[versionAt]
        val titleLine = lines.drop(versionAt).first { Regex("""Title +GitHub""").containsMatchIn(it) }
        assertEquals(titleLine.indexOf("Title"), versionLine.indexOf("Version"), "labels aligned")
        assertEquals(titleLine.indexOf("GitHub"), versionLine.indexOf("2 of 2"), "values aligned")
        terminal.addInput(KeyStroke(KeyType.Escape))
        waitFor(terminal) { "2FA code" !in it }
        terminal.addInput(KeyStroke(KeyType.F10))
        ui.join(5000)
        val folder = AppFolder(dir.resolve("data"))
        Vault.open(folder.vaults().single().storage(), FakeTrezor(1, DeviceHint("dev1", "Black belt"))).use { vault ->
            val entry = vault.entries.single()
            assertEquals(Secret("pw", "", key), vault.reveal(entry.id).latest.secret)
        }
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
        // Here: a vault of its own, and the same place set up.
        val folder = AppFolder(dir.resolve("data"))
        val own = folder.createVault(trezor, "One").use { it.add("GitHub", "pavel", "", Secret("pw")); it.id }
        val configFile = AppConfigFile(dir.resolve("config.json"))
        val place = tpm2.vault.SyncTarget("folder", tpm2.vault.SyncTarget.FOLDER, "Folder cloud", path = dir.resolve("cloud").toString())
        configFile.save(AppConfig(sync = listOf(place)).opened(folder.path.toAbsolutePath().normalize().toString(), own))
        val terminal = DefaultVirtualTerminal(TerminalSize(110, 30))
        val ui = thread { runTui(TerminalScreen(terminal), Target(folder, null, Workspace(configFile))) { trezor } }
        waitFor(terminal) { "GitHub" in it }

        terminal.addInput(KeyStroke('v', false, true)) // Alt+V: the vault list
        waitFor(terminal) { "Get a vault from a sync place" in it }
        repeat(2) { terminal.addInput(KeyStroke(KeyType.ArrowDown)) }
        terminal.addInput(KeyStroke(KeyType.Enter))
        val list = waitFor(terminal) { "Get a vault from Folder cloud" in it }
        assertTrue(list.lines().any { "Family" in it && family.take(8) in it && "Black belt" in it }, list)
        terminal.addInput(KeyStroke(KeyType.Enter)) // the only one
        waitFor(terminal) { "Where to keep “Family”" in it }
        // Another folder, typed into the field (it doesn't exist yet: created).
        terminal.addInput(KeyStroke(KeyType.ReverseTab))
        terminal.addInput(KeyStroke('a', true, false))
        dir.resolve("second").toString().forEach { terminal.addInput(KeyStroke(it, false, false)) }
        terminal.addInput(KeyStroke(KeyType.F2))
        waitFor(terminal) { "Create the folder" in it }
        terminal.addInput(KeyStroke(KeyType.F2))
        // Copied, and opened from there.
        waitFor(terminal) { "Netflix" in it }
        assertEquals(listOf(family), AppFolder(dir.resolve("second")).vaults().map { it.id })
        assertEquals(listOf(family), AppConfigFile(dir.resolve("config.json")).load().syncTarget("folder")!!.vaults)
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
        // Said over the bottom border, then gone.
        val bottom = after.lines().last()
        assertTrue(bottom.startsWith("└─") && ("copied" in bottom.lowercase() || "clipboard" in bottom.lowercase()), bottom)
        val faded = waitFor(terminal) { "copied" !in it.lowercase() && "clipboard" !in it.lowercase() }
        assertTrue(faded.lines().last().trim('└', '─', '┘').isEmpty(), faded.lines().last())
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
                if (!encrypt && askOnDecrypt) throw tpm2.trezor.TrezorCancelledException()
                return real.cipherKeyValue(path, label, value, encrypt, askOnEncrypt, askOnDecrypt)
            }
        }
        val (terminal, ui) = start(cancelling)
        val screen = waitFor(terminal) { "No vault open" in it }
        Thread.sleep(300)
        val after = waitFor(terminal) { true }
        assertTrue("Error" !in after && "Cancelled" !in after && "Try again" !in after, after)
        terminal.addInput(KeyStroke(KeyType.F10))
        ui.join(5000)
        assertTrue("No vault open" in screen)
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
