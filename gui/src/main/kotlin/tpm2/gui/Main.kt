package tpm2.gui

import androidx.compose.ui.window.application
import tpm2.app.AppLog
import tpm2.app.Workspace
import kotlin.system.exitProcess

/** The desktop GUI: opens the vault used last (choosing another comes later) and shows its items. */
fun main() {
    AppLog.init()
    // Whatever fails unexpectedly is kept in the log (not only printed to the terminal).
    Thread.setDefaultUncaughtExceptionHandler { thread, e -> log.error(e) { "unexpected error on ${thread.name}: ${e.message ?: e.javaClass.simpleName}" } }
    useOwnFontCache() // before anything loads Skia
    val gui = Gui(Workspace())
    application(exitProcessOnExit = false) { MainWindow(gui) }
    // The window is gone: lock the vault, let the Trezor go (a few seconds at most), and end, whatever
    // still runs. Should even that hang (a stuck USB call in a shutdown hook), it's cut short.
    Thread({ Thread.sleep(5_000); Runtime.getRuntime().halt(1) }, "tpm2-exit").apply { isDaemon = true }.start()
    gui.close()
    exitProcess(0)
}
