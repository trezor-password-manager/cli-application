package tpm2.cli.tui

import tpm2.app.VaultChoiceModel
import kotlin.io.path.Path
import com.googlecode.lanterna.SGR
import com.googlecode.lanterna.TerminalSize
import com.googlecode.lanterna.gui2.*
import com.googlecode.lanterna.gui2.table.TableModel
import com.googlecode.lanterna.input.KeyType
import tpm2.vault.AppFolder
import tpm2.vault.DeviceHint
import tpm2.vault.VaultFolder
import java.nio.file.Path

/** What [VaultDialog] chose, in [folder]. */
internal sealed interface VaultChoice {
    val folder: AppFolder

    /** Open [vault], with Trezor [trezor] (`null`: any connected one that opens it). */
    data class Open(override val folder: AppFolder, val vault: VaultFolder, val trezor: String? = null) : VaultChoice

    /** Create a new vault there. */
    data class Create(override val folder: AppFolder) : VaultChoice

    /** Get a vault from a sync place. */
    data class Get(override val folder: AppFolder) : VaultChoice
}

/**
 * Choosing the vault to open (see [VaultChoiceModel]): the connected Trezors on top (green
 * unlocked, gray locked), then the folder, then its vaults; those a connected Trezor is known to
 * open first, their names in green.
 */
internal class VaultDialog(private val model: VaultChoiceModel) : ResultDialog<VaultChoice>("Open a vault") {
    private val folderBox = Dropdown().apply { width = 56 }
    /** One line per connected Trezor: green unlocked, gray locked. */
    private val trezorList = Panel(LinearLayout(Direction.VERTICAL).setSpacing(0))
    private val hint = hint("")
    private var builtFor = 0
    private val table: ClickableTable = object : ClickableTable("Vault", "ID", "Trezors", "Created", "Changed", "Path", onMove = { moved() }) {
        override fun onBeforeDrawing() {
            super.onBeforeDrawing()
            if (size.columns > 0 && size.columns != builtFor) fill(size.columns)
        }
    }

    init {
        folderBox.onOpen = ::fillFolders
        table.setSelectAction { press(VaultChoiceModel.Action.OPEN) }
        // The name in green: a connected Trezor opens it (the selected row too, as its background).
        table.tableCellRenderer = ColoredCellRenderer({ row, column ->
            Colors.available.takeIf { column == 0 && model.state.value.rows.getOrNull(row)?.available == true }
        })
        layout(
            Panel(LinearLayout(Direction.VERTICAL)).apply {
                addComponent(fieldName("Trezors", Colors.heading))
                addComponent(trezorList)
                addComponent(EmptySpace())
                addComponent(Panel(LinearLayout(Direction.HORIZONTAL)).apply {
                    addComponent(fieldName("Folder  ", Colors.heading))
                    addComponent(folderBox)
                })
                addComponent(EmptySpace())
                addComponent(table, FILL)
                addComponent(hint)
            },
            *keysOf(model.keys, ::press),
        )
        show()
        table.takeFocus()
    }

    private fun moved() { model.select(table.selectedRow) }

    private fun press(action: VaultChoiceModel.Action) {
        when (action) {
            VaultChoiceModel.Action.HELP -> return help()
            VaultChoiceModel.Action.OPEN -> model.open()
            VaultChoiceModel.Action.RESCAN -> model.scan()
            VaultChoiceModel.Action.GET -> model.get()
            VaultChoiceModel.Action.CLEAR_HISTORY -> model.clearHistory()
            VaultChoiceModel.Action.CREATE -> model.create()
            VaultChoiceModel.Action.CANCEL -> return cancel()
        }
        val choice = model.state.value.choice ?: return show()
        val folder = AppFolder(Path(choice.folder))
        finish(when (choice) {
            is VaultChoiceModel.Choice.Open -> VaultChoice.Open(folder, folder.vault(choice.vaultId))
            is VaultChoiceModel.Choice.Create -> VaultChoice.Create(folder)
            is VaultChoiceModel.Choice.Get -> VaultChoice.Get(folder)
        })
    }

    private fun fillFolders() {
        folderBox.items = model.folders.map { path ->
            DropdownItem(shortPath(Path(path), folderBox.width)) { changeFolder(Path(path)) }
        } + DropdownItem("Open another folder…", Colors.hint) {
            val shown = Path(model.state.value.folder)
            FolderChooserDialog("Open a folder with vaults", shown.parent ?: shown).showDialog(textGUI as WindowBasedTextGUI)
                ?.let(::changeFolder)
        }
        folderBox.selected = 0
    }

    private fun changeFolder(path: Path) {
        model.changeFolder(path.toAbsolutePath().normalize().toString())
        show()
        table.takeFocus()
    }

    /** Draws the state: the Trezors, the folder, its vaults, the hint. */
    private fun show() {
        val s = model.state.value
        folderBox.text = shortPath(Path(s.folder), folderBox.width - 2)
        trezorList.removeAllComponents()
        for (t in s.trezors) {
            val line = Label(t.text)
            when (t.look) {
                VaultChoiceModel.TrezorLook.UNREADABLE -> line.setForegroundColor(Colors.hint)
                VaultChoiceModel.TrezorLook.UNLOCKED -> line.setForegroundColor(Colors.available).addStyle(SGR.BOLD)
                VaultChoiceModel.TrezorLook.LOCKED -> line.setForegroundColor(com.googlecode.lanterna.TextColor.ANSI.BLACK_BRIGHT)
                VaultChoiceModel.TrezorLook.UNKNOWN -> line.addStyle(SGR.BOLD)
                VaultChoiceModel.TrezorLook.NONE -> line.setForegroundColor(Colors.hint)
            }
            trezorList.addComponent(line)
        }
        // As many rows as there are vaults (there are few).
        val rows = s.rows.size.coerceIn(2, 12)
        table.setVisibleRows(rows)
        table.preferredSize = TerminalSize(110, rows + 1)
        fill(builtFor.takeIf { it > 0 } ?: table.preferredSize.columns)
        table.selectedRow = s.selected
        hint.text = s.hint
        refit()
    }

    /** The rows, padded to the columns: the path takes what the others leave (its start cut off). */
    private fun fill(width: Int) {
        builtFor = width
        val rows = model.state.value.rows.map { r ->
            listOf(r.name, r.vault.id.take(8), r.trezors, r.created, r.changed, shortPath(Path(r.folder), 200))
        }
        fun widest(i: Int, title: String, max: Int) = (listOf(title.length) + rows.map { it[i].length }).max().coerceAtMost(max)
        val name = widest(0, "Vault", 24)
        val trezors = widest(2, "Trezors", 16)
        val fixed = name + 8 + trezors + 10 + 16 + 5 // the gaps between the columns
        val widths = listOf(name, 8, trezors, 10, 16, (width - fixed).coerceAtLeast(8))
        fun fit(text: String, w: Int) = if (text.length <= w) text.padEnd(w) else text.take(w - 1) + "…"
        fun fitStart(text: String, w: Int) = if (text.length <= w) text.padEnd(w) else "…" + text.takeLast(w - 1)
        val headings = listOf("Vault", "ID", "Trezors", "Created", "Changed", "Path")
        val tableModel = TableModel<String>(*headings.mapIndexed { i, c -> fit(c, widths[i]) }.toTypedArray())
        for (row in rows) tableModel.addRow(row.mapIndexed { i, c -> if (i == 5) fitStart(c, widths[i]) else fit(c, widths[i]) })
        table.tableModel = tableModel
        table.selectedRow = model.state.value.selected.coerceIn(0, (rows.size - 1).coerceAtLeast(0))
    }

    private fun help() {
        val body = Panel(LinearLayout(Direction.VERTICAL)).apply {
            addComponent(fieldName("Which Trezor opens which vault", Colors.heading))
            addComponent(Label(
                "A vault opens with every Trezor that has the same seed (the recovery words)\n" +
                    "and the same passphrase as the one that created it: a backup Trezor, or a\n" +
                    "new one restored from the words. Nothing else is needed.",
            ))
            addComponent(EmptySpace())
            addComponent(Label("Personal").setForegroundColor(Colors.available))
            addComponent(Label(
                "  A vault in green: a connected Trezor is known to open it (it has before).\n" +
                    "  Others: none of the connected Trezors has opened it yet. One with the same\n" +
                    "  seed and passphrase still does, and is remembered from then on; another\n" +
                    "  one is told apart before you confirm anything.",
            ))
            addComponent(EmptySpace())
            addComponent(Label("1: Black belt").setForegroundColor(Colors.available).addStyle(SGR.BOLD))
            addComponent(Label("  A Trezor in green is unlocked (its PIN entered),").setForegroundColor(null))
            addComponent(Label("2: Spare").setForegroundColor(com.googlecode.lanterna.TextColor.ANSI.BLACK_BRIGHT))
            addComponent(Label("  in gray locked: it asks for the PIN when the vault opens."))
            addComponent(EmptySpace())
            addComponent(fieldName("Keys", Colors.heading))
            addComponent(Label(
                "Enter, F2   unlock the vault (confirm on the Trezor)\n" +
                    "F3         look for Trezors again, after plugging one in (a locked\n" +
                    "           Trezor shows up only once its PIN is entered)\n" +
                    "F5         get a vault from a sync place (Google Drive, a folder)\n" +
                    "F7         create a vault here\n" +
                    "F10, Esc   quit at the start; otherwise back to the open vault\n" +
                    "F6         Clear history: forget the recent folders (the list shows\n" +
                    "           the vaults in the folder shown and the recent ones)\n" +
                    "Folder     a recent one, or Open another folder…",
            ))
        }
        TextDialog("Help: opening a vault", body).showDialog(textGUI as WindowBasedTextGUI)
    }
}
