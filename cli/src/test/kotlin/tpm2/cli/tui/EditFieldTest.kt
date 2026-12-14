package tpm2.cli.tui

import com.googlecode.lanterna.TerminalPosition
import com.googlecode.lanterna.TerminalSize
import com.googlecode.lanterna.TextColor
import com.googlecode.lanterna.gui2.BasicWindow
import com.googlecode.lanterna.input.MouseAction
import com.googlecode.lanterna.input.MouseActionType
import com.googlecode.lanterna.screen.TerminalScreen
import com.googlecode.lanterna.terminal.virtual.DefaultVirtualTerminal
import kotlin.concurrent.thread
import kotlin.test.assertTrue
import com.googlecode.lanterna.gui2.TextBox
import com.googlecode.lanterna.input.KeyStroke
import com.googlecode.lanterna.input.KeyType
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class EditFieldTest {
    private class FakeClipboard : tpm2.app.Clipboard {
        var text: String? = null
        var secret = false
        override fun copy(text: String) = "Copied.".also { this.text = text; secret = false }
        override fun copySecret(text: String, what: String) = "Copied.".also { this.text = text; secret = true }
        override fun paste() = text
    }

    private val clipboard = FakeClipboard()

    @BeforeTest
    fun install() {
        EditField.clipboard = clipboard
    }

    @AfterTest
    fun uninstall() {
        EditField.clipboard = null
    }

    private fun EditField.press(type: KeyType, shift: Boolean = false, times: Int = 1) =
        repeat(times) { handleKeyStroke(KeyStroke(type, false, false, shift)) }

    private fun EditField.ctrl(c: Char) = handleKeyStroke(KeyStroke(c, true, false))
    private fun EditField.type(text: String) = text.forEach { handleKeyStroke(KeyStroke(it, false, false)) }

    private fun field(text: String) = EditField(TerminalSize(30, 1), text).apply { setCaretPosition(text.length) }

    @Test
    fun shiftArrowsSelectAndCtrlCCopies() {
        val f = field("hello world")
        f.press(KeyType.ArrowLeft, shift = true, times = 5)
        assertEquals("world", f.selectedText)
        f.ctrl('c')
        assertEquals("world", clipboard.text)
        f.press(KeyType.Home, shift = true)
        assertEquals("hello world", f.selectedText)
        f.press(KeyType.ArrowRight) // a plain move drops the selection
        assertEquals("", f.selectedText)
    }

    @Test
    fun altLettersTypeNothing() {
        val f = field("Personal")
        assertEquals(com.googlecode.lanterna.gui2.Interactable.Result.UNHANDLED, f.handleKeyStroke(KeyStroke('2', false, true)))
        assertEquals("Personal", f.text, "Alt+2 is the window's")
        f.type("2")
        assertEquals("Personal2", f.text)
    }

    @Test
    fun typingAndDeletingReplaceTheSelection() {
        val f = field("hello world")
        f.press(KeyType.ArrowLeft, shift = true, times = 5)
        f.type("there")
        assertEquals("hello there", f.text)
        f.press(KeyType.Home, shift = true)
        f.press(KeyType.Backspace)
        assertEquals("", f.text)
    }

    @Test
    fun ctrlXCutsAndCtrlVPastes() {
        val f = field("abc def")
        f.ctrl('a')
        f.ctrl('x')
        assertEquals("", f.text)
        assertEquals("abc def", clipboard.text)
        f.type("> ")
        f.ctrl('v')
        assertEquals("> abc def", f.text)
        assertEquals(9, f.caretPosition.column)
        // Ctrl+letters type nothing.
        f.ctrl('q')
        assertEquals("> abc def", f.text)
    }

    @Test
    fun pastingIntoOneLineJoinsLinesAndRespectsValidation() {
        val f = field("")
        clipboard.text = "one\ntwo\n"
        f.ctrl('v')
        assertEquals("one two", f.text)
        val digits = EditField(TerminalSize(5, 1), "1").setValidationPattern(Regex("[0-9]{0,3}").toPattern()) as EditField
        clipboard.text = "12a"
        digits.ctrl('v')
        assertEquals("1", digits.text)
        clipboard.text = "23"
        digits.ctrl('v')
        assertEquals("123", digits.text) // inserted at the caret
    }

    @Test
    fun multiLineSelection() {
        val f = EditField(TerminalSize(30, 3), "first\nsecond\nthird", TextBox.Style.MULTI_LINE)
        f.setCaretPosition(0, 2)
        f.press(KeyType.ArrowDown, shift = true)
        assertEquals("rst\nse", f.selectedText)
        f.ctrl('v') // the clipboard is empty: nothing happens
        clipboard.text = "X"
        f.ctrl('v')
        assertEquals("fiXcond\nthird", f.text)
    }

    @Test
    fun hiddenTextIsNotCopiedAndSecretsCopyAsSecrets() {
        val hidden = field("p4ss").apply { setMask('*') } as EditField
        hidden.ctrl('a')
        hidden.ctrl('c')
        assertNull(clipboard.text)
        val shown = field("p4ss").apply { secret = true }
        shown.ctrl('a')
        shown.ctrl('c')
        assertEquals("p4ss", clipboard.text)
        assertEquals(true, clipboard.secret)
    }

    @Test
    fun theSelectionIsDrawnHighlighted() {
        val terminal = com.googlecode.lanterna.terminal.virtual.DefaultVirtualTerminal(TerminalSize(40, 5))
        val screen = com.googlecode.lanterna.screen.TerminalScreen(terminal).also { it.startScreen() }
        val gui = com.googlecode.lanterna.gui2.MultiWindowTextGUI(screen)
        gui.theme = tuiTheme()
        val f = field("hello world")
        val window = com.googlecode.lanterna.gui2.BasicWindow().apply {
            setHints(listOf(com.googlecode.lanterna.gui2.Window.Hint.NO_DECORATIONS, com.googlecode.lanterna.gui2.Window.Hint.FIXED_POSITION))
            position = com.googlecode.lanterna.TerminalPosition.TOP_LEFT_CORNER
            component = f
        }
        gui.addWindow(window)
        f.press(KeyType.ArrowLeft, shift = true, times = 5)
        gui.updateScreen()
        val backgrounds = (0 until 11).map { terminal.getBufferCharacter(com.googlecode.lanterna.TerminalPosition(it, 0)).backgroundColor }
        assertEquals(List(6) { Colors.focusedBackground } + List(5) { Colors.textSelectionBackground }, backgrounds)
        screen.stopScreen()
    }

    /** [f] in a window at the screen's top left corner, so screen and field positions are the same. */
    private fun shown(f: EditField): com.googlecode.lanterna.screen.TerminalScreen {
        val terminal = com.googlecode.lanterna.terminal.virtual.DefaultVirtualTerminal(TerminalSize(40, 6))
        val screen = com.googlecode.lanterna.screen.TerminalScreen(terminal).also { it.startScreen() }
        val gui = com.googlecode.lanterna.gui2.MultiWindowTextGUI(screen)
        gui.addWindow(com.googlecode.lanterna.gui2.BasicWindow().apply {
            setHints(listOf(com.googlecode.lanterna.gui2.Window.Hint.NO_DECORATIONS, com.googlecode.lanterna.gui2.Window.Hint.FIXED_POSITION))
            position = com.googlecode.lanterna.TerminalPosition.TOP_LEFT_CORNER
            component = f
        })
        gui.updateScreen()
        return screen
    }

    private fun EditField.mouse(type: com.googlecode.lanterna.input.MouseActionType, column: Int, row: Int = 0) =
        handleKeyStroke(com.googlecode.lanterna.input.MouseAction(type, 1, com.googlecode.lanterna.TerminalPosition(column, row)))

    @Test
    fun dragSelectsAndDoubleClickSelectsAWord() {
        val f = field("hello big world")
        val screen = shown(f)
        f.mouse(com.googlecode.lanterna.input.MouseActionType.CLICK_DOWN, 2)
        f.mouse(com.googlecode.lanterna.input.MouseActionType.DRAG, 5)
        f.mouse(com.googlecode.lanterna.input.MouseActionType.DRAG, 8)
        f.mouse(com.googlecode.lanterna.input.MouseActionType.CLICK_RELEASE, 8)
        assertEquals("llo bi", f.selectedText)
        // Dragging past the end selects to the end.
        f.mouse(com.googlecode.lanterna.input.MouseActionType.CLICK_DOWN, 6)
        f.mouse(com.googlecode.lanterna.input.MouseActionType.DRAG, 39, 3)
        assertEquals("big world", f.selectedText)
        f.mouse(com.googlecode.lanterna.input.MouseActionType.CLICK_RELEASE, 39, 3)
        // A click without a drag only moves the caret.
        f.mouse(com.googlecode.lanterna.input.MouseActionType.CLICK_DOWN, 1)
        f.mouse(com.googlecode.lanterna.input.MouseActionType.CLICK_RELEASE, 1)
        assertEquals("", f.selectedText)
        assertEquals(1, f.caretPosition.column)
        // Double-click: the word.
        f.mouse(com.googlecode.lanterna.input.MouseActionType.CLICK_DOWN, 7)
        f.mouse(com.googlecode.lanterna.input.MouseActionType.CLICK_RELEASE, 7)
        f.mouse(com.googlecode.lanterna.input.MouseActionType.CLICK_DOWN, 7)
        f.mouse(com.googlecode.lanterna.input.MouseActionType.CLICK_RELEASE, 7)
        assertEquals("big", f.selectedText)
        f.ctrl('c')
        assertEquals("big", clipboard.text)
        screen.stopScreen()
    }

    @Test
    fun dragAcrossLines() {
        val f = EditField(TerminalSize(30, 3), "first\nsecond\nthird", TextBox.Style.MULTI_LINE)
        val screen = shown(f)
        f.mouse(com.googlecode.lanterna.input.MouseActionType.CLICK_DOWN, 3, 0)
        f.mouse(com.googlecode.lanterna.input.MouseActionType.DRAG, 2, 2)
        f.mouse(com.googlecode.lanterna.input.MouseActionType.CLICK_RELEASE, 2, 2)
        assertEquals("st\nsecond\nth", f.selectedText)
        screen.stopScreen()
    }

    @Test
    fun unfocusedFieldsAreBlueAndAClickFocusesThem() {
        val terminal = com.googlecode.lanterna.terminal.virtual.DefaultVirtualTerminal(TerminalSize(40, 5))
        val screen = com.googlecode.lanterna.screen.TerminalScreen(terminal).also { it.startScreen() }
        val gui = com.googlecode.lanterna.gui2.MultiWindowTextGUI(screen)
        gui.theme = tuiTheme()
        val first = field("one")
        val second = field("two")
        gui.addWindow(com.googlecode.lanterna.gui2.BasicWindow().apply {
            setHints(listOf(com.googlecode.lanterna.gui2.Window.Hint.NO_DECORATIONS, com.googlecode.lanterna.gui2.Window.Hint.FIXED_POSITION))
            position = com.googlecode.lanterna.TerminalPosition.TOP_LEFT_CORNER
            component = com.googlecode.lanterna.gui2.Panel().apply { addComponent(first); addComponent(second) }
        })
        first.takeFocus()
        gui.updateScreen()
        fun background(row: Int) = terminal.getBufferCharacter(com.googlecode.lanterna.TerminalPosition(1, row)).backgroundColor
        assertEquals(Colors.focusedBackground, background(0))
        assertEquals(Colors.fieldBackground, background(1), "not focused: a field's own blue")
        // A click on the second field focuses it.
        gui.activeWindow.handleInput(com.googlecode.lanterna.input.MouseAction(com.googlecode.lanterna.input.MouseActionType.CLICK_DOWN, 1, com.googlecode.lanterna.TerminalPosition(1, 1)))
        gui.updateScreen()
        assertEquals(true, second.isFocused)
        assertEquals(Colors.fieldBackground, background(0))
        assertEquals(Colors.focusedBackground, background(1))
        screen.stopScreen()
    }

    @Test
    fun aRightClickOpensCutCopyPasteAndSelectAll() {
        val terminal = DefaultVirtualTerminal(TerminalSize(60, 16))
        val screen = TerminalScreen(terminal).also { it.startScreen() }
        val f = field("hello world")
        val window = BasicWindow().apply { component = f; setCloseWindowWithEscape(true) }
        val ui = thread {
            val gui = TuiGui(screen, TextColor.ANSI.DEFAULT)
            gui.theme = tuiTheme()
            gui.addWindowAndWait(window)
        }
        fun screenText() = (0 until 16).joinToString("\n") { row -> (0 until 60).joinToString("") { terminal.getBufferCharacter(TerminalPosition(it, row)).characterString } }
        fun waitFor(condition: (String) -> Boolean): String {
            val deadline = System.currentTimeMillis() + 5000
            while (true) {
                val text = screenText()
                if (condition(text) || System.currentTimeMillis() > deadline) return text
                Thread.sleep(50)
            }
        }
        fun rightClick(text: String, offset: Int = 0) {
            val lines = waitFor { text in it }.lines()
            val row = lines.indexOfFirst { text in it }
            val at = TerminalPosition(lines[row].indexOf(text) + offset, row)
            terminal.addInput(MouseAction(MouseActionType.CLICK_DOWN, RIGHT_BUTTON, at))
            terminal.addInput(MouseAction(MouseActionType.CLICK_RELEASE, 0, at))
        }
        fun disabled(menu: String, label: String) =
            menu.lines().indexOfFirst { label in it && "Ctrl+" in it }.let { row ->
                terminal.getBufferCharacter(TerminalPosition(menu.lines()[row].indexOf(label), row)).foregroundColor == TextColor.ANSI.BLACK_BRIGHT
            }

        // Nothing selected: Cut and Copy are gray; S runs Select all.
        rightClick("world", 2)
        val menu = waitFor { "Select all" in it }
        assertTrue("Ctrl+X" in menu && "Ctrl+V" in menu, menu)
        assertTrue(disabled(menu, "Cut") && disabled(menu, "Copy") && !disabled(menu, "Paste"), menu)
        terminal.addInput(KeyStroke('s', false, false))
        waitFor { "Select all" !in it }
        assertEquals("hello world", f.selectedText)

        // In the selection: it stays; Copy (down from Cut) copies it.
        rightClick("world", 2)
        waitFor { "Select all" in it }
        terminal.addInput(KeyStroke(KeyType.ArrowDown))
        terminal.addInput(KeyStroke(KeyType.Enter))
        waitFor { "Select all" !in it }
        assertEquals("hello world", clipboard.text)

        // Shift+F10: the same menu at the caret; P pastes over the selection.
        terminal.addInput(KeyStroke(KeyType.F10, false, false, true))
        waitFor { "Select all" in it }
        clipboard.text = "hi"
        terminal.addInput(KeyStroke('p', false, false))
        waitFor { "Select all" !in it }
        assertEquals("hi", f.text)
        terminal.addInput(KeyStroke(KeyType.Escape))
        ui.join(5000)
        screen.stopScreen()
    }
}
