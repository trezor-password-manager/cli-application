package tpm2.cli.tui

import com.googlecode.lanterna.TerminalPosition
import com.googlecode.lanterna.TerminalSize
import com.googlecode.lanterna.TextColor
import com.googlecode.lanterna.input.KeyStroke
import com.googlecode.lanterna.input.KeyType
import com.googlecode.lanterna.screen.TerminalScreen
import com.googlecode.lanterna.terminal.virtual.DefaultVirtualTerminal
import java.nio.file.Files
import java.nio.file.Path
import kotlin.concurrent.thread
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FileChooserTest {
    private val dir: Path = Files.createTempDirectory("tpm2-files")

    @AfterTest
    fun cleanUp() {
        dir.toFile().deleteRecursively()
    }

    /** Shows the dialog on a virtual terminal; returns the terminal and the result (once closed). */
    private fun show(make: () -> FileChooserDialog): Pair<DefaultVirtualTerminal, () -> Path?> {
        val terminal = DefaultVirtualTerminal(TerminalSize(100, 30))
        val screen = TerminalScreen(terminal).also { it.startScreen() }
        var chosen: Path? = null
        val ui = thread { chosen = make().showDialog(com.googlecode.lanterna.gui2.MultiWindowTextGUI(screen, TextColor.ANSI.DEFAULT)) }
        return terminal to { ui.join(5000); screen.stopScreen(); chosen }
    }

    private fun type(terminal: DefaultVirtualTerminal, text: String) = text.forEach { terminal.addInput(KeyStroke(it, false, false)) }

    @Test
    fun theFieldOnTopFollowsTheListAndTakesAPastedPath() {
        dir.resolve("docs").createDirectories()
        dir.resolve("docs/export.json").writeText("{}")
        dir.resolve("a.txt").writeText("a")
        val (terminal, result) = show { FileChooserDialog("Import", dir) }
        dir.resolve("b").createDirectories()
        val first = waitFor(terminal) { "a.txt" in it && "docs/" in it }
        val fieldRow = first.lines().indexOfFirst { "File" in it && dir.toString() in it }
        val rows = first.lines()
        val folderRows = listOf("b/", "docs/").map { name -> rows.indexOfFirst { name in it && "File " !in it } }
        val fileRow = rows.indexOfFirst { "a.txt" in it && "File " !in it }
        assertTrue(fieldRow in 0 until folderRows.first(), "the field is above the list")
        assertTrue(folderRows[0] < folderRows[1] && folderRows[1] < fileRow, "folders first, each by name:\n$first")
        assertTrue(dir.resolve("b").toString() in first, "the first folder is highlighted")
        val header = rows[folderRows.first() - 2]
        assertTrue(header.indexOf("Modified") < header.indexOf("Size") && header.indexOf("Size") < header.indexOf("Name"), header)

        terminal.addInput(KeyStroke(KeyType.ArrowDown))
        waitFor(terminal) { dir.resolve("docs").toString() in it }
        terminal.addInput(KeyStroke(KeyType.Enter)) // opens docs/
        waitFor(terminal) { dir.resolve("docs/export.json").toString() in it }

        // A pasted path, Enter: chosen.
        terminal.addInput(KeyStroke(KeyType.ReverseTab))
        repeat(200) { terminal.addInput(KeyStroke(KeyType.Backspace)) }
        type(terminal, dir.resolve("a.txt").toString())
        terminal.addInput(KeyStroke(KeyType.Enter))
        assertEquals(dir.resolve("a.txt"), result())
    }

    @Test
    fun savingKeepsTheNameWhileTheFolderChanges() {
        dir.resolve("sub").createDirectories()
        val (terminal, result) = show { FileChooserDialog("Export", dir, save = true, suggestedName = "out.pdf") }
        waitFor(terminal) { dir.resolve("out.pdf").toString() in it }
        terminal.addInput(KeyStroke(KeyType.Tab)) // to the list
        terminal.addInput(KeyStroke(KeyType.ArrowUp)) // ".."
        terminal.addInput(KeyStroke(KeyType.ArrowDown)) // "sub/"
        val onSub = waitFor(terminal) { dir.resolve("sub/out.pdf").toString() in it }
        assertTrue(dir.resolve("sub/out.pdf").toString() in onSub, onSub)
        terminal.addInput(KeyStroke(KeyType.Enter)) // into sub/
        waitFor(terminal) { "sub" in it.lines().first { l -> "Save as" in l } }
        terminal.addInput(KeyStroke(KeyType.F2))
        assertEquals(dir.resolve("sub/out.pdf"), result())
    }

    private fun waitFor(terminal: DefaultVirtualTerminal, condition: (String) -> Boolean): String {
        val deadline = System.currentTimeMillis() + 10_000
        while (true) {
            val size = terminal.terminalSize
            val text = (0 until size.rows).joinToString("\n") { row ->
                (0 until size.columns).joinToString("") { col -> terminal.getBufferCharacter(TerminalPosition(col, row)).characterString }.trimEnd()
            }
            if (runCatching { condition(text) }.getOrDefault(false) || System.currentTimeMillis() > deadline) return text
            Thread.sleep(100)
        }
    }
}
