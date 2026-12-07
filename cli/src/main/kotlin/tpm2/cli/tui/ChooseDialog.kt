package tpm2.cli.tui

import com.googlecode.lanterna.TerminalSize
import com.googlecode.lanterna.gui2.*
import com.googlecode.lanterna.gui2.table.TableModel
import com.googlecode.lanterna.input.KeyType

/**
 * Lets the user pick one of [items], shown as rows of [columns] (by [cells]): Enter, F2 or a
 * double click chooses, F10 or Esc cancels. [text] explains above the list, [hintFor] under it
 * for the highlighted row.
 */
internal class ChooseDialog<T : Any>(
    title: String,
    text: String,
    private val columns: List<String>,
    private val items: List<T>,
    private val cells: (T) -> List<String>,
    private val hintFor: (T) -> String = { "" },
    chooseLabel: String = "Choose",
) : ResultDialog<T>(title) {
    private val hint = hint("")
    private var builtFor = 0
    private val table = object : ClickableTable(*columns.toTypedArray(), onMove = { showHint() }) {
        // The columns share the width the dialog gives (known once drawn).
        override fun onBeforeDrawing() {
            super.onBeforeDrawing()
            if (size.columns > 0 && size.columns != builtFor) fill(size.columns)
        }
    }.apply {
        setVisibleRows(items.size.coerceIn(3, 12))
        preferredSize = TerminalSize(60, items.size.coerceIn(3, 12) + 1)
    }

    init {
        table.setSelectAction { choose() }
        fill(table.preferredSize.columns)
        layout(
            Panel(LinearLayout(Direction.VERTICAL)).apply {
                addComponent(Label(text))
                addComponent(EmptySpace())
                addComponent(table, FILL)
                addComponent(hint)
            },
            Key(KeyType.F2, chooseLabel) { choose() },
            cancelKey(),
        )
        table.takeFocus()
        showHint()
    }

    private fun choose() {
        items.getOrNull(table.selectedRow)?.let(::finish)
    }

    private fun showHint() {
        hint.text = items.getOrNull(table.selectedRow)?.let(hintFor) ?: ""
    }

    /** Every cell padded to its column's width: the first column takes what the others leave. */
    private fun fill(width: Int) {
        builtFor = width
        val rows = items.map(cells)
        val natural = columns.indices.map { i -> maxOf(columns[i].length, rows.maxOfOrNull { it[i].length } ?: 0) }
        val others = natural.drop(1).map { it.coerceAtMost(30) }
        val first = (width - others.sum() - columns.size).coerceAtLeast(12)
        val widths = listOf(first) + others
        fun fit(text: String, w: Int) = if (text.length <= w) text.padEnd(w) else text.take(w - 1) + "…"
        val model = TableModel<String>(*columns.mapIndexed { i, c -> fit(c, widths[i]) }.toTypedArray())
        for (row in rows) model.addRow(row.mapIndexed { i, c -> fit(c, widths[i]) })
        val selected = table.selectedRow
        table.tableModel = model
        table.selectedRow = selected.coerceIn(0, (rows.size - 1).coerceAtLeast(0))
    }
}
