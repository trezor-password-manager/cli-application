package tpm2.cli.tui

import com.googlecode.lanterna.TerminalPosition
import com.googlecode.lanterna.TerminalSize
import com.googlecode.lanterna.TextColor
import com.googlecode.lanterna.gui2.MultiWindowTextGUI
import com.googlecode.lanterna.input.KeyStroke
import com.googlecode.lanterna.input.KeyType
import com.googlecode.lanterna.screen.TerminalScreen
import com.googlecode.lanterna.terminal.virtual.DefaultVirtualTerminal
import java.nio.file.Files
import java.nio.file.Path
import kotlin.concurrent.thread
import kotlin.io.path.createDirectories
import kotlin.io.path.isDirectory
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FolderChooserTest {
    private val dir: Path = Files.createTempDirectory("tpm2-folders")

    @AfterTest
    fun cleanUp() {
        dir.toFile().deleteRecursively()
    }

    @Test
    fun listsFoldersFirstAndCreatesAndChoosesFolders() {
        dir.resolve("beta").createDirectories()
        dir.resolve("Alpha").createDirectories()
        dir.resolve("charlie.txt").writeText("x")
        dir.resolve("other/deep").createDirectories()

        val terminal = DefaultVirtualTerminal(TerminalSize(100, 30))
        val screen = TerminalScreen(terminal).also { it.startScreen() }
        var chosen: Path? = null
        var failure: Throwable? = null
        val ui = thread {
            try {
                // The thread that makes the GUI is its GUI thread.
                val gui = MultiWindowTextGUI(screen, TextColor.ANSI.DEFAULT)
                chosen = FolderChooserDialog("Open a folder", dir).showDialog(gui)
            } catch (e: Throwable) {
                failure = e
            }
        }

        val first = waitFor(terminal) { "charlie.txt" in it || failure != null }
        failure?.let { throw it }
        assertTrue("Folder" in first && dir.toString() in first, "the field shows the folder")
        assertTrue("Enter opens" !in first)
        val header = first.lines().first { "Modified" in it }
        assertTrue(header.indexOf("Modified") < header.indexOf("Size") && header.indexOf("Size") < header.indexOf("Name"), header)
        val names = listOf("Alpha/", "beta/", "other/", "charlie.txt").map { first.indexOf(it) }
        assertEquals(names.sorted(), names, "folders first, then files, each by name ignoring case")

        // Moving in the list doesn't change the folder chosen: the one shown.
        terminal.addInput(KeyStroke(KeyType.ArrowDown))
        terminal.addInput(KeyStroke(KeyType.ArrowDown))
        Thread.sleep(300)
        val moved = waitFor(terminal) { true }
        assertTrue(moved.lines().any { "Folder" in it && it.trimEnd('│', ' ').endsWith(dir.toString()) }, "the field still names the folder shown:\n$moved")

        // F7 creates a folder and goes into it.
        terminal.addInput(KeyStroke(KeyType.F7))
        waitFor(terminal) { "New folder" in it && "Name" in it }
        "Delta".forEach { terminal.addInput(KeyStroke(it, false, false)) }
        terminal.addInput(KeyStroke(KeyType.Enter))
        val created = waitFor(terminal) { dir.resolve("Delta").toString() in it && "charlie.txt" !in it }
        assertTrue(dir.resolve("Delta").isDirectory())
        assertTrue(dir.resolve("Delta").toString() in created && "charlie.txt" !in created, "inside the new folder: $created")

        // A path pasted into the field: Enter goes there, F2 chooses it.
        terminal.addInput(KeyStroke(KeyType.ReverseTab)) // to the field
        repeat(200) { terminal.addInput(KeyStroke(KeyType.Backspace)) }
        dir.resolve("other").toString().forEach { terminal.addInput(KeyStroke(it, false, false)) }
        terminal.addInput(KeyStroke(KeyType.Enter))
        waitFor(terminal) { "deep/" in it }
        terminal.addInput(KeyStroke(KeyType.F2))
        ui.join(5000)
        assertEquals(dir.resolve("other"), chosen)
        screen.stopScreen()
    }

    private fun waitFor(terminal: DefaultVirtualTerminal, condition: (String) -> Boolean): String {
        val deadline = System.currentTimeMillis() + 10_000
        while (true) {
            val size = terminal.terminalSize
            val text = (0 until size.rows).joinToString("\n") { row ->
                (0 until size.columns).joinToString("") { col -> terminal.getBufferCharacter(TerminalPosition(col, row)).characterString }.trimEnd()
            }
            if (condition(text) || System.currentTimeMillis() > deadline) return text
            Thread.sleep(100)
        }
    }
}
