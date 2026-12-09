package tpm2.cli.tui

import com.googlecode.lanterna.TerminalSize
import com.googlecode.lanterna.gui2.*
import com.googlecode.lanterna.gui2.table.TableModel
import com.googlecode.lanterna.input.KeyStroke
import com.googlecode.lanterna.input.KeyType
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.*

/**
 * Picks a file to open, or a place to save one ([save]). The field at the top holds the full path:
 * it follows the highlighted file or folder (when saving, the file name stays and the folder
 * follows), and a path can be typed or pasted into it (`~` is the home folder). Enter (or F2)
 * there goes to a folder, or opens or saves the file. In the list, Enter opens a folder or chooses
 * a file, Backspace goes up.
 */
internal class FileChooserDialog(
    title: String,
    start: Path,
    private val save: Boolean = false,
    suggestedName: String = "",
    hintText: String = "",
) : ResultDialog<Path>(title) {
    private var dir: Path = start.toAbsolutePath().normalize()
    private var showHidden = false
    private var shown: List<Path?> = emptyList() // null is ".."
    /** When saving: the file name the field keeps while the folder changes. */
    private var fileName = suggestedName
    private val path = EditField(TerminalSize(40, 1))
    private val error = ErrorLabel()
    private val table = FileList({ showHighlighted() }).apply { setSelectAction { choose() } }

    init {
        layout(
            Panel(LinearLayout(Direction.VERTICAL)).apply {
                if (hintText.isNotEmpty()) addComponent(hint(hintText))
                addComponent(Panel(LinearLayout(Direction.HORIZONTAL)).apply {
                    addComponent(fieldName(if (save) "Save as" else "File", Colors.title))
                    addComponent(path, FILL_GROW)
                }, FILL)
                addComponent(table, FILL)
                addComponent(error)
            },
            Key(KeyType.F2, if (save) "Save" else "Open") { submit() },
            Key(KeyType.F3, "Hidden") {
                showHidden = !showHidden
                list()
            },
            cancelKey(),
        )
        list()
        if (save) path.takeFocus() else table.takeFocus() // saving: Enter saves right away under the suggested name
    }

    override fun handleInput(key: KeyStroke): Boolean = when {
        key.keyType == KeyType.Enter && path.isFocused -> true.also { submit() }
        key.keyType == KeyType.Backspace && table.isFocused -> true.also { up() }
        else -> super.handleInput(key)
    }

    /** Enter (or a double click) in the list: open a folder, choose a file. */
    private fun choose() {
        val row = table.selectedRow
        if (row !in shown.indices) return
        val entry = shown[row] ?: return up()
        when {
            entry.isDirectory() -> open(entry)
            save -> {
                fileName = entry.name
                showHighlighted()
                path.takeFocus()
            }
            else -> finish(entry)
        }
    }

    /** F2, or Enter in the field: the path there. */
    private fun submit() {
        val text = path.text.trim()
        if (text.isEmpty()) {
            error.text = if (save) "Type a file name." else "Choose a file."
            return
        }
        val target = dir.resolve(text.replaceFirst(Regex("^~(?=/|$)"), System.getProperty("user.home"))).normalize()
        when {
            target.isDirectory() -> {
                open(target)
                table.takeFocus()
            }
            !save && !target.isRegularFile() -> error.text = "No such file: ${target.name}"
            save && target.parent?.isDirectory() != true -> error.text = "No such folder: ${target.parent}"
            save && target.exists() &&
                !confirm(textGUI as WindowBasedTextGUI, "Replace?", "${target.name} already exists.\nReplace it?") -> {}
            else -> finish(target)
        }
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

    /**
     * The field follows the list: the highlighted file or folder (the parent for ".."). When saving,
     * the highlighted folder (or the one shown) with the file name, or the highlighted file.
     */
    private fun showHighlighted() {
        val row = table.selectedRow
        val entry = if (row in shown.indices) shown[row] else dir
        val highlighted = when {
            row !in shown.indices -> dir
            entry == null -> dir.parent ?: dir
            else -> entry
        }
        val shownPath = when {
            !save -> highlighted
            highlighted.isDirectory() -> if (highlighted == dir.parent) dir.resolve(fileName) else highlighted.resolve(fileName)
            else -> highlighted.also { fileName = it.name }
        }
        path.text = shownPath.toString()
        path.setCaretPosition(path.text.length)
        error.text = ""
    }

    /** Fills the list with [dir]'s content; false (and a message) if it can't be read. */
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
            .sortedWith(FileList.FOLDERS_FIRST)
        shown = (if (dir.parent != null) listOf<Path?>(null) else emptyList()) + visible
        // Start on the first real entry rather than "..".
        table.show(shown, selected = if (shown.firstOrNull() == null && shown.size > 1) 1 else 0)
        if (save) {
            // Saving starts with the folder shown, not whatever happens to be highlighted.
            path.text = dir.resolve(fileName).toString()
            path.setCaretPosition(path.text.length)
        } else {
            showHighlighted()
        }
        return true
    }

}

/** "1.4 MB" style sizes. */
internal fun formatSize(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "%.1f kB".format(bytes / 1024.0)
    bytes < 1024L * 1024 * 1024 -> "%.1f MB".format(bytes / (1024.0 * 1024))
    else -> "%.1f GB".format(bytes / (1024.0 * 1024 * 1024))
}

/** [path] with the home folder as "~", cut from the left to at most [max] characters. */
internal fun shortPath(path: Path, max: Int): String {
    val home = System.getProperty("user.home")
    val text = path.toAbsolutePath().toString().let { if (it == home || it.startsWith("$home/")) "~" + it.removePrefix(home) else it }
    return if (text.length <= max) text else "…" + text.takeLast(max - 1)
}

/** Where to start looking for files: ~/Downloads if there is one, else the home folder. */
internal fun downloadsOrHome(): Path {
    val home = Path(System.getProperty("user.home"))
    return home.resolve("Downloads").takeIf { it.isDirectory() } ?: home
}
