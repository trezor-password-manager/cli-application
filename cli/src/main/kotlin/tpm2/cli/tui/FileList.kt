package tpm2.cli.tui

import tpm2.app.formatTime
import com.googlecode.lanterna.TerminalSize
import com.googlecode.lanterna.gui2.table.TableModel
import java.nio.file.Path
import kotlin.io.path.fileSize
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.isDirectory
import kotlin.io.path.name

/**
 * The list of every file selector: Modified, Size and Name, the name taking the rest of the width
 * (up to the dialog's border). [paths] are shown in the given order; `null` stands for "..".
 * [label] gives a path's name as shown (folders get a "/").
 */
internal class FileList(onMove: () -> Unit, private val label: (Path) -> String = ::defaultLabel) :
    ClickableTable("Modified", "Size", "Name", onMove = onMove) {
    private var paths: List<Path?> = emptyList()
    private var rows: List<Triple<String, String, String>> = emptyList()
    private var builtFor = -1

    init {
        setVisibleRows(VISIBLE_ROWS)
        // A fixed preferred size, so a dialog doesn't depend on the first folder shown; it may be wider.
        preferredSize = TerminalSize(TIME_WIDTH + SIZE_WIDTH + MIN_NAME_WIDTH + SPACING, VISIBLE_ROWS + 1)
    }

    /** Shows [paths], selecting row [selected]. */
    fun show(paths: List<Path?>, selected: Int = 0) {
        this.paths = paths
        rows = paths.map { path ->
            if (path == null) Triple("", "", "..")
            else {
                val isDir = path.isDirectory()
                Triple(
                    runCatching { formatTime(path.getLastModifiedTime().toMillis()) }.getOrDefault(""),
                    if (isDir) "" else formatSize(runCatching { path.fileSize() }.getOrDefault(0)),
                    label(path),
                )
            }
        }.ifEmpty { listOf(Triple("", "", "(empty)")) }
        build(selected)
    }

    /** Fills the table for the current width; every cell is padded, so the columns stay put. */
    private fun build(selected: Int) {
        val width = if (size.columns > 0) size.columns else preferredSize.columns
        val nameWidth = (width - TIME_WIDTH - SIZE_WIDTH - SPACING).coerceAtLeast(MIN_NAME_WIDTH / 2)
        val model = TableModel<String>(fit("Modified", TIME_WIDTH), "Size".padStart(SIZE_WIDTH), fit("Name", nameWidth))
        for ((time, size, name) in rows) model.addRow(fit(time, TIME_WIDTH), size.padStart(SIZE_WIDTH), fit(name, nameWidth))
        tableModel = model
        selectedRow = selected.coerceIn(0, (model.rowCount - 1).coerceAtLeast(0))
        builtFor = width
    }

    /** Once the dialog has its final width, the name column grows to fill it. */
    override fun onBeforeDrawing() {
        super.onBeforeDrawing()
        if (size.columns > 0 && size.columns != builtFor) build(selectedRow)
    }

    private fun fit(text: String, width: Int) = if (text.length <= width) text.padEnd(width) else text.take(width - 1) + "…"

    companion object {
        const val VISIBLE_ROWS = 14
        private const val TIME_WIDTH = 16
        private const val SIZE_WIDTH = 9
        private const val MIN_NAME_WIDTH = 46
        /** The spaces between the columns, and room for the scroll bar. */
        private const val SPACING = 3

        fun defaultLabel(path: Path) = if (path.isDirectory()) "${path.name}/" else path.name

        /** How every selector orders a folder's content: by name, ignoring case, folders and files together. */
        val BY_NAME: Comparator<Path> = compareBy(String.CASE_INSENSITIVE_ORDER) { it.name }

        /** Folders first, then files, each by name. */
        val FOLDERS_FIRST: Comparator<Path> = compareBy<Path> { !it.isDirectory() }.then(BY_NAME)
    }
}
