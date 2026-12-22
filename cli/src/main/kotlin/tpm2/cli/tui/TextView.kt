package tpm2.cli.tui

import com.googlecode.lanterna.TerminalSize
import com.googlecode.lanterna.gui2.Direction
import com.googlecode.lanterna.gui2.EmptySpace
import com.googlecode.lanterna.gui2.Label
import com.googlecode.lanterna.gui2.LinearLayout
import com.googlecode.lanterna.gui2.Panel
import com.googlecode.lanterna.gui2.TextBox
import com.googlecode.lanterna.gui2.Window
import com.googlecode.lanterna.input.KeyStroke
import com.googlecode.lanterna.input.KeyType
import tpm2.app.TextViewModel

/**
 * A text to read over the whole screen (see [TextViewModel]): the log, what a merge would do. It
 * can be selected and copied (Ctrl+C); F7 (Ctrl+F) finds in it, ↓ ↑ (Enter) through the matches;
 * Esc closes the find bar, then it.
 */
internal class TextViewDialog(private val model: TextViewModel) : ResultDialog<Unit>(model.title) {
    override val widthPercent = 100

    private val box = EditField(TerminalSize(40, 10), model.text, TextBox.Style.MULTI_LINE)
    private val findField = EditField(TerminalSize(30, 1))
    private val findCount = Label("").setForegroundColor(Colors.title)
    private val findBar = Panel(LinearLayout(Direction.HORIZONTAL).setSpacing(1)).apply {
        addComponent(fieldName("Find", Colors.title))
        addComponent(findField)
        addComponent(findCount)
        addComponent(hint(" ↓ Enter: next  ↑: previous  Esc: close"))
    }

    init {
        setHints(listOf(Window.Hint.MODAL, Window.Hint.FULL_SCREEN))
        box.isReadOnly = true
        // The end in sight (a log's latest lines); a report from its start.
        if (model.fromEnd) box.setCaretPosition(box.lineCount - 1, 0) else box.setCaretPosition(0, 0)
        findField.setTextChangeListener { text, byUser ->
            if (byUser) {
                model.find(text)
                showFound()
                draw()
            }
        }
        layout(
            Panel(LinearLayout(Direction.VERTICAL).setSpacing(0)).apply {
                if (model.info.isNotEmpty()) addComponent(hint(model.info))
                addComponent(findBar)
                addComponent(box, LinearLayout.createLayoutData(LinearLayout.Alignment.Fill, LinearLayout.GrowPolicy.CanGrow))
                addComponent(EmptySpace(TerminalSize(1, 1)))
            },
        )
        draw()
    }

    private fun showFound() {
        model.state.value.found?.let { box.selectRange(it) }
    }

    private fun draw() {
        val s = model.state.value
        findBar.setVisible(s.findOpen)
        findCount.text = s.findText
        setKeys(*model.keys.map { key -> Key(KeyType.entries[KeyType.F1.ordinal + key.fKey - 1], key.label) { press(key.action) } }.toTypedArray())
    }

    override fun handleInput(key: KeyStroke): Boolean {
        val inFind = focusedInteractable === findField
        when {
            key.keyType == KeyType.Escape && model.state.value.findOpen -> {
                model.closeFind()
                draw()
                box.takeFocus()
            }
            key.keyType == KeyType.Escape -> press(TextViewModel.Action.CLOSE)
            key.keyType == KeyType.Character && key.isCtrlDown && key.character.lowercaseChar() == 'f' -> press(TextViewModel.Action.FIND)
            inFind && (key.keyType == KeyType.Enter || key.keyType == KeyType.ArrowDown) -> next(+1)
            inFind && key.keyType == KeyType.ArrowUp -> next(-1)
            else -> return super.handleInput(key)
        }
        return true
    }

    private fun next(step: Int) {
        model.findNext(step)
        showFound()
        draw()
    }

    private fun press(action: TextViewModel.Action) {
        when (action) {
            TextViewModel.Action.FIND -> {
                model.openFind()
                draw()
                findField.takeFocus()
                if (findField.text.isNotEmpty()) findField.selectAll()
            }
            TextViewModel.Action.CLOSE -> {
                model.close()
                close()
            }
        }
    }
}
