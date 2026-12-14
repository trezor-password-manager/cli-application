package tpm2.gui

import java.io.File
import javax.swing.JFileChooser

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

/** A file chosen in the system's file chooser, starting in [start] (or where the last one was); `null` if none. */
fun chooseOpenFile(title: String, start: File? = null): String? {
    swingLook
    val chooser = JFileChooser(start ?: startDir()).apply {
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
    val chooser = JFileChooser(startDir()).apply {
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
    val chooser = JFileChooser(start).apply {
        dialogTitle = title
        fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
    }
    if (chooser.showOpenDialog(null) != JFileChooser.APPROVE_OPTION) return null
    return chooser.selectedFile.path
}
