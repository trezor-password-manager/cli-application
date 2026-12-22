package tpm2.cli.tui

import tpm2.app.ConnectedTrezor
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
import tpm2.app.*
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

    /** This computer's settings and places, kept here. */
    private class FakeConfig(var placesNow: List<SyncTarget> = emptyList()) : ComputerConfig {
        var saved: Settings? = null
        var savedPlaces: List<SyncTarget>? = null
        val sync = mutableMapOf<String, Boolean>()
        override var settings = Settings()
        override fun saveSettings(settings: Settings) { this.settings = settings; saved = settings }
        override val places get() = placesNow
        override fun savePlaces(places: List<SyncTarget>) { savedPlaces = places; placesNow = places }
        override fun syncOn(vaultId: String) = sync[vaultId] ?: false
        override fun setSync(vaultId: String, on: Boolean) { sync[vaultId] = on }
    }

    /** The open vault ("Personal"), for its settings window: made with a stand-in Trezor. */
    private val session: AppSession by lazy {
        val device = object : SessionDevice {
            override fun cipherKeyValue(path: String, label: String, value: ByteArray, encrypt: Boolean, askOnEncrypt: Boolean, askOnDecrypt: Boolean): ByteArray {
                val pad = "$path|$label|$askOnEncrypt|$askOnDecrypt".hashCode()
                return ByteArray(value.size) { i -> (value[i].toInt() xor (pad shr (i % 4 * 8)) xor i * 31).toByte() }
            }
            override fun deviceHint() = DeviceHint("a", "Black belt")
            override fun current() = deviceHint()
            override fun disconnect() {}
            override fun close() {}
        }
        val ports = object : Tasks, Notices, tpm2.app.Clipboard, Progress, Questions, UiThread {
            override suspend fun <T> run(message: String, task: () -> T) = task()
            override fun info(text: String) {}
            override fun error(text: String) {}
            override fun problem(error: Throwable) = throw AssertionError(error)
            override fun copy(text: String) = "Copied."
            override fun copySecret(text: String, what: String) = "Copied."
            override fun paste(): String? = null
            override fun status(text: String, cancellable: Boolean, onCancel: (() -> Unit)?) {}
            override val isCancelled = false
            override fun confirm(title: String, text: String) = true
            override fun post(block: () -> Unit) = block()
        }
        AppSession(AppPorts(ports, ports, ports, device, ports, ports, ports, DesktopFiles())).also { s ->
            kotlinx.coroutines.runBlocking { s.create("Personal", null, FolderVault.maker(tpm2.vault.AppFolder(dir.resolve("data"))) { emptyList() }) }
        }
    }

    private val paths get() = SettingsPaths(dir.resolve("config.json"), dir.resolve("logs/tpm2.log"), dir.resolve("vaults"))

    /** Shows the window [make] makes; the returned function waits till it's closed and gives it. */
    private fun <D : ResultDialog<Unit>> show(make: () -> D): Pair<DefaultVirtualTerminal, () -> D> {
        val terminal = DefaultVirtualTerminal(TerminalSize(110, 34))
        val screen = TerminalScreen(terminal).also { it.startScreen() }
        var dialog: D? = null
        val ui = thread {
            // The GUI belongs to the thread that runs it.
            val gui = com.googlecode.lanterna.gui2.MultiWindowTextGUI(screen)
            gui.theme = tuiTheme()
            EditField.clipboard = null
            val made = make()
            dialog = made
            made.showDialog(gui)
        }
        return terminal to { ui.join(10_000); screen.stopScreen(); dialog!! }
    }

    private fun vaultPage(config: FakeConfig = FakeConfig(), canImport: Boolean = false, devices: List<DeviceHint>? = null): Pair<VaultSettingsModel, Pair<DefaultVirtualTerminal, () -> VaultSettingsDialog>> {
        val model = if (devices == null) VaultSettingsModel(session, config, trezors, canImport, canChangeVault = true)
        else VaultSettingsModel(session, config, trezors, canImport, canChangeVault = true, devices = devices)
        return model to show { VaultSettingsDialog(model, paths) }
    }

    private fun syncPage(sync: SyncSetup, config: FakeConfig = FakeConfig(sync.targets)): Triple<SyncPlacesModel, FakeConfig, Pair<DefaultVirtualTerminal, () -> SyncPlacesDialog>> {
        val model = SyncPlacesModel(config, SetupPlaces(sync), canBrowse = sync.browse != null)
        return Triple(model, config, show { SyncPlacesDialog(model, sync) })
    }

    @Test
    fun vaultSettingsTurnSyncOnAndOfferImport() {
        val config = FakeConfig(listOf(SyncTarget("folder", SyncTarget.FOLDER, path = dir.toString())))
        val (model, shown) = vaultPage(config, canImport = true)
        val (terminal, result) = shown
        val vault = waitFor(terminal) { "F5 Import" in it }
        assertTrue(vault.lines().any { "Sync" in it && "[ ]" in it && "to every place in Tools › Sync places" in it }, "off until turned on\n$vault")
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
        result()
        assertEquals(true, config.sync[session.vault!!.id])
        assertEquals(VaultSettingsModel.Next.IMPORT, model.state.value.next)
    }

    @Test
    fun eachPageIsAWindowOfItsOwn() {
        val (vaultModel, shown) = vaultPage()
        val (terminal, result) = shown
        val vault = waitFor(terminal) { "F6 Change vault" in it }
        assertTrue("Vault settings" in vault && "This computer" !in vault && "Generator" !in vault, "no tabs\n$vault")
        assertTrue("Folder" in vault && "/vaults" in vault && "Privacy mode" !in vault, vault)
        // The folder is plain text, not a field.
        val folderRow = vault.lines().indexOfFirst { "Folder" in it }
        val folderAt = com.googlecode.lanterna.TerminalPosition(vault.lines()[folderRow].indexOf("/"), folderRow)
        assertEquals(com.googlecode.lanterna.TextColor.ANSI.DEFAULT, terminal.getBufferCharacter(folderAt).backgroundColor)
        terminal.addInput(KeyStroke(KeyType.F1))
        assertTrue("Armed" in waitFor(terminal) { "Help: Vault settings" in it })
        terminal.addInput(KeyStroke(KeyType.Escape))
        waitFor(terminal) { "Help: Vault settings" !in it }
        terminal.addInput(KeyStroke(KeyType.Escape)) // nothing changed: closes
        result()
        assertTrue(!vaultModel.state.value.done)

        // This computer: names on the left, the boxes and the seconds field lined up on the right.
        val (computerTerminal, _) = show { ComputerSettingsDialog(ComputerSettingsModel(FakeConfig()), paths) }
        val computer = waitFor(computerTerminal) { "Privacy mode" in it }
        val lines = computer.lines()
        assertTrue(lines.any { "This computer" in it && "──" in it }, "its title\n$computer")
        val column = lines.first { "Clear copied passwords after" in it }.indexOf("30")
        for (name in listOf("Privacy mode", "Show the time in the list", "Debug detail in the log")) {
            assertEquals(column, lines.first { name in it }.indexOf("["), computer)
        }
        assertTrue(lines.any { "Log" in it && "logs/tpm2.log" in it }, computer)
        assertTrue(lines.any { "Settings" in it && "config.json" in it }, computer)
        computerTerminal.addInput(KeyStroke(KeyType.F1))
        val help = waitFor(computerTerminal) { "Help: This computer" in it }
        assertTrue("typed twice" in help && "to the minute" in help, help)
        computerTerminal.addInput(KeyStroke(KeyType.Escape))
        waitFor(computerTerminal) { "Help: This computer" !in it }
        computerTerminal.addInput(KeyStroke(KeyType.Escape))

        val (generatorTerminal, _) = show { GeneratorSettingsDialog(GeneratorSettingsModel(FakeConfig())) }
        assertTrue("Password generator" in waitFor(generatorTerminal) { "Lowercase" in it && "Privacy mode" !in it })
        generatorTerminal.addInput(KeyStroke(KeyType.Escape))

        val (_, _, syncShown) = syncPage(setup())
        val (syncTerminal, _) = syncShown
        val sync = waitFor(syncTerminal) { "Where vaults are synced" in it }
        assertTrue("Sync places" in sync && "F5 Google" in sync.replace(Regex(" +"), " "), sync)
        syncTerminal.addInput(KeyStroke(KeyType.Escape))
    }

    @Test
    fun savesTheTimeTheClipboardAndTheLogSettings() {
        val config = FakeConfig()
        val (terminal, result) = show { ComputerSettingsDialog(ComputerSettingsModel(config), paths) }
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
        assertTrue(general.lines().any { "Date to show" in it && "last modified" in it }, general)
        repeat(4) { terminal.addInput(KeyStroke(KeyType.ReverseTab)) } // the date (past the search's two, show details)
        terminal.addInput(KeyStroke(KeyType.Enter)) // opens the drop-down
        terminal.addInput(KeyStroke(KeyType.ArrowDown))
        terminal.addInput(KeyStroke(KeyType.Enter))
        waitFor(terminal) { s -> s.lines().any { "Date to show" in it && "last used" in it } }
        terminal.addInput(KeyStroke(KeyType.ReverseTab)) // show the time
        terminal.addInput(KeyStroke(' ', false, false))
        terminal.addInput(KeyStroke(KeyType.ReverseTab)) // ask for the passphrase
        terminal.addInput(KeyStroke(' ', false, false))
        repeat(7) { terminal.addInput(KeyStroke(KeyType.Tab)) } // debug detail
        terminal.addInput(KeyStroke(' ', false, false))
        waitFor(terminal) { s -> s.lines().any { "Show the time" in it && "[x]" in it } && s.lines().any { "Debug detail" in it && "[x]" in it } }
        terminal.addInput(KeyStroke(KeyType.F2))
        result()
        assertEquals(Settings(askPassphrase = false, showTime = true, listDate = tpm2.vault.ListDate.USED, clipboardSeconds = 45, debugLog = true), config.saved)
    }

    @Test
    fun theVaultsTrezorsShowWhetherTheyAreHere() {
        trezors = listOf(ConnectedTrezor(DeviceHint("a", "Black belt"), unlocked = true), ConnectedTrezor(DeviceHint("b", "Spare"), unlocked = false))
        val (_, shown) = vaultPage(devices = listOf(DeviceHint("a", "Black belt"), DeviceHint("b", "Spare"), DeviceHint("c", "Old")))
        val (terminal, result) = shown
        val general = waitFor(terminal) { "Black belt" in it }
        val line = { name: String -> general.lines().first { name in it }.replace(Regex(" +"), " ") }
        assertTrue("Trezor “Black belt” armed" in line("Black belt"), general)
        assertTrue("Trezor “Spare” locked" in line("Spare"), general)
        assertTrue("Trezor “Old” missing" in line("Old"), general)
        terminal.addInput(KeyStroke(KeyType.Escape))
        result()
    }

    @Test
    fun listsOnlyThePlacesAndAddsGoogleAccountsAndFolders() {
        val existing = SyncTarget("gdrive", SyncTarget.GOOGLE_DRIVE, "Google Drive (b@example.com)", account = "b@example.com", vaults = listOf("v2"))
        val (model, config, shown) = syncPage(setup(targets = listOf(existing)))
        val (terminal, result) = shown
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
        result()
        val targets = assertNotNull(config.savedPlaces)
        assertEquals(listOf("gdrive", "gdrive2", "folder"), targets.map { it.id })
        assertEquals("a@example.com", targets[1].account)
        assertEquals(listOf("gdrive2", "folder"), model.addedPlaces.map { it.id })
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
        val (_, _, shown) = syncPage(sync)
        val (terminal, result) = shown
        val first = waitFor(terminal) { "b@example.com" in it }.replace(Regex(" +"), " ")
        // Not signed in: no Browse; Sign in instead.
        assertTrue("F3 Browse" !in first && "F7 Sign in" in first, first)
        repeat(2) { terminal.addInput(KeyStroke(KeyType.ArrowDown)) } // into the list, then the folder
        val second = waitFor(terminal) { "F3 Browse" in it.replace(Regex(" +"), " ") }.replace(Regex(" +"), " ")
        assertTrue("F7 Sign in" !in second, "a folder needs no signing in: $second")
        terminal.addInput(KeyStroke(KeyType.F3))
        val dialog = result()
        assertEquals(listOf("folder"), browsed)
        assertEquals(chosen, dialog.open)
    }

    @Test
    fun signingInAgainAsAnotherAccountKeepsThePlacesSignIn() {
        // The place is b@example.com's; the browser signs in as a@example.com.
        val place = SyncTarget("gdrive", SyncTarget.GOOGLE_DRIVE, "Google Drive (b@example.com)", account = "b@example.com", vaults = listOf("v1"))
        val (terminal, result) = syncPage(setup(targets = listOf(place))).third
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
        val (terminal, result) = syncPage(setup(targets = listOf(place))).third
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
        val (model, _, shown) = syncPage(setup())
        val (terminal, result) = shown
        waitFor(terminal) { "Where vaults are synced" in it }
        terminal.addInput(KeyStroke(KeyType.F5))
        waitFor(terminal) { "a@example.com" in it }
        terminal.addInput(KeyStroke(KeyType.Escape))
        waitFor(terminal) { "Discard changes?" in it }
        terminal.addInput(KeyStroke(KeyType.F2)) // yes
        result()
        assertTrue(!model.state.value.done)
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
