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
import kotlin.io.path.readText

/** The Trezor for the length of a TUI run. */
internal interface SessionDevice : DeviceCipher, AutoCloseable {
    /** Ends the device session; the next call reconnects. */
    fun disconnect()
}

/** Runs the full-screen interface until the user quits. */
fun runTui(folder: AppFolder) = runTui(folder, ::TuiDevice)

internal fun runTui(folder: AppFolder, newDevice: (Worker) -> SessionDevice) = runTui(
    DefaultTerminalFactory()
        .setUnixTerminalCtrlCBehaviour(UnixLikeTerminal.CtrlCBehaviour.TRAP)
        .setTerminalEmulatorTitle("tpm2")
        .createScreen(),
    folder, newDevice,
)

internal fun runTui(screen: Screen, folder: AppFolder, newDevice: (Worker) -> SessionDevice) {
    screen.startScreen()
    try {
        val gui = MultiWindowTextGUI(screen, TextColor.ANSI.BLACK)
        gui.theme = SimpleTheme.makeTheme(
            true,
            TextColor.ANSI.WHITE, TextColor.ANSI.BLUE, // base
            TextColor.ANSI.BLACK, TextColor.ANSI.CYAN, // editable
            TextColor.ANSI.BLACK, TextColor.ANSI.CYAN, // selected
            TextColor.ANSI.BLACK, // GUI background
        ).apply {
            // Without this the dialogs' shadow is drawn in the base colors and just blanks what's below.
            addOverride(WindowShadowRenderer::class.java, TextColor.ANSI.BLACK_BRIGHT, TextColor.ANSI.BLACK)
        }
        TuiApp(gui, folder, newDevice).use { it.run() }
    } finally {
        screen.stopScreen()
    }
}

private class TuiApp(
    private val gui: WindowBasedTextGUI,
    private val folder: AppFolder,
    newDevice: (Worker) -> SessionDevice,
) : AutoCloseable {
    private val worker = Worker(gui)
    private val device = newDevice(worker)
    private val clipboard = Clipboard()
    private var vault: Vault? = null
    private val vaultPath: Path get() = folder.vaultFile
    private var settings = Settings()

    private val window = BasicWindow("tpm2 — ${folder.path}")
    private val search = TextBox(TerminalSize(30, 1))
    private val count = Label("")
    private var shown: List<Entry> = emptyList()
    private val table = object : Table<String>(*COLUMNS) {
        override fun handleKeyStroke(keyStroke: KeyStroke): Interactable.Result =
            super.handleKeyStroke(keyStroke).also { showDetails() }
    }
    private val detailTitle = Label("").setForegroundColor(Colors.title).addStyle(SGR.BOLD)
    private val detailUsername = Label("").setForegroundColor(Colors.username)
    private val detailUrl = Label("").setForegroundColor(Colors.url)
    private val detailNote = Label("").setForegroundColor(Colors.note)
    private val detailModified = Label("")
    private val keyBar = KeyBar(
        listOf(
            Key(KeyType.F1, "Help") { showHelp(gui) },
            Key(KeyType.F2, "Reveal") { reveal(copy = false) },
            Key(KeyType.F3, "Copy") { reveal(copy = true) },
            Key(KeyType.F4, "Edit") { edit() },
            Key(KeyType.F5, "Import") { import() },
            Key(KeyType.F6, "User") { selected()?.let { message(clipboard.copy(it.username)) } },
            Key(KeyType.F7, "New") { add() },
            Key(KeyType.F8, "Delete") { delete() },
            Key(KeyType.F9, "Setup") { editSettings() },
            Key(KeyType.F10, "Quit") { window.close() },
        ),
        hidden = { gui.windows.size > 1 }, // a dialog is open; it shows its own keys
    )

    init {
        search.setTextChangeListener { _, _ -> refresh() }
        table.setSelectAction { reveal(copy = false) }
        table.tableCellRenderer = object : DefaultTableCellRenderer<String>() {
            override fun applyStyle(
                table: Table<String>, cell: String?, columnIndex: Int, rowIndex: Int, isSelected: Boolean,
                textGUIGraphics: TextGUIGraphics,
            ) {
                super.applyStyle(table, cell, columnIndex, rowIndex, isSelected, textGUIGraphics)
                if (!isSelected) textGUIGraphics.setForegroundColor(COLUMN_COLORS[columnIndex])
                if (columnIndex == 0) textGUIGraphics.enableModifiers(SGR.BOLD)
            }
        }
        table.tableHeaderRenderer = object : TableHeaderRenderer<String> {
            override fun getPreferredSize(table: Table<String>, label: String, columnIndex: Int) = TerminalSize(label.length, 1)

            override fun drawHeader(table: Table<String>, label: String, index: Int, textGUIGraphics: TextGUIGraphics) {
                textGUIGraphics.applyThemeStyle(table.themeDefinition.normal)
                    .setForegroundColor(COLUMN_COLORS[index])
                    .enableModifiers(SGR.BOLD, SGR.UNDERLINE)
                    .putString(0, 0, label)
            }
        }

        val details = Panel(GridLayout(2).setHorizontalSpacing(2).setVerticalSpacing(0)).apply {
            fun row(name: String, color: TextColor?, value: Label) {
                addComponent(if (color == null) Label(name) else fieldName(name, color))
                addComponent(value, GRID_FILL)
            }
            row("Title", Colors.title, detailTitle)
            row("Username", Colors.username, detailUsername)
            row("URL", Colors.url, detailUrl)
            row("Note", Colors.note, detailNote)
            row("Modified", null, detailModified)
        }

        val searchRow = Panel(LinearLayout(Direction.HORIZONTAL)).apply {
            addComponent(Label("Search:").setForegroundColor(Colors.heading).addStyle(SGR.BOLD))
            addComponent(search, LinearLayout.createLayoutData(LinearLayout.Alignment.Fill, LinearLayout.GrowPolicy.CanGrow))
            addComponent(count)
        }
        window.component = Panel(LinearLayout(Direction.VERTICAL)).apply {
            addComponent(searchRow, FILL)
            addComponent(table.withBorder(Borders.singleLine()), FILL_GROW)
            addComponent(details.withBorder(Borders.singleLine("Entry")), FILL)
            addComponent(keyBar, FILL)
        }
        window.setHints(listOf(Window.Hint.FULL_SCREEN))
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
                vault = if (vaultPath.exists()) {
                    worker.run("Unlocking the vault…") { Vault.open(folder.vaultStorage(), device) }
                } else {
                    if (!confirm(gui, "No vault", "There is no vault at\n$vaultPath\n\nCreate a new one?")) return false
                    worker.run("Creating the vault…") { Vault.create(folder.vaultStorage(), device) }
                }
                return true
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
            tableFocused && key.keyType == KeyType.Insert -> add()
            tableFocused && key.keyType == KeyType.Delete -> delete()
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

    private fun selected(): Entry? = shown.getOrNull(table.selectedRow)

    private fun refresh() {
        val vault = vault ?: return
        val previous = selected()?.id
        val all = vault.entries
        val (matches, problem) = try {
            all.filter(EntryQuery.parse(search.text)::matches) to null
        } catch (e: IllegalArgumentException) {
            emptyList<Entry>() to e.message
        }
        shown = matches.sortedWith(NEWEST_FIRST)
        count.text = problem?.let { " $it" } ?: " ${shown.size} of ${all.size}"
        count.foregroundColor = if (problem != null) TextColor.ANSI.RED else null

        val widths = columnWidths()
        val model = TableModel<String>(*COLUMNS.mapIndexed { i, name -> fit(name, widths[i]) }.toTypedArray())
        for (e in shown) {
            model.addRow(listOf(e.title, e.username, e.url, e.publicNote).mapIndexed { i, cell -> fit(cell, widths[i]) })
        }
        table.tableModel = model
        if (shown.isNotEmpty()) table.selectedRow = shown.indexOfFirst { it.id == previous }.coerceAtLeast(0)
        showDetails()
    }

    private fun showDetails() {
        val e = selected()
        detailTitle.text = e?.title ?: if (vault?.entries?.isEmpty() == true) "The vault is empty. Press F7 to add an entry." else "No entry selected."
        detailUsername.text = e?.username ?: ""
        detailUrl.text = e?.url ?: ""
        detailNote.text = e?.publicNote?.lines()?.joinToString(" ") ?: ""
        detailModified.text = e?.let { formatTime(it.modified) } ?: ""
    }

    /** Splits the window width between the columns; the cells are cut to fit with "…". */
    private fun columnWidths(): List<Int> {
        val available = (gui.screen.terminalSize.columns - 4 - (COLUMNS.size - 1)).coerceAtLeast(40)
        val title = available * 24 / 100
        val user = available * 22 / 100
        val url = available * 26 / 100
        return listOf(title, user, url, available - title - user - url)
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
            val form = EntryDialog(entry, settings, revealSecret).showDialog(gui) ?: return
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
        val file = ImportDialog().showDialog(gui) ?: return
        val result = attempt {
            if (!file.exists()) throw IllegalArgumentException("$file doesn't exist.")
            BitwardenImport.parse(file.readText(), file.fileName.toString())
        } ?: return
        if (result.entries.isEmpty()) {
            showError(gui, IllegalArgumentException("$file contains no entries to import."))
            return
        }
        val plan = attempt { worker.run("Comparing ${result.entries.size} entries with the vault…") { vault.planImport(result.entries) } } ?: return
        if (!ImportPlanDialog(plan, result.skipped).showDialog(gui).let { it == true }) return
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
        val COLUMNS = arrayOf("Title", "Username", "URL", "Note")
        val COLUMN_COLORS = listOf(Colors.title, Colors.username, Colors.url, Colors.note)
    }
}
