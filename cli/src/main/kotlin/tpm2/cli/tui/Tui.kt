package tpm2.cli.tui

import tpm2.app.ItemText
import tpm2.app.askingPassphrase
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
import tpm2.app.AppSession
import tpm2.app.AppPorts
import tpm2.app.EntryFormModel
import tpm2.app.FileScreenModel
import tpm2.app.FolderLocations
import tpm2.app.VaultChoiceModel
import tpm2.app.BrowseModel
import tpm2.app.NewVaultModel
import tpm2.app.VaultEntry
import tpm2.app.ComputerConfig
import tpm2.app.ComputerSettingsModel
import tpm2.app.GeneratorSettingsModel
import tpm2.app.SettingsPage
import tpm2.app.SyncPlacesModel
import tpm2.app.VaultSettingsModel
import tpm2.app.RevealModel
import tpm2.app.CardFormModel
import tpm2.app.ItemFormModel
import tpm2.app.SeedFormModel
import tpm2.app.DesktopFiles
import tpm2.app.ItemChanges
import tpm2.app.NewItem
import tpm2.app.CancelledException
import tpm2.app.FolderVault
import tpm2.app.UiThread
import tpm2.app.FolderFiles
import kotlinx.coroutines.runBlocking
import tpm2.app.ConnectedTrezor
import tpm2.app.FilePicker
import tpm2.app.Notices
import tpm2.app.SessionDevice
import tpm2.app.SystemClipboard
import tpm2.app.UsbDevice
import tpm2.sync.SignInRequiredException
import tpm2.sync.TargetResult
import tpm2.cli.Target
import tpm2.app.Workspace
import tpm2.app.ItemDetails
import tpm2.app.ListColumns
import tpm2.app.formatDate
import tpm2.app.formatTime
import tpm2.app.asComputerConfig
import tpm2.app.asBrowserLinks
import tpm2.vault.*
import tpm2.vault.importer.BitwardenImport
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.io.path.exists
import kotlin.io.path.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.fileSize
import kotlin.io.path.readText


/** Runs the full-screen interface until the user quits, starting with [target]'s folder and vault. */
fun runTui(target: Target) = runTui(target) { worker ->
    TuiPrompts(worker).let { UsbDevice(it.askingPassphrase { target.workspace.settings.askPassphrase }, it) }
}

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
    private val clipboard = SystemClipboard().also { EditField.clipboard = it }
    /** Choosing files and the fading messages, as the core's ports. */
    private val files: FilePicker = TuiFilePicker(gui)
    private val notices: Notices = TuiNotices(gui)
    /** The app without its UI: the open vault, the list as shown, what's done with them; this draws it. */
    private val session = AppSession(AppPorts(
        TuiTasks(worker), notices, clipboard, device, TuiPrompts(worker), TuiQuestions(gui),
        // What the session learns in the background (a sync) is handled on the GUI thread, then drawn.
        object : UiThread {
            override fun post(block: () -> Unit) = gui.guiThread.invokeLater { block(); updateTitle(); drawList() }
        },
        DesktopFiles(),
    ))

    /** Runs one of the session's actions from the GUI thread (its blocking work runs in the busy window). */
    private fun <T> act(action: suspend AppSession.() -> T): T = runBlocking { session.action() }
    private val vault: Vault? get() = session.vault
    /** The open vault's folder, with its encrypted files. */
    private var vaultFolder: VaultFolder? = null
    private var settings = Settings()
    /** F6: which kind of item the list shows; `null`: all. */
    private val typeFilter: ItemKind? get() = session.list.value.typeFilter
    /** Where the file selector opens; it remembers the last folder used. */
    private var lastDir: Path = downloadsOrHome()

    private val window = BasicWindow()
    private val search = EditField(TerminalSize(30, 1))
    private val count = Label("")
    /** The list's rows: entries, and files as entries of kind [ItemKind.FILE]. */
    private val shown: List<Entry> get() = session.list.value.items
    private val table = ClickableTable("") { moved() }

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
        search.setTextChangeListener { _, _ -> session.search(search.text); drawList() }
        table.setSelectAction { open() }
        // A click on a heading sorts by that column; another, the other way round.
        table.onHeaderClick = { x ->
            var left = 0
            val widths = itemWidths(gui.screen.terminalSize.columns)
            val column = widths.indexOfFirst { w -> (x < left + w + 1).also { left += w + 1 } }
            if (column >= 0) {
                session.sortBy(column)
                drawList()
            }
        }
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
        browserSocket?.close()
        session.lock()
        device.close()
        clipboard.close()
    }

    /** This computer's settings and places, as the core's settings windows reach them. */
    private val config: ComputerConfig = workspace.asComputerConfig { vaultFolder }

    /** A settings window: the vault's (Vault › Vault settings) or this computer's (Tools; F9 is This computer). */
    private fun editSettings(page: SettingsPage = SettingsPage.COMPUTER) {
        val paths = SettingsPaths(workspace.configPath, tpm2.app.AppLog.file, folder.path)
        when (page) {
            SettingsPage.VAULT -> {
                val connected = if (vault != null) attempt { device.connectedTrezors() }.orEmpty() else emptyList()
                val model = VaultSettingsModel(session, config, connected, canImport = vault != null, canChangeVault = true)
                VaultSettingsDialog(model, paths).showDialog(gui)
                if (!model.state.value.done) return
                message("Settings saved")
                updateTitle()
                drawList()
                when (model.state.value.next) {
                    VaultSettingsModel.Next.IMPORT -> import()
                    VaultSettingsModel.Next.CHANGE_VAULT -> chooseVault()
                    null -> {}
                }
            }
            SettingsPage.COMPUTER, SettingsPage.GENERATOR -> {
                val saved = if (page == SettingsPage.COMPUTER) {
                    val model = ComputerSettingsModel(config)
                    ComputerSettingsDialog(model, paths).showDialog(gui)
                    model.state.value.done
                } else {
                    val model = GeneratorSettingsModel(config)
                    GeneratorSettingsDialog(model).showDialog(gui)
                    model.state.value.done
                }
                if (!saved) return
                settings = workspace.settings
                appLog.info { "settings saved: privacy mode ${if (settings.privacyMode) "on" else "off"}, generator ${settings.generator}" }
                applySettings()
                message("Settings saved")
            }
            SettingsPage.SYNC -> {
                val setup = SyncSetup(
                    vault?.id, workspace.config.sync,
                    chooseFolder = { files.folder("Folder to sync to", folder.path.toString())?.let(::Path) },
                    browse = { g, place -> browse(g, place) },
                )
                val model = SyncPlacesModel(config, SetupPlaces(setup))
                val dialog = SyncPlacesDialog(model, setup)
                dialog.showDialog(gui)
                if (!model.state.value.done) return
                // Sync where the open vault is synced now.
                session.restartSync()
                message("Settings saved")
                val open = dialog.open
                if (open == null) fetchVaults(model.addedPlaces) else openChosen(open)
            }
        }
    }

    /** Opens a vault chosen while browsing a place (it may be in another folder); whether it opened. */
    private fun openChosen(choice: VaultChoice.Open): Boolean {
        val previous = folder
        folder = choice.folder
        if (unlock(choice.vault)) return true
        folder = previous
        return false
    }

    /** Getting vaults from sync places: listing one, checking out, removing. */
    private val placeVaults by lazy { tpm2.app.PlaceVaults(workspace, TuiTasks(worker), TuiPrompts(worker), notices) }

    /** Offers the vaults in newly added places that this computer doesn't have yet. */
    private fun fetchVaults(places: List<SyncTarget>) {
        for (place in places) {
            val listing = act { placeVaults.list(place) } ?: continue
            val missing = placeVaults.notHere(listing, folder.path)
            if (missing.isEmpty()) continue
            val text = "${place.title} has ${missing.size} vault${if (missing.size == 1) "" else "s"} this computer doesn't have.\n\nSee them, to check one out?"
            if (confirm(gui, "Vaults found", text)) browse(gui, place, listing)?.let { openChosen(it) }
        }
    }

    /**
     * Gets a vault from a sync place: chooses the place (if there are several), then lists its
     * vaults to check one out ([browse]) and opens the one chosen. Returns whether it opened.
     */
    private fun getVault(): Boolean {
        val places = workspace.config.sync
        if (places.isEmpty()) {
            if (confirm(gui, "No sync places", "Vaults are got from a sync place (Google Drive, a folder),\nand none is set up yet.\n\nSet one up now (Settings → Sync)?")) {
                editSettings(SettingsPage.SYNC)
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
    private fun browse(gui: WindowBasedTextGUI, place: SyncTarget, known: tpm2.app.PlaceVaults.Listing? = null): VaultChoice.Open? {
        val listing = known ?: act { placeVaults.list(place) } ?: return null
        val model = BrowseModel(
            place.title, listing.entries,
            localCopy = { id -> placeVaults.localCopy(id, folder.path)?.toString() }, openVault = vault?.id,
        )
        return BrowseDialog(
            model,
            checkout = { v ->
                val name = v.label.ifEmpty { v.id.take(8) }
                files.folder("Where to keep “$name” on this computer", folder.path.toString())?.let(::Path)
                    ?.takeIf { dir -> act { placeVaults.checkOut(listing, v.id, dir) } }
            },
            remove = { v -> act { placeVaults.remove(listing, v.id) } },
        ).showDialog(gui)
    }

    /**
     * The vault dialog: the folder, the vault and the Trezor. Opens, creates or gets the vault
     * chosen; asks again if that fails. Cancelling at [startup] (no vault open yet) quits.
     */
    private fun chooseVault(startup: Boolean = false) {
        while (true) {
            val open = vaultFolder?.id
            val openIn = folder.path.toAbsolutePath().normalize()
            val choice = VaultDialog(VaultChoiceModel(
                FolderLocations(), openIn.toString(), workspace.recentFolders.map { it.toAbsolutePath().normalize().toString() },
                highlight = { f -> if (Path(f) == openIn && open != null) open else workspace.lastVault(AppFolder(Path(f))) },
                trezors = { device.connectedTrezors() },
                cancelLabel = if (startup && vault == null) "Quit" else "Cancel",
                clearRecent = { workspace.clearRecent(AppFolder(openIn)).map { it.toAbsolutePath().normalize().toString() } },
            )).showDialog(gui)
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
        val source = FolderVault(target, folder) { workspace.syncTargets(target) }
        if (!act { unlock(source, trezor) }) return false
        opened(target)
        return true
    }

    /** Asks for a name and the Trezor to use, and creates a vault in the current folder. Returns whether it did. */
    private fun createVault(): Boolean {
        val trezors = attempt { worker.run("Looking for Trezors…") { device.connectedDevices() } } ?: return false
        val form = NewVaultModel(trezors)
        NewVaultDialog(form, folder.path).showDialog(gui)
        if (!form.state.value.done) return false
        val target = folder
        if (!act { create(form.label, form.trezorId, FolderVault.maker(target) { workspace.syncTargets(it) }) }) return false
        opened(target.vault(vault!!.id))
        return true
    }

    /** The session opened the vault in [target]: remembered, and shown. */
    private fun opened(target: VaultFolder) {
        vaultFolder = target
        attempt { workspace.opened(folder, target.id) }
        search.text = ""
        updateTitle()
        drawList()
        table.takeFocus()
    }

    /** Closes the open vault, wiping its keys. */
    private fun lock() {
        session.lock()
        vaultFolder = null
        updateTitle()
        drawList()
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
        // Shift+arrows (Home, End, PgUp, PgDn): the rows passed marked, from where the selection was.
        if (tableFocused && key !is MouseAction && key.isShiftDown && key.keyType in RANGE_KEYS) {
            markRange(key.keyType)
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
        listDate = settings.listDate,
        showKeyBar = settings.showKeyBar,
        privacy = settings.privacyMode,
        marked = session.list.value.marked.size,
        selectedMarked = selected()?.id in session.list.value.marked,
        allMarked = session.list.value.let { it.items.isNotEmpty() && it.marked.size == it.items.size },
        trash = session.list.value.trash,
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
            CommandId.IMPORT_BITWARDEN, CommandId.IMPORT_FIREFOX, CommandId.IMPORT_CHROME -> import(Commands.importSource(id)!!)
            CommandId.SHOW_LOG -> TextViewDialog(tpm2.app.TextViewModel.ofLog(tpm2.app.AppLog.file.toString(), { tpm2.app.AppLog.file.readText() })).showDialog(gui)
            CommandId.SAVE_AS -> saveAs()
            CommandId.MERGE -> merge()
            CommandId.SYNC_NOW -> session.syncNow()
            CommandId.LOCK -> lock()
            CommandId.VAULT_SETTINGS -> editSettings(SettingsPage.VAULT)
            CommandId.QUIT -> quit()
            CommandId.REVEAL -> open()
            CommandId.EXPORT_FILE -> exportFile()
            CommandId.COPY_PASSWORD -> copy()
            CommandId.COPY_USERNAME -> selected()?.let { session.copyUsername(it.id) }
            CommandId.EDIT -> edit()
            CommandId.DELETE -> delete()
            CommandId.RESTORE -> restore()
            CommandId.EMPTY_TRASH -> emptyTrash()
            CommandId.SHOW_TRASH -> {
                session.showTrash(!session.list.value.trash)
                showTypes()
                drawList()
            }
            CommandId.SELECT -> selected()?.let { e ->
                session.toggleMark(e.id)
                // On to the next row, as in Midnight Commander: Ins Ins Ins marks a run.
                val next = (table.selectedRow + 1).coerceAtMost(table.tableModel.rowCount - 1)
                drawList()
                if (next >= 0) table.selectedRow = next
                moved()
            }
            CommandId.SELECT_ALL -> {
                session.markAll()
                drawList()
            }
            CommandId.SELECT_NONE -> {
                session.clearMarks()
                drawList()
            }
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
            CommandId.DATE_MODIFIED, CommandId.DATE_USED, CommandId.DATE_CREATED ->
                changeSettings { it.copy(listDate = Commands.dateOf(id)!!) }
            CommandId.SHOW_KEY_BAR -> changeSettings { it.copy(showKeyBar = !it.showKeyBar) }
            CommandId.PRIVACY -> changeSettings { it.copy(privacyMode = !it.privacyMode) }
            CommandId.SETTINGS -> editSettings(SettingsPage.COMPUTER)
            CommandId.GENERATOR_SETTINGS -> editSettings(SettingsPage.GENERATOR)
            CommandId.SYNC_PLACES -> editSettings(SettingsPage.SYNC)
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
        session.nextType()
        showTypes()
        drawList()
        table.takeFocus()
    }

    /** Shows items of [kind] only (`null`: all). */
    private fun showType(kind: ItemKind?) {
        session.showType(kind)
        showTypes()
        drawList()
        table.takeFocus()
    }

    /**
     * The line under the search, like a key in the bar: "F6 type: all | passwords | cards | seeds |
     * files", the type shown highlighted. A click on a type shows it; on "F6 type:", the next one.
     */
    private fun showTypes() {
        fun plain(text: String, bold: Boolean = false, action: (() -> Unit)? = null) =
            FramePanel.Segment(text, Colors.menu, Colors.menuBackground, bold, action)
        // The trash shown: said first (View › Show trash again shows the items).
        val segments = mutableListOf(plain(" "))
        if (session.list.value.trash) {
            segments += FramePanel.Segment("Trash", Colors.focused, Colors.focusedBackground, bold = true) { run(CommandId.SHOW_TRASH) }
            segments += plain("  ")
        }
        segments += listOf(plain("F6", bold = true) { nextType() }, plain(" type: ") { nextType() })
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
        session.opened.value.let { o -> if (!o.open) null else o.label.ifEmpty { "Unnamed ${o.id?.take(8)}" } },
        session.opened.value.trezor.ifEmpty { null },
        session.opened.value.sync.ifEmpty { null },
    ).joinToString(" · ")

    /** The frame's top line, and on its bottom line whether a sync runs. */
    private fun updateTitle() {
        frame.setTitle(0, frameTitle())
        frame.footer = if (session.opened.value.syncing) SYNCING else null
    }

    private fun columnColors() = listOf(Colors.date, Colors.hint, Colors.title, Colors.date, Colors.available, Colors.username, Colors.url, Colors.note)

    private fun selected(): Entry? = session.list.value.selected

    /** The list's selection moved (keys, the mouse): the session follows, then the details. */
    private fun moved() {
        session.endRange() // without Shift: the next range starts here
        session.select(shown.getOrNull(table.selectedRow)?.id)
        showDetails()
    }

    /** Shift+[key]: the selection moves, marking the rows from where the range started to it. */
    private fun markRange(key: KeyType) {
        val rows = table.tableModel.rowCount
        if (rows == 0) return
        val at = table.selectedRow.coerceAtLeast(0)
        val page = (table.size.rows - 2).coerceAtLeast(1)
        val to = when (key) {
            KeyType.ArrowUp -> at - 1
            KeyType.ArrowDown -> at + 1
            KeyType.PageUp -> at - page
            KeyType.PageDown -> at + page
            KeyType.Home -> 0
            else -> rows - 1
        }.coerceIn(0, rows - 1)
        val id = shown.getOrNull(to)?.id ?: return
        session.markRange(selected()?.id, id)
        session.select(id)
        drawList()
    }

    private fun selectedFile(): FileEntry? =
        selected()?.takeIf { it.kind == ItemKind.FILE }?.let { e -> vault?.files?.find { it.id == e.id } }

    /** The vault changed (or the screen did): the list again from the session, then drawn. */
    private fun refresh() {
        session.refresh()
        drawList()
    }

    /** Draws the session's list: the rows, the count, the selection, the details. */
    private fun drawList() {
        val list = session.list.value
        val widths = itemWidths(gui.screen.terminalSize.columns)
        count.text = list.countText.takeIf { it.isNotEmpty() }?.let { " $it" } ?: ""
        count.foregroundColor = if (list.searchError != null) TextColor.ANSI.RED else null
        // The column sorted by: ▲ (A to Z, the oldest, the fewest first) or ▼ on its heading.
        val sort = list.sort
        val model = TableModel<String>(*ListColumns.names(list.date).mapIndexed { i, name ->
            val arrow = if (sort.descending) "▼" else "▲"
            // A narrow column (Ver, P): its name cut to make room for the arrow.
            fit(if (i != sort.column) name else if (name.length + 1 <= widths[i]) name + arrow else name.take(widths[i] - 1) + arrow, widths[i])
        }.toTypedArray())
        for (e in shown) {
            val marked = e.id in list.marked
            model.addRow(
                ListColumns.cells(e, settings.showTime, list.date).mapIndexed { i, cell ->
                    // A marked row: ▶ before its title (Ins toggles it, Ctrl+A all).
                    val text = if (i == TITLE_COLUMN && marked) "▶ $cell" else cell
                    fit(if (i == ListColumns.VERSIONS) text.padStart(VERSIONS_WIDTH) else text, widths[i])
                },
            )
        }
        table.tableModel = model
        if (model.rowCount > 0) table.selectedRow = list.selectedIndex.coerceAtLeast(0)
        showDetails()
    }

    private fun showDetails() {
        val details = ItemDetails.of(selected(), session.list.value.emptyText)
        // The section's line names what's selected: Password, Card, Seed, File.
        if (settings.showDetails) frame.setTitle(2, details.heading)
        updateKeyBar()
        details.left.forEachIndexed { i, (name, _) -> leftNames[i].text = name }
        details.right.forEachIndexed { i, (name, _) -> rightNames[i].text = name }
        listOf(detailTitle, detailUsername, detailUrl, detailNote).zip(details.left).forEach { (label, row) -> label.text = row.second }
        listOf(detailModified, detailVersions, detailProtected, detailRead).zip(details.right).forEach { (label, row) -> label.text = row.second }
    }

    /**
     * Splits the width between the columns (the frame takes 2, the gaps 1 each, the scroll bar 1);
     * cells are cut with "…". (Columns that don't fit are dropped whole: with a scroll bar, the last.)
     */
    /** The settings that take effect outside the dialogs: the list's dates, the clipboard, the log. */
    /** Where browser extensions connect, while Tools › This computer › Browser extensions is on. */
    private var browserSocket: tpm2.app.BrowserSocket? = null

    private fun serveBrowsers(on: Boolean) {
        if (!on) {
            browserSocket?.close()
            browserSocket = null
            return
        }
        if (browserSocket != null) return
        val socket = tpm2.app.BrowserSocket(newSession = {
            tpm2.app.BrowserSession(
                workspace.asBrowserLinks(),
                // On the GUI thread, as the rest of the session (a Trezor prompt shows there).
                onApp = { block -> onGui { runBlocking { session.block() } } },
                allow = { name ->
                    onGui {
                        confirm(gui, "Browser extension", "“$name” asks to connect to tpm2. Once paired, it can ask for the\n" +
                            "logins of the page shown and fill them in when you choose (a\nprotected one asks the Trezor).\n\nAllow it?")
                    }
                },
                now = System::currentTimeMillis,
            )
        })
        browserSocket = socket
        if (!attempt { socket.start() }.let { it == true }) browserSocket = null
    }

    /** [block] run on the GUI thread, from another (a browser's connection), its result back. */
    private fun <T> onGui(block: () -> T): T {
        var result: Result<T>? = null
        gui.guiThread.invokeAndWait { result = runCatching(block) }
        return result!!.getOrThrow()
    }

    private fun applySettings() {
        serveBrowsers(settings.browser)
        session.searchWith(tpm2.app.SearchOptions(settings.searchWholeWords, settings.searchHistory))
        session.listDate(settings.listDate)
        if (vault != null) drawList()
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
        tpm2.app.AppLog.debug(settings.debugLog)
        refresh()
    }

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

    /** Enter / F2: reveals an entry, or opens a file's screen. */
    private fun open() {
        if (selectedFile() == null) reveal(copy = false) else openFile()
    }

    /** F3 / Ctrl+C: copies a password or card number; seeds are written down, not copied. */
    private fun copy() {
        val entry = selected() ?: return
        act { copySecret(entry.id) }
        drawList() // the read time
    }

    private fun reveal(copy: Boolean) {
        if (copy) return copy()
        val entry = selected() ?: return
        val vault = vault ?: return
        try {
            revealLoop(entry, vault)
        } finally {
            drawList() // the read time
        }
    }

    /** Reveals [entry] to show it; an unprotected one without the Trezor (its older, protected versions on request). */
    private fun revealLoop(entry: Entry, vault: Vault) {
        var all = false
        while (true) {
            val revealed = act { reveal(entry.id, all) } ?: return
            revealed.use {
                val model = RevealModel(session, entry, it, settings.privacyMode, vault.attachedFiles(entry.id))
                when (RevealDialog(model, editFile = { file -> editFile(file, fromOwner = true) }).showDialog(gui)) {
                    // F4 there: edit, with the secrets revealed already (no second confirmation).
                    RevealModel.Next.EDIT -> return edit(entry, already = it)
                    RevealModel.Next.ALL -> all = true
                    RevealModel.Next.DELETED -> return drawList()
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

    /** A new password; [model]: a clone's form, filled in already. */
    private fun addLogin(model: EntryFormModel? = null) {
        val vault = vault ?: return
        val model = model ?: EntryFormModel(session, null, settings.privacyMode, settings.generator, vault.protectNew)
        EntryDialog(model, ::actOn, chooseAttachment = { chooseAttachment("Attach a file to the new entry") }).showDialog(gui)
        if (!model.state.value.done) return
        search.text = "" // (the session cleared it)
        showTypes()
        drawList()
    }

    /** A file to attach, chosen where the last one was. */
    private fun chooseAttachment(title: String) =
        files.openFile(title, lastDir.toString())?.also { lastDir = Path(it).parent ?: lastDir }

    /** Runs a dialog model's long action from the GUI thread (the busy window shows meanwhile). */
    private fun actOn(action: suspend () -> Unit) = runBlocking { action() }

    /** A new card or seed; [model]: a clone's form, filled in already. */
    private fun addItem(kind: ItemKind, model: ItemFormModel? = null) {
        val vault = vault ?: return
        val model = model ?: itemForm(kind, null, vault.protectNew, null)
        act { model.start() }
        itemDialog(model).showDialog(gui)
        if (!model.state.value.done) return
        search.text = "" // (the session cleared it)
        showTypes()
        drawList()
    }

    /** Shows the item [id] selected, the search cleared (and the type, if it hides it). */
    private fun select(id: String) {
        search.text = "" // (the session follows the field)
        session.showItem(id)
        showTypes()
        drawList()
    }

    /** F4: edits [entry] (the selected item); [already] revealed (the caller closes it): its secrets open right away. */
    private fun edit(entry: Entry? = selected(), already: Revealed? = null) {
        entry ?: return
        when (entry.kind) {
            ItemKind.LOGIN -> editLogin(entry, already)
            ItemKind.FILE -> openFile(edit = true)
            else -> editItem(entry, already)
        }
    }

    private fun editLogin(entry: Entry, already: Revealed?) {
        val model = EntryFormModel(session, entry, settings.privacyMode, settings.generator, already = already)
        var cloned: EntryFormModel? = null
        try {
            if (!act { model.start() }) return
            val dialog = EntryDialog(
                model, ::actOn,
                chooseAttachment = { chooseAttachment("Attach a file to “${entry.title}”") },
                editFile = { file -> editFile(file, fromOwner = true) },
            )
            dialog.showDialog(gui)
            cloned = dialog.cloned
        } finally {
            model.close()
        }
        drawList()
        cloned?.let(::addLogin) // F9 Clone: the copy's form, in this one's place
    }

    /** A card or seed: revealed first (one confirmation, if protected), then the form with everything filled in. */
    private fun editItem(entry: Entry, already: Revealed?) {
        val vault = vault ?: return
        val model = itemForm(entry.kind, entry, vault.protectNew, already)
        var cloned: ItemFormModel? = null
        try {
            if (!act { model.start() }) return
            val dialog = itemDialog(model)
            dialog.showDialog(gui)
            cloned = dialog.cloned
        } finally {
            model.close()
        }
        drawList()
        cloned?.let { addItem(entry.kind, it) } // F9 Clone: the copy's form, in this one's place
    }

    /** A card's or seed's form model; today's date tells an expired card. */
    private fun itemForm(kind: ItemKind, entry: Entry?, protectNew: Boolean, already: Revealed?): ItemFormModel {
        val today = java.time.LocalDate.now()
        return if (kind == ItemKind.CARD) CardFormModel(session, entry, settings.privacyMode, protectNew, today.year, today.monthValue, already)
        else SeedFormModel(session, entry, settings.privacyMode, already)
    }

    private fun itemDialog(model: ItemFormModel): ItemDialog = when (model) {
        is CardFormModel -> CardDialog(model, ::actOn)
        is SeedFormModel -> SeedDialog(model, ::actOn)
    }

    /** Imports an export from another password manager: new entries are added, changed ones get a new version. */
    /** Vault › Save as: a copy of the vault, under a name asked for. */
    private fun saveAs() {
        if (vault == null) return
        val (name, folder) = SaveAsDialog(session.copyName, session.dataFolder.orEmpty()).showDialog(gui) ?: return
        val saved = act { saveAs(name, folder) } ?: return
        // The folder among the recent ones: the vault dialog shows it.
        if (saved.isNotEmpty()) workspace.known(tpm2.vault.AppFolder(java.nio.file.Path.of(tpm2.app.expandHome(folder)).toAbsolutePath().normalize()))
    }

    /**
     * Vault › Merge with vault: chooses a copy of the open vault, or another vault of its seed (in
     * its folder and the recent ones, or another folder), shows what merging it would do by group,
     * and merges the groups ticked.
     */
    private fun merge() {
        if (vault == null) return
        val recent = workspace.recentFolders.map { it.toAbsolutePath().normalize().toString() }
        val copies = act { mergeCopies(recent) } ?: return
        val choice = ChooseDialog(
            "Merge with vault",
            if (copies.isEmpty()) "No copy of this vault (Vault › Save as), nor another vault of its seed,\nin the recent folders." else "Merge which vault into this one?",
            listOf("Vault", "Is", "Changed", "Folder"),
            copies.map { MergeSourceChoice.Copy(it) } + MergeSourceChoice.Elsewhere,
            cells = { c ->
                when (c) {
                    is MergeSourceChoice.Copy -> listOf(c.copy.label.ifEmpty { c.copy.id.take(8) }, c.copy.kind, c.copy.changed?.let { tpm2.app.formatTime(it) }.orEmpty(), shortPath(Path(c.copy.folder), 40))
                    MergeSourceChoice.Elsewhere -> listOf("Another folder…", "", "", "")
                }
            },
        ).showDialog(gui) ?: return
        val copy = when (choice) {
            is MergeSourceChoice.Copy -> choice.copy
            MergeSourceChoice.Elsewhere -> {
                val dir = files.folder("Folder with a vault to merge", folder.path.toString()) ?: return
                val found = act { mergeCopies(listOf(dir), withOwn = false) } ?: return
                when (found.size) {
                    0 -> return showError(gui, Exception("No vault to merge in $dir.\n\nCopies of this vault (Vault › Save as, or copies of those) and other vaults of its seed can be merged."))
                    1 -> found.single()
                    else -> ChooseDialog(
                        "Merge with vault", "Merge which vault into this one?", listOf("Vault", "Is", "Changed"), found,
                        cells = { listOf(it.label.ifEmpty { it.id.take(8) }, it.kind, it.changed?.let { t -> tpm2.app.formatTime(t) }.orEmpty()) },
                    ).showDialog(gui) ?: return
                }
            }
        }
        val plan = act { previewMerge(copy) } ?: return
        val model = tpm2.app.MergeModel(copy, plan)
        if (MergeDialog(model).showDialog(gui) != true) return appLog.info { "merge cancelled" }
        act { merge(copy, plan, model.chosen) }
        drawList()
    }

    /** Vault › Import ▸: where from, beside the Vault menu (its Import line). */
    private fun import() {
        if (vault == null) return
        val lines = Commands.menu(MenuId.VAULT, commandState())
        val items = lines.filterIsInstance<tpm2.app.MenuLine.Item>()
        val width = 6 + items.maxOf { it.label.length } + items.maxOf { it.shortcut.length }.let { if (it > 0) it + 3 else 0 }
        val row = 2 + lines.indexOfFirst { it is tpm2.app.MenuLine.Item && it.command.id == CommandId.IMPORT }
        val result = MenuPopup(Commands.submenu(CommandId.IMPORT, commandState()).toPopup(), menuBar.columnOf(MenuId.VAULT) + width - 1, row).choose(gui)
        if (result is MenuPopup.Result.Run) run(result.command as CommandId)
    }

    /** Imports an export of [source]: chosen, what importing it would do shown, then done if wanted. */
    private fun import(source: tpm2.app.ImportSource) {
        if (vault == null) return
        val file = files.openFile("Import from ${source.title}", downloadsOrHome().toString(), hint = source.hint) ?: return
        val preview = act { previewImport(file, source) } ?: return
        if (ImportPlanDialog(preview.plan, preview.skipped).showDialog(gui) != true) return appLog.info { "import cancelled" }
        act { applyImport(preview) }
        search.text = "" // (the session cleared it)
        drawList()
    }

    /**
     * F8: the item (or the marked ones) to the trash, no question (it can be restored); in the
     * trash, deleted for good, asking first.
     */
    private fun delete() {
        val marked = session.list.value.marked
        val inTrash = session.list.value.trash
        if (marked.isNotEmpty()) {
            val n = tpm2.app.Commands.itemsText(marked.size)
            if (inTrash) {
                if (!confirmDelete(gui, "Delete for good", "Delete $n for good (their histories, the encrypted files)?\nThis cannot be undone.")) return
                message("Deleted ${tpm2.app.Commands.itemsText(session.deleteMarked())} for good")
            } else {
                message("Moved ${tpm2.app.Commands.itemsText(session.trashMarked())} to the trash (View › Show trash)")
            }
            drawList()
            return
        }
        val entry = selected() ?: return
        if (inTrash) {
            if (!confirmDelete(gui, "Delete for good", "Delete “${entry.title}” for good?\nThis cannot be undone.")) return
            if (session.delete(entry.id)) message("Deleted “${entry.title}” for good")
        } else if (session.trash(entry.id)) {
            message("“${entry.title}” moved to the trash (View › Show trash)")
        }
        drawList()
    }

    /** F5 in the trash: the item (or the marked ones) back where it was. */
    private fun restore() {
        val marked = session.list.value.marked
        if (marked.isNotEmpty()) {
            message("Restored ${tpm2.app.Commands.itemsText(session.trashMarked(restoring = true))}")
        } else {
            val entry = selected() ?: return
            if (session.restore(entry.id)) message("“${entry.title}” restored")
        }
        drawList()
    }

    /** Everything in the trash deleted for good, asking first. */
    private fun emptyTrash() {
        if (!confirmDelete(gui, "Delete all", "Delete everything in the trash for good?\nThis cannot be undone.")) return
        message("Deleted ${tpm2.app.Commands.itemsText(session.emptyTrash())} for good")
        drawList()
    }

    /** New › File: encrypts a file into the vault folder. The original stays where it is. */
    private fun addFile() {
        if (vault == null) return
        val source = files.openFile("Encrypt a file", lastDir.toString())?.let(::Path) ?: return
        lastDir = source.parent ?: lastDir
        act { addFile(source.toString()) } ?: return
        search.text = "" // (the session cleared it)
        showTypes()
        drawList()
    }

    /**
     * A file's screen (see [FileScreenModel]): its title and note, its content as text (decrypted
     * into memory, the Trezor confirms), export, import again, restore, delete; [edit]: editable at
     * once. Returns what changed: the file as it is now (saved or imported again: a new ID), or that
     * it was deleted; `null`: nothing.
     */
    private fun editFile(file: FileEntry, fromOwner: Boolean = false, edit: Boolean = false): FileChange? {
        val vault = vault ?: return null
        val model = FileScreenModel(session, file)
        if (!act { model.open(edit) }) return null
        FileScreenDialog(
            model, ::actOn, columns = gui.screen.terminalSize.columns,
            chooseExport = ::exportTarget,
            chooseSource = { f ->
                val start = f.path?.let { Path(it).parent }?.takeIf { it.isDirectory() } ?: lastDir
                files.openFile("Import “${f.name}” again", start.toString())?.also { lastDir = Path(it).parent ?: lastDir }
            },
            showOwner = if (fromOwner) null else { ->
                file.entryId?.let { id -> vault.entries.find { it.id == id } }?.let { entry ->
                    try {
                        revealLoop(entry, vault)
                    } finally {
                        refresh() // the read time
                    }
                }
            },
        ).showDialog(gui)
        val s = model.state.value
        return when {
            s.deleted -> FileChange.Deleted
            s.file != file -> FileChange.Saved(s.file)
            else -> null
        }
    }

    /** Where to export [file] to: the name it was imported as suggested, not its title. */
    private fun exportTarget(file: FileEntry): String? {
        val fileName = file.path?.let { Path(it).fileName?.toString() } ?: file.name
        val target = files.saveFile("Export “${file.name}”", lastDir.toString(), fileName) ?: return null
        lastDir = Path(target).parent ?: lastDir
        return target
    }

    /** Item › Export… on a file: decrypts it to a chosen place (confirm on the Trezor). */
    private fun exportFile(file: FileEntry? = selectedFile()): Unit? {
        file ?: return null
        val target = exportTarget(file) ?: return null
        return if (act { exportFile(file, target) }) Unit else null
    }

    /** F2 / Enter on a file: its screen; F4: editable at once. */
    private fun openFile(edit: Boolean = false) {
        val file = selectedFile() ?: return
        val change = editFile(file, edit = edit)
        refresh()
        if (change is FileChange.Saved) select(change.file.id)
    }


    /** Feedback on the bottom line, fading (and in the log). */
    private fun message(text: String, error: Boolean = false) = if (error) notices.error(text) else notices.info(text)

    /** Runs [block], showing any error in a dialog; returns `null` on error. */
    private fun <T> attempt(block: () -> T): T? =
        try {
            block()
        } catch (e: Exception) {
            showError(gui, e)
            null
        }

    private companion object {
        val ITEM_COLUMNS = ListColumns.names.toTypedArray()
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

/** The keys that, with Shift, mark a range of rows. */
private val RANGE_KEYS = setOf(KeyType.ArrowUp, KeyType.ArrowDown, KeyType.PageUp, KeyType.PageDown, KeyType.Home, KeyType.End)
