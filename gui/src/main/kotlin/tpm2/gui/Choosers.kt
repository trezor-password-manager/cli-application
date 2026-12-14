package tpm2.gui

import java.io.File
import javax.swing.JFileChooser

/** The folder the last file was chosen in (or saved to): the next chooser starts there. */
private var lastDir: File? = null

private fun startDir() = lastDir ?: File(System.getProperty("user.home"))

/** A file chosen in the system's file chooser, starting in [start] (or where the last one was); `null` if none. */
fun chooseOpenFile(title: String, start: File? = null): String? {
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
    val chooser = JFileChooser(startDir()).apply {
        dialogTitle = title
        selectedFile = File(currentDirectory, name)
    }
    if (chooser.showSaveDialog(null) != JFileChooser.APPROVE_OPTION) return null
    lastDir = chooser.selectedFile.parentFile
    return chooser.selectedFile.path
}
