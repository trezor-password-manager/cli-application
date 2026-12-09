package tpm2.cli.tui

import com.googlecode.lanterna.SGR
import com.googlecode.lanterna.TerminalSize
import com.googlecode.lanterna.gui2.*
import com.googlecode.lanterna.gui2.table.DefaultTableCellRenderer
import com.googlecode.lanterna.gui2.table.Table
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
 * Chooses the vault to open: shown at the start and on request (Settings, Alt+V). The connected
 * Trezors on top (green unlocked, gray locked), then the folder, then its vaults; those a
 * connected Trezor is known to open come first, their names in green.
 */
internal class VaultDialog(
    start: AppFolder,
    private val recent: List<Path>,
    /** The vault to highlight (the open one, or the one opened last). */
    private val highlight: (AppFolder) -> String?,
    private val trezors: () -> List<ConnectedTrezor>,
    cancelLabel: String,
) : ResultDialog<VaultChoice>("Open a vault") {
    private var folder = start
    private val folderBox = Dropdown().apply { width = 56 }
    /** One line per connected Trezor: green unlocked, gray locked. */
    private val trezorList = Panel(LinearLayout(Direction.VERTICAL).setSpacing(0))
    private var connected: List<ConnectedTrezor> = emptyList()
    private var vaults: List<Row> = emptyList()
    private val hint = hint("")
    private var builtFor = 0
    private val table = object : ClickableTable("Vault", "ID", "Trezors") {
        override fun onBeforeDrawing() {
            super.onBeforeDrawing()
            if (size.columns > 0 && size.columns != builtFor) fill(size.columns)
        }
    }

    private class Row(val folder: VaultFolder, val name: String, val devices: List<DeviceHint>, val available: Boolean)

    init {
        folderBox.onOpen = ::fillFolders
        table.setSelectAction { open() }
        table.tableCellRenderer = object : DefaultTableCellRenderer<String>() {
            override fun applyStyle(
                table: Table<String>, cell: String?, columnIndex: Int, rowIndex: Int, isSelected: Boolean,
                textGUIGraphics: TextGUIGraphics,
            ) {
                super.applyStyle(table, cell, columnIndex, rowIndex, isSelected, textGUIGraphics)
                // The name in green: a connected Trezor opens it.
                if (!isSelected && columnIndex == 0 && vaults.getOrNull(rowIndex)?.available == true) {
                    textGUIGraphics.setForegroundColor(Colors.available)
                }
            }
        }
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
            Key(KeyType.F1, "Help") { help() },
            Key(KeyType.F2, "Open") { open() },
            Key(KeyType.F3, "Rescan") { scan(); show() },
            Key(KeyType.F5, "Get from sync") { finish(VaultChoice.Get(folder)) },
            Key(KeyType.F7, "New vault") { finish(VaultChoice.Create(folder)) },
            cancelKey(cancelLabel),
        )
        scan()
        show()
        table.takeFocus()
    }

    private fun open() {
        val row = vaults.getOrNull(table.selectedRow) ?: return
        finish(VaultChoice.Open(folder, row.folder))
    }

    /** Looks for connected Trezors again (one may have been plugged in). */
    private fun scan() {
        connected = runCatching { trezors() }.getOrDefault(emptyList())
    }

    private fun fillFolders() {
        val current = folder.path.toAbsolutePath().normalize()
        val folders = (listOf(current) + recent.map { it.toAbsolutePath().normalize() }).distinct()
        folderBox.items = folders.map { path ->
            DropdownItem(shortPath(path, folderBox.width)) { changeFolder(path) }
        } + DropdownItem("Open another folder…", Colors.hint) {
            FolderChooserDialog("Open a folder with vaults", folder.path.parent ?: folder.path).showDialog(textGUI as WindowBasedTextGUI)
                ?.let(::changeFolder)
        }
        folderBox.selected = 0
    }

    /** Shows [path]'s vaults (unless it's the folder shown), and moves on to them. */
    private fun changeFolder(path: Path) {
        if (path.toAbsolutePath().normalize() != folder.path.toAbsolutePath().normalize()) {
            folder = AppFolder(path)
            tpm2.cli.appLog.info { "vault dialog: folder ${folder.path}" }
            show()
        }
        table.takeFocus()
    }

    /** A connected Trezor's label; the one the vaults remember if it gave none; else its ID. */
    private fun name(d: DeviceHint): String =
        d.label.trim().ifEmpty {
            vaults.flatMap { it.devices }.firstOrNull { it.id == d.id && it.label.isNotBlank() }?.label?.trim()
                ?: d.id
        }

    /** Fills everything from the folder and the connected Trezors. */
    private fun show() {
        folderBox.text = shortPath(folder.path.toAbsolutePath().normalize(), folderBox.width - 2)
        val ids = connected.map { it.hint.id }.toSet()
        val keep = vaults.getOrNull(table.selectedRow)?.folder?.id ?: highlight(folder)
        vaults = runCatching { folder.vaults() }.getOrDefault(emptyList()).map { v ->
            val info = runCatching { v.info() }.getOrNull()
            val devices = info?.devices.orEmpty()
            Row(v, info?.label?.takeIf { it.isNotEmpty() } ?: "Unnamed ${v.id.take(8)}", devices, devices.any { it.id in ids })
        }.sortedWith(compareByDescending<Row> { it.available }.thenBy { it.name.lowercase() })

        trezorList.removeAllComponents()
        if (connected.isEmpty()) trezorList.addComponent(hint("  None connected: plug one in and unlock it (enter the PIN), then F3"))
        connected.forEachIndexed { i, t ->
            val note = when {
                t.problem != null -> "  (can't read it: ${t.problem.take(50)}; F3 tries again)"
                t.unlocked == false -> "  (locked: PIN not entered yet)"
                else -> ""
            }
            val line = Label("  ${i + 1}: ${name(t.hint)}$note")
            when {
                t.problem != null -> line.setForegroundColor(Colors.hint)
                t.unlocked == true -> line.setForegroundColor(Colors.available).addStyle(SGR.BOLD)
                t.unlocked == false -> line.setForegroundColor(com.googlecode.lanterna.TextColor.ANSI.BLACK_BRIGHT)
                else -> line.addStyle(SGR.BOLD)
            }
            trezorList.addComponent(line)
        }

        // As many rows as there are vaults (there are few).
        val rows = vaults.size.coerceIn(2, 12)
        table.setVisibleRows(rows)
        table.preferredSize = TerminalSize(72, rows + 1)
        table.selectedRow = vaults.indexOfFirst { it.folder.id == keep }.coerceAtLeast(0)
        fill(builtFor.takeIf { it > 0 } ?: table.preferredSize.columns)
        hint.text = when {
            vaults.isEmpty() -> "No vault in this folder: F7 creates one, F5 gets one from a sync place."
            vaults.none { it.available } && connected.isNotEmpty() ->
                "None is known to open with the connected Trezor; it may still (F1 tells why)."
            else -> ""
        }
        refit()
    }

    /** The rows, padded to the columns: the name takes what the others leave. */
    private fun fill(width: Int) {
        builtFor = width
        val rows = vaults.map { r ->
            listOf(r.name, r.folder.id.take(8), r.devices.joinToString { it.label.trim().ifEmpty { it.id.take(8) } }.ifEmpty { "-" })
        }
        val trezorsWidth = (listOf("Trezors".length) + rows.map { it[2].length }).max().coerceAtMost(30)
        val widths = listOf((width - 8 - trezorsWidth - 2).coerceAtLeast(12), 8, trezorsWidth)
        fun fit(text: String, w: Int) = if (text.length <= w) text.padEnd(w) else text.take(w - 1) + "…"
        val model = TableModel<String>(*listOf("Vault", "ID", "Trezors").mapIndexed { i, c -> fit(c, widths[i]) }.toTypedArray())
        for (row in rows) model.addRow(row.mapIndexed { i, c -> fit(c, widths[i]) })
        val selected = table.selectedRow
        table.tableModel = model
        table.selectedRow = selected.coerceIn(0, (rows.size - 1).coerceAtLeast(0))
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
                    "Folder     a recent one, or Open another folder…",
            ))
        }
        TextDialog("Help: opening a vault", body).showDialog(textGUI as WindowBasedTextGUI)
    }
}
