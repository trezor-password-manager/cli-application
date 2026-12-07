package tpm2.cli.tui

import tpm2.sync.RemoteVault
import tpm2.sync.cloneVault
import tpm2.sync.remoteVaults
import tpm2.cli.appLog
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
}

/** Runs the full-screen interface until the user quits, starting with [target]'s folder and vault. */
fun runTui(target: Target) = runTui(target, ::TuiDevice)

internal fun runTui(target: Target, newDevice: (Worker) -> SessionDevice) {
    val terminal = DefaultTerminalFactory()
        .setUnixTerminalCtrlCBehaviour(UnixLikeTerminal.CtrlCBehaviour.TRAP)
        .setTerminalEmulatorTitle("tpm2")
        .setMouseCaptureMode(MouseCaptureMode.CLICK_RELEASE_DRAG)
        .createTerminal()
    val sgr = enableSgrMouse(terminal)
    try {
        runTui(TerminalScreen(terminal), target, newDevice)
    } finally {
        if (sgr) disableSgrMouse()
    }
}

internal fun runTui(screen: Screen, target: Target, newDevice: (Worker) -> SessionDevice) {
    screen.startScreen()
    try {
        val gui = TuiGui(screen, TextColor.ANSI.DEFAULT)
        gui.theme = tuiTheme()
        TuiApp(gui, target.workspace, target.folder, target.vault, newDevice).use { it.run() }
    } finally {
        screen.stopScreen()
    }
}

/** What the main screen lists. */
private enum class Mode { PASSWORDS, FILES }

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
    private var mode = Mode.PASSWORDS
    /** Where the file selector opens; it remembers the last folder used. */
    private var lastDir: Path = downloadsOrHome()

    private val window = BasicWindow()
    private val folderBox = Dropdown()
    private val vaultBox = Dropdown()
    /** The Trezor in use; shown only while a vault is open. */
    private val trezorLabel = Label("").setForegroundColor(Colors.date)
    /** How syncing goes, while the open vault is synced somewhere. */
    private val syncLabel = Label("")
    private var sync: SyncService? = null
    private val search = EditField(TerminalSize(30, 1))
    private val count = Label("")
    private var shown: List<Entry> = emptyList()
    private var shownFiles: List<FileEntry> = emptyList()
    private val table = ClickableTable("") { showDetails() }

    private val detailTitle = Label("").setForegroundColor(Colors.title).addStyle(SGR.BOLD)
    private val detailUsername = Label("").setForegroundColor(Colors.username)
    private val detailUrl = Label("").setForegroundColor(Colors.url)
    private val detailNote = Label("").setForegroundColor(Colors.note)
    private val detailModified = Label("")
    private val detailVersions = Label("")
    private val fileName = Label("").setForegroundColor(Colors.title).addStyle(SGR.BOLD)
    private val fileSize = Label("").setForegroundColor(Colors.username)
    private val fileNote = Label("").setForegroundColor(Colors.note)
    private val fileAdded = Label("")
    private val entryDetails: Panel
    private val fileDetails: Panel
    private val detailsHolder = Panel(LinearLayout(Direction.VERTICAL).setSpacing(0))
    private val frame: FramePanel

    private val passwordKeys = listOf(
        Key(KeyType.F1, "Help") { showHelp(gui, files = mode == Mode.FILES) },
        Key(KeyType.F2, "Reveal") { reveal(copy = false) },
        Key(KeyType.F3, "Copy password") { reveal(copy = true) },
        Key(KeyType.F4, "Edit") { edit() },
        Key(KeyType.F5, "Import") { import() },
        Key(KeyType.F6, "Files") { switchMode() },
        Key(KeyType.F7, "New") { add() },
        Key(KeyType.F8, "Delete") { delete() },
        Key(KeyType.F9, "Settings") { editSettings() },
        Key(KeyType.F10, "Quit") { quit() },
    )
    private val fileKeys = listOf(
        Key(KeyType.F1, "Help") { showHelp(gui, files = mode == Mode.FILES) },
        Key(KeyType.F2, "Export") { exportFile() },
        Key(KeyType.F4, "Edit") { editFile() },
        Key(KeyType.F6, "Passwords") { switchMode() },
        Key(KeyType.F7, "Add") { addFile() },
        Key(KeyType.F8, "Delete") { deleteFile() },
        Key(KeyType.F9, "Settings") { editSettings() },
        Key(KeyType.F10, "Quit") { quit() },
    )
    private val keyBar = KeyBar(passwordKeys, hidden = { gui.windows.size > 1 }) // a dialog shows its own keys

    init {
        search.setTextChangeListener { _, _ -> refresh() }
        table.setSelectAction { if (mode == Mode.PASSWORDS) reveal(copy = false) else exportFile() }
        table.tableCellRenderer = object : DefaultTableCellRenderer<String>() {
            override fun applyStyle(
                table: Table<String>, cell: String?, columnIndex: Int, rowIndex: Int, isSelected: Boolean,
                textGUIGraphics: TextGUIGraphics,
            ) {
                super.applyStyle(table, cell, columnIndex, rowIndex, isSelected, textGUIGraphics)
                if (!isSelected) textGUIGraphics.setForegroundColor(columnColors()[columnIndex])
                if (columnIndex == TITLE_COLUMN) textGUIGraphics.enableModifiers(SGR.BOLD)
            }
        }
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
        fun Panel.row(name: String, color: TextColor?, value: Label) {
            addComponent(if (color == null) Label(name) else fieldName(name, color))
            addComponent(value, GRID_FILL)
        }
        // What on the left; when (and how often changed) at the top right.
        entryDetails = Panel(BorderLayout()).apply {
            addComponent(grid().apply {
                row("Title", Colors.title, detailTitle)
                row("Username", Colors.username, detailUsername)
                row("URL", Colors.url, detailUrl)
                row("Note", Colors.note, detailNote)
            }, BorderLayout.Location.CENTER)
            addComponent(grid().apply {
                row("Modified", null, detailModified)
                row("Versions", null, detailVersions)
            }, BorderLayout.Location.RIGHT)
        }
        fileDetails = Panel(BorderLayout()).apply {
            addComponent(grid().apply {
                row("Name", Colors.title, fileName)
                row("Size", Colors.username, fileSize)
                row("Note", Colors.note, fileNote)
                row("", null, Label("")) // same height as the entry panel, so the list doesn't jump
            }, BorderLayout.Location.CENTER)
            addComponent(grid().apply { row("Added", null, fileAdded) }, BorderLayout.Location.RIGHT)
        }
        detailsHolder.addComponent(entryDetails, FILL)

        // Fresh lists every time one opens: Trezors may have been plugged in or out.
        folderBox.onOpen = ::updateChoosers
        vaultBox.onOpen = ::updateChoosers
        val chooserRow = Panel(LinearLayout(Direction.HORIZONTAL)).apply {
            addComponent(Label("Folder:").setForegroundColor(Colors.heading).addStyle(SGR.BOLD))
            addComponent(folderBox)
            addComponent(Label(" Vault:").setForegroundColor(Colors.heading).addStyle(SGR.BOLD))
            addComponent(vaultBox)
            addComponent(trezorLabel)
            addComponent(syncLabel)
        }
        val searchRow = Panel(LinearLayout(Direction.HORIZONTAL)).apply {
            addComponent(Label("Search:").setForegroundColor(Colors.heading).addStyle(SGR.BOLD))
            addComponent(search, LinearLayout.createLayoutData(LinearLayout.Alignment.Fill, LinearLayout.GrowPolicy.CanGrow))
            addComponent(count)
        }
        // One frame around search, list and details; neighbouring sections share a single line.
        frame = FramePanel(listOf(frameTitle(), null, null, "Entry"))
            .section(chooserRow)
            .section(searchRow)
            .section(table, grow = true)
            .section(detailsHolder)
        window.component = Panel(LinearLayout(Direction.VERTICAL).setSpacing(0)).apply {
            addComponent(keyBar, FILL) // at the top, like a menu bar
            addComponent(frame, FILL_GROW)
        }
        window.setHints(listOf(Window.Hint.FULL_SCREEN, Window.Hint.NO_DECORATIONS))
        window.addWindowListener(object : WindowListenerAdapter() {
            override fun onInput(basePane: Window, keyStroke: KeyStroke, deliverEvent: AtomicBoolean) {
                if (handleKey(keyStroke)) deliverEvent.set(false)
            }

            override fun onResized(window: Window, oldSize: TerminalSize?, newSize: TerminalSize?) {
                updateChoosers()
                refresh()
            }
        })
    }

    fun run() {
        gui.addWindow(window)
        workspace.error?.let { showError(gui, Exception("$it\n\nUsing the default settings; changes aren't saved until the file is fixed.")) }
        settings = workspace.settings
        table.takeFocus()
        openFolder(folder, selector, startup = true)
        refresh()
        gui.waitForWindowToClose(window)
    }

    /** Closes the main window, ending the app; not while a dialog or list is open over it. */
    private fun quit() {
        if (gui.windows.size > 1) return
        window.close()
    }

    override fun close() {
        stopSync()
        vault?.close()
        device.close()
        clipboard.close()
    }

    /** F9: the settings, and the open vault's name. */
    private fun editSettings(tab: Int = 0) {
        val vault = vault
        val setup = SyncSetup(vault?.id, workspace.config.sync, chooseFolder = { FolderChooserDialog("Folder to sync to", folder.path).showDialog(it) })
        val paths = SettingsPaths(workspace.configPath, tpm2.cli.AppLog.file, folder.path)
        val result = SettingsDialog(settings, vault?.label, vault?.devices.orEmpty(), setup, paths, tab).showDialog(gui) ?: return
        if (attempt { workspace.saveSettings(result.settings) } == null) return
        if (result.settings != settings) appLog.info { "settings saved: privacy mode ${if (result.settings.privacyMode) "on" else "off"}, generator ${result.settings.generator}" }
        settings = result.settings
        if (vault != null && result.vaultLabel != null && result.vaultLabel != vault.label) {
            attempt { vault.rename(result.vaultLabel) } ?: return
            updateChoosers()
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
            fetchVaults(targets.filter { it.id in result.addedTargets })
        }
        message("Settings saved")
    }

    /** Offers the vaults in newly added places that this computer doesn't have yet. */
    private fun fetchVaults(places: List<SyncTarget>) {
        for (place in places) {
            val remote = attempt { worker.run("Looking for vaults in ${place.title}…") { remoteVaults(SyncTargets.provider(place), place.id) } } ?: continue
            val missing = remote.filter { localCopy(it.id) == null }
            if (missing.isEmpty()) continue
            val text = "${place.title} has ${missing.size} vault${if (missing.size == 1) "" else "s"} this computer doesn't have.\n\nGet one now?"
            if (confirm(gui, "Vaults found", text)) getVault(place, remote)
        }
    }

    /** Where vault [id] is on this computer: in the current folder or a recent one; `null` if nowhere. */
    private fun localCopy(id: String): java.nio.file.Path? =
        (listOf(folder.path) + workspace.recentFolders).distinct().firstOrNull { dir ->
            runCatching { AppFolder(dir).vaults().any { it.id == id } }.getOrDefault(false)
        }

    /**
     * Gets a vault from a sync place: chooses the place (if there are several), lists its vaults by
     * name, asks where to keep the chosen one on this computer, copies it there and opens it.
     */
    private fun getVault(given: SyncTarget? = null, known: List<RemoteVault>? = null) {
        val places = workspace.config.sync
        if (places.isEmpty()) {
            if (confirm(gui, "No sync places", "Vaults are got from a sync place (Google Drive, a folder),\nand none is set up yet.\n\nSet one up now (Settings → Sync)?")) {
                editSettings(tab = 2)
            }
            return
        }
        val place = given ?: places.singleOrNull() ?: ChooseDialog(
            "Get a vault", "Which place to get it from?", listOf("Place", "Vaults synced"), places,
            cells = { listOf(it.title, it.vaults.size.toString()) },
        ).showDialog(gui) ?: return
        val provider = attempt { SyncTargets.provider(place) } ?: return
        val remote = known ?: attempt { worker.run("Looking for vaults in ${place.title}…") { remoteVaults(provider, place.id) } } ?: return
        if (remote.isEmpty()) {
            message("There are no vaults in ${place.title} yet")
            return
        }
        val chosen = ChooseDialog(
            "Get a vault from ${place.title}",
            "Choose the vault to copy to this computer. It opens with any Trezor that has its seed.",
            listOf("Vault", "ID", "Trezors", "On this computer"),
            remote,
            cells = { v ->
                listOf(
                    v.label.ifEmpty { "(no name)" },
                    v.id.take(8),
                    v.info?.devices?.joinToString { it.label.ifEmpty { it.id.take(8) } }.orEmpty().ifEmpty { "-" },
                    localCopy(v.id)?.let { shortPath(it, 30) } ?: "",
                )
            },
            hintFor = { v -> localCopy(v.id)?.let { "Already in $it: getting it again only syncs it." } ?: "" },
            chooseLabel = "Get",
        ).showDialog(gui) ?: return
        val name = chosen.label.ifEmpty { chosen.id.take(8) }
        val start = localCopy(chosen.id) ?: folder.path
        val destination = FolderChooserDialog("Where to keep “$name” on this computer", start).showDialog(gui) ?: return
        val target = AppFolder(destination)
        attempt { worker.run("Copying “$name” from ${place.title}…") { cloneVault(target, place.id, provider, chosen.id) } } ?: return
        // Synced with this place from now on.
        workspace.config.syncTarget(place.id)?.let { attempt { workspace.saveSyncTarget(it.copy(vaults = (it.vaults + chosen.id).distinct())) } }
        appLog.info { "vault ${chosen.id.take(8)} got from ${place.id} into ${target.path}" }
        openFolder(target, chosen.id)
    }

    /**
     * Shows [newFolder] and opens a vault in it: the one [selector] names, else (at [startup] only)
     * the one opened there last, else the only one. With several, the vault list opens to choose;
     * with none, it offers to create one. The vault open so far is locked.
     */
    private fun openFolder(newFolder: AppFolder, selector: String?, startup: Boolean = false) {
        if (!startup) lock()
        folder = newFolder
        workspace.opened(newFolder, null)
        updateChoosers()
        val location = try {
            newFolder.locate(selector ?: if (startup) workspace.lastVault(newFolder) else null)
        } catch (e: VaultException) {
            if (selector != null) showError(gui, e)
            message("Choose a vault")
            openChooser(vaultBox)
            return
        }
        when (location) {
            VaultLocation.None -> {
                if (confirm(gui, "No vault", "There is no vault in\n${newFolder.path}\n\nCreate one?")) createVault()
            }
            VaultLocation.Legacy -> {
                val text = "The vault in\n${newFolder.path}\nuses the previous format.\n\n" +
                    "Convert it? Everything is kept; the old file stays as vault.tpm2.format2."
                if (!confirm(gui, "Convert the vault", text)) return
                val opened = attempt { worker.run("Converting the vault…") { newFolder.open(location, device) to device.current() } } ?: return
                install(newFolder.vault(opened.first.id), opened.first, opened.second)
            }
            is VaultLocation.Found -> unlock(location.folder)
        }
    }

    /**
     * Opens the vault in [target] (one confirmation on the Trezor), replacing the open one. If
     * opening fails, the open one stays open. Returns whether it opened.
     */
    private fun unlock(target: VaultFolder): Boolean {
        val info = runCatching { target.info() }.getOrNull()
        val name = info?.label?.takeIf { it.isNotEmpty() }?.let { "“$it”" } ?: "the vault"
        while (true) {
            try {
                val (opened, trezor) = worker.run("Unlocking $name…") {
                    chooseDevice(info)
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

    /** Asks for a name and the Trezor to use, and creates a vault in the current folder. */
    private fun createVault() {
        val trezors = attempt { worker.run("Looking for Trezors…") { device.connectedDevices() } } ?: return
        val form = NewVaultDialog(folder.path, trezors).showDialog(gui) ?: return
        val target = folder
        val (created, trezor) = attempt {
            worker.run("Creating the vault…") {
                form.trezor?.let { device.prefer(listOf(it)) }
                target.createVault(device, form.label) to device.current()
            }
        } ?: return
        install(target.vault(created.id), created, trezor)
        message("Created the vault${created.label.takeIf { it.isNotEmpty() }?.let { " “$it”" } ?: ""}")
    }

    /** Makes [opened] the open vault, locking the previous one. */
    private fun install(target: VaultFolder, opened: Vault, trezor: DeviceHint?) {
        lock()
        vault = opened
        vaultFolder = target
        attempt { workspace.opened(folder, opened.id) }
        trezorLabel.text = trezor?.let { "   ${Vault.describe(it)}" } ?: ""
        startSync(target, opened)
        search.text = ""
        updateChoosers()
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
        trezorLabel.text = ""
        refresh()
    }

    /**
     * Fills the folder and vault lists at the top. Vaults a connected Trezor is known to open come
     * first, in green; the others follow in red.
     */
    private fun updateChoosers() {
        val width = gui.screen.terminalSize.columns
        folderBox.width = (width * 40 / 100).coerceIn(20, 60)
        vaultBox.width = (width * 30 / 100).coerceIn(16, 40)

        val current = folder.path.toAbsolutePath().normalize()
        val folders = (listOf(current) + workspace.recentFolders.map { it.toAbsolutePath().normalize() }).distinct()
        folderBox.text = shortPath(current, folderBox.width - 2)
        folderBox.items = folders.map { path -> DropdownItem(shortPath(path, folderBox.width), action = { folderChosen(path) }) } +
            DropdownItem("Open another folder…", Colors.hint) { folderChosen(null) }
        folderBox.selected = 0

        val connected = device.connectedIds()
        val vaults = runCatching { folder.vaults() }.getOrDefault(emptyList())
            .map { it to runCatching { it.info() }.getOrNull() }
            .map { (vault, info) -> Triple(vault, info?.label?.takeIf { it.isNotEmpty() } ?: "Unnamed ${vault.id.take(8)}", info?.devices?.any { it.id in connected } == true) }
            .sortedWith(compareByDescending<Triple<VaultFolder, String, Boolean>> { it.third }.thenBy { it.second.lowercase() })
        val open = vaultFolder?.id
        vaultBox.text = vaults.firstOrNull { it.first.id == open }?.second
            ?: if (vaults.isEmpty()) "(no vault)" else "(choose a vault)"
        // ● also marks them, for terminals without colors.
        vaultBox.items = vaults.map { (vault, name, available) ->
            DropdownItem(
                (if (available) "● " else "  ") + name,
                if (available) Colors.available else Colors.unavailable,
            ) { if (vault.id != vaultFolder?.id) unlock(vault) }
        } + DropdownItem("  New vault…", Colors.hint) { createVault() } +
            DropdownItem("  Get a vault from a sync place…", Colors.hint) { getVault() }
        vaultBox.selected = vaults.indexOfFirst { it.first.id == open }.coerceAtLeast(0)
    }

    /** Opens a list at the top, e.g. with Alt+V. */
    private fun openChooser(box: Dropdown) {
        box.takeFocus()
        box.open()
    }

    /** A folder from the list, or `null` for "Open another folder…". */
    private fun folderChosen(path: java.nio.file.Path?) {
        val chosen = path
            ?: FolderChooserDialog("Open a folder with vaults", folder.path.parent ?: folder.path).showDialog(gui)
        if (chosen != null && chosen.toAbsolutePath().normalize() != folder.path.toAbsolutePath().normalize()) {
            openFolder(AppFolder(chosen), null)
        }
        updateChoosers()
    }

    private fun handleKey(key: KeyStroke): Boolean {
        val tableFocused = table.isFocused
        when {
            keyBar.handle(key) -> {}
            key.isAltDown && key.character?.lowercaseChar() == 'f' -> openChooser(folderBox)
            key.isAltDown && key.character?.lowercaseChar() == 'v' -> openChooser(vaultBox)
            tableFocused && key.keyType == KeyType.Insert -> if (mode == Mode.PASSWORDS) add() else addFile()
            tableFocused && key.keyType == KeyType.Delete -> if (mode == Mode.PASSWORDS) delete() else deleteFile()
            key.isCtrlDown && key.character?.lowercaseChar() == 'q' -> quit()
            // Ctrl+C: in the table, copies the entry's password (like F3); in a field, its selection.
            key.isCtrlDown && key.character?.lowercaseChar() == 'c' -> {
                if (tableFocused && mode == Mode.PASSWORDS) reveal(copy = true) else return false
            }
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

    /** F6: passwords ⇄ files. The search is per list, so it's cleared. */
    private fun switchMode() {
        mode = if (mode == Mode.PASSWORDS) Mode.FILES else Mode.PASSWORDS
        keyBar.keys = if (mode == Mode.PASSWORDS) passwordKeys else fileKeys
        detailsHolder.removeAllComponents()
        detailsHolder.addComponent(if (mode == Mode.PASSWORDS) entryDetails else fileDetails, FILL)
        frame.setTitle(0, frameTitle())
        frame.setTitle(3, if (mode == Mode.PASSWORDS) "Entry" else "File")
        search.text = ""
        refresh()
        table.takeFocus()
    }

    private fun frameTitle() = "tpm2 — ${if (mode == Mode.PASSWORDS) "passwords" else "files"}"

    private fun columnColors() =
        if (mode == Mode.PASSWORDS) listOf(Colors.date, Colors.title, Colors.date, Colors.username, Colors.url, Colors.note)
        else listOf(Colors.date, Colors.title, Colors.username, Colors.note)

    private fun selected(): Entry? = if (mode == Mode.PASSWORDS) shown.getOrNull(table.selectedRow) else null

    private fun selectedFile(): FileEntry? = if (mode == Mode.FILES) shownFiles.getOrNull(table.selectedRow) else null

    private fun refresh() {
        val vault = vault
        if (vault == null) {
            shown = emptyList()
            shownFiles = emptyList()
            val width = gui.screen.terminalSize.columns
            table.tableModel = if (mode == Mode.PASSWORDS) {
                passwordWidths(width).let { w -> TableModel(*PASSWORD_COLUMNS.mapIndexed { i, name -> fit(name, w[i]) }.toTypedArray()) }
            } else {
                fileWidths(width).let { w -> TableModel(*FILE_COLUMNS.mapIndexed { i, name -> fit(name, w[i]) }.toTypedArray()) }
            }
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
        val width = gui.screen.terminalSize.columns
        val model: TableModel<String>
        val previousRow: Int
        if (mode == Mode.PASSWORDS) {
            val previous = shown.getOrNull(table.selectedRow)?.id
            val all = vault.entries
            shown = if (query == null) emptyList() else all.filter(query::matches).sortedWith(NEWEST_FIRST)
            if (query != null) countText(shown.size, all.size)
            val widths = passwordWidths(width)
            model = TableModel(*PASSWORD_COLUMNS.mapIndexed { i, name -> fit(name, widths[i]) }.toTypedArray())
            for (e in shown) {
                model.addRow(
                    listOf(formatDate(e.modified), e.title, e.versions.toString().padStart(VERSIONS_WIDTH), e.username, e.url, e.publicNote)
                        .mapIndexed { i, cell -> fit(cell, widths[i]) },
                )
            }
            previousRow = shown.indexOfFirst { it.id == previous }
        } else {
            val previous = shownFiles.getOrNull(table.selectedRow)?.id
            val all = vault.files
            // Files are searched like entries: the name as title, the note as public note.
            shownFiles = if (query == null) emptyList() else all
                .filter { query.matches(Entry(it.id, it.name, "", "", it.publicNote, it.added, it.added)) }
                .sortedWith(compareByDescending<FileEntry> { it.added }.thenBy { it.name.lowercase() })
            if (query != null) countText(shownFiles.size, all.size)
            val widths = fileWidths(width)
            model = TableModel(*FILE_COLUMNS.mapIndexed { i, name -> fit(name, widths[i]) }.toTypedArray())
            for (f in shownFiles) {
                model.addRow(listOf(formatDate(f.added), f.name, formatSize(f.size), f.publicNote).mapIndexed { i, cell -> fit(cell, widths[i]) })
            }
            previousRow = shownFiles.indexOfFirst { it.id == previous }
        }
        table.tableModel = model
        if (model.rowCount > 0) table.selectedRow = previousRow.coerceAtLeast(0)
        showDetails()
    }

    private fun countText(shown: Int, all: Int) {
        count.text = " $shown of $all"
        count.foregroundColor = null
    }

    private fun showDetails() {
        if (mode == Mode.PASSWORDS) {
            val e = selected()
            detailTitle.text = e?.title ?: when {
                vault == null -> "No vault open. Choose one in the Vault list above (Alt+V)."
                vault?.entries?.isEmpty() == true -> "The vault is empty. Press F7 to add an entry."
                else -> "No entry selected."
            }
            detailUsername.text = e?.username ?: ""
            detailUrl.text = e?.url ?: ""
            detailNote.text = e?.publicNote?.lines()?.joinToString(" ") ?: ""
            detailModified.text = e?.let { formatTime(it.modified) } ?: ""
            detailVersions.text = e?.let { if (it.versions == 1) "1" else "${it.versions} (F2 shows them)" } ?: ""
        } else {
            val f = selectedFile()
            fileName.text = f?.name ?: when {
                vault == null -> "No vault open. Choose one in the Vault list above (Alt+V)."
                vault?.files?.isEmpty() == true -> "No encrypted files yet. Press F7 to add one."
                else -> "No file selected."
            }
            fileSize.text = f?.let { "${formatSize(it.size)} (${"%,d".format(it.size)} bytes)" } ?: ""
            fileNote.text = f?.publicNote?.lines()?.joinToString(" ") ?: ""
            fileAdded.text = f?.let { formatTime(it.added) } ?: ""
        }
    }

    /**
     * Splits the width between the columns (the frame takes 2, the gaps 1 each, the scroll bar 1);
     * cells are cut with "…". (Columns that don't fit are dropped whole: with a scroll bar, the last.)
     */
    private fun passwordWidths(width: Int): List<Int> {
        val available = (width - 3 - (PASSWORD_COLUMNS.size - 1) - DATE_WIDTH - VERSIONS_WIDTH).coerceAtLeast(40)
        val title = available * 24 / 100
        val user = available * 22 / 100
        val url = available * 26 / 100
        return listOf(DATE_WIDTH, title, VERSIONS_WIDTH, user, url, available - title - user - url)
    }

    private fun fileWidths(width: Int): List<Int> {
        val available = (width - 3 - (FILE_COLUMNS.size - 1) - DATE_WIDTH - SIZE_WIDTH).coerceAtLeast(40)
        val name = available * 55 / 100
        return listOf(DATE_WIDTH, name, SIZE_WIDTH, available - name)
    }

    private fun fit(text: String, width: Int): String {
        val line = text.lines().joinToString(" ")
        return if (line.length <= width) line.padEnd(width) else line.take(width - 1) + "…"
    }

    private fun reveal(copy: Boolean) {
        val entry = selected() ?: return
        val vault = vault ?: return
        val doing = if (copy) "Copying the password of “${entry.title}”…" else "Revealing “${entry.title}”…"
        val revealed = attempt { worker.run(doing) { vault.reveal(entry.id) } } ?: return
        revealed.use {
            if (copy) {
                val status = clipboard.copySecret(it.latest.secret.password)
                appLog.info { "entry ${entry.id.take(8)}: password copied to the clipboard ($status)" }
                message(status)
            } else {
                appLog.info { "entry ${entry.id.take(8)}: shown (${it.versions.size} versions)" }
                RevealDialog(it, clipboard, settings).showDialog(gui)
            }
        }
    }

    private fun add() {
        val vault = vault ?: return
        val form = EntryDialog(null, settings).showDialog(gui) ?: return
        val entry = attempt {
            worker.run("Saving “${form.title}”…") {
                vault.add(form.title, form.username, form.url, Secret(form.password!!, form.secretNote ?: ""), form.publicNote)
            }
        } ?: return
        search.text = ""
        refresh()
        table.selectedRow = shown.indexOfFirst { it.id == entry.id }.coerceAtLeast(0)
        showDetails()
    }

    private fun edit() {
        val vault = vault ?: return
        val entry = selected() ?: return
        var revealed: Revealed? = null
        try {
            val revealSecret = {
                attempt { worker.run("Revealing “${entry.title}”…") { vault.reveal(entry.id) } }?.also { revealed = it }
            }
            val hasNote = attempt { worker.run("Opening “${entry.title}”…") { vault.hasSecretNote(entry.id) } } ?: return
            val form = EntryDialog(entry, settings, revealSecret, hasNote).showDialog(gui) ?: return
            attempt {
                worker.run("Saving “${form.title}”…") {
                    vault.edit(
                        entry.id, form.title, form.username, form.url, form.password, form.secretNote, form.publicNote,
                        revealed = revealed,
                    )
                }
            }
        } finally {
            revealed?.close()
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
        val vault = vault ?: return
        val entry = selected() ?: return
        val who = if (entry.username.isEmpty()) "" else " (${entry.username})"
        if (!confirm(gui, "Delete", "Delete “${entry.title}”$who?\nThis cannot be undone.")) return
        attempt { vault.remove(entry.id) }
        refresh()
    }

    /** F7 in files mode: encrypts a file into the vault folder. The original stays where it is. */
    private fun addFile() {
        val vault = vault ?: return
        val source = FileChooserDialog("Encrypt a file", lastDir).showDialog(gui) ?: return
        lastDir = source.parent ?: lastDir
        val total = runCatching { source.fileSize() }.getOrDefault(0)
        val file = attempt {
            worker.run("Encrypting “${source.fileName}”…") { vault.importFile(vaultFolder!!, source, progress = progress(total)) }
        } ?: return
        search.text = ""
        refresh()
        table.selectedRow = shownFiles.indexOfFirst { it.id == file.id }.coerceAtLeast(0)
        showDetails()
        message("Encrypted “${file.name}”; the original is still at ${shortPath(source, 40)}")
    }

    /** F2 / Enter in files mode: decrypts the file to a chosen place (confirm on the Trezor). */
    private fun exportFile() {
        val vault = vault ?: return
        val file = selectedFile() ?: return
        val target = FileChooserDialog("Export “${file.name}”", lastDir, save = true, suggestedName = file.name).showDialog(gui) ?: return
        lastDir = target.parent ?: lastDir
        attempt {
            worker.run("Decrypting “${file.name}”…") { vault.exportFile(vaultFolder!!, file.id, target, progress(file.size)) }
        } ?: return
        appLog.info { "file ${file.id.take(8)} decrypted to a file (${file.size} B)" }
        appLog.debug { "file ${file.id.take(8)} decrypted to $target" }
        message("Saved to ${shortPath(target, 50)}")
    }

    private fun editFile() {
        val vault = vault ?: return
        val file = selectedFile() ?: return
        val (name, note) = FileDialog(file).showDialog(gui) ?: return
        attempt { worker.run("Saving “$name”…") { vault.editFile(file.id, name, note) } }
        refresh()
    }

    private fun deleteFile() {
        val vault = vault ?: return
        val file = selectedFile() ?: return
        if (!confirm(gui, "Delete", "Delete the encrypted “${file.name}”?\nThis cannot be undone.")) return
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
        if (workspace.syncTargets(opened.id).isEmpty()) return
        syncLabel.text = "  ⇅ …"
        syncLabel.foregroundColor = Colors.date
        lateinit var service: SyncService
        service = SyncService(target, { workspace.syncTargets(opened.id) }) { results ->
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
        syncLabel.text = ""
        service.close() // pushes a change still waiting
    }

    /** After a sync (on the GUI thread): shows what came in, squashes now and then, and the status. */
    private fun synced(service: SyncService, results: List<TargetResult>) {
        if (service !== sync) return // the vault was locked meanwhile
        val vault = vault ?: return
        val folder = vaultFolder ?: return
        val changed = runCatching { vault.refresh() }.getOrDefault(false)
        if (changed) {
            runCatching { vault.deleteRemovedFiles(folder) }
            updateChoosers()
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
            syncLabel.text = "  ⇅ " + java.time.LocalTime.now().format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"))
            syncLabel.foregroundColor = Colors.date
        } else {
            val first = failed.first()
            syncLabel.text = "  ⇅ ${first.target.id}: " + (if (first.error is SignInRequiredException) "sign in (tpm2 sync add ${first.target.type})" else "failed")
            syncLabel.foregroundColor = Colors.secret
            if (changed.not()) message("Sync with ${first.target.title}: ${first.error?.message ?: first.error?.javaClass?.simpleName}")
        }
    }

    private fun message(text: String) {
        count.text = " $text"
        count.foregroundColor = TextColor.ANSI.CYAN
    }

    /** Runs [block], showing any error in a dialog; returns `null` on error. */
    private fun <T> attempt(block: () -> T): T? =
        try {
            block()
        } catch (e: Exception) {
            showError(gui, e)
            null
        }

    private companion object {
        val PASSWORD_COLUMNS = arrayOf("Modified", "Title", "Ver", "Username", "URL", "Note")
        val FILE_COLUMNS = arrayOf("Added", "Name", "Size", "Note")
        const val TITLE_COLUMN = 1
        const val DATE_WIDTH = 10 // yyyy-MM-dd
        /** The number of versions, right-aligned under "Ver". */
        const val VERSIONS_WIDTH = 3
        const val SIZE_WIDTH = 9
    }
}
