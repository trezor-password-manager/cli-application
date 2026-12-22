package tpm2.cli.tui

import com.googlecode.lanterna.TerminalSize
import com.googlecode.lanterna.gui2.Direction
import com.googlecode.lanterna.gui2.EmptySpace
import com.googlecode.lanterna.gui2.Label
import com.googlecode.lanterna.gui2.LinearLayout
import com.googlecode.lanterna.gui2.Panel
import com.googlecode.lanterna.gui2.TextBox
import com.googlecode.lanterna.gui2.Window
import com.googlecode.lanterna.gui2.WindowBasedTextGUI
import com.googlecode.lanterna.input.KeyStroke
import com.googlecode.lanterna.input.KeyType
import tpm2.app.TextFileModel

/**
 * A file shown as text (see [TextFileModel]), over the whole screen in place of the list: to read,
 * then F4 Edit to change it and F2 Save. Its result: [Next.FILE], the file's window is to open
 * (F7); `null`: closed.
 */
internal class TextFileDialog(
    private val model: TextFileModel,
    private val act: (suspend () -> Unit) -> Unit,
) : ResultDialog<TextFileDialog.Next>(model.state.value.file.name) {
    enum class Next { FILE }

    override val widthPercent = 100

    private val box = EditField(TerminalSize(40, 10), model.state.value.text, TextBox.Style.MULTI_LINE)
    private val info = Label("").setForegroundColor(Colors.hint)
    private val error = ErrorLabel()

    init {
        setHints(listOf(Window.Hint.MODAL, Window.Hint.FULL_SCREEN))
        box.isReadOnly = true
        box.setCaretPosition(0, 0)
        // Lanterna's box drops the empty lines at the end: the file's are kept (they can't be seen).
        box.setTextChangeListener { text, byUser ->
            if (byUser) {
                model.setText(text.trimEnd('\n') + model.state.value.saved.takeLastWhile { it == '\n' })
                draw()
            }
        }
        layout(
            Panel(LinearLayout(Direction.VERTICAL).setSpacing(0)).apply {
                addComponent(box, LinearLayout.createLayoutData(LinearLayout.Alignment.Fill, LinearLayout.GrowPolicy.CanGrow))
                addComponent(EmptySpace(TerminalSize(1, 1)))
                addComponent(info)
                addComponent(error)
            },
        )
        draw()
    }

    private fun draw() {
        val s = model.state.value
        title = s.file.name + if (s.editing) " (editing)" else ""
        box.isReadOnly = !s.editing
        if (box.text.trimEnd('\n') != s.text.trimEnd('\n')) box.text = s.text
        info.text = s.info
        error.text = s.error.orEmpty()
        setKeys(*model.keys.map { key -> Key(KeyType.entries[KeyType.F1.ordinal + key.fKey - 1], key.label) { press(key.action) } }.toTypedArray())
    }

    /** Esc: as F10 (Cancel editing, or Close). */
    override fun handleInput(key: KeyStroke): Boolean {
        if (key.keyType == KeyType.Escape) {
            press(TextFileModel.Action.CLOSE)
            return true
        }
        return super.handleInput(key)
    }

    private fun press(action: TextFileModel.Action) {
        when (action) {
            TextFileModel.Action.HELP -> help()
            TextFileModel.Action.EDIT -> {
                model.edit()
                box.setCaretPosition(0, 0) // from the top
                box.takeFocus()
            }
            TextFileModel.Action.SAVE -> act { model.save() }
            TextFileModel.Action.FILE -> {
                model.close()
                return finish(Next.FILE)
            }
            TextFileModel.Action.DETACH -> {} // the GUI's
            TextFileModel.Action.CLOSE -> {
                val question = model.cancelQuestion
                if (question != null && !confirm(textGUI as WindowBasedTextGUI, "Discard changes?", question)) return
                model.cancel()
            }
        }
        if (model.state.value.done) return close()
        draw()
    }

    /** F1: what it is and what the keys do. */
    private fun help() {
        val body = Panel(LinearLayout(Direction.VERTICAL)).apply {
            addComponent(Label(
                "The file decrypted into memory only: nothing is written to the disk.\n" +
                    "Shown to read; F4 to change it, F2 to save (encrypted again).",
            ))
            addComponent(EmptySpace())
            addComponent(heading("Keys"))
            addComponent(helpTable(listOf(
                "F4" to "edit the text",
                "F2" to "save it (editing); the Trezor isn't asked",
                "F7" to "the file's window: title, note, export, re-import",
                "Ctrl+C" to "copy what's selected (Shift+arrows, Ctrl+A)",
                "F10, Esc" to "editing: cancel (asks if changed); else close",
            ), keys = true))
        }
        TextDialog("Help: View file", body).showDialog(textGUI as WindowBasedTextGUI)
    }
}
