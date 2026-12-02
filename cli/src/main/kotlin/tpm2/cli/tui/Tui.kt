package tpm2.cli.tui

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
import com.googlecode.lanterna.terminal.DefaultTerminalFactory
import com.googlecode.lanterna.terminal.ansi.UnixLikeTerminal
import tpm2.cli.NEWEST_FIRST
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

    /** With several Trezors connected, connect to one with an ID from [ids]. */
    fun prefer(ids: Collection<String>) {}
}

/** Runs the full-screen interface until the user quits; [vault] picks one of several vaults by ID prefix. */
fun runTui(folder: AppFolder, vault: String? = null) = runTui(folder, vault, ::TuiDevice)

internal fun runTui(folder: AppFolder, vault: String?, newDevice: (Worker) -> SessionDevice) = runTui(
    DefaultTerminalFactory()
        .setUnixTerminalCtrlCBehaviour(UnixLikeTerminal.CtrlCBehaviour.TRAP)
        .setTerminalEmulatorTitle("tpm2")
        .createScreen(),
    folder, vault, newDevice,
)

internal fun runTui(screen: Screen, folder: AppFolder, vault: String?, newDevice: (Worker) -> SessionDevice) {
    screen.startScreen()
    try {
        val gui = MultiWindowTextGUI(screen, TextColor.ANSI.DEFAULT)
        gui.theme = SimpleTheme.makeTheme(
            true,
            TextColor.ANSI.DEFAULT, TextColor.ANSI.DEFAULT, // base: the terminal's own colors
            TextColor.ANSI.BLACK, TextColor.ANSI.CYAN, // editable
            TextColor.ANSI.BLACK, TextColor.ANSI.CYAN, // selected
            TextColor.ANSI.DEFAULT, // GUI background
        ).apply {
            // Without this the dialogs' shadow is drawn in the base colors and just blanks what's below.
            addOverride(WindowShadowRenderer::class.java, TextColor.ANSI.BLACK_BRIGHT, TextColor.ANSI.BLACK)
        }
        TuiApp(gui, folder, vault, newDevice).use { it.run() }
    } finally {
        screen.stopScreen()
    }
}

/** What the main screen lists. */
private enum class Mode { PASSWORDS, FILES }

private class TuiApp(
    private val gui: WindowBasedTextGUI,
    private val folder: AppFolder,
    private val selector: String?,
    newDevice: (Worker) -> SessionDevice,
) : AutoCloseable {
    private val worker = Worker(gui)
    private val device = newDevice(worker)
    private val clipboard = Clipboard()
    private var vault: Vault? = null
    /** The open vault's folder, with its encrypted files. */
    private var vaultFolder: VaultFolder? = null
    private var settings = Settings()
    private var mode = Mode.PASSWORDS
    /** Where the file selector opens; it remembers the last folder used. */
    private var lastDir: Path = downloadsOrHome()

    private val window = BasicWindow()
    private val search = TextBox(TerminalSize(30, 1))
    private val count = Label("")
    private var shown: List<Entry> = emptyList()
    private var shownFiles: List<FileEntry> = emptyList()
    private val table = object : Table<String>("") {
        override fun handleKeyStroke(keyStroke: KeyStroke): Interactable.Result =
            super.handleKeyStroke(keyStroke).also { showDetails() }
    }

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
        Key(KeyType.F3, "Copy") { reveal(copy = true) },
        Key(KeyType.F4, "Edit") { edit() },
        Key(KeyType.F5, "Import") { import() },
        Key(KeyType.F6, "Files") { switchMode() },
        Key(KeyType.F7, "New") { add() },
        Key(KeyType.F8, "Delete") { delete() },
        Key(KeyType.F9, "Setup") { editSettings() },
        Key(KeyType.F10, "Quit") { window.close() },
    )
    private val fileKeys = listOf(
        Key(KeyType.F1, "Help") { showHelp(gui, files = mode == Mode.FILES) },
        Key(KeyType.F2, "Export") { exportFile() },
        Key(KeyType.F4, "Edit") { editFile() },
        Key(KeyType.F6, "Passwords") { switchMode() },
        Key(KeyType.F7, "Add") { addFile() },
        Key(KeyType.F8, "Delete") { deleteFile() },
        Key(KeyType.F9, "Setup") { editSettings() },
        Key(KeyType.F10, "Quit") { window.close() },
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

        val searchRow = Panel(LinearLayout(Direction.HORIZONTAL)).apply {
            addComponent(Label("Search:").setForegroundColor(Colors.heading).addStyle(SGR.BOLD))
            addComponent(search, LinearLayout.createLayoutData(LinearLayout.Alignment.Fill, LinearLayout.GrowPolicy.CanGrow))
            addComponent(count)
        }
        // One frame around search, list and details; neighbouring sections share a single line.
        frame = FramePanel(listOf(frameTitle(), null, "Entry"))
            .section(searchRow)
            .section(table, grow = true)
            .section(detailsHolder)
        window.component = Panel(LinearLayout(Direction.VERTICAL).setSpacing(0)).apply {
            addComponent(frame, FILL_GROW)
            addComponent(keyBar, FILL)
        }
        window.setHints(listOf(Window.Hint.FULL_SCREEN, Window.Hint.NO_DECORATIONS))
        window.addWindowListener(object : WindowListenerAdapter() {
            override fun onInput(basePane: Window, keyStroke: KeyStroke, deliverEvent: AtomicBoolean) {
                if (handleKey(keyStroke)) deliverEvent.set(false)
            }

            override fun onResized(window: Window, oldSize: TerminalSize?, newSize: TerminalSize?) = refresh()
        })
    }

    fun run() {
        gui.addWindow(window)
        loadSettings()
        if (!unlock()) return
        refresh()
        table.takeFocus()
        gui.waitForWindowToClose(window)
    }

    override fun close() {
        vault?.close()
        device.close()
        clipboard.close()
    }

    /** Reads the settings; if they are broken, says so and runs with the defaults (the file stays as it is). */
    private fun loadSettings() {
        settings = try {
            folder.loadSettings()
        } catch (e: Exception) {
            showError(gui, Exception("${folder.settingsFile}: ${e.message}\n\nUsing the default settings."))
            Settings()
        }
    }

    private fun editSettings() {
        val changed = SettingsDialog(settings).showDialog(gui) ?: return
        if (attempt { folder.saveSettings(changed) } == null) return
        settings = changed
        message("Settings saved")
    }

    /** Opens (or offers to create) the vault. Returns false if the user gave up. */
    private fun unlock(): Boolean {
        while (true) {
            try {
                val location = folder.locate(selector)
                val opened = when (location) {
                    VaultLocation.None -> {
                        if (!confirm(gui, "No vault", "There is no vault in\n${folder.path}\n\nCreate a new one?")) return false
                        worker.run("Creating the vault…") { folder.createVault(device) }
                    }
                    VaultLocation.Legacy -> {
                        val text = "The vault in\n${folder.path}\nuses the previous format.\n\n" +
                            "Convert it? Everything is kept; the old file stays as vault.tpm2.format2."
                        if (!confirm(gui, "Convert the vault", text)) return false
                        worker.run("Converting the vault…") { folder.open(location, device) }
                    }
                    is VaultLocation.Found -> {
                        // The Trezor that opened it last, if several are connected.
                        device.prefer(runCatching { location.folder.info().devices.map { it.id } }.getOrDefault(emptyList()))
                        worker.run("Unlocking the vault…") { folder.open(location, device) }
                    }
                }
                vault = opened
                vaultFolder = (location as? VaultLocation.Found)?.folder ?: folder.vault(opened.id)
                return true
            } catch (e: VaultException) {
                if (e !is VaultCryptoException) {
                    showError(gui, e) // e.g. several vaults, or a damaged file: retrying won't help
                    return false
                }
                device.disconnect()
                showError(gui, e)
                if (!confirm(gui, "Vault locked", "Try again?")) return false
            } catch (e: Exception) {
                device.disconnect() // so a retry asks for the passphrase again
                showError(gui, e)
                if (!confirm(gui, "Vault locked", "Try again?")) return false
            }
        }
    }

    private fun handleKey(key: KeyStroke): Boolean {
        val tableFocused = table.isFocused
        when {
            keyBar.handle(key) -> {}
            tableFocused && key.keyType == KeyType.Insert -> if (mode == Mode.PASSWORDS) add() else addFile()
            tableFocused && key.keyType == KeyType.Delete -> if (mode == Mode.PASSWORDS) delete() else deleteFile()
            key.isCtrlDown && key.character?.lowercaseChar() in setOf('q', 'c') -> window.close()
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
        frame.setTitle(2, if (mode == Mode.PASSWORDS) "Entry" else "File")
        search.text = ""
        refresh()
        table.takeFocus()
    }

    private fun frameTitle() =
        "tpm2 — ${if (mode == Mode.PASSWORDS) "passwords" else "files"} — ${shortPath(folder.path, MAX_PATH)}"

    private fun columnColors() =
        if (mode == Mode.PASSWORDS) listOf(Colors.date, Colors.title, Colors.username, Colors.url, Colors.note)
        else listOf(Colors.date, Colors.title, Colors.username, Colors.note)

    private fun selected(): Entry? = if (mode == Mode.PASSWORDS) shown.getOrNull(table.selectedRow) else null

    private fun selectedFile(): FileEntry? = if (mode == Mode.FILES) shownFiles.getOrNull(table.selectedRow) else null

    private fun refresh() {
        val vault = vault ?: return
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
                model.addRow(listOf(formatDate(e.modified), e.title, e.username, e.url, e.publicNote).mapIndexed { i, cell -> fit(cell, widths[i]) })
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
            detailTitle.text = e?.title ?: if (vault?.entries?.isEmpty() == true) "The vault is empty. Press F7 to add an entry." else "No entry selected."
            detailUsername.text = e?.username ?: ""
            detailUrl.text = e?.url ?: ""
            detailNote.text = e?.publicNote?.lines()?.joinToString(" ") ?: ""
            detailModified.text = e?.let { formatTime(it.modified) } ?: ""
            detailVersions.text = e?.let { if (it.versions == 1) "1" else "${it.versions} (F2 shows them)" } ?: ""
        } else {
            val f = selectedFile()
            fileName.text = f?.name ?: if (vault?.files?.isEmpty() == true) "No encrypted files yet. Press F7 to add one." else "No file selected."
            fileSize.text = f?.let { "${formatSize(it.size)} (${"%,d".format(it.size)} bytes)" } ?: ""
            fileNote.text = f?.publicNote?.lines()?.joinToString(" ") ?: ""
            fileAdded.text = f?.let { formatTime(it.added) } ?: ""
        }
    }

    /** Splits the width between the columns (the frame takes 2, the gaps 1 each); cells are cut with "…". */
    private fun passwordWidths(width: Int): List<Int> {
        val available = (width - 2 - (PASSWORD_COLUMNS.size - 1) - DATE_WIDTH).coerceAtLeast(40)
        val title = available * 24 / 100
        val user = available * 22 / 100
        val url = available * 26 / 100
        return listOf(DATE_WIDTH, title, user, url, available - title - user - url)
    }

    private fun fileWidths(width: Int): List<Int> {
        val available = (width - 2 - (FILE_COLUMNS.size - 1) - DATE_WIDTH - SIZE_WIDTH).coerceAtLeast(40)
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
        val revealed = attempt { worker.run("Revealing “${entry.title}”…") { vault.reveal(entry.id) } } ?: return
        revealed.use {
            if (copy) message(clipboard.copySecret(it.latest.secret.password)) else RevealDialog(it, clipboard, settings).showDialog(gui)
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
        if (ImportPlanDialog(plan, result.skipped).showDialog(gui) != true) return
        if (plan.added + plan.updated > 0) {
            val total = plan.items.size
            attempt {
                worker.run("Importing…") { vault.applyImport(plan) { done -> worker.status("$done of $total") } }
            } ?: return
            search.text = ""
            refresh()
        }
        message("Imported: ${plan.added} new, ${plan.updated} updated, ${plan.unchanged} unchanged")
        if (confirm(gui, "Delete the export?", "The export holds all your passwords unencrypted.\nDelete it now?\n\n$file")) {
            attempt { java.nio.file.Files.delete(file) }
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
            val percent = if (total <= 0) 100 else (done * 100 / total).toInt()
            if (percent != shownPercent) {
                shownPercent = percent
                worker.status("$percent %  (${formatSize(done)} of ${formatSize(total)})")
            }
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
        const val MAX_PATH = 40
        val PASSWORD_COLUMNS = arrayOf("Modified", "Title", "Username", "URL", "Note")
        val FILE_COLUMNS = arrayOf("Added", "Name", "Size", "Note")
        const val TITLE_COLUMN = 1
        const val DATE_WIDTH = 10 // yyyy-MM-dd
        const val SIZE_WIDTH = 9
    }
}
