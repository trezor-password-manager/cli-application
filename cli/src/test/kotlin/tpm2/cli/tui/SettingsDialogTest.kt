package tpm2.cli.tui

import com.googlecode.lanterna.TerminalPosition
import com.googlecode.lanterna.TerminalSize
import com.googlecode.lanterna.input.KeyStroke
import com.googlecode.lanterna.input.KeyType
import com.googlecode.lanterna.input.MouseAction
import com.googlecode.lanterna.input.MouseActionType
import com.googlecode.lanterna.screen.TerminalScreen
import com.googlecode.lanterna.terminal.virtual.DefaultVirtualTerminal
import com.sun.net.httpserver.HttpServer
import tpm2.sync.GoogleAuth
import tpm2.sync.GoogleEndpoints
import tpm2.vault.DeviceHint
import tpm2.vault.Settings
import tpm2.vault.SyncTarget
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SettingsDialogTest {
    private val dir: Path = Files.createTempDirectory("tpm2-settings")
    /** Google's token endpoint, as far as signing in needs it. */
    private val google = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/token") { ex ->
            val body = """{"access_token":"a","expires_in":3600,"refresh_token":"r"}""".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        start()
    }
    private val endpoints = GoogleEndpoints(auth = "http://127.0.0.1:1/auth", token = "http://127.0.0.1:${google.address.port}/token")
    private val forgotten = mutableListOf<String>()
    private var devices = emptyList<DeviceHint>()
    private var trezors = emptyList<ConnectedTrezor>()
    private val adopted = mutableListOf<String>()
    @Volatile private var hint: String? = null

    @AfterTest
    fun cleanUp() {
        google.stop(0)
        dir.toFile().deleteRecursively()
    }

    private fun setup(vaultId: String? = "v1", targets: List<SyncTarget> = emptyList()) = SyncSetup(
        vaultId,
        targets,
        auth = { GoogleAuth("client", null, dir.resolve("${it.id}.json"), endpoints) },
        account = { "a@example.com" },
        hasGoogleClient = { true },
        openBrowser = { url -> browse(url); true },
        settle = { t, account, _ -> t.copy(name = "Google Drive ($account)", account = account) },
        forget = { forgotten += it.id },
        adopt = { from, to -> adopted += "${from.id} -> ${to.id}" },
        chooseFolder = { dir },
    )

    /** Stands in for the browser: Google sends it back to tpm2 with a code. */
    private fun browse(url: String) {
        val query = URI(url).rawQuery.split('&').associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), Charsets.UTF_8) }
        hint = query["login_hint"]
        val back = query.getValue("redirect_uri") + "/?code=c&state=" + query.getValue("state")
        thread { HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI(back)).build(), HttpResponse.BodyHandlers.discarding()) }
    }

    private fun show(sync: SyncSetup, syncOn: Boolean = false, canImport: Boolean = false): Pair<DefaultVirtualTerminal, () -> SettingsResult?> {
        val terminal = DefaultVirtualTerminal(TerminalSize(110, 34))
        val screen = TerminalScreen(terminal).also { it.startScreen() }
        var result: SettingsResult? = null
        val ui = thread {
            // The GUI belongs to the thread that runs it.
            val gui = com.googlecode.lanterna.gui2.MultiWindowTextGUI(screen)
            gui.theme = tuiTheme()
            EditField.clipboard = null
            result = SettingsDialog(
                Settings(), "Personal", devices, sync, SettingsPaths(dir.resolve("config.json"), dir.resolve("logs/tpm2.log"), dir.resolve("vaults")),
                canChangeVault = true, trezors = { trezors }, syncOn = syncOn, canImport = canImport,
            ).showDialog(gui)
        }
        return terminal to { ui.join(10_000); screen.stopScreen(); result }
    }

    @Test
    fun theVaultTabTurnsSyncOnAndOffersImport() {
        val (terminal, result) = show(setup(targets = listOf(SyncTarget("folder", SyncTarget.FOLDER, path = dir.toString()))), canImport = true)
        val vault = waitFor(terminal) { "F5 Import" in it }
        assertTrue(vault.lines().any { "Sync" in it && "[ ]" in it && "to the places in the Sync tab" in it }, "off until turned on\n$vault")
        // Tab to the box, Space turns it on; F5 saves and asks for the import.
        repeat(8) {
            val s = waitFor(terminal) { true }
            val row = s.lines().indexOfFirst { "Sync" in it && "[" in it && "places" in it }
            val col = s.lines()[row].indexOf("[")
            if (terminal.getBufferCharacter(com.googlecode.lanterna.TerminalPosition(col, row)).backgroundColor != Colors.focusedBackground) {
                terminal.addInput(KeyStroke(KeyType.Tab))
                Thread.sleep(150)
            }
        }
        terminal.addInput(KeyStroke(' ', false, false))
        waitFor(terminal) { it.lines().any { l -> "Sync" in l && "[x]" in l && "places" in l } }
        terminal.addInput(KeyStroke(KeyType.F5))
        val saved = assertNotNull(result())
        assertEquals(true, saved.syncOn)
        assertTrue(saved.importNext)
    }

    @Test
    fun tabsSwitchWithAltNumbersAndClicks() {
        val (terminal, result) = show(setup())
        val general = waitFor(terminal) { "F6 Change vault" in it }
        assertTrue("Vault" in general && "This computer" in general && "Generator" in general && "Sync" in general, general)
        assertTrue("Folder" in general && "/vaults" in general && "Privacy mode" !in general, general)
        assertTrue("(the same on every computer)" !in general, general)
        // The folder is plain text, not a field.
        val folderRow = general.lines().indexOfFirst { "Folder" in it }
        val folderAt = com.googlecode.lanterna.TerminalPosition(general.lines()[folderRow].indexOf("/"), folderRow)
        assertEquals(com.googlecode.lanterna.TextColor.ANSI.DEFAULT, terminal.getBufferCharacter(folderAt).backgroundColor)
        terminal.addInput(KeyStroke(KeyType.F1))
        assertTrue("Armed" in waitFor(terminal) { "Help: Vault" in it })
        terminal.addInput(KeyStroke(KeyType.Escape))
        waitFor(terminal) { "Help: Vault" !in it }
        // This computer: names on the left, the boxes and the seconds field lined up on the right.
        terminal.addInput(KeyStroke('2', false, true))
        val computer = waitFor(terminal) { "Privacy mode" in it }
        val lines = computer.lines()
        val column = lines.first { "Clear copied passwords after" in it }.indexOf("30")
        for (name in listOf("Privacy mode", "Show the time in the list", "Debug detail in the log")) {
            assertEquals(column, lines.first { name in it }.indexOf("["), computer)
        }
        assertTrue(lines.any { "Log" in it && "logs/tpm2.log" in it }, computer)
        assertTrue(lines.any { "Settings" in it && "config.json" in it }, computer)
        terminal.addInput(KeyStroke(KeyType.F1))
        val help = waitFor(terminal) { "Help: This computer" in it }
        assertTrue("typed twice" in help && "to the minute" in help, help)
        terminal.addInput(KeyStroke(KeyType.Escape))
        waitFor(terminal) { "Help: This computer" !in it }
        terminal.addInput(KeyStroke('3', false, true))
        waitFor(terminal) { "Lowercase" in it && "Privacy mode" !in it }
        // A click on "Sync".
        val screen = waitFor(terminal) { true }
        val row = screen.lines().indexOfFirst { "Vault" in it && "This computer" in it && "Sync" in it }
        terminal.addInput(MouseAction(MouseActionType.CLICK_DOWN, 1, TerminalPosition(screen.lines()[row].indexOf("Sync"), row)))
        terminal.addInput(MouseAction(MouseActionType.CLICK_RELEASE, 0, TerminalPosition(screen.lines()[row].indexOf("Sync"), row)))
        val sync = waitFor(terminal) { "Where vaults are synced" in it }
        assertTrue("F5 Google" in sync.replace(Regex(" +"), " "), sync)
        terminal.addInput(KeyStroke(KeyType.Escape)) // nothing changed: closes
        assertNull(result())
    }

    @Test
    fun savesTheTimeTheClipboardAndTheLogSettings() {
        val (terminal, result) = show(setup())
        terminal.addInput(KeyStroke('2', false, true))
        val general = waitFor(terminal) { "Clear copied passwords after" in it }
        // The seconds field: out of range is refused, on its tab.
        val lines = general.lines()
        val row = lines.indexOfFirst { "Clear copied passwords after" in it }
        val at = TerminalPosition(lines[row].indexOf("30"), row)
        terminal.addInput(MouseAction(MouseActionType.CLICK_DOWN, 1, at))
        terminal.addInput(MouseAction(MouseActionType.CLICK_RELEASE, 0, at))
        terminal.addInput(KeyStroke('a', true, false))
        terminal.addInput(KeyStroke('2', false, false))
        terminal.addInput(KeyStroke(KeyType.F2))
        waitFor(terminal) { "5 to 600 seconds" in it }
        terminal.addInput(KeyStroke('a', true, false))
        "45".forEach { terminal.addInput(KeyStroke(it, false, false)) }
        repeat(2) { terminal.addInput(KeyStroke(KeyType.ReverseTab)) } // show the time (past show details)
        terminal.addInput(KeyStroke(' ', false, false))
        repeat(3) { terminal.addInput(KeyStroke(KeyType.Tab)) } // debug detail
        terminal.addInput(KeyStroke(' ', false, false))
        waitFor(terminal) { s -> s.lines().any { "Show the time" in it && "[x]" in it } && s.lines().any { "Debug detail" in it && "[x]" in it } }
        terminal.addInput(KeyStroke(KeyType.F2))
        val saved = assertNotNull(result()).settings
        assertEquals(Settings(showTime = true, clipboardSeconds = 45, debugLog = true), saved)
    }

    @Test
    fun theVaultsTrezorsShowWhetherTheyAreHere() {
        devices = listOf(DeviceHint("a", "Black belt"), DeviceHint("b", "Spare"), DeviceHint("c", "Old"))
        trezors = listOf(ConnectedTrezor(DeviceHint("a", "Black belt"), unlocked = true), ConnectedTrezor(DeviceHint("b", "Spare"), unlocked = false))
        val (terminal, result) = show(setup())
        val general = waitFor(terminal) { "Black belt" in it }
        val line = { name: String -> general.lines().first { name in it }.replace(Regex(" +"), " ") }
        assertTrue("Trezor “Black belt” armed" in line("Black belt"), general)
        assertTrue("Trezor “Spare” locked" in line("Spare"), general)
        assertTrue("Trezor “Old” missing" in line("Old"), general)
        terminal.addInput(KeyStroke(KeyType.Escape))
        assertNull(result())
    }

    @Test
    fun listsOnlyThePlacesAndAddsGoogleAccountsAndFolders() {
        val existing = SyncTarget("gdrive", SyncTarget.GOOGLE_DRIVE, "Google Drive (b@example.com)", account = "b@example.com", vaults = listOf("v2"))
        val (terminal, result) = show(setup(targets = listOf(existing)))
        waitFor(terminal) { "F6 Change vault" in it }
        terminal.addInput(KeyStroke('4', false, true))
        val tab = waitFor(terminal) { "b@example.com" in it }
        // Places only: no per-vault checkbox, no vault counts, no talk of sharing.
        assertTrue("[x]" !in tab && "[ ]" !in tab && "vault" !in tab.lines().first { "b@example.com" in it }, tab)
        assertTrue("shared" !in tab && "family" !in tab, tab)
        terminal.addInput(KeyStroke(KeyType.F1))
        assertTrue("whose sync is on" in waitFor(terminal) { "Help: Sync" in it })
        terminal.addInput(KeyStroke(KeyType.Escape))
        waitFor(terminal) { "Help: Sync" !in it }
        terminal.addInput(KeyStroke(KeyType.F5))
        waitFor(terminal) { "a@example.com" in it }
        terminal.addInput(KeyStroke(KeyType.F6))
        waitFor(terminal) { "Folder ${dir.toString().take(20)}" in it }
        terminal.addInput(KeyStroke(KeyType.F2))
        val saved = assertNotNull(result())
        val targets = assertNotNull(saved.sync)
        assertEquals(listOf("gdrive", "gdrive2", "folder"), targets.map { it.id })
        assertEquals("a@example.com", targets[1].account)
        assertEquals(setOf("gdrive2", "folder"), saved.addedTargets)
        assertTrue(Files.exists(dir.resolve("gdrive2.json")), "signed in")
        assertTrue(forgotten.isEmpty())
    }

    @Test
    fun browseIsOfferedForPlacesThatCanBeLookedIntoAndOpensTheVaultChosen() {
        val signedOut = SyncTarget("gdrive", SyncTarget.GOOGLE_DRIVE, "Google Drive (b@example.com)", account = "b@example.com")
        val folder = SyncTarget("folder", SyncTarget.FOLDER, "Folder $dir", path = dir.toString())
        val browsed = mutableListOf<String>()
        val chosen = VaultChoice.Open(tpm2.vault.AppFolder(dir), tpm2.vault.AppFolder(dir).vault("0123456789abcdef0123456789abcdef"))
        val sync = SyncSetup(
            "v1", listOf(signedOut, folder),
            auth = { GoogleAuth("client", null, dir.resolve("${it.id}.json"), endpoints) },
            browse = { _, t -> browsed += t.id; chosen },
        )
        val (terminal, result) = show(sync)
        waitFor(terminal) { "F6 Change vault" in it }
        terminal.addInput(KeyStroke('4', false, true))
        val first = waitFor(terminal) { "b@example.com" in it }.replace(Regex(" +"), " ")
        // Not signed in: no Browse; Sign in instead.
        assertTrue("F3 Browse" !in first && "F7 Sign in" in first, first)
        repeat(2) { terminal.addInput(KeyStroke(KeyType.ArrowDown)) } // into the list, then the folder
        val second = waitFor(terminal) { "F3 Browse" in it.replace(Regex(" +"), " ") }.replace(Regex(" +"), " ")
        assertTrue("F7 Sign in" !in second, "a folder needs no signing in: $second")
        terminal.addInput(KeyStroke(KeyType.F3))
        val saved = assertNotNull(result())
        assertEquals(listOf("folder"), browsed)
        assertEquals(chosen, saved.open)
    }

    @Test
    fun signingInAgainAsAnotherAccountKeepsThePlacesSignIn() {
        // The place is b@example.com's; the browser signs in as a@example.com.
        val place = SyncTarget("gdrive", SyncTarget.GOOGLE_DRIVE, "Google Drive (b@example.com)", account = "b@example.com", vaults = listOf("v1"))
        val (terminal, result) = show(setup(targets = listOf(place)))
        waitFor(terminal) { "F6 Change vault" in it }
        terminal.addInput(KeyStroke('4', false, true))
        waitFor(terminal) { "b@example.com" in it }
        terminal.addInput(KeyStroke(KeyType.F7))
        val screen = waitFor(terminal) { "nothing changed" in it }
        assertTrue("Signed in as a@example.com, not b@example.com" in screen, screen)
        assertEquals("b@example.com", hint, "Google is told which account is expected")
        assertEquals(emptyList(), adopted)
        assertEquals(listOf("gdrive-signing-in"), forgotten)
        terminal.addInput(KeyStroke(KeyType.F10))
        result()
    }

    @Test
    fun signingInAgainAsTheSameAccountReplacesTheSignIn() {
        val place = SyncTarget("gdrive", SyncTarget.GOOGLE_DRIVE, "Google Drive (a@example.com)", account = "a@example.com", vaults = listOf("v1"))
        val (terminal, result) = show(setup(targets = listOf(place)))
        waitFor(terminal) { "F6 Change vault" in it }
        terminal.addInput(KeyStroke('4', false, true))
        waitFor(terminal) { "a@example.com" in it }
        terminal.addInput(KeyStroke(KeyType.F7))
        val deadline = System.currentTimeMillis() + 5000
        while (adopted.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertEquals(listOf("gdrive-signing-in -> gdrive"), adopted)
        assertEquals(emptyList(), forgotten)
        terminal.addInput(KeyStroke(KeyType.F10))
        result()
    }

    @Test
    fun cancellingAfterSigningInAsksAndSignsOut() {
        val (terminal, result) = show(setup())
        waitFor(terminal) { "F6 Change vault" in it }
        terminal.addInput(KeyStroke('4', false, true))
        waitFor(terminal) { "Where vaults are synced" in it }
        terminal.addInput(KeyStroke(KeyType.F5))
        waitFor(terminal) { "a@example.com" in it }
        terminal.addInput(KeyStroke(KeyType.Escape))
        waitFor(terminal) { "Discard changes?" in it }
        terminal.addInput(KeyStroke(KeyType.F2)) // yes
        assertNull(result())
        assertEquals(listOf("gdrive"), forgotten)
    }

    private fun waitFor(terminal: DefaultVirtualTerminal, condition: (String) -> Boolean): String {
        val deadline = System.currentTimeMillis() + 10_000
        while (true) {
            val size = terminal.terminalSize
            val text = (0 until size.rows).joinToString("\n") { row ->
                (0 until size.columns).joinToString("") { col -> terminal.getBufferCharacter(TerminalPosition(col, row)).characterString }.trimEnd()
            }
            if (runCatching { condition(text) }.getOrDefault(false)) return text
            if (System.currentTimeMillis() > deadline) throw AssertionError("Timed out; the screen:\n$text\n" + Thread.getAllStackTraces().filter { it.key.name.startsWith("Thread-") }.map { (t, st) -> t.name + "\n" + st.take(25).joinToString("\n") }.joinToString("\n\n"))
            Thread.sleep(100)
        }
    }
}
