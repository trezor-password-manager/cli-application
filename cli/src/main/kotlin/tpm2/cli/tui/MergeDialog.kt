package tpm2.cli.tui

import com.googlecode.lanterna.SGR
import com.googlecode.lanterna.gui2.*
import tpm2.app.MergeModel

/**
 * Vault › Merge with vault, a copy chosen (see [MergeModel]): its new, updated and deleted items,
 * each group ticked to be merged or not (Space or a click). True: merge the ones ticked.
 */
internal class MergeDialog(private val model: MergeModel) : ResultDialog<Boolean>("Merge with “${model.name}”") {
    override val widthPercent = 0

    init {
        val grid = Panel(GridLayout(3).setHorizontalSpacing(2).setVerticalSpacing(0))
        var first: CheckBox? = null
        for (row in model.rows) {
            val box = CheckBox(row.group.title).setChecked(row.checked).setEnabled(row.enabled)
            box.addListener { model.toggle(row.group); keys() }
            if (row.enabled && first == null) first = box
            grid.addComponent(box)
            grid.addComponent(Label(row.count.toString()).addStyle(SGR.BOLD))
            grid.addComponent(hint(if (row.enabled) "${row.does}: ${row.names}" else ""), GRID_FILL)
        }
        layout(
            Panel(LinearLayout(Direction.VERTICAL)).apply {
                addComponent(Label(model.intro))
                addComponent(EmptySpace())
                addComponent(grid, FILL)
                model.keptText?.let {
                    addComponent(EmptySpace())
                    addComponent(hint(it))
                }
            },
        )
        keys()
        defaultAction = { press(MergeModel.Action.MERGE) }
        first?.takeFocus()
    }

    /** The key bar: F2 Merge only while a group is ticked. */
    private fun keys() = setKeys(*keysOf(model.keys, ::press))

    private fun press(action: MergeModel.Action) {
        when (action) {
            MergeModel.Action.HELP -> TextDialog("Help: merging", Label(model.help)).showDialog(textGUI as WindowBasedTextGUI)
            MergeModel.Action.MERGE -> if (model.canMerge) finish(true)
            MergeModel.Action.DETAILS -> TextViewDialog(model.report()).showDialog(textGUI as WindowBasedTextGUI)
            MergeModel.Action.CANCEL -> cancel()
        }
    }
}

/** What Vault › Merge offers to merge from: a copy found, or another folder to look in. */
internal sealed interface MergeSourceChoice {
    data class Copy(val copy: tpm2.app.VaultCopy) : MergeSourceChoice
    data object Elsewhere : MergeSourceChoice
}
