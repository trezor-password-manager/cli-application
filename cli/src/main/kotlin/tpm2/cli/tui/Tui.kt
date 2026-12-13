package tpm2.cli.tui

import tpm2.sync.RemoteVault
import tpm2.sync.cloneVault
import tpm2.sync.remoteVaults
import tpm2.cli.appLog
import tpm2.app.CommandId
import tpm2.app.CommandState
import tpm2.app.Commands
import tpm2.app.MenuId
import com.googlecode.lanterna.input.MouseAction
import com.googlecode.lanterna.input.MouseActionType
import com.googlecode.lanterna.TerminalPosition
import kotlin.io.path.deleteIfExists
import tpm2.vault.SyncTarget
import tpm2.sync.SyncTargets
import com.googlecode.lanterna.SGR
import com.googlecode.lanterna.TerminalSize
import com.googlecode.lanterna.TextColor
import com.googlecode.lanterna.graphics.SimpleTheme
import com.googlecode.lanterna.gui2.*
import com.googlecode.lanterna.gui2.table.DefaultTableCellRenderer
import com.googlecode.lanterna.gui2.table.Table
import com.googlecode.lanterna.gui2.table.TableHeaderRenderer
import com.googlecode.lanterna.gui2.table.TableModel
import com.googlecode.lanterna.input.KeyStroke
import com.googlecode.lanterna.input.KeyType
import com.googlecode.lanterna.screen.Screen
import com.googlecode.lanterna.screen.TerminalScreen
import com.googlecode.lanterna.terminal.DefaultTerminalFactory
import com.googlecode.lanterna.terminal.MouseCaptureMode
import com.googlecode.lanterna.terminal.ansi.UnixLikeTerminal
import tpm2.cli.NEWEST_FIRST
import tpm2.cli.SyncService
import tpm2.sync.SignInRequiredException
import tpm2.sync.TargetResult
import tpm2.cli.Target
import tpm2.cli.Workspace
import tpm2.vault.*
import tpm2.vault.importer.BitwardenImport
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.io.path.exists
import kotlin.io.path.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.fileSize
import kotlin.io.path.readText

/** The Trezor for the length of a TUI run. */
internal interface SessionDevice : DeviceCipher, AutoCloseable {
    /** Ends the device session; the next call reconnects. */
    fun disconnect()

    /** With several Trezors connected, use one with an ID from [ids] (switching if needed). */
    fun prefer(ids: Collection<String>) {}

    /** The Trezor in use, if connected. */
    fun current(): DeviceHint? = null

    /** The IDs of the connected Trezors, without opening them. */
    fun connectedIds(): List<String> = emptyList()

    /** The connected Trezors with their labels. */
    fun connectedDevices(): List<DeviceHint> = connectedIds().map { DeviceHint(it) }

    /** The connected Trezors with whether each is unlocked (its PIN entered; `null`: unknown). */
    fun connectedTrezors(): List<ConnectedTrezor> = connectedDevices().map { ConnectedTrezor(it) }
}

/**
 * A connected Trezor, and whether it's unlocked (its PIN entered); `null`: it didn't say.
 * [problem]: why it couldn't be read (e.g. still starting, or in use by another app).
 */
internal data class ConnectedTrezor(val hint: DeviceHint, val unlocked: Boolean? = null, val problem: String? = null)

/** Runs the full-screen interface until the user quits, starting with [target]'s folder and vault. */
fun runTui(target: Target) = runTui(target, ::TuiDevice)

internal fun runTui(target: Target, newDevice: (Worker) -> SessionDevice) {
    // On Windows, the console it was started in (Lanterna can't use it on its own).
    val terminal = WindowsConsoleTerminal.createOrNull(UnixLikeTerminal.CtrlCBehaviour.TRAP)
        ?.apply { setMouseCaptureMode(MouseCaptureMode.CLICK_RELEASE_DRAG) }
        ?: DefaultTerminalFactory()
            .setUnixTerminalCtrlCBehaviour(UnixLikeTerminal.CtrlCBehaviour.TRAP)
            .setTerminalEmulatorTitle("Trezor Password Manager")
            // Without a terminal (javaw, a desktop shortcut): Lanterna's own window, in a clear font.
            .setTerminalEmulatorFontConfiguration(emulatorFonts())
            .setInitialTerminalSize(TerminalSize(120, 36))
            .setMouseCaptureMode(MouseCaptureMode.CLICK_RELEASE_DRAG)
            .createTerminal()
    appLog.info { "terminal: ${terminal.javaClass.simpleName}" }
    val sgr = enableSgrMouse(terminal)
    try {
        runTui(TerminalScreen(terminal), target, newDevice)
    } finally {
        if (sgr) disableSgrMouse()
    }
}

/**
 * Fonts for Lanterna's own window, smoothed: the first one installed of the usual monospaced
 * ones. (Lanterna's default on Windows is Courier New, unsmoothed.)
 */
private fun emulatorFonts(): com.googlecode.lanterna.terminal.swing.SwingTerminalFontConfiguration {
    val size = 16
    val fonts = listOf("Cascadia Mono", "Consolas", "JetBrains Mono", "DejaVu Sans Mono", "Menlo", "Lucida Console", "Monospaced")
        .map { java.awt.Font(it, java.awt.Font.PLAIN, size) }
    val installed = com.googlecode.lanterna.terminal.swing.AWTTerminalFontConfiguration.filterMonospaced(*fonts.toTypedArray())
        .filter { it.family == it.name || it.name == "Monospaced" }
    return com.googlecode.lanterna.terminal.swing.SwingTerminalFontConfiguration(
        true, com.googlecode.lanterna.terminal.swing.AWTTerminalFontConfiguration.BoldMode.EVERYTHING_BUT_SYMBOLS,
        *installed.ifEmpty { fonts.takeLast(1) }.toTypedArray(),
    )
}

internal fun runTui(screen: Screen, target: Target, newDevice: (Worker) -> SessionDevice) {
    screen.startScreen()
    try {
        val gui = TuiGui(screen, TextColor.ANSI.DEFAULT)
        gui.theme = tuiTheme()
        TuiApp(gui, target.workspace, target.folder, target.requested, newDevice).use { it.run() }
    } finally {
        screen.stopScreen()
    }
}

/** What the main screen lists. */

private class TuiApp(
    private val gui: WindowBasedTextGUI,
    private val workspace: Workspace,
    /** The data folder shown; its vaults are listed at the top. */
    private var folder: AppFolder,
    private val selector: String?,
    newDevice: (Worker) -> SessionDevice,
) : AutoCloseable {
    private val worker = Worker(gui)
    private val device = newDevice(worker)
    private val clipboard = Clipboard().also { EditField.clipboard = it }
    private var vault: Vault? = null
    /** The open vault's folder, with its encrypted files. */
    private var vaultFolder: VaultFolder? = null
    private var settings = Settings()
    /** F6: which kind of item the list shows; `null`: all. */
    private var typeFilter: ItemKind? = null
    /** Where the file selector opens; it remembers the last folder used. */
    private var lastDir: Path = downloadsOrHome()

    private val window = BasicWindow()
    /** The Trezor in use, for the title; only while a vault is open. */
    private var trezorText = ""
    /** How syncing goes, for the title, while the open vault is synced somewhere. */
    private var syncText = ""
    private var sync: SyncService? = null
    private val search = EditField(TerminalSize(30, 1))
    private val count = Label("")
    /** The list's rows: entries, and files as entries of kind [ItemKind.FILE]. */
    private var shown: List<Entry> = emptyList()
    private val table = ClickableTable("") { showDetails() }

    private val detailTitle = Label("").setForegroundColor(Colors.title).addStyle(SGR.BOLD)
    private val detailUsername = Label("").setForegroundColor(Colors.username)
    private val detailUrl = Label("").setForegroundColor(Colors.url)
    private val detailNote = Label("").setForegroundColor(Colors.note)
    private val detailModified = Label("")
    private val detailVersions = Label("")
    private val detailProtected = Label("")
    private val detailRead = Label("")
    /** The details' row names: they depend on the item's kind. */
    private val leftNames = listOf(Colors.title, Colors.username, Colors.url, Colors.note).map { fieldName("", it) }
    private val rightNames = List(4) { Label("") }
    private val details: Panel
    private val detailsHolder = Panel(LinearLayout(Direction.VERTICAL).setSpacing(0))
    private val frame: FramePanel

    /** The F-key bar, at the bottom (View › Show the F-key bar): built from the command table. */
    private val keyBar = KeyBar(emptyList(), hidden = { dialogOpen() }) // a dialog shows its own keys
    /** The menus, on the top line. */
    private val menuBar: MenuBar = MenuBar { clicked ->
        // The open menu's title clicked again: that click closed it already. Another title: its menu.
        if (clicked != menuBar.open) openMenu(clicked)
    }

    init {
        search.setTextChangeListener { _, _ -> refresh() }
        table.setSelectAction { open() }
        // The selected row keeps the column colors (as its background).
        table.tableCellRenderer = ColoredCellRenderer({ _, column -> columnColors()[column] }, { it == TITLE_COLUMN })
        table.tableHeaderRenderer = object : TableHeaderRenderer<String> {
            override fun getPreferredSize(table: Table<String>, label: String, columnIndex: Int) = TerminalSize(label.length, 1)

            override fun drawHeader(table: Table<String>, label: String, index: Int, textGUIGraphics: TextGUIGraphics) {
                textGUIGraphics.applyThemeStyle(table.themeDefinition.normal)
                    .setForegroundColor(columnColors()[index])
                    .enableModifiers(SGR.BOLD, SGR.UNDERLINE)
                    .putString(0, 0, label)
            }
        }

        fun grid() = Panel(GridLayout(2).setHorizontalSpacing(2).setVerticalSpacing(0))
        // What on the left; when (and how often changed) at the top right. The names follow the kind.
        details = Panel(BorderLayout()).apply {
            addComponent(grid().apply {
                listOf(detailTitle, detailUsername, detailUrl, detailNote).forEachIndexed { i, value ->
                    addComponent(leftNames[i])
                    addComponent(value, GRID_FILL)
                }
            }, BorderLayout.Location.CENTER)
            addComponent(grid().apply {
                listOf(detailModified, detailVersions, detailProtected, detailRead).forEachIndexed { i, value ->
                    addComponent(rightNames[i])
                    addComponent(value, GRID_FILL)
                }
            }, BorderLayout.Location.RIGHT)
        }
        detailsHolder.addComponent(details, FILL)

        val searchRow = Panel(LinearLayout(Direction.HORIZONTAL)).apply {
            addComponent(Label("Search:").setForegroundColor(Colors.heading).addStyle(SGR.BOLD))
            addComponent(search, LinearLayout.createLayoutData(LinearLayout.Alignment.Fill, LinearLayout.GrowPolicy.CanGrow))
            addComponent(count)
        }
        // One frame around search, list and details; neighbouring sections share a single line.
        frame = FramePanel(listOf(frameTitle(), null, "Item"))
            .section(searchRow)
            .section(table, grow = true)
            .section(detailsHolder)
        showTypes()
        window.component = Panel(LinearLayout(Direction.VERTICAL).setSpacing(0)).apply {
            addComponent(menuBar, FILL)
            addComponent(frame, FILL_GROW)
            addComponent(keyBar, FILL) // at the bottom, as in Midnight Commander
        }
        window.setHints(listOf(Window.Hint.FULL_SCREEN, Window.Hint.NO_DECORATIONS))
        window.addWindowListener(object : WindowListenerAdapter() {
            override fun onInput(basePane: Window, keyStroke: KeyStroke, deliverEvent: AtomicBoolean) {
                if (handleKey(keyStroke)) deliverEvent.set(false)
            }

            override fun onResized(window: Window, oldSize: TerminalSize?, newSize: TerminalSize?) {
                refresh()
            }
        })
    }

    fun run() {
        gui.addWindow(window)
        workspace.error?.let { showError(gui, Exception("$it\n\nUsing the default settings; changes aren't saved until the file is fixed.")) }
        settings = workspace.settings
        applySettings()
        clipboard.onCleared = { message("Clipboard cleared") }
        table.takeFocus()
        // A vault named on the command line opens right away; otherwise the vault dialog asks.
        if (selector != null) openFolder(folder, selector) else chooseVault(startup = true)
        refresh()
        gui.waitForWindowToClose(window)
    }

    /** Closes the main window, ending the app; not while a dialog or list is open over it. */
    private fun quit() {
        if (dialogOpen()) return
        window.close()
    }

    /** Whether a dialog or list is open over the main window (messages on the bottom line don't count). */
    private fun dialogOpen() = gui.windows.count { Window.Hint.NO_FOCUS !in it.hints } > 1

    override fun close() {
        stopSync()
        vault?.close()
        device.close()
        clipboard.close()
    }

    /** F9: the settings, and the open vault's name. */
    private fun editSettings(tab: Int = 0) {
        val vault = vault
        val setup = SyncSetup(
            vault?.id, workspace.config.sync,
            chooseFolder = { FolderChooserDialog("Folder to sync to", folder.path).showDialog(it) },
            browse = { g, place -> browse(g, place) },
        )
        val paths = SettingsPaths(workspace.configPath, tpm2.cli.AppLog.file, folder.path)
        val result = SettingsDialog(
            settings, vault?.label, vault?.devices.orEmpty(), setup, paths, tab, canChangeVault = true,
            trezors = { device.connectedTrezors() },
            protectNew = vault?.protectNew ?: true,
            syncOn = vaultFolder?.let { workspace.syncOn(it) } ?: false,
            canImport = vault != null,
        ).showDialog(gui) ?: return
        if (attempt { workspace.saveSettings(result.settings) } == null) return
        if (result.settings != settings) appLog.info { "settings saved: privacy mode ${if (result.settings.privacyMode) "on" else "off"}, generator ${result.settings.generator}" }
        settings = result.settings
        applySettings()
        if (vault != null && result.vaultLabel != null && result.vaultLabel != vault.label) {
            attempt { vault.rename(result.vaultLabel) } ?: return
            updateTitle()
        }
        if (vault != null && result.protectNew != null && result.protectNew != vault.protectNew) {
            attempt { vault.setProtectNew(result.protectNew) } ?: return
        }
        val target = vaultFolder
        if (vault != null && target != null && result.syncOn != null && result.syncOn != workspace.syncOn(target)) {
            attempt { workspace.setSync(vault.id, result.syncOn) } ?: return
            appLog.info { "vault ${vault.id.take(8)}: sync ${if (result.syncOn) "on" else "off"}" }
            stopSync()
            startSync(target, vault) // nothing, if off
        }
        result.sync?.let { targets ->
            if (attempt { workspace.saveSyncTargets(targets) } == null) return
            appLog.info {
                "sync places saved: " + targets.joinToString { t -> "${t.id} (${t.type}, ${t.vaults.size} vaults)" }.ifEmpty { "none" } +
                    (if (result.addedTargets.isEmpty()) "" else "; added ${result.addedTargets.joinToString()}") +
                    (if (result.removedTargets.isEmpty()) "" else "; removed ${result.removedTargets.joinToString { it.id }}")
            }
            result.removedTargets.forEach { runCatching { SyncTargets.tokenFile(it).deleteIfExists() } }
            // Sync where the open vault is synced now.
            val target = vaultFolder
            if (vault != null && target != null) {
                stopSync()
                startSync(target, vault)
            }
            if (result.open == null) fetchVaults(targets.filter { it.id in result.addedTargets })
        }
        message("Settings saved")
        if (result.importNext) return import()
        result.open?.let { openChosen(it) }
        if (result.changeVault) chooseVault()
    }

    /** Opens a vault chosen while browsing a place (it may be in another folder); whether it opened. */
    private fun openChosen(choice: VaultChoice.Open): Boolean {
        val previous = folder
        folder = choice.folder
        if (unlock(choice.vault)) return true
        folder = previous
        return false
    }

    /** Offers the vaults in newly added places that this computer doesn't have yet. */
    private fun fetchVaults(places: List<SyncTarget>) {
        for (place in places) {
            val remote = attempt { worker.run("Looking for vaults in ${place.title}…") { remoteVaults(SyncTargets.provider(place), place.id) } } ?: continue
            val missing = remote.filter { localCopy(it.id) == null }
            if (missing.isEmpty()) continue
            val text = "${place.title} has ${missing.size} vault${if (missing.size == 1) "" else "s"} this computer doesn't have.\n\nSee them, to check one out?"
            if (confirm(gui, "Vaults found", text)) browse(gui, place, remote)?.let { openChosen(it) }
        }
    }

    /** Where vault [id] is on this computer: in the current folder or a recent one; `null` if nowhere. */
    private fun localCopy(id: String): java.nio.file.Path? =
        (listOf(folder.path) + workspace.recentFolders).distinct().firstOrNull { dir ->
            runCatching { AppFolder(dir).vaults().any { it.id == id } }.getOrDefault(false)
        }

    /**
     * Gets a vault from a sync place: chooses the place (if there are several), then lists its
     * vaults to check one out ([browse]) and opens the one chosen. Returns whether it opened.
     */
    private fun getVault(): Boolean {
        val places = workspace.config.sync
        if (places.isEmpty()) {
            if (confirm(gui, "No sync places", "Vaults are got from a sync place (Google Drive, a folder),\nand none is set up yet.\n\nSet one up now (Settings → Sync)?")) {
                editSettings(tab = SettingsDialog.SYNC)
            }
            return false
        }
        val place = places.singleOrNull() ?: ChooseDialog(
            "Get a vault", "Which place to look in?", listOf("Place"), places,
            cells = { listOf(it.title) },
        ).showDialog(gui) ?: return false
        val chosen = browse(gui, place) ?: return false
        return openChosen(chosen)
    }

    /**
     * The vaults in [place] ([known] if already listed), to check out: F2 asks where to keep one on
     * this computer and copies it there. Returns the vault chosen to open.
     */
    private fun browse(gui: WindowBasedTextGUI, place: SyncTarget, known: List<RemoteVault>? = null): VaultChoice.Open? {
        val provider = attempt { SyncTargets.provider(place) } ?: return null
        val remote = known ?: attempt { worker.run("Looking for vaults in ${place.title}…") { remoteVaults(provider, place.id) } } ?: return null
        appLog.info { "browsing ${place.id}: ${remote.size} vaults" }
        return BrowseDialog(
            place.title, remote, ::localCopy,
            checkout = { v -> checkout(gui, place, provider, v) },
            remove = { v ->
                val removed = attempt { worker.run("Removing “${v.label.ifEmpty { v.id.take(8) }}” from ${place.title}…") { provider.remove(v.id) } } != null
                if (removed) appLog.info { "vault ${v.id.take(8)} removed from ${place.id}" }
                removed
            },
            openVault = vault?.id,
        ).showDialog(gui)
    }

    /**
     * Copies vault [v] from [place] into a folder the user chooses, showing how far it is; F10
     * stops it (what was copied so far is removed again). The folder, or `null` if not copied.
     */
    private fun checkout(gui: WindowBasedTextGUI, place: SyncTarget, provider: tpm2.sync.SyncProvider, v: RemoteVault): java.nio.file.Path? {
        val name = v.label.ifEmpty { v.id.take(8) }
        val destination = FolderChooserDialog("Where to keep “$name” on this computer", folder.path).showDialog(gui) ?: return null
        val target = AppFolder(destination)
        val vaultDir = target.vault(v.id).path
        val existed = java.nio.file.Files.exists(vaultDir)
        return try {
            worker.run("Checking out “$name” from ${place.title}…") {
                worker.status("Starting…", cancellable = true)
                cloneVault(
                    target, place.id, provider, v.id,
                    progress = { p ->
                        worker.status(
                            "${p.files} of ${p.totalFiles} files, ${formatSize(p.bytes)} of ${formatSize(p.totalBytes)}",
                            cancellable = true,
                        )
                    },
                    cancelled = { worker.isCancelled },
                )
            }
            appLog.info { "vault ${v.id.take(8)} checked out from ${place.id} into $destination" }
            workspace.setSync(v.id, true) // got from a place: kept in sync with it
            destination
        } catch (e: tpm2.sync.SyncCancelledException) {
            // Half a vault would look like one: away with it (unless it was there before).
            if (!existed) runCatching { vaultDir.toFile().deleteRecursively() }
            appLog.info { "checking out vault ${v.id.take(8)} from ${place.id} cancelled" }
            message("Check-out cancelled")
            null
        } catch (e: Exception) {
            if (!existed) runCatching { vaultDir.toFile().deleteRecursively() }
            showError(gui, e)
            null
        }
    }

    /**
     * The vault dialog: the folder, the vault and the Trezor. Opens, creates or gets the vault
     * chosen; asks again if that fails. Cancelling at [startup] (no vault open yet) quits.
     */
    private fun chooseVault(startup: Boolean = false) {
        while (true) {
            val open = vaultFolder?.id
            val openIn = folder.path.toAbsolutePath().normalize()
            val choice = VaultDialog(
                folder, workspace.recentFolders,
                highlight = { f -> if (f.path.toAbsolutePath().normalize() == openIn && open != null) open else workspace.lastVault(f) },
                trezors = { device.connectedTrezors() },
                cancelLabel = if (startup && vault == null) "Quit" else "Cancel",
            ).showDialog(gui)
            if (choice == null) {
                if (startup && vault == null) window.close()
                return
            }
            appLog.info { "vault dialog: ${choice.javaClass.simpleName.lowercase()} in ${choice.folder.path}" + ((choice as? VaultChoice.Open)?.let { " vault ${it.vault.id.take(8)}" } ?: "") }
            // The open vault itself (not another copy of it, in another folder): nothing to do.
            if (choice is VaultChoice.Open && choice.vault.id == open && choice.folder.path.toAbsolutePath().normalize() == openIn) return
            val previous = folder
            folder = choice.folder
            val done = when (choice) {
                is VaultChoice.Open -> unlock(choice.vault, choice.trezor)
                is VaultChoice.Create -> createVault()
                is VaultChoice.Get -> getVault()
            }
            if (done) return
            folder = previous // nothing opened: the open vault's folder stays
        }
    }

    /**
     * Opens the vault [selector] names in [newFolder] (e.g. --vault, or one just got from a sync
     * place); the vault dialog if it isn't there.
     */
    private fun openFolder(newFolder: AppFolder, selector: String?) {
        val location = try {
            newFolder.locate(selector)
        } catch (e: VaultException) {
            showError(gui, e)
            return chooseVault(startup = vault == null)
        }
        when (location) {
            VaultLocation.None -> chooseVault(startup = vault == null)
            is VaultLocation.Found -> {
                val previous = folder
                folder = newFolder
                if (!unlock(location.folder)) {
                    folder = previous
                    if (vault == null) chooseVault(startup = true)
                }
            }
        }
    }

    /**
     * Opens the vault in [target] (one confirmation on the Trezor), replacing the open one. If
     * opening fails, the open one stays open. Returns whether it opened.
     */
    private fun unlock(target: VaultFolder, trezor: String? = null): Boolean {
        val info = runCatching { target.info() }.getOrNull()
        val name = info?.label?.takeIf { it.isNotEmpty() }?.let { "“$it”" } ?: "the vault"
        while (true) {
            try {
                val (opened, trezor) = worker.run("Unlocking $name…") {
                    if (trezor != null) device.prefer(listOf(trezor)) else chooseDevice(info)
                    folder.open(VaultLocation.Found(target), device) to device.current()
                }
                install(target, opened, trezor)
                return true
            } catch (e: tpm2.trezor.TrezorCancelledException) {
                device.disconnect()
                return false // cancelled on purpose: no error, no "try again?"
            } catch (e: VaultException) {
                if (e !is VaultCryptoException) {
                    showError(gui, e) // e.g. a damaged file: retrying won't help
                    return false
                }
                device.disconnect() // so a retry can use another Trezor, and asks for the passphrase again
                showError(gui, e)
                val retry = if (e is WrongDeviceException) "Connect the right Trezor (or use the right passphrase).\n\nTry again?" else "Try again?"
                if (!confirm(gui, "Vault locked", retry)) return false
            } catch (e: Exception) {
                device.disconnect() // so a retry asks for the passphrase again
                showError(gui, e)
                if (!confirm(gui, "Vault locked", "Try again?")) return false
            }
        }
    }

    /**
     * Makes the session use a Trezor that opens the vault described by [info]: one known to open it
     * if connected; else, with several connected, the first whose seed matches (each may ask for its
     * PIN and passphrase). Runs on the worker thread.
     */
    private fun chooseDevice(info: VaultInfo?) {
        val known = info?.devices?.map { it.id }.orEmpty()
        val connected = device.connectedIds()
        if (info == null || info.seeds.isEmpty() || connected.size <= 1 || connected.any { it in known }) {
            device.prefer(known)
            return
        }
        for (id in connected) {
            device.prefer(listOf(id))
            worker.status("Checking which Trezor opens the vault: ${device.deviceHint()?.let(Vault::describe) ?: id}")
            if (Vault.seedId(device) in info.seeds) return
        }
        throw WrongDeviceException("None of the connected Trezors opens this vault (a different seed or passphrase).", info.devices)
    }

    /** Asks for a name and the Trezor to use, and creates a vault in the current folder. Returns whether it did. */
    private fun createVault(): Boolean {
        val trezors = attempt { worker.run("Looking for Trezors…") { device.connectedDevices() } } ?: return false
        val form = NewVaultDialog(folder.path, trezors).showDialog(gui) ?: return false
        val target = folder
        val (created, trezor) = attempt {
            worker.run("Creating the vault…") {
                form.trezor?.let { device.prefer(listOf(it)) }
                target.createVault(device, form.label) to device.current()
            }
        } ?: return false
        install(target.vault(created.id), created, trezor)
        message("Created the vault${created.label.takeIf { it.isNotEmpty() }?.let { " “$it”" } ?: ""}")
        return true
    }

    /** Makes [opened] the open vault, locking the previous one. */
    private fun install(target: VaultFolder, opened: Vault, trezor: DeviceHint?) {
        lock()
        vault = opened
        vaultFolder = target
        attempt { workspace.opened(folder, opened.id) }
        trezorText = trezor?.let { Vault.describe(it) } ?: ""
        startSync(target, opened)
        search.text = ""
        updateTitle()
        refresh()
        table.takeFocus()
    }

    /** Closes the open vault, wiping its keys. */
    private fun lock() {
        stopSync()
        vault?.let { appLog.info { "vault ${it.id.take(8)} locked (its keys wiped from memory)" } }
        vault?.close()
        vault = null
        vaultFolder = null
        trezorText = ""
        updateTitle()
        refresh()
    }

    private fun handleKey(key: KeyStroke): Boolean {
        val tableFocused = table.isFocused
        // The context menus: Shift+F10 in the list (in a field, the field's own), or a right-click on a row.
        if (key.keyType == KeyType.F10 && key.isShiftDown) {
            if (!tableFocused) return false
            table.selectedOnScreen()?.let { itemMenu(it.withRelative(2, 1)) }
            return true
        }
        if (key is MouseAction && key.actionType == MouseActionType.CLICK_DOWN && key.button == RIGHT_BUTTON) {
            val row = table.rowAt(key.position) ?: return false
            table.takeFocus()
            table.selectedRow = row
            showDetails()
            itemMenu(key.position.withRelativeRow(1))
            return true
        }
        val commandKey = commandKey(key)
        val command = commandKey?.let { Commands.forKey(it, commandState(), inList = tableFocused) }
        val refusal = if (command == null) commandKey?.let { Commands.refusal(it, commandState(), inList = tableFocused) } else null
        when {
            key is MouseAction && (menuBar.handle(key) || keyBar.handle(key) || frame.click(key)) -> {}
            // Alt+letter: a menu.
            key.isAltDown && key.keyType == KeyType.Character && MenuId.entries.any { it.mnemonic == key.character.lowercaseChar() } ->
                openMenu(MenuId.entries.first { it.mnemonic == key.character.lowercaseChar() })
            // A command's key (F-keys, Ctrl+C in the list, Del, Ins…): see the command table.
            command != null -> run(command)
            refusal != null -> message(refusal)
            key.keyType == KeyType.Escape -> {
                if (search.text.isNotEmpty()) search.text = ""
                table.takeFocus()
            }
            search.isFocused && (key.keyType == KeyType.Enter || key.keyType == KeyType.ArrowDown) -> table.takeFocus()
            tableFocused && key.keyType == KeyType.Character && !key.isCtrlDown && !key.isAltDown -> {
                val c = key.character
                if (c == ' ') return false
                if (c != '/') search.text += c
                search.takeFocus()
                search.setCaretPosition(0, search.text.length)
            }
            else -> return false
        }
        return true
    }

    /** What the commands depend on, now. */
    private fun commandState() = CommandState(
        vaultOpen = vault != null,
        selected = selected()?.kind,
        typeFilter = typeFilter,
        syncOn = vaultFolder?.let { workspace.syncOn(it) } ?: false,
        showDetails = settings.showDetails,
        showTime = settings.showTime,
        showKeyBar = settings.showKeyBar,
        privacy = settings.privacyMode,
    )

    /** The F-key bar for the selected item: the enabled commands with an F-key. */
    private fun updateKeyBar() {
        keyBar.keys = Commands.keyBar(commandState()).map { k ->
            Key(KeyType.entries[KeyType.F1.ordinal + k.key.n - 1], k.label) { run(k.command) }.apply { if (k.danger) danger() }
        }
    }

    /** [key] as the command table names keys; `null`: none of its kind. */
    private fun commandKey(key: KeyStroke): tpm2.app.Key? = when {
        key.keyType.ordinal in KeyType.F1.ordinal..KeyType.F19.ordinal -> tpm2.app.Key.F(key.keyType.ordinal - KeyType.F1.ordinal + 1)
        key.isCtrlDown && !key.isAltDown && key.keyType == KeyType.Character -> tpm2.app.Key.Ctrl(key.character.lowercaseChar())
        key.keyType == KeyType.Enter && !key.isCtrlDown && !key.isAltDown -> tpm2.app.Key.Enter
        key.keyType == KeyType.Insert -> tpm2.app.Key.Insert
        key.keyType == KeyType.Delete -> tpm2.app.Key.Delete
        else -> null
    }

    /** Opens [start]'s menu; Left/Right go to the neighbouring ones. */
    private fun openMenu(start: MenuId) {
        if (dialogOpen()) return
        var menu = start
        try {
            while (true) {
                menuBar.open = menu
                val result = MenuPopup(Commands.menu(menu, commandState()).toPopup(), menuBar.columnOf(menu)).choose(gui) ?: return
                when (result) {
                    is MenuPopup.Result.Run -> {
                        menuBar.open = null
                        return run(result.command as CommandId)
                    }
                    is MenuPopup.Result.Move -> menu = MenuId.entries[(menu.ordinal + result.step + MenuId.entries.size) % MenuId.entries.size]
                    is MenuPopup.Result.Open -> menu = result.menu
                }
            }
        } finally {
            menuBar.open = null
        }
    }

    /** The selected item's context menu (the Item menu) at [at] on the screen. */
    private fun itemMenu(at: TerminalPosition) {
        if (dialogOpen() || selected() == null) return
        when (val result = MenuPopup(Commands.menu(MenuId.ITEM, commandState()).toPopup(), at.column, at.row).choose(gui)) {
            is MenuPopup.Result.Run -> run(result.command as CommandId)
            is MenuPopup.Result.Open -> openMenu(result.menu)
            else -> {}
        }
    }

    /** Runs a command from the table: by its key, the menus or the F-key bar. */
    private fun run(id: CommandId) {
        when (id) {
            CommandId.OPEN_VAULT -> chooseVault()
            CommandId.IMPORT -> import()
            CommandId.SYNC_NOW -> sync?.let { it.request(); message("Syncing…") }
            CommandId.LOCK -> lock()
            CommandId.VAULT_SETTINGS -> editSettings(SettingsDialog.VAULT)
            CommandId.QUIT -> quit()
            CommandId.REVEAL -> open()
            CommandId.COPY_PASSWORD -> copy()
            CommandId.EDIT -> edit()
            CommandId.DELETE -> delete()
            CommandId.NEW -> add()
            CommandId.NEW_PASSWORD -> add(ItemKind.LOGIN)
            CommandId.NEW_CARD -> add(ItemKind.CARD)
            CommandId.NEW_SEED -> add(ItemKind.SEED)
            CommandId.NEW_FILE -> add(ItemKind.FILE)
            CommandId.SHOW_ALL -> showType(null)
            CommandId.SHOW_PASSWORDS -> showType(ItemKind.LOGIN)
            CommandId.SHOW_CARDS -> showType(ItemKind.CARD)
            CommandId.SHOW_SEEDS -> showType(ItemKind.SEED)
            CommandId.SHOW_FILES -> showType(ItemKind.FILE)
            CommandId.NEXT_TYPE -> nextType()
            CommandId.SHOW_DETAILS -> changeSettings { it.copy(showDetails = !it.showDetails) }
            CommandId.SHOW_TIME -> changeSettings { it.copy(showTime = !it.showTime) }
            CommandId.SHOW_KEY_BAR -> changeSettings { it.copy(showKeyBar = !it.showKeyBar) }
            CommandId.PRIVACY -> changeSettings { it.copy(privacyMode = !it.privacyMode) }
            CommandId.SETTINGS -> editSettings(SettingsDialog.COMPUTER)
            CommandId.GENERATOR_SETTINGS -> editSettings(SettingsDialog.GENERATOR)
            CommandId.SYNC_PLACES -> editSettings(SettingsDialog.SYNC)
            CommandId.HELP -> showHelp(gui)
            CommandId.ABOUT -> showAbout(gui)
        }
    }

    /** A setting switched from the View menu: saved on this computer and applied. */
    private fun changeSettings(change: (Settings) -> Settings) {
        val changed = change(settings)
        attempt { workspace.saveSettings(changed) } ?: return
        settings = changed
        applySettings()
    }

    /** F6: the next kind of item to show: all, passwords, cards, seeds, files, all again. */
    private fun nextType() {
        val order = listOf(null) + ItemKind.entries
        showType(order[(order.indexOf(typeFilter) + 1) % order.size])
    }

    /** Shows items of [kind] only (`null`: all). */
    private fun showType(kind: ItemKind?) {
        typeFilter = kind
        showTypes()
        refresh()
        table.takeFocus()
    }

    /**
     * The line under the search, like a key in the bar: "F6 type: all | passwords | cards | seeds |
     * files", the type shown highlighted. A click on a type shows it; on "F6 type:", the next one.
     */
    private fun showTypes() {
        fun plain(text: String, bold: Boolean = false, action: (() -> Unit)? = null) =
            FramePanel.Segment(text, Colors.menu, Colors.menuBackground, bold, action)
        val segments = mutableListOf(plain(" "), plain("F6", bold = true) { nextType() }, plain(" type: ") { nextType() })
        (listOf(null) + ItemKind.entries).forEachIndexed { i, kind ->
            if (i > 0) segments += plain(" | ")
            val name = kind?.plural?.lowercase() ?: "all"
            segments += if (kind == typeFilter) FramePanel.Segment(name, Colors.focused, Colors.focusedBackground, bold = true) { showType(kind) }
            else plain(name) { showType(kind) }
        }
        segments += plain(" ")
        frame.setStrip(1, segments)
    }

    /** The app, the vault, its Trezor and how syncing goes, in the frame's top line. */
    private fun frameTitle() = listOfNotNull(
        "Trezor Password Manager",
        vault?.label?.ifEmpty { "Unnamed ${vault?.id?.take(8)}" },
        trezorText.ifEmpty { null },
        syncText.ifEmpty { null },
    ).joinToString(" · ")

    private fun updateTitle() {
        frame.setTitle(0, frameTitle())
    }

    private fun columnColors() = listOf(Colors.date, Colors.hint, Colors.title, Colors.date, Colors.available, Colors.username, Colors.url, Colors.note)

    private fun selected(): Entry? = shown.getOrNull(table.selectedRow)

    private fun selectedFile(): FileEntry? =
        selected()?.takeIf { it.kind == ItemKind.FILE }?.let { e -> vault?.files?.find { it.id == e.id } }

    /** A file as a row of the list. */
    private fun fileItem(f: FileEntry) = Entry(
        f.id, f.name, "", "", f.publicNote, f.added, f.added, versions = 0, kind = ItemKind.FILE,
        fields = mapOf(ItemText.SIZE to formatSize(f.size)),
    )

    private fun refresh() {
        val vault = vault
        val width = gui.screen.terminalSize.columns
        val widths = itemWidths(width)
        if (vault == null) {
            shown = emptyList()
            table.tableModel = TableModel(*ITEM_COLUMNS.mapIndexed { i, name -> fit(name, widths[i]) }.toTypedArray())
            count.text = ""
            showDetails()
            return
        }
        val query = try {
            EntryQuery.parse(search.text)
        } catch (e: IllegalArgumentException) {
            null.also {
                count.text = " ${e.message}"
                count.foregroundColor = TextColor.ANSI.RED
            }
        }
        val previous = shown.getOrNull(table.selectedRow)?.id
        val all = (vault.entries + vault.files.map(::fileItem)).filter { typeFilter == null || it.kind == typeFilter }
        shown = if (query == null) emptyList() else all.filter(query::matches).sortedWith(NEWEST_FIRST)
        if (query != null) countText(shown.size, all.size)
        val model = TableModel<String>(*ITEM_COLUMNS.mapIndexed { i, name -> fit(name, widths[i]) }.toTypedArray())
        for (e in shown) {
            model.addRow(
                listOf(
                    listDate(e.modified), ItemText.type(e.kind), e.title,
                    if (e.kind == ItemKind.FILE) "" else e.versions.toString().padStart(VERSIONS_WIDTH),
                    // P: protected (revealing asks the Trezor); files always ask, so they show nothing.
                    if (e.kind != ItemKind.FILE && e.protected) "✓" else "",
                    ItemText.who(e), ItemText.detail(e), e.publicNote,
                ).mapIndexed { i, cell -> fit(cell, widths[i]) },
            )
        }
        val previousRow = shown.indexOfFirst { it.id == previous }
        table.tableModel = model
        if (model.rowCount > 0) table.selectedRow = previousRow.coerceAtLeast(0)
        showDetails()
    }

    private fun countText(shown: Int, all: Int) {
        count.text = " $shown of $all"
        count.foregroundColor = null
    }

    private fun showDetails() {
        val e = selected()
        val kind = e?.kind
        // The section's line names what's selected: Password, Card, Seed, File.
        if (settings.showDetails) frame.setTitle(2, kind?.title ?: "Item")
        updateKeyBar()
        val left = when (kind) {
            ItemKind.CARD -> listOf("Title", "Holder", "Card", "Note")
            ItemKind.SEED -> listOf("Title", "Wallet", "Seed", "Note")
            ItemKind.FILE -> listOf("Title", "", "Size", "Note")
            else -> listOf("Title", "Username", "URL", "Note")
        }
        val right = if (kind == ItemKind.FILE) listOf("Added", "", "", "") else listOf("Modified", "Versions", "Protected", "Last read")
        left.forEachIndexed { i, name -> leftNames[i].text = name }
        right.forEachIndexed { i, name -> rightNames[i].text = name }
        detailTitle.text = e?.title ?: when {
            vault == null -> "No vault open: Vault › Open or change vault (Alt+V, O) opens one."
            shown.isEmpty() && search.text.isEmpty() && typeFilter == null -> "The vault is empty. Press F7 to add an item."
            shown.isEmpty() && search.text.isEmpty() -> "No ${typeFilter!!.plural.lowercase()} yet. Press F7 to add one, F6 to see the others."
            else -> "Nothing selected."
        }
        detailUsername.text = e?.let(ItemText::who) ?: ""
        detailUrl.text = e?.let(ItemText::detail) ?: ""
        detailNote.text = e?.publicNote?.lines()?.joinToString(" ") ?: ""
        detailModified.text = e?.let { formatTime(it.modified) } ?: ""
        if (kind == ItemKind.FILE) {
            detailVersions.text = ""
            detailProtected.text = ""
            detailRead.text = ""
            return
        }
        detailVersions.text = e?.let { if (it.versions == 1) "1" else "${it.versions} (F2 shows them)" } ?: ""
        detailProtected.text = when (e?.protected) {
            null -> ""
            true -> "yes"
            false -> "no"
        }
        detailRead.text = e?.let { if (it.readAt == 0L) "not recorded" else formatTime(it.readAt) } ?: ""
    }

    /**
     * Splits the width between the columns (the frame takes 2, the gaps 1 each, the scroll bar 1);
     * cells are cut with "…". (Columns that don't fit are dropped whole: with a scroll bar, the last.)
     */
    /** The settings that take effect outside the dialogs: the list's dates, the clipboard, the log. */
    private fun applySettings() {
        clipboard.clearAfterSeconds = settings.clipboardSeconds.toLong()
        // The F-key bar at the bottom, or (View › Show the F-key bar) the list in its room too.
        val main = window.component as Panel
        val barShown = keyBar.parent == main
        if (settings.showKeyBar && !barShown) main.addComponent(keyBar, FILL)
        if (!settings.showKeyBar && barShown) main.removeComponent(keyBar)
        Toast.linesBelow = if (settings.showKeyBar) 1 else 0
        // The details under the list, or (Settings › This computer) the list in their room too.
        val shown = detailsHolder.parent == frame
        if (settings.showDetails && !shown) frame.section(detailsHolder)
        if (!settings.showDetails && shown) {
            frame.removeSection(detailsHolder)
            frame.setTitle(2, null) // else it would land on the bottom line
        }
        tpm2.cli.AppLog.debug(settings.debugLog)
        refresh()
    }

    /** When an entry or file changed, as the list shows it: the day, or (Settings) to the minute. */
    private fun listDate(millis: Long) = if (settings.showTime) formatTime(millis) else formatDate(millis)

    private fun dateWidth() = if (settings.showTime) DATE_TIME_WIDTH else DATE_WIDTH

    private fun itemWidths(width: Int): List<Int> {
        val available = (width - 3 - (ITEM_COLUMNS.size - 1) - dateWidth() - TYPE_WIDTH - VERSIONS_WIDTH - PROTECTED_WIDTH).coerceAtLeast(40)
        val title = available * 22 / 100
        val user = available * 17 / 100
        val detail = available * 34 / 100
        return listOf(dateWidth(), TYPE_WIDTH, title, VERSIONS_WIDTH, PROTECTED_WIDTH, user, detail, available - title - user - detail)
    }

    private fun fit(text: String, width: Int): String {
        val line = text.lines().joinToString(" ")
        return if (line.length <= width) line.padEnd(width) else line.take(width - 1) + "…"
    }

    /** Enter / F2: reveals an entry, or exports a file. */
    private fun open() {
        if (selected()?.kind == ItemKind.FILE) exportFile() else reveal(copy = false)
    }

    /** F3 / Ctrl+C: copies a password or card number; seeds are written down, not copied. */
    private fun copy() {
        when (selected()?.kind) {
            null, ItemKind.FILE -> {}
            ItemKind.SEED -> message("Seeds aren't copied: F2 shows the words to write down.")
            else -> reveal(copy = true)
        }
    }

    private fun reveal(copy: Boolean) {
        val entry = selected() ?: return
        val vault = vault ?: return
        val what = if (entry.kind == ItemKind.CARD) "card number" else "password"
        val doing = if (copy) "Copying the $what of “${entry.title}”…" else "Revealing “${entry.title}”…"
        try {
            revealLoop(entry, vault, doing, copy)
        } finally {
            refresh() // the read time
        }
    }

    /** Reveals [entry] to copy or show it; an unprotected one without the Trezor (its older, protected versions on request). */
    private fun revealLoop(entry: Entry, vault: Vault, doing: String, copy: Boolean) {
        var all = false
        while (true) {
            val revealed = attempt { worker.run(doing) { vault.reveal(entry.id, all) } } ?: return
            revealed.use {
                if (copy) {
                    val card = entry.kind == ItemKind.CARD
                    val secret = it.latest.secret
                    val status = if (card) clipboard.copySecret(secret.fields[ItemFields.NUMBER].orEmpty(), "Card number") else clipboard.copySecret(secret.password)
                    appLog.info { "entry ${entry.id.take(8)}: ${if (card) "card number" else "password"} copied to the clipboard ($status)" }
                    message(status)
                    return
                }
                appLog.info { "entry ${entry.id.take(8)}: shown (${it.versions.size} versions)" }
                when (RevealDialog(entry, it, clipboard, settings, vault.attachedFiles(entry.id), editFile = { file -> editFile(file, fromOwner = true) }).showDialog(gui)) {
                    // F4 there: edit, with the secrets revealed already (no second confirmation).
                    RevealDialog.Next.EDIT -> return edit(entry, already = it)
                    RevealDialog.Next.ALL -> all = true
                    RevealDialog.Next.DELETE -> return remove(entry)
                    null -> return
                }
            }
        }
    }

    /** F7 / Ins: a new item of the kind the list shows, or (showing all) of the kind chosen. */
    private fun add() {
        if (vault == null) return
        typeFilter?.let { add(it) } ?: openMenu(MenuId.NEW)
    }

    /** New › Password, Card, Seed or File. */
    private fun add(kind: ItemKind) {
        if (vault == null) return
        when (kind) {
            ItemKind.LOGIN -> addLogin()
            ItemKind.FILE -> addFile()
            else -> addItem(kind)
        }
    }

    private fun addLogin() {
        val vault = vault ?: return
        val form = EntryDialog(null, settings, protectNew = vault.protectNew).showDialog(gui) ?: return
        val entry = attempt {
            worker.run("Saving “${form.title}”…") {
                vault.add(
                    form.title, form.username, form.url, Secret(form.password!!, form.secretNote ?: "", form.totp.orEmpty()), form.publicNote,
                    protected = form.protect,
                )
            }
        } ?: return
        select(entry.id)
    }

    /** A new card or seed. */
    private fun addItem(kind: ItemKind) {
        val vault = vault ?: return
        val dialog = if (kind == ItemKind.CARD) CardDialog(null, null, settings, vault.protectNew) else SeedDialog(null, null, settings)
        val form = dialog.showDialog(gui) ?: return
        val entry = attempt {
            worker.run("Saving “${form.title}”…") {
                vault.add(
                    form.title, "", "", Secret("", form.secretNote, fields = form.secretFields), form.publicNote,
                    protected = form.protect, kind = kind, fields = form.fields,
                )
            }
        } ?: return
        select(entry.id)
    }

    /** Shows the item [id] selected, the search cleared (and the type, if it hides it). */
    private fun select(id: String) {
        search.text = ""
        refresh()
        if (shown.none { it.id == id }) {
            typeFilter = null
            showTypes()
            refresh()
        }
        table.selectedRow = shown.indexOfFirst { it.id == id }.coerceAtLeast(0)
        showDetails()
    }

    /** F4: edits [entry] (the selected item); [already] revealed (the caller closes it): its secrets open right away. */
    private fun edit(entry: Entry? = selected(), already: Revealed? = null) {
        entry ?: return
        when (entry.kind) {
            ItemKind.LOGIN -> editLogin(entry, already)
            ItemKind.FILE -> editFile()
            else -> editItem(entry, already)
        }
    }

    private fun editLogin(entry: Entry, already: Revealed?) {
        val vault = vault ?: return
        var revealed: Revealed? = null
        try {
            val revealSecret = {
                already ?: revealed ?: attempt { worker.run("Revealing “${entry.title}”…") { vault.reveal(entry.id, all = false) } }?.also { revealed = it }
            }
            val (hasNote, hasTotp) = attempt { worker.run("Opening “${entry.title}”…") { vault.hasSecretNote(entry.id) to vault.hasTotp(entry.id) } } ?: return
            // An unprotected entry's secrets open right away: revealing them asks nothing.
            val dialog = EntryDialog(
                entry, settings, revealSecret, hasNote, hasTotp,
                revealNow = already != null || !entry.protected,
                revealMasked = already == null,
                attachedFiles = vault.attachedFiles(entry.id),
                attachFile = { attachFile(entry) },
                editFile = { file -> editFile(file, fromOwner = true) },
            )
            val form = dialog.showDialog(gui) ?: return if (dialog.deleteRequested) remove(entry) else Unit
            attempt {
                worker.run("Saving “${form.title}”…") {
                    vault.edit(
                        entry.id, form.title, form.username, form.url, form.password, form.secretNote, form.publicNote,
                        revealed = revealed ?: already,
                        totp = form.totp,
                        protected = form.protect,
                    )
                }
            }
        } finally {
            revealed?.close()
        }
        refresh()
    }

    /** A card or seed: revealed first (one confirmation, if protected), then the form with everything filled in. */
    private fun editItem(entry: Entry, already: Revealed?) {
        val vault = vault ?: return
        val revealed = already ?: attempt { worker.run("Revealing “${entry.title}”…") { vault.reveal(entry.id, all = false) } } ?: return
        try {
            val secret = revealed.latest.secret
            val dialog = if (entry.kind == ItemKind.CARD) CardDialog(entry, secret, settings, vault.protectNew) else SeedDialog(entry, secret, settings)
            val form = dialog.showDialog(gui) ?: return if (dialog.deleteRequested) remove(entry) else Unit
            attempt {
                worker.run("Saving “${form.title}”…") {
                    vault.edit(
                        entry.id, title = form.title, note = form.secretNote, publicNote = form.publicNote, revealed = revealed,
                        protected = form.protect, fields = form.fields, secretFields = form.secretFields,
                    )
                }
            }
        } finally {
            if (already == null) revealed.close()
        }
        refresh()
    }

    /** Imports an export from another password manager: new entries are added, changed ones get a new version. */
    private fun import() {
        val vault = vault ?: return
        val file = FileChooserDialog(
            "Import from Bitwarden", downloadsOrHome(),
            hintText = "In Bitwarden: File › Export vault, as .json (not the encrypted one) or .csv.",
        ).showDialog(gui) ?: return
        val result = attempt { BitwardenImport.parse(file.readText(), file.fileName.toString()) } ?: return
        if (result.entries.isEmpty()) {
            showError(gui, IllegalArgumentException("$file contains no entries to import."))
            return
        }
        val plan = attempt { worker.run("Comparing ${result.entries.size} entries with the vault…") { vault.planImport(result.entries) } } ?: return
        appLog.info { "import from a Bitwarden export: ${result.entries.size} entries read, ${result.skipped.size} skipped; plan: ${plan.added} new, ${plan.updated} updated, ${plan.unchanged} unchanged" }
        if (ImportPlanDialog(plan, result.skipped).showDialog(gui) != true) return appLog.info { "import cancelled" }
        if (plan.added + plan.updated > 0) {
            val total = plan.items.size
            attempt {
                worker.run("Importing…") { vault.applyImport(plan) { done -> worker.status("$done of $total") } }
            } ?: return
            search.text = ""
            refresh()
        }
        appLog.info { "imported: ${plan.added} new, ${plan.updated} updated" }
        message("Imported: ${plan.added} new, ${plan.updated} updated, ${plan.unchanged} unchanged")
        if (confirm(gui, "Delete the export?", "The export holds all your passwords unencrypted.\nDelete it now?\n\n$file")) {
            attempt { java.nio.file.Files.delete(file) }?.also { appLog.info { "the Bitwarden export was deleted" } }
        }
    }

    private fun delete() {
        val entry = selected() ?: return
        if (entry.kind == ItemKind.FILE) return deleteFile()
        if (confirmDeleteEntry(gui, entry)) remove(entry)
    }

    /** Deletes [entry] (asked already). */
    private fun remove(entry: Entry) {
        val vault = vault ?: return
        attempt { vault.remove(entry.id) }?.also { appLog.info { "entry ${entry.id.take(8)}: deleted" } }
        refresh()
    }

    /** New › File: encrypts a file into the vault folder. The original stays where it is. */
    private fun addFile() {
        val vault = vault ?: return
        val source = FileChooserDialog("Encrypt a file", lastDir).showDialog(gui) ?: return
        lastDir = source.parent ?: lastDir
        val total = runCatching { source.fileSize() }.getOrDefault(0)
        val file = attempt {
            worker.run("Encrypting “${source.fileName}”…") { vault.importFile(vaultFolder!!, source, progress = progress(total)) }
        } ?: return
        select(file.id)
        message("Encrypted “${file.name}”; the original is still at ${shortPath(source, 40)}")
    }

    /** F7 in the edit window: encrypts a file into the vault, attached to [entry]. The original stays where it is. */
    private fun attachFile(entry: Entry): FileEntry? {
        val vault = vault ?: return null
        val source = FileChooserDialog("Attach a file to “${entry.title}”", lastDir).showDialog(gui) ?: return null
        lastDir = source.parent ?: lastDir
        val total = runCatching { source.fileSize() }.getOrDefault(0)
        val file = attempt {
            worker.run("Encrypting “${source.fileName}”…") { vault.importFile(vaultFolder!!, source, entryId = entry.id, progress = progress(total)) }
        } ?: return null
        appLog.info { "entry ${entry.id.take(8)}: file ${file.id.take(8)} attached" }
        return file
    }

    /**
     * The file window: name and note, export, import again, restore, delete. Returns what changed:
     * the file as it is now (imported again: a new ID), or that it was deleted; `null`: nothing.
     */
    private fun editFile(file: FileEntry, fromOwner: Boolean = false): FileChange? {
        val vault = vault ?: return null
        val folder = vaultFolder ?: return null
        val ops = object : FileOps {
            override fun owner(file: FileEntry) = file.entryId?.let { id -> vault.entries.find { it.id == id } }?.title

            override fun showOwner(file: FileEntry) {
                val entry = file.entryId?.let { id -> vault.entries.find { it.id == id } } ?: return
                try {
                    revealLoop(entry, vault, "Revealing “${entry.title}”…", copy = false)
                } finally {
                    refresh() // the read time
                }
            }

            override fun status(file: FileEntry) = fileStatus(file)

            override fun export(file: FileEntry) = exportFile(file)

            override fun reimport(file: FileEntry, fromPlace: Boolean): FileEntry? {
                val source = if (fromPlace) null else {
                    val start = file.path?.let { Path(it).parent }?.takeIf { it.isDirectory() } ?: lastDir
                    FileChooserDialog("Import “${file.name}” again", start).showDialog(gui)?.also { lastDir = it.parent ?: lastDir } ?: return null
                }
                val size = (source ?: file.path?.let { Path(it) })?.let { runCatching { it.fileSize() }.getOrNull() } ?: 0
                val new = attempt {
                    worker.run("Encrypting “${file.name}”…") { vault.reimportFile(folder, file.id, source, progress(size)) }
                } ?: return null
                appLog.info { "file ${file.id.take(8)}: imported again as ${new.id.take(8)}" }
                return new
            }

            override fun restore(file: FileEntry, status: FileStatus): Unit? {
                val path = file.path ?: return null
                if (status == FileStatus.CHANGED &&
                    !confirm(gui, "Restore?", "${shortPath(Path(path), 50)} changed since it was imported.\nReplace it with the vault's?")
                ) return null
                attempt { worker.run("Decrypting “${file.name}”…") { vault.restoreFile(folder, file.id, progress(file.size)) } } ?: return null
                appLog.info { "file ${file.id.take(8)} restored to where it came from" }
                message("Restored to ${shortPath(Path(path), 50)}")
                return Unit
            }
        }
        val dialog = FileDialog(file, ops, ownerButton = !fromOwner)
        val form = dialog.showDialog(gui)
        val now = dialog.file
        val imported = now.takeIf { it != file }?.let { FileChange.Saved(it) }
        if (dialog.deleteRequested) {
            attempt { vault.deleteFile(folder, now.id) } ?: return imported
            appLog.info { "file ${now.id.take(8)}: deleted" }
            return FileChange.Deleted
        }
        if (form == null) return imported
        val (name, note) = form
        return attempt { worker.run("Saving “$name”…") { vault.editFile(now.id, name, note) } }?.let { FileChange.Saved(it) } ?: imported
    }

    /** F2 / Enter on a file: decrypts the file to a chosen place (confirm on the Trezor). */
    private fun exportFile(file: FileEntry? = selectedFile()): Unit? {
        val vault = vault ?: return null
        file ?: return null
        // Suggested: the file's own name (where it came from), not its title.
        val fileName = file.path?.let { Path(it).fileName?.toString() } ?: file.name
        val target = FileChooserDialog("Export “${file.name}”", lastDir, save = true, suggestedName = fileName).showDialog(gui) ?: return null
        lastDir = target.parent ?: lastDir
        attempt {
            worker.run("Decrypting “${file.name}”…") { vault.exportFile(vaultFolder!!, file.id, target, progress(file.size)) }
        } ?: return null
        appLog.info { "file ${file.id.take(8)} decrypted to a file (${file.size} B)" }
        appLog.debug { "file ${file.id.take(8)} decrypted to $target" }
        message("Saved to ${shortPath(target, 50)}")
        return Unit
    }

    private fun editFile() {
        val file = selectedFile() ?: return
        val change = editFile(file)
        refresh()
        if (change is FileChange.Saved) select(change.file.id)
    }

    private fun deleteFile() {
        val vault = vault ?: return
        val file = selectedFile() ?: return
        if (!confirmDelete(gui, "Delete", "Delete the encrypted “${file.name}”?\nThis cannot be undone.")) return
        attempt { vault.deleteFile(vaultFolder!!, file.id) }
        refresh()
    }

    /** Progress for the busy window, updated at most once per percent. */
    private fun progress(total: Long): (Long) -> Unit {
        var shownPercent = -1
        return { done ->
            if (worker.isCancelled) throw OperationCancelledException()
            val percent = if (total <= 0) 100 else (done * 100 / total).toInt()
            if (percent != shownPercent) {
                shownPercent = percent
                worker.status("$percent %  (${formatSize(done)} of ${formatSize(total)})", cancellable = true)
            }
        }
    }

    /**
     * Syncs [opened] in the background while it's open, if it's synced anywhere: right after every
     * change, and every minute to pick up changes made elsewhere.
     */
    private fun startSync(target: VaultFolder, opened: Vault) {
        if (workspace.syncTargets(target).isEmpty()) return
        syncText = "⇅ …"
        updateTitle()
        lateinit var service: SyncService
        service = SyncService(
            target, { workspace.syncTargets(target) },
            onStart = { gui.guiThread.invokeLater { if (service === sync) frame.footer = SYNCING } },
        ) { results ->
            gui.guiThread.invokeLater { synced(service, results) }
        }
        sync = service
        opened.onCommit = { service.request() }
        service.start()
    }

    private fun stopSync() {
        val service = sync ?: return
        sync = null
        vault?.onCommit = null
        frame.footer = null
        syncText = ""
        updateTitle()
        service.close() // pushes a change still waiting
    }

    /** After a sync (on the GUI thread): shows what came in, squashes now and then, and the status. */
    private fun synced(service: SyncService, results: List<TargetResult>) {
        if (service !== sync) return // the vault was locked meanwhile
        frame.footer = null
        val vault = vault ?: return
        val folder = vaultFolder ?: return
        val changed = runCatching { vault.refresh() }.getOrDefault(false)
        if (changed) {
            runCatching { vault.deleteRemovedFiles(folder) }
            updateTitle()
            refresh()
        }
        if (vault.squashDue && service.lock.tryLock()) {
            try {
                if (runCatching { vault.squash() }.getOrDefault(false)) service.request()
            } finally {
                service.lock.unlock()
            }
        }
        val failed = results.filter { it.error != null }
        if (failed.isEmpty()) {
            syncText = "⇅ " + java.time.LocalTime.now().format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"))
            updateTitle()
        } else {
            val first = failed.first()
            syncText = "⇅ ${first.target.id}: " + (if (first.error is SignInRequiredException) "sign in (Settings › Sync)" else "failed")
            updateTitle()
            if (changed.not()) message("Sync with ${first.target.title}: ${first.error?.message ?: first.error?.javaClass?.simpleName}", error = true)
        }
    }

    /** Feedback on the bottom line, fading (and in the log). */
    private fun message(text: String, error: Boolean = false) = Toast.show(gui, text, error)

    /** Runs [block], showing any error in a dialog; returns `null` on error. */
    private fun <T> attempt(block: () -> T): T? =
        try {
            block()
        } catch (e: Exception) {
            showError(gui, e)
            null
        }

    private companion object {
        val ITEM_COLUMNS = arrayOf("Modified", "Type", "Title", "Ver", "P", "Username", "URL, details", "Note")
        const val TITLE_COLUMN = 2
        const val TYPE_WIDTH = 4
        const val DATE_WIDTH = 10 // yyyy-MM-dd
        const val DATE_TIME_WIDTH = 16 // yyyy-MM-dd HH:mm
        const val SYNCING = " ⇅ Syncing… "
        /** The number of versions, right-aligned under "Ver". */
        const val VERSIONS_WIDTH = 3
        /** "P": a tick for a protected item. */
        const val PROTECTED_WIDTH = 1
    }
}
