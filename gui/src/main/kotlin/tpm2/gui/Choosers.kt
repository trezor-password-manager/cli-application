package tpm2.gui

import java.awt.Component
import java.awt.Container
import java.io.File
import javax.swing.JDialog
import javax.swing.JFileChooser
import javax.swing.JTable
import javax.swing.SwingUtilities
import javax.swing.UIManager

/**
 * Swing's look for the file choosers (the system's, not Swing's own white one): FlatLaf, dark or
 * light as the system's theme is. Once, before the first chooser.
 */
private val swingLook by lazy {
    runCatching {
        if (darkSystem()) com.formdev.flatlaf.FlatDarkLaf.setup() else com.formdev.flatlaf.FlatLightLaf.setup()
    }.onFailure { log.warn(it) { "couldn't set the file choosers' look" } }
}

/** Whether the system's theme is dark (as Compose's isSystemInDarkTheme tells it, here without Compose). */
internal var darkSystem: () -> Boolean = { true }

/** The folder the last file was chosen in (or saved to): the next chooser starts there. */
private var lastDir: File? = null

private fun startDir() = lastDir ?: File(System.getProperty("user.home"))

/** Where the choosers' place is kept (the main window's file); `null`: not kept (tests). */
internal var chooserPlace: WindowPlace? = null

/**
 * The app's file chooser: the details view (date modified, size, then the name taking the rest),
 * where it was last and as big (kept on this computer, as the main window's place).
 */
internal class Chooser(start: File) : JFileChooser(start) {
    public override fun createDialog(parent: Component?): JDialog = super.createDialog(parent).apply {
        chooserPlace?.chooserBounds()?.let { bounds = it }
        addWindowListener(object : java.awt.event.WindowAdapter() {
            override fun windowDeactivated(e: java.awt.event.WindowEvent?) = keep()
            override fun windowClosed(e: java.awt.event.WindowEvent?) = keep()
            private fun keep() {
                if (isVisible || bounds.width > 0) chooserPlace?.saveChooserBounds(bounds)
            }
        })
        detailsView()
    }

    /** The details view, its columns in order: date, size, then the name (the last: it takes the rest). */
    private fun detailsView() {
        runCatching { actionMap.get("viewTypeDetails")?.actionPerformed(java.awt.event.ActionEvent(this, 0, "viewTypeDetails")) }
            .onFailure { log.debug { "no details view: ${it.message}" } }
        arrange()
        // The table's columns are made again in another folder.
        addPropertyChangeListener(DIRECTORY_CHANGED_PROPERTY) { SwingUtilities.invokeLater(::arrange) }
    }

    private fun arrange() {
        val table = tableIn(this) ?: return
        val columns = table.columnModel
        fun index(key: String): Int {
            val name = UIManager.getString(key, locale) ?: return -1
            return (0 until columns.columnCount).firstOrNull { columns.getColumn(it).headerValue == name } ?: -1
        }
        runCatching {
            for ((to, key) in listOf("FileChooser.fileDateHeaderText", "FileChooser.fileSizeHeaderText").withIndex()) {
                val at = index(key)
                if (at >= 0 && at != to) columns.moveColumn(at, to)
            }
            val name = index("FileChooser.fileNameHeaderText")
            if (name >= 0 && name != columns.columnCount - 1) columns.moveColumn(name, columns.columnCount - 1)
            // As wide as a date with its time, a size, in the table's font.
            val metrics = table.getFontMetrics(table.font)
            fun fit(key: String, sample: String) = index(key).takeIf { it >= 0 }?.let { at ->
                val width = metrics.stringWidth(sample) + 24
                columns.getColumn(at).apply { preferredWidth = width; this.width = width }
            }
            fit("FileChooser.fileDateHeaderText", "12/31/2026, 12:59 PM")
            fit("FileChooser.fileSizeHeaderText", "999.9 MB")
            table.autoResizeMode = JTable.AUTO_RESIZE_LAST_COLUMN
            table.doLayout()
        }.onFailure { log.debug { "the chooser's columns: ${it.message}" } }
    }

    internal fun tableIn(c: Container): JTable? =
        c.components.firstNotNullOfOrNull { (it as? JTable) ?: (it as? Container)?.let(::tableIn) }
}

/** A file chosen in the system's file chooser, starting in [start] (or where the last one was); `null` if none. */
fun chooseOpenFile(title: String, start: File? = null): String? {
    swingLook
    val chooser = Chooser(start ?: startDir()).apply {
        dialogTitle = title
        fileSelectionMode = JFileChooser.FILES_ONLY
    }
    if (chooser.showOpenDialog(null) != JFileChooser.APPROVE_OPTION) return null
    lastDir = chooser.selectedFile.parentFile
    return chooser.selectedFile.path
}

/** Where to save, chosen in the system's file chooser ([name] suggested); `null` if nowhere. */
fun chooseSaveFile(title: String, name: String): String? {
    swingLook
    val chooser = Chooser(startDir()).apply {
        dialogTitle = title
        selectedFile = File(currentDirectory, name)
    }
    if (chooser.showSaveDialog(null) != JFileChooser.APPROVE_OPTION) return null
    lastDir = chooser.selectedFile.parentFile
    return chooser.selectedFile.path
}

/** A folder chosen in the system's file chooser, starting in [start]; `null` if none. */
fun chooseFolder(title: String, start: File): String? {
    swingLook
    val chooser = Chooser(start).apply {
        dialogTitle = title
        fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
    }
    if (chooser.showOpenDialog(null) != JFileChooser.APPROVE_OPTION) return null
    return chooser.selectedFile.path
}
