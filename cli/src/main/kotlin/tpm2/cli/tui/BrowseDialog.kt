package tpm2.cli.tui

import com.googlecode.lanterna.TerminalSize
import com.googlecode.lanterna.gui2.*
import com.googlecode.lanterna.gui2.table.TableModel
import com.googlecode.lanterna.input.KeyType
import tpm2.sync.RemoteVault
import tpm2.vault.AppFolder
import java.nio.file.Path

/**
 * The vaults in a sync place: F2 checks one out (asks where to keep it on this computer, copies it
 * there; it's synced from then on), F4 opens one this computer has, F8 removes one from the place.
 * Returns the vault to open, if one was chosen.
 */
internal class BrowseDialog(
    private val placeTitle: String,
    vaults: List<RemoteVault>,
    /** Where a vault is on this computer; `null` if nowhere. */
    private val localCopy: (String) -> Path?,
    /** Checks [RemoteVault] out: asks where, copies it; the folder it's in now, `null` if not. */
    private val checkout: (RemoteVault) -> Path?,
    /** Deletes [RemoteVault]'s copy in the place (asked already); whether it's gone. */
    private val remove: (RemoteVault) -> Boolean,
    /** The open vault's ID: it can't be removed (its sync would put it back right away). */
    private val openVault: String? = null,
) : ResultDialog<VaultChoice.Open>("Vaults in $placeTitle") {
    private val vaults = vaults.toMutableList()
    private val hint = hint("")
    private var builtFor = 0
    private val openKey = Key(KeyType.F4, "Open") { open() }
    private val checkoutKey = Key(KeyType.F2, "Check out") { checkOut() }
    private val removeKey = Key(KeyType.F8, "Remove") { removeSelected() }.danger()
    private val table = object : ClickableTable(*HEADERS.toTypedArray(), onMove = { update() }) {
        override fun onBeforeDrawing() {
            super.onBeforeDrawing()
            if (size.columns > 0 && size.columns != builtFor) fill(size.columns)
        }
    }.apply {
        setVisibleRows(vaults.size.coerceIn(3, 12))
        preferredSize = TerminalSize(76, vaults.size.coerceIn(3, 12) + 1)
    }

    init {
        table.setSelectAction { if (selected()?.let { localCopy(it.id) } != null) open() else checkOut() }
        fill(table.preferredSize.columns)
        layout(
            Panel(LinearLayout(Direction.VERTICAL)).apply {
                addComponent(table, FILL)
                addComponent(hint)
            },
            checkoutKey,
            openKey,
            removeKey,
            cancelKey("Close"),
        )
        table.takeFocus()
        update()
    }

    private fun selected(): RemoteVault? = vaults.getOrNull(table.selectedRow)

    private fun open() {
        val v = selected() ?: return
        val dir = localCopy(v.id) ?: return
        val folder = AppFolder(dir)
        finish(VaultChoice.Open(folder, folder.vault(v.id)))
    }

    private fun checkOut() {
        val v = selected() ?: return
        if (localCopy(v.id) != null) return // checked out already: F4 opens it
        val dir = checkout(v) ?: return
        fill(builtFor)
        update()
        val name = v.label.ifEmpty { v.id.take(8) }
        if (confirm(textGUI as WindowBasedTextGUI, "Checked out", "“$name” is in $dir now, and synced from here on.\n\nOpen it?")) {
            val folder = AppFolder(dir)
            finish(VaultChoice.Open(folder, folder.vault(v.id)))
        }
    }

    /** F8: deletes the highlighted vault's copy in the place, after asking. */
    private fun removeSelected() {
        val v = selected() ?: return
        if (v.id == openVault) return
        val name = v.label.ifEmpty { v.id.take(8) }
        val here = localCopy(v.id)
        val text = "Delete “$name” from $placeTitle, for good?" +
            (if (here == null) "\n\nIt isn't on this computer: unless another computer has it, it's gone." else "\n\nThe copy in ${shortPath(here, 50)} stays.") +
            "\nA computer that has it puts it back there when it opens it (every vault syncs\nto every place)."
        if (!confirmDelete(textGUI as WindowBasedTextGUI, "Remove from $placeTitle", text, action = "Remove")) return
        if (!remove(v)) return
        vaults.remove(v)
        table.setVisibleRows(vaults.size.coerceIn(3, 12))
        fill(builtFor)
        update()
        toast("Removed “$name” from $placeTitle")
    }

    /** The keys and the hint for the highlighted vault: no check-out for one that's here already. */
    private fun update() {
        val v = selected()
        val here = v?.let { localCopy(it.id) }
        hint.text = when {
            vaults.isEmpty() -> "No vault there yet: vaults opened here are synced there on their own."
            v?.id == openVault -> "The open vault: it's synced there (and would be put back if removed)."
            here != null -> "Checked out in ${shortPath(here, 50)}: F4 (or Enter) opens it."
            else -> "Not on this computer: F2 (or Enter) checks it out."
        }
        when {
            v == null -> setKeys(cancelKey("Close"))
            v.id == openVault -> setKeys(cancelKey("Close"))
            here != null -> setKeys(openKey, removeKey, cancelKey("Close"))
            else -> setKeys(checkoutKey, removeKey, cancelKey("Close"))
        }
    }

    /** Every cell padded to its column's width: the name takes what the others leave. */
    private fun fill(width: Int) {
        builtFor = width
        val rows = vaults.map { v ->
            listOf(
                v.label.ifEmpty { "(no name)" },
                v.id.take(8),
                v.size?.let(::formatSize) ?: "?",
                v.info?.devices?.joinToString { it.label.trim().ifEmpty { it.id.take(8) } }.orEmpty().ifEmpty { "-" },
                localCopy(v.id)?.let { shortPath(it, 24) } ?: "",
            )
        }
        val headers = HEADERS
        val others = (1 until headers.size).map { i -> maxOf(headers[i].length, rows.maxOfOrNull { it[i].length } ?: 0).coerceAtMost(24) }
        val widths = listOf((width - others.sum() - headers.size).coerceAtLeast(12)) + others
        fun fit(text: String, w: Int) = if (text.length <= w) text.padEnd(w) else text.take(w - 1) + "…"
        val model = TableModel<String>(*headers.mapIndexed { i, c -> fit(c, widths[i]) }.toTypedArray())
        for (row in rows) model.addRow(row.mapIndexed { i, c -> fit(c, widths[i]) })
        val selected = table.selectedRow
        table.tableModel = model
        table.selectedRow = selected.coerceIn(0, (rows.size - 1).coerceAtLeast(0))
    }

    private companion object {
        val HEADERS = listOf("Vault", "ID", "Size", "Trezors", "On this computer")
    }
}
