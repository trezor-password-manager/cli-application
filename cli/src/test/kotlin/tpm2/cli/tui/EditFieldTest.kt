package tpm2.cli.tui

import com.googlecode.lanterna.TerminalSize
import com.googlecode.lanterna.gui2.TextBox
import com.googlecode.lanterna.input.KeyStroke
import com.googlecode.lanterna.input.KeyType
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class EditFieldTest {
    private class FakeClipboard : TextClipboard {
        var text: String? = null
        var secret = false
        override fun copy(text: String) = "Copied.".also { this.text = text; secret = false }
        override fun copySecret(text: String) = "Copied.".also { this.text = text; secret = true }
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
}
