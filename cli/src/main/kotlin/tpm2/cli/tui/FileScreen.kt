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
import tpm2.app.FileScreenModel
import tpm2.vault.FileEntry
import tpm2.vault.FileStatus

/**
 * A file's screen (see [FileScreenModel]), over the whole screen in place of the list: its title and
 * note, where it came from and how the file there compares, the item it belongs to, and its content
 * as text. Shown to read; F4 Edit makes the title, the note and the text editable, F2 Save keeps
 * them. [act] runs the model's long actions; [chooseExport] and [chooseSource] pick where to export
 * to and what to import; [showOwner] opens the item it belongs to ("Belongs to" is a button then;
 * else just its title, e.g. opened from the item).
 */
internal class FileScreenDialog(
    private val model: FileScreenModel,
    private val act: (suspend () -> Unit) -> Unit,
    private val chooseExport: (FileEntry) -> String?,
    private val chooseSource: (FileEntry) -> String?,
    showOwner: (() -> Unit)? = null,
    /** The screen's width: the path cut to fit beside its name and how the file there compares. */
    columns: Int = 100,
) : ResultDialog<Unit>(model.state.value.file.name) {
    private val pathWidth = (columns - 4 - 15 - 2 - 22).coerceAtLeast(16)
    /** The checksum on one line, or on two of 32 in a narrow screen. */
    private val shaLine = if (columns - 4 - 15 >= 64) 64 else 32
    private val sha = Label("")

    override val widthPercent = 100

    private val titleField = field(model.state.value.title)
    private val noteField = field(model.state.value.note, rows = 2)
    private val place = Label("").setForegroundColor(Colors.url)
    private val status = Label("")
    private var ownerButton: KeyButton? = null
    private val box = EditField(TerminalSize(40, 10), model.state.value.text, TextBox.Style.MULTI_LINE)
    private val notShown = hint("")
    private val findField = EditField(TerminalSize(30, 1))
    private val findCount = Label("").setForegroundColor(Colors.title)
    /** F7, Ctrl+F: what to find, how many there are; ↓ ↑ (Enter) the next, the one before; Esc closes it. */
    private val findBar = Panel(LinearLayout(Direction.HORIZONTAL).setSpacing(1)).apply {
        addComponent(fieldName("Find", Colors.title))
        addComponent(findField)
        addComponent(findCount)
        addComponent(hint(" ↓ Enter: next  ↑: previous  Esc: close"))
    }
    private val info = Label("").setForegroundColor(Colors.hint)
    private val error = ErrorLabel()

    init {
        setHints(listOf(Window.Hint.MODAL, Window.Hint.FULL_SCREEN))
        val s = model.state.value
        titleField.setTextChangeListener { text, byUser -> if (byUser) { model.setTitle(text); draw() } }
        noteField.setTextChangeListener { text, byUser -> if (byUser) { model.setNote(text); draw() } }
        box.setCaretPosition(0, 0)
        // Lanterna's box drops the empty lines at the end: the file's are kept (they can't be seen).
        box.setTextChangeListener { text, byUser ->
            if (byUser) {
                model.setText(text.trimEnd('\n') + model.state.value.savedText.takeLastWhile { it == '\n' })
                draw()
            }
        }
        layout(
            Panel(LinearLayout(Direction.VERTICAL).setSpacing(0)).apply {
                addComponent(Form().apply {
                    row("Title", Colors.title, titleField)
                    row("Note", Colors.note, noteField)
                    row("Imported from", Colors.url, Panel(LinearLayout(Direction.HORIZONTAL).setSpacing(2)).apply {
                        addComponent(place)
                        addComponent(status)
                    })
                    row("SHA-256", null, sha)
                    s.owner?.let { owner ->
                        if (showOwner != null) {
                            val button = KeyButton(owner, maxWidth = 40) {
                                showOwner()
                                model.ownerChanged()
                                draw()
                            }
                            ownerButton = button
                            row("Belongs to", Colors.title, Panel(LinearLayout(Direction.HORIZONTAL)).apply { addComponent(button) })
                        } else {
                            row("Belongs to", Colors.title, Label(owner))
                        }
                    }
                }, FILL)
                addComponent(EmptySpace(TerminalSize(1, 1)))
                addComponent(findBar)
                if (s.notShown == null) {
                    addComponent(box, LinearLayout.createLayoutData(LinearLayout.Alignment.Fill, LinearLayout.GrowPolicy.CanGrow))
                } else {
                    addComponent(notShown, LinearLayout.createLayoutData(LinearLayout.Alignment.Fill, LinearLayout.GrowPolicy.CanGrow))
                }
                addComponent(EmptySpace(TerminalSize(1, 1)))
                addComponent(info)
                addComponent(error)
            },
        )
        findField.setTextChangeListener { text, byUser ->
            if (byUser) {
                model.find(text)
                showFound()
                draw()
            }
        }
        findBar.setVisible(false)
        draw()
    }

    /** The match shown selected in the text, in sight. */
    private fun showFound() {
        model.state.value.found?.let { box.selectRange(it) }
    }

    private fun draw() {
        val s = model.state.value
        setTitle(s.file.name + if (s.editing) " (editing)" else "")
        for (f in listOf(titleField, noteField, box)) f.isReadOnly = !s.editing
        if (titleField.text != s.title) titleField.text = s.title
        if (noteField.text != s.note) noteField.text = s.note
        if (box.text.trimEnd('\n') != s.text.trimEnd('\n')) box.text = s.text
        place.text = s.file.path?.let { shortPath(kotlin.io.path.Path(it), pathWidth) } ?: "not known"
        status.text = if (s.file.path == null) "" else s.status.text
        sha.text = s.file.sha256?.chunked(shaLine)?.joinToString("\n") ?: "not known"
        status.setForegroundColor(when (s.status) {
            FileStatus.SAME -> Colors.available
            FileStatus.CHANGED, FileStatus.MISSING -> Colors.warning
            FileStatus.UNKNOWN -> Colors.hint
        })
        s.owner?.let { ownerButton?.text = it }
        notShown.text = s.notShownText
        findBar.setVisible(s.findOpen)
        findCount.text = s.findText
        info.text = s.info
        error.text = s.error.orEmpty()
        setKeys(*model.keys.map { key ->
            Key(KeyType.entries[KeyType.F1.ordinal + key.fKey - 1], key.label) { press(key.action) }.apply { if (key.danger) danger() }
        }.toTypedArray())
    }

    /** Esc: as F10 (Cancel editing, or Close), or the find bar closed; Ctrl+F: Find; in the find field, ↓ ↑ Enter go through the matches. */
    override fun handleInput(key: KeyStroke): Boolean {
        val inFind = focusedInteractable === findField
        when {
            key.keyType == KeyType.Escape && model.state.value.findOpen -> {
                model.closeFind()
                draw()
                if (model.state.value.notShown == null) box.takeFocus()
            }
            key.keyType == KeyType.Escape -> press(FileScreenModel.Action.CLOSE)
            key.keyType == KeyType.Character && key.isCtrlDown && key.character.lowercaseChar() == 'f' -> press(FileScreenModel.Action.FIND)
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

    private fun press(action: FileScreenModel.Action) {
        val gui = textGUI as WindowBasedTextGUI
        val file = model.state.value.file
        when (action) {
            FileScreenModel.Action.HELP -> help()
            FileScreenModel.Action.EDIT -> {
                model.edit()
                draw()
                if (model.state.value.notShown == null) {
                    box.setCaretPosition(0, 0) // from the top
                    box.takeFocus()
                } else {
                    titleField.takeFocus()
                }
            }
            FileScreenModel.Action.SAVE -> act { model.save() }
            FileScreenModel.Action.EXPORT -> chooseExport(file)?.let { target -> act { model.export(target) } }
            FileScreenModel.Action.RESTORE -> act { model.restore() }
            // Changed where it came from: that one again, if wanted; else one chosen.
            FileScreenModel.Action.REIMPORT -> {
                val question = model.reimportQuestion
                if (question != null && confirm(gui, "Re-import", question)) {
                    act { model.reimport(null) }
                } else {
                    chooseSource(file)?.let { source -> act { model.reimport(source) } }
                }
            }
            // To the trash: no question; in the trash, for good: asked first.
            FileScreenModel.Action.DELETE -> {
                val question = model.deleteQuestion
                if (question != null && !confirmDelete(gui, "Delete for good", question)) return
                model.delete()
            }
            FileScreenModel.Action.FIND -> {
                model.openFind()
                draw()
                findField.takeFocus()
                if (findField.text.isNotEmpty()) findField.selectAll()
                return
            }
            FileScreenModel.Action.DETACH -> {} // the GUI's
            FileScreenModel.Action.CLOSE -> {
                val question = model.cancelQuestion
                if (question != null && !confirm(gui, "Discard changes?", question)) return
                model.cancel()
            }
        }
        if (model.state.value.done) return finish(Unit)
        draw()
    }

    /** F1: what it shows and what the keys do. */
    private fun help() {
        val body = Panel(LinearLayout(Direction.VERTICAL)).apply {
            addComponent(Label(
                "The file decrypted into memory only: nothing is written to the disk.\n" +
                    "Shown to read; F4 to change the title, the note and the text.",
            ))
            addComponent(EmptySpace())
            addComponent(heading("Fields"))
            addComponent(helpTable(listOf(
                "Title" to "the Trezor shows it when decrypting; not the file name",
                "Note" to "not secret; searchable",
                "Imported from" to "where from, and the file there: same, differs or missing",
                "SHA-256" to "the checksum of the content in the vault",
                "Belongs to" to "the password it's attached to; its button shows it",
            ), keys = false))
            addComponent(EmptySpace())
            addComponent(heading("Keys"))
            addComponent(helpTable(listOf(
                "F3" to "export: decrypt a copy to a place you choose (confirm)",
                "F4" to "edit; then F2 saves (a new title asks the Trezor once)",
                "F5" to "restore: decrypt it back to where it came from (confirm)",
                "F6" to "re-import: the changed file there, or one you choose",
                "F8" to "to the trash; there, delete it for good (asks first)",
                "F7, Ctrl+F" to "find in the text: ↓ or Enter the next, ↑ the one before",
                "Ctrl+C" to "copy what's selected (Shift+arrows, Ctrl+A)",
                "F10, Esc" to "editing: cancel (asks if changed); else close",
            ), keys = true))
        }
        TextDialog("Help: File", body).showDialog(textGUI as WindowBasedTextGUI)
    }
}
