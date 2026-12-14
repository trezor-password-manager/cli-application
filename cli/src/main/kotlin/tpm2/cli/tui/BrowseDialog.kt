package tpm2.cli.tui

import com.googlecode.lanterna.TerminalSize
import com.googlecode.lanterna.gui2.*
import com.googlecode.lanterna.gui2.table.TableModel
import com.googlecode.lanterna.input.KeyType
import tpm2.app.BrowseModel
import tpm2.app.VaultEntry
import tpm2.vault.AppFolder
import java.nio.file.Path

/**
 * The vaults in a sync place (see [BrowseModel]): F2 checks one out ([checkout] asks where to keep it
 * on this computer and copies it there; it's synced from then on), F4 opens one this computer has, F8
 * removes one from the place ([remove], after asking). Returns the vault to open, if one was chosen.
 */
internal class BrowseDialog(
    private val model: BrowseModel,
    /** Checks a vault out: asks where, copies it; the folder it's in now, `null` if not. */
    private val checkout: (VaultEntry) -> Path?,
    /** Deletes a vault's copy in the place (asked already); whether it's gone. */
    private val remove: (VaultEntry) -> Boolean,
) : ResultDialog<VaultChoice.Open>("Vaults in ${model.placeTitle}") {
    private val hint = hint("")
    private var builtFor = 0
    private val table: ClickableTable = object : ClickableTable(*HEADERS.toTypedArray(), onMove = { moved() }) {
        override fun onBeforeDrawing() {
            super.onBeforeDrawing()
            if (size.columns > 0 && size.columns != builtFor) fill(size.columns)
        }
    }.apply {
        val rows = model.state.value.rows.size.coerceIn(3, 12)
        setVisibleRows(rows)
        preferredSize = TerminalSize(76, rows + 1)
    }

    init {
        table.setSelectAction { model.enterAction?.let(::press) }
        fill(table.preferredSize.columns)
        layout(
            Panel(LinearLayout(Direction.VERTICAL)).apply {
                addComponent(table, FILL)
                addComponent(hint)
            },
        )
        table.takeFocus()
        update()
    }

    private fun moved() {
        model.select(table.selectedRow)
        update()
    }

    private fun press(action: BrowseModel.Action) {
        val row = model.state.value.row
        when (action) {
            BrowseModel.Action.OPEN -> model.open()
            BrowseModel.Action.CHECK_OUT -> {
                row ?: return
                val dir = checkout(row.vault) ?: return
                model.checkedOut(dir.toString())
                fill(builtFor)
                update()
                val name = row.vault.label.ifEmpty { row.vault.id.take(8) }
                if (confirm(textGUI as WindowBasedTextGUI, "Checked out", "“$name” is in $dir now, and synced from here on.\n\nOpen it?")) model.open()
            }
            BrowseModel.Action.REMOVE -> {
                row ?: return
                val question = model.removeQuestion { shortPath(Path.of(it), 50) } ?: return
                if (!confirmDelete(textGUI as WindowBasedTextGUI, "Remove from ${model.placeTitle}", question, action = "Remove")) return
                if (!remove(row.vault)) return
                model.removed()?.let { toast(it) }
                table.setVisibleRows(model.state.value.rows.size.coerceIn(3, 12))
                fill(builtFor)
            }
            BrowseModel.Action.CLOSE -> return cancel()
        }
        model.state.value.open?.let { (dir, id) ->
            val folder = AppFolder(Path.of(dir))
            return finish(VaultChoice.Open(folder, folder.vault(id)))
        }
        update()
    }

    /** The keys and the hint for the highlighted vault. */
    private fun update() {
        hint.text = model.hint { shortPath(Path.of(it), 50) }
        setKeys(*keysOf(model.keys, ::press))
    }

    /** Every cell padded to its column's width: the name takes what the others leave. */
    private fun fill(width: Int) {
        builtFor = width
        val rows = model.state.value.rows.map { r ->
            listOf(r.name, r.vault.id.take(8), r.size?.let(::formatSize) ?: "?", r.trezors, r.here?.let { shortPath(Path.of(it), 24) } ?: "")
        }
        val headers = HEADERS
        val others = (1 until headers.size).map { i -> maxOf(headers[i].length, rows.maxOfOrNull { it[i].length } ?: 0).coerceAtMost(24) }
        val widths = listOf((width - others.sum() - headers.size).coerceAtLeast(12)) + others
        fun fit(text: String, w: Int) = if (text.length <= w) text.padEnd(w) else text.take(w - 1) + "…"
        val tableModel = TableModel<String>(*headers.mapIndexed { i, c -> fit(c, widths[i]) }.toTypedArray())
        for (row in rows) tableModel.addRow(row.mapIndexed { i, c -> fit(c, widths[i]) })
        table.tableModel = tableModel
        table.selectedRow = model.state.value.selected.coerceIn(0, (rows.size - 1).coerceAtLeast(0))
    }

    private companion object {
        val HEADERS = listOf("Vault", "ID", "Size", "Trezors", "On this computer")
    }
}
