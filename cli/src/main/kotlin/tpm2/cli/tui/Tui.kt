package tpm2.cli.tui

import com.googlecode.lanterna.SGR
import com.googlecode.lanterna.TerminalSize
import com.googlecode.lanterna.TextColor
import com.googlecode.lanterna.graphics.SimpleTheme
import com.googlecode.lanterna.gui2.*
import com.googlecode.lanterna.gui2.table.Table
import com.googlecode.lanterna.gui2.table.TableModel
import com.googlecode.lanterna.input.KeyStroke
import com.googlecode.lanterna.input.KeyType
import com.googlecode.lanterna.terminal.DefaultTerminalFactory
import com.googlecode.lanterna.terminal.ansi.UnixLikeTerminal
import tpm2.vault.*
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.io.path.exists

/** The Trezor for the length of a TUI run. */
internal interface SessionDevice : DeviceCipher, AutoCloseable {
    /** Ends the device session; the next call reconnects. */
    fun disconnect()
}

/** Runs the full-screen interface until the user quits. */
fun runTui(vaultPath: Path) = runTui(vaultPath, ::TuiDevice)

internal fun runTui(vaultPath: Path, newDevice: (Worker) -> SessionDevice) {
    val screen = DefaultTerminalFactory()
        .setUnixTerminalCtrlCBehaviour(UnixLikeTerminal.CtrlCBehaviour.TRAP)
        .setTerminalEmulatorTitle("tpm2")
        .createScreen()
    screen.startScreen()
    try {
        val gui = MultiWindowTextGUI(screen, TextColor.ANSI.BLACK)
        gui.theme = SimpleTheme.makeTheme(
            true,
            TextColor.ANSI.WHITE, TextColor.ANSI.BLUE, // base
            TextColor.ANSI.BLACK, TextColor.ANSI.CYAN, // editable
            TextColor.ANSI.BLACK, TextColor.ANSI.CYAN, // selected
            TextColor.ANSI.BLACK, // GUI background
        )
        TuiApp(gui, vaultPath, newDevice).use { it.run() }
    } finally {
        screen.stopScreen()
    }
}

private class TuiApp(
    private val gui: WindowBasedTextGUI,
    private val vaultPath: Path,
    newDevice: (Worker) -> SessionDevice,
) : AutoCloseable {
    private val worker = Worker(gui)
    private val device = newDevice(worker)
    private val clipboard = Clipboard()
    private var vault: Vault? = null

    private val window = BasicWindow("tpm2 — $vaultPath")
    private val search = TextBox(TerminalSize(30, 1))
    private val count = Label("")
    private var shown: List<Entry> = emptyList()
    private val table = object : Table<String>(*COLUMNS) {
        override fun handleKeyStroke(keyStroke: KeyStroke): Interactable.Result =
            super.handleKeyStroke(keyStroke).also { showDetails() }
    }
    private val details = Label("")

    init {
        search.setTextChangeListener { _, _ -> refresh() }
        table.setSelectAction { reveal(copy = false) }

        val searchRow = Panel(LinearLayout(Direction.HORIZONTAL)).apply {
            addComponent(Label("Search:"))
            addComponent(search, LinearLayout.createLayoutData(LinearLayout.Alignment.Fill, LinearLayout.GrowPolicy.CanGrow))
            addComponent(count)
        }
        window.component = Panel(LinearLayout(Direction.VERTICAL)).apply {
            addComponent(searchRow, LinearLayout.createLayoutData(LinearLayout.Alignment.Fill))
            addComponent(
                table.withBorder(Borders.singleLine()),
                LinearLayout.createLayoutData(LinearLayout.Alignment.Fill, LinearLayout.GrowPolicy.CanGrow),
            )
            addComponent(details.withBorder(Borders.singleLine("Entry")), LinearLayout.createLayoutData(LinearLayout.Alignment.Fill))
            addComponent(keyBar(), LinearLayout.createLayoutData(LinearLayout.Alignment.Fill))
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

    /** Opens (or offers to create) the vault. Returns false if the user gave up. */
    private fun unlock(): Boolean {
        while (true) {
            try {
                vault = if (vaultPath.exists()) {
                    worker.run("Unlocking the vault…") { Vault.open(FileVaultStorage(vaultPath), device) }
                } else {
                    if (!confirm(gui, "No vault", "There is no vault at\n$vaultPath\n\nCreate a new one?")) return false
                    worker.run("Creating the vault…") { Vault.create(FileVaultStorage(vaultPath), device) }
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
            key.keyType == KeyType.F1 -> showHelp(gui)
            key.keyType == KeyType.F2 -> reveal(copy = false)
            key.keyType == KeyType.F3 -> reveal(copy = true)
            key.keyType == KeyType.F4 -> edit()
            key.keyType == KeyType.F5 -> selected()?.let { message(clipboard.copy(it.username)) }
            key.keyType == KeyType.F7 || (tableFocused && key.keyType == KeyType.Insert) -> add()
            key.keyType == KeyType.F8 || (tableFocused && key.keyType == KeyType.Delete) -> delete()
            key.keyType == KeyType.F10 -> window.close()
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
        shown = matches.sortedBy { it.title.lowercase() }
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
        details.text = if (e == null) {
            if (vault?.entries?.isEmpty() == true) "The vault is empty. Press F7 to add an entry.\n\n\n" else "No entry selected.\n\n\n"
        } else {
            "Username:  ${e.username}\nURL:       ${e.url}\nNote:      ${e.publicNote.lines().joinToString(" ")}\n" +
                "Modified:  ${formatTime(e.modified)}"
        }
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
        val secret = attempt { worker.run("Revealing “${entry.title}”…") { vault.reveal(entry.id) } } ?: return
        if (copy) message(clipboard.copySecret(secret.password)) else RevealDialog(entry, secret, clipboard).showDialog(gui)
    }

    private fun add() {
        val vault = vault ?: return
        val form = EntryDialog(null).showDialog(gui) ?: return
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
        val form = EntryDialog(entry).showDialog(gui) ?: return
        attempt {
            worker.run("Saving “${form.title}”…") {
                vault.edit(entry.id, form.title, form.username, form.url, form.password, form.secretNote, form.publicNote)
            }
        }
        refresh()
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

    /** Midnight Commander–style function key bar. */
    private fun keyBar(): Panel {
        val bar = Panel(LinearLayout(Direction.HORIZONTAL).setSpacing(0))
        for ((key, name) in listOf("1" to "Help", "2" to "Reveal", "3" to "Copy", "4" to "Edit", "5" to "User", "7" to "New", "8" to "Delete", "10" to "Quit")) {
            bar.addComponent(Label(" $key").setForegroundColor(TextColor.ANSI.WHITE).setBackgroundColor(TextColor.ANSI.BLACK).addStyle(SGR.BOLD))
            bar.addComponent(Label(name.padEnd(7)).setForegroundColor(TextColor.ANSI.BLACK).setBackgroundColor(TextColor.ANSI.CYAN))
        }
        return bar
    }

    private companion object {
        val COLUMNS = arrayOf("Title", "Username", "URL", "Note")
    }
}
