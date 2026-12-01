package tpm2.cli.tui

import com.googlecode.lanterna.SGR
import com.googlecode.lanterna.TerminalSize
import com.googlecode.lanterna.gui2.*
import com.googlecode.lanterna.gui2.table.Table
import com.googlecode.lanterna.gui2.table.TableModel
import com.googlecode.lanterna.input.KeyStroke
import com.googlecode.lanterna.input.KeyType
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.*

/**
 * Picks a file to open, or a place to save one ([save]). Enter on a folder opens it, Backspace goes
 * up. A name or path can also be typed into the field (`~` is the home folder): a folder opens, a
 * file is chosen.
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
    private val location = Label("").setForegroundColor(Colors.heading).addStyle(SGR.BOLD)
    private val name = TextBox(TerminalSize(40, 1), suggestedName)
    private val error = ErrorLabel()
    private val table = Table<String>("Name", "Size", "Modified").apply {
        setVisibleRows(VISIBLE_ROWS)
        // A fixed size, so the dialog doesn't depend on the first folder shown.
        preferredSize = TerminalSize(NAME_WIDTH + SIZE_WIDTH + TIME_WIDTH + 2, VISIBLE_ROWS + 1)
        setSelectAction { choose() }
    }

    init {
        layout(
            Panel(LinearLayout(Direction.VERTICAL)).apply {
                if (hintText.isNotEmpty()) addComponent(hint(hintText))
                addComponent(location)
                addComponent(table, FILL)
                addComponent(Panel(LinearLayout(Direction.HORIZONTAL)).apply {
                    addComponent(fieldName(if (save) "Save as" else "Name", Colors.title))
                    addComponent(name, FILL_GROW)
                }, FILL)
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
        if (save) name.takeFocus() // Enter saves right away under the suggested name
    }

    override fun handleInput(key: KeyStroke): Boolean = when {
        key.keyType == KeyType.Enter && name.isFocused -> true.also { submit() }
        key.keyType == KeyType.Backspace && table.isFocused -> true.also { up() }
        else -> super.handleInput(key)
    }

    /** Enter in the list: open a folder, choose a file. */
    private fun choose() {
        val row = table.selectedRow
        if (row !in shown.indices) return
        val path = shown[row] ?: return up()
        when {
            path.isDirectory() -> open(path)
            save -> {
                name.text = path.name
                name.takeFocus()
            }
            else -> finish(path)
        }
    }

    /** F2 or Enter in the name field. */
    private fun submit() {
        val text = name.text.trim()
        if (text.isEmpty()) {
            if (!save) choose() else error.text = "Type a file name."
            return
        }
        val path = dir.resolve(text.replaceFirst(Regex("^~(?=/|$)"), System.getProperty("user.home"))).normalize()
        when {
            path.isDirectory() -> {
                name.text = ""
                open(path)
            }
            !save && !path.isRegularFile() -> error.text = "No such file: ${path.name}"
            save && path.parent?.isDirectory() != true -> error.text = "No such folder: ${path.parent}"
            save && path.exists() &&
                !confirm(textGUI as WindowBasedTextGUI, "Replace?", "${path.name} already exists.\nReplace it?") -> {}
            else -> finish(path)
        }
    }

    /** Goes to the parent folder, selecting the folder we came from. */
    private fun up() {
        val from = dir
        open(dir.parent ?: return)
        shown.indexOf(from).takeIf { it >= 0 }?.let { table.selectedRow = it }
    }

    private fun open(path: Path) {
        val previous = dir
        dir = path
        if (!list()) {
            dir = previous
            list()
        }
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
            .sortedWith(compareBy<Path>({ !it.isDirectory() }, { it.name.lowercase() }))
        shown = (if (dir.parent != null) listOf<Path?>(null) else emptyList()) + visible

        // Every cell padded to its column's width, so the columns stay put from folder to folder.
        val model = TableModel<String>(fit("Name", NAME_WIDTH), "Size".padStart(SIZE_WIDTH), fit("Modified", TIME_WIDTH))
        fun row(name: String, size: String = "", time: String = "") =
            model.addRow(fit(name, NAME_WIDTH), size.padStart(SIZE_WIDTH), fit(time, TIME_WIDTH))
        for (path in shown) {
            if (path == null) {
                row("..")
                continue
            }
            val isDir = path.isDirectory()
            row(
                if (isDir) path.name + "/" else path.name,
                if (isDir) "" else formatSize(runCatching { path.fileSize() }.getOrDefault(0)),
                runCatching { formatTime(path.getLastModifiedTime().toMillis()) }.getOrDefault(""),
            )
        }
        if (shown.isEmpty()) row("(empty)")
        table.tableModel = model
        // Start on the first real entry rather than "..".
        table.selectedRow = if (shown.firstOrNull() == null && shown.size > 1) 1 else 0
        location.text = shortPath(dir, MAX_LOCATION)
        return true
    }

    private fun fit(text: String, width: Int) = if (text.length <= width) text.padEnd(width) else text.take(width - 1) + "…"

    private companion object {
        const val VISIBLE_ROWS = 14
        const val NAME_WIDTH = 46
        const val SIZE_WIDTH = 9
        const val TIME_WIDTH = 16
        const val MAX_LOCATION = 70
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
