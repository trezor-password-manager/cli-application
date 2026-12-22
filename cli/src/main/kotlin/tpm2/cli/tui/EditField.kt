package tpm2.cli.tui

import com.googlecode.lanterna.TerminalPosition
import com.googlecode.lanterna.TerminalSize
import com.googlecode.lanterna.gui2.Interactable
import com.googlecode.lanterna.gui2.TextBox
import com.googlecode.lanterna.gui2.TextGUIGraphics
import com.googlecode.lanterna.input.KeyStroke
import com.googlecode.lanterna.input.KeyType
import com.googlecode.lanterna.input.MouseAction
import com.googlecode.lanterna.input.MouseActionType
import java.util.regex.Pattern

/**
 * A text field with a selection and the clipboard: Shift+arrows (and Shift+Home/End) select,
 * Ctrl+A selects everything, Ctrl+C copies, Ctrl+X cuts and Ctrl+V pastes. Typing, Backspace or
 * Delete replace the selection. With the mouse: press and drag to select, double-click for a word.
 * A right-click (or Shift+F10) opens a menu: Cut, Copy, Paste, Select all.
 *
 * A masked field (a hidden password) can't be copied from. A [secret] field copies like the
 * passwords do: the clipboard is cleared after a while.
 */
internal open class EditField(
    size: TerminalSize,
    text: String = "",
    style: Style = Style.SINGLE_LINE,
) : TextBox(size, text, style) {
    /** Whether the content is secret (copied to the clipboard only for a while). */
    var secret = false

    /** Where the selection started; the caret is its other end. `null`: nothing selected. */
    private var anchor: TerminalPosition? = null
    private var pattern: Pattern? = null
    private var lastClick = 0L
    private var lastClickAt: TerminalPosition? = null

    init {
        setRenderer(SelectionRenderer())
    }

    override fun setValidationPattern(validationPattern: Pattern?): TextBox {
        pattern = validationPattern
        return super.setValidationPattern(validationPattern)
    }

    /** The selected text; empty if nothing is selected. */
    val selectedText: String
        get() = selection()?.let { (from, to) -> text(from, to) } ?: ""

    fun selectAll() {
        val last = lineCount - 1
        anchor = TerminalPosition(0, 0)
        setCaretPosition(last, getLine(last).length)
        invalidate()
    }

    /** Selects [range] of the text (offsets in it, its lines joined by line breaks), the caret at its end: in sight. */
    fun selectRange(range: IntRange) {
        fun at(offset: Int): TerminalPosition {
            var row = 0
            var start = 0
            while (row < lineCount - 1 && start + getLine(row).length < offset) {
                start += getLine(row).length + 1
                row++
            }
            return TerminalPosition((offset - start).coerceIn(0, getLine(row).length), row)
        }
        val from = at(range.first)
        val to = at(range.last + 1)
        anchor = from
        setCaretPosition(to.row, to.column)
        invalidate()
    }

    override fun handleKeyStroke(key: KeyStroke): Interactable.Result {
        if (key is MouseAction) return mouse(key)
        if (key.keyType == KeyType.F10 && key.isShiftDown) return Interactable.Result.HANDLED.also { contextMenu(caretOnScreen()) }
        // Alt+letter is the window's (menus): it types nothing (Alt+2 isn't "2").
        if (key.isAltDown && key.keyType == KeyType.Character) return Interactable.Result.UNHANDLED
        val ctrl = key.isCtrlDown && !key.isAltDown && key.keyType == KeyType.Character
        if (ctrl) {
            when (key.character.lowercaseChar()) {
                'a' -> selectAll()
                'c' -> copy()
                'x' -> if (copy() && !isReadOnly) replaceSelection("")
                'v' -> paste()
            }
            return Interactable.Result.HANDLED // other Ctrl+letters type nothing
        }
        if (key.isShiftDown && key.keyType in MOVES) return select(key)
        // Read-only, all of it in sight (fewer lines than rows): ↓ goes on to what's next. (Lanterna
        // waits for the view's bottom to be the last line exactly, which it never is then.)
        if (isReadOnly && key.keyType == KeyType.ArrowDown && renderer.viewTopLeft.row + size.rows >= lineCount) {
            return Interactable.Result.MOVE_FOCUS_DOWN
        }
        val selected = selection()
        if (selected != null && !isReadOnly) {
            when (key.keyType) {
                KeyType.Backspace, KeyType.Delete -> return Interactable.Result.HANDLED.also { replaceSelection("") }
                KeyType.Character -> replaceSelection("")
                KeyType.Enter -> if (lineCount > 1 || isMultiLine()) replaceSelection("")
                else -> {}
            }
        }
        anchor = null
        invalidate()
        return super.handleKeyStroke(key)
    }

    override fun afterLeaveFocus(direction: Interactable.FocusChangeDirection?, nextInFocus: Interactable?) {
        anchor = null
        super.afterLeaveFocus(direction, nextInFocus)
    }

    /** A press puts the caret there, a drag selects up to the mouse, a double-click selects a word. */
    private fun mouse(action: MouseAction): Interactable.Result {
        // A right-click: the menu, the selection kept if it was clicked (else the caret goes there).
        if (action.actionType == MouseActionType.CLICK_DOWN && action.button == RIGHT_BUTTON) {
            if (!isFocused) takeFocus()
            val at = positionAt(action.position)
            val inSelection = selection()?.let { (from, to) -> !before(at, from) && before(at, to) } == true
            if (!inSelection) {
                anchor = null
                setCaretPosition(at.row, at.column)
            }
            invalidate()
            contextMenu(action.position.withRelativeRow(1))
            return Interactable.Result.HANDLED
        }
        when (action.actionType) {
            MouseActionType.CLICK_DOWN -> {
                if (!isFocused) takeFocus()
                val at = positionAt(action.position)
                val now = System.currentTimeMillis()
                val double = at == lastClickAt && now - lastClick < DOUBLE_CLICK_MS
                lastClick = if (double) 0 else now
                lastClickAt = at
                setCaretPosition(at.row, at.column)
                anchor = at
                if (double) selectWord(at)
            }
            MouseActionType.DRAG -> {
                val at = positionAt(action.position)
                if (anchor == null) anchor = caretPosition
                setCaretPosition(at.row, at.column)
            }
            MouseActionType.CLICK_RELEASE -> if (anchor == caretPosition) anchor = null
            else -> return super.handleKeyStroke(action) // the wheel scrolls
        }
        invalidate()
        return Interactable.Result.HANDLED
    }

    /** The text position under a screen position, clamped to the text (a drag may leave the field). */
    private fun positionAt(screen: TerminalPosition): TerminalPosition {
        val view = renderer.viewTopLeft
        val row = (screen.row - globalPosition.row + view.row).coerceIn(0, lineCount - 1)
        val column = (screen.column - globalPosition.column + view.column).coerceIn(0, getLine(row).length)
        return TerminalPosition(column, row)
    }

    /** Selects the word (letters and digits, or else a run of other non-space characters) at [at]. */
    private fun selectWord(at: TerminalPosition) {
        val line = getLine(at.row)
        if (line.isEmpty()) return
        val index = at.column.coerceAtMost(line.length - 1)
        val kind = { c: Char -> if (c.isLetterOrDigit() || c == '_') 0 else if (c.isWhitespace()) 1 else 2 }
        val k = kind(line[index])
        var start = index
        while (start > 0 && kind(line[start - 1]) == k) start--
        var end = index + 1
        while (end < line.length && kind(line[end]) == k) end++
        anchor = TerminalPosition(start, at.row)
        setCaretPosition(at.row, end)
    }

    /** Shift + a move: the caret moves, the selection follows. */
    private fun select(key: KeyStroke): Interactable.Result {
        val start = anchor ?: caretPosition
        val result = super.handleKeyStroke(KeyStroke(key.keyType, false, false, false))
        anchor = start.takeIf { it != caretPosition }
        invalidate()
        // Shift+↑/↓ in a one-line field: no move to the next field.
        return if (result == Interactable.Result.HANDLED) result else Interactable.Result.HANDLED
    }

    /** Cut, Copy, Paste and Select all, at [at] on the screen; what can't be done now is gray. */
    private fun contextMenu(at: TerminalPosition) {
        val gui = textGUI as? com.googlecode.lanterna.gui2.WindowBasedTextGUI ?: return
        val selected = selectedText.isNotEmpty()
        val hidden = mask != null
        val lines = listOf(
            PopupLine.Item(FieldAction.CUT, "Cut", "Ctrl+X", enabled = selected && !hidden && !isReadOnly),
            PopupLine.Item(FieldAction.COPY, "Copy", "Ctrl+C", enabled = selected && !hidden),
            PopupLine.Item(FieldAction.PASTE, "Paste", "Ctrl+V", enabled = !isReadOnly && clipboard != null),
            PopupLine.Separator,
            PopupLine.Item(FieldAction.SELECT_ALL, "Select all", "Ctrl+A", enabled = text.isNotEmpty()),
        )
        val chosen = (MenuPopup(lines, at.column, at.row).choose(gui) as? MenuPopup.Result.Run)?.command ?: return
        when (chosen as FieldAction) {
            FieldAction.CUT -> if (copy() && !isReadOnly) replaceSelection("")
            FieldAction.COPY -> copy()
            FieldAction.PASTE -> paste()
            FieldAction.SELECT_ALL -> selectAll()
        }
        invalidate()
    }

    private enum class FieldAction { CUT, COPY, PASTE, SELECT_ALL }

    /** Where the caret is on the screen, just below it (for the menu Shift+F10 opens). */
    private fun caretOnScreen(): TerminalPosition {
        val view = renderer.viewTopLeft
        return globalPosition.withRelative(caretPosition.column - view.column, caretPosition.row - view.row + 1)
    }

    private fun before(a: TerminalPosition, b: TerminalPosition) = a.row < b.row || (a.row == b.row && a.column < b.column)

    /** Copies the selection; false if there was nothing to copy (or it's hidden). */
    private fun copy(): Boolean {
        val text = selectedText
        if (text.isEmpty() || mask != null) return false
        val clipboard = clipboard ?: return false
        Toast.show(textGUI, if (secret) clipboard.copySecret(text, "Selection") else clipboard.copy(text))
        return true
    }

    private fun paste() {
        if (isReadOnly) return
        val pasted = clipboard?.paste() ?: return
        replaceSelection(if (isMultiLine()) pasted.replace("\r\n", "\n") else pasted.lines().joinToString(" ").trimEnd())
    }

    /** Replaces the selection (or inserts at the caret) with [replacement], if the result is valid. */
    private fun replaceSelection(replacement: String) {
        val (from, to) = selection() ?: (caretPosition to caretPosition)
        val before = text(TerminalPosition(0, 0), from)
        val after = text(to, TerminalPosition(getLine(lineCount - 1).length, lineCount - 1))
        val result = before + replacement + after
        val valid = pattern?.let { p -> result.split("\n").all { it.isEmpty() || p.matcher(it).matches() } } ?: true
        if (!valid) return
        anchor = null
        text = result
        // The caret goes after what was inserted.
        val upToCaret = before + replacement
        val row = upToCaret.count { it == '\n' }
        setCaretPosition(row, upToCaret.length - (upToCaret.lastIndexOf('\n') + 1))
        invalidate()
    }

    /** The selection's start and end, in order; `null` if nothing is selected. */
    private fun selection(): Pair<TerminalPosition, TerminalPosition>? {
        val a = anchor ?: return null
        val c = caretPosition.let { it.withColumn(it.column.coerceAtMost(getLine(it.row).length)) }
        if (a == c) return null
        return if (a.row < c.row || (a.row == c.row && a.column < c.column)) a to c else c to a
    }

    /** The text between two positions (in order). */
    private fun text(from: TerminalPosition, to: TerminalPosition): String =
        if (from.row == to.row) getLine(from.row).substring(from.column, to.column)
        else buildString {
            append(getLine(from.row).substring(from.column))
            for (row in from.row + 1 until to.row) append('\n').append(getLine(row))
            append('\n').append(getLine(to.row).substring(0, to.column))
        }

    private fun isMultiLine() = preferredSize.rows > 1

    /** Lanterna's drawing, then the selected part again in the selection's colors. */
    private inner class SelectionRenderer : DefaultTextBoxRenderer() {
        override fun drawComponent(graphics: TextGUIGraphics, component: TextBox) {
            super.drawComponent(graphics, component)
            val (from, to) = selection() ?: return
            val view = viewTopLeft
            val columns = graphics.size.columns - if (lineCount > graphics.size.rows && graphics.size.columns > 1) 1 else 0
            graphics.setForegroundColor(Colors.textSelection).setBackgroundColor(Colors.textSelectionBackground)
            for (row in 0 until graphics.size.rows) {
                val line = row + view.row
                if (line !in from.row..to.row || line >= lineCount) continue
                val text = getLine(line)
                val start = if (line == from.row) from.column else 0
                // A selected line break shows as one selected space.
                val end = if (line == to.row) to.column else text.length + 1
                for (index in start until end) {
                    val x = index - view.column
                    if (x !in 0 until columns) continue
                    val ch = when {
                        index >= text.length -> ' '
                        mask != null -> mask
                        else -> text[index]
                    }
                    graphics.setCharacter(x, row, ch)
                }
            }
        }
    }

    companion object {
        /** The app's clipboard; set when the TUI starts. */
        @Volatile var clipboard: tpm2.app.Clipboard? = null

        private const val DOUBLE_CLICK_MS = 400L

        private val MOVES = setOf(
            KeyType.ArrowLeft, KeyType.ArrowRight, KeyType.ArrowUp, KeyType.ArrowDown, KeyType.Home, KeyType.End,
        )
    }
}

/**
 * A path to read and copy, not to edit: plain text (no field background) until focused; it can
 * still be selected (drag, or Ctrl+A) and copied (Ctrl+C).
 */
internal class PathField(path: java.nio.file.Path) : EditField(TerminalSize(30, 1), path.toString()) {
    init {
        isReadOnly = true
    }
}
