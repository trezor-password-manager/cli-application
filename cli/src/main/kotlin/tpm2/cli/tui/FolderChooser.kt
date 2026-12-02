package tpm2.cli.tui

import com.googlecode.lanterna.TerminalSize
import com.googlecode.lanterna.gui2.*
import com.googlecode.lanterna.gui2.table.Table
import com.googlecode.lanterna.gui2.table.TableModel
import com.googlecode.lanterna.input.KeyStroke
import com.googlecode.lanterna.input.KeyType
import tpm2.vault.AppFolder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.*

/**
 * Picks a folder. The field at the top holds the folder that F2 chooses: the one shown, or the one
 * highlighted in the list. A path can be typed or pasted into it (`~` is the home folder); Enter
 * there goes to it. In the list, Enter opens a folder and Backspace goes up; files are listed too,
 * to tell folders apart. F7 creates a folder.
 */
internal class FolderChooserDialog(title: String, start: Path) : ResultDialog<Path>(title) {
    private var dir: Path = start.toAbsolutePath().normalize()
    private var showHidden = false
    private var shown: List<Path?> = emptyList() // null is ".."
    private val path = TextBox(TerminalSize(40, 1))
    private val error = ErrorLabel()
    private val table = object : Table<String>("Modified", "Size", "Name") {
        override fun handleKeyStroke(keyStroke: KeyStroke): Interactable.Result =
            super.handleKeyStroke(keyStroke).also { showHighlighted() }
    }.apply {
        setVisibleRows(VISIBLE_ROWS)
        // A fixed size, so the dialog doesn't depend on the first folder shown.
        preferredSize = TerminalSize(TIME_WIDTH + SIZE_WIDTH + NAME_WIDTH + 2, VISIBLE_ROWS + 1)
        setSelectAction { enter() }
    }

    init {
        layout(
            Panel(LinearLayout(Direction.VERTICAL)).apply {
                addComponent(Panel(LinearLayout(Direction.HORIZONTAL)).apply {
                    addComponent(fieldName("Folder", Colors.title))
                    addComponent(path, FILL_GROW)
                }, FILL)
                addComponent(table, FILL)
                addComponent(error)
            },
            Key(KeyType.F2, "Choose") { choose() },
            Key(KeyType.F3, "Hidden") {
                showHidden = !showHidden
                list()
            },
            Key(KeyType.F7, "New folder") { newFolder() },
            cancelKey(),
        )
        list()
        table.takeFocus()
    }

    override fun handleInput(key: KeyStroke): Boolean = when {
        key.keyType == KeyType.Enter && path.isFocused -> true.also { goToTyped() }
        key.keyType == KeyType.Backspace && table.isFocused -> true.also { up() }
        else -> super.handleInput(key)
    }

    /** The folder the field names, relative to the one shown. */
    private fun typed(): Path? {
        val text = path.text.trim().ifEmpty { return null }
        return dir.resolve(text.replaceFirst(Regex("^~(?=/|$)"), System.getProperty("user.home"))).normalize()
    }

    /** F2: the folder in the field; one that doesn't exist yet is created if the user agrees. */
    private fun choose() {
        val target = typed() ?: dir
        when {
            target.isDirectory() -> finish(target)
            target.exists() -> error.text = "Not a folder: ${target.name}"
            confirm(textGUI as WindowBasedTextGUI, "New folder", "Create the folder\n$target?") ->
                try {
                    finish(target.createDirectories())
                } catch (e: Exception) {
                    error.text = "Can't create it: ${e.message ?: e.javaClass.simpleName}"
                }
        }
    }

    /** Enter in the field: goes to the folder typed or pasted there. */
    private fun goToTyped() {
        val target = typed() ?: return
        when {
            target.isDirectory() -> {
                open(target)
                table.takeFocus()
            }
            target.exists() -> error.text = "Not a folder: ${target.name}"
            else -> error.text = "No such folder (F2 offers to create it)"
        }
    }

    /** Enter in the list: opens a folder. */
    private fun enter() {
        val row = table.selectedRow
        if (row !in shown.indices) return
        val entry = shown[row] ?: return up()
        if (entry.isDirectory()) open(entry)
    }

    /** F7: creates a folder in the one shown and highlights it. */
    private fun newFolder() {
        val name = TextInputDialog("New folder", "Name", hintText = "In ${shortPath(dir, 50)}").showDialog(textGUI as WindowBasedTextGUI)
            ?: return
        val created = try {
            dir.resolve(name).normalize().createDirectories()
        } catch (e: Exception) {
            error.text = "Can't create it: ${e.message ?: e.javaClass.simpleName}"
            return
        }
        list()
        shown.indexOf(created).takeIf { it >= 0 }?.let { table.selectedRow = it }
        showHighlighted()
        table.takeFocus()
    }

    /** Goes to the parent folder, highlighting the folder we came from. */
    private fun up() {
        val from = dir
        open(dir.parent ?: return)
        shown.indexOf(from).takeIf { it >= 0 }?.let { table.selectedRow = it }
        showHighlighted()
    }

    private fun open(target: Path) {
        val previous = dir
        dir = target
        if (!list()) {
            dir = previous
            list()
        }
    }

    /** The field follows the list: the highlighted folder (or the parent for ".."), else the one shown. */
    private fun showHighlighted() {
        val row = table.selectedRow
        val entry = if (row in shown.indices) shown[row] else dir
        val folder = when {
            row !in shown.indices -> dir
            entry == null -> dir.parent ?: dir
            entry.isDirectory() -> entry
            else -> dir
        }
        path.text = folder.toString()
        path.setCaretPosition(path.text.length)
        error.text = ""
    }

    /** Fills the list with [dir]'s content, by name ignoring case; false (and a message) if it can't be read. */
    private fun list(): Boolean {
        val entries = try {
            Files.list(dir).use { stream -> stream.toList() }
        } catch (e: Exception) {
            error.text = "Can't open ${dir.name}: ${e.message ?: e.javaClass.simpleName}"
            return false
        }
        error.text = ""
        val visible = entries
            .filter { showHidden || !it.name.startsWith(".") }
            .sortedWith(compareBy<Path, String>(String.CASE_INSENSITIVE_ORDER) { it.name })
        shown = (if (dir.parent != null) listOf<Path?>(null) else emptyList()) + visible

        // Every cell padded to its column's width, so the columns stay put from folder to folder.
        val model = TableModel<String>(fit("Modified", TIME_WIDTH), "Size".padStart(SIZE_WIDTH), fit("Name", NAME_WIDTH))
        fun row(time: String, size: String, name: String) =
            model.addRow(fit(time, TIME_WIDTH), size.padStart(SIZE_WIDTH), fit(name, NAME_WIDTH))
        for (entry in shown) {
            if (entry == null) {
                row("", "", "..")
                continue
            }
            val isDir = entry.isDirectory()
            row(
                runCatching { formatTime(entry.getLastModifiedTime().toMillis()) }.getOrDefault(""),
                if (isDir) "" else formatSize(runCatching { entry.fileSize() }.getOrDefault(0)),
                when {
                    !isDir -> entry.name
                    entry.resolve(AppFolder.VAULTS_DIR).isDirectory() -> "${entry.name}/  (vaults)"
                    else -> "${entry.name}/"
                },
            )
        }
        table.tableModel = model
        table.selectedRow = 0
        path.text = dir.toString()
        path.setCaretPosition(path.text.length)
        return true
    }

    private fun fit(text: String, width: Int) = if (text.length <= width) text.padEnd(width) else text.take(width - 1) + "…"

    private companion object {
        const val VISIBLE_ROWS = 14
        const val TIME_WIDTH = 16
        const val SIZE_WIDTH = 9
        const val NAME_WIDTH = 46
    }
}
