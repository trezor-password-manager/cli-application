package tpm2.cli.tui

import com.googlecode.lanterna.SGR
import com.googlecode.lanterna.TerminalPosition
import com.googlecode.lanterna.TextColor
import com.googlecode.lanterna.gui2.BasicWindow
import com.googlecode.lanterna.gui2.Label
import com.googlecode.lanterna.gui2.TextGUI
import com.googlecode.lanterna.gui2.Window
import com.googlecode.lanterna.gui2.WindowBasedTextGUI
import tpm2.cli.appLog
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Short feedback ("Copied.", "Saved.") on the screen's bottom line, over the window border, fading
 * away after a few seconds. Never takes the focus. Each message is logged too.
 */
internal object Toast {
    private val timer = Executors.newSingleThreadScheduledExecutor { Thread(it, "tpm2-toast").apply { isDaemon = true } }
    private var window: BasicWindow? = null
    private var shown = 0

    /** Lines under the one messages go on: the F-key bar's, when it's shown (they go on the frame's bottom line). */
    @Volatile var linesBelow = 0

    /** How long a message stays bright, then each fading step. */
    var holdMillis = 3000L
    private const val STEP_MILLIS = 400L

    /** Shows [text] (an error in red). Callable from any thread. */
    fun show(gui: TextGUI?, text: String, error: Boolean = false) {
        if (text.isBlank()) return
        if (error) appLog.warn { "shown: $text" } else appLog.info { "shown: $text" }
        val windows = gui as? WindowBasedTextGUI ?: return
        windows.guiThread.invokeLater { open(windows, text, error) }
    }

    private fun open(gui: WindowBasedTextGUI, text: String, error: Boolean) {
        window?.close()
        val size = gui.screen.terminalSize
        val line = " ${text.lines().joinToString(" ")} "
        val fitted = if (line.length <= size.columns - 4) line else line.take(size.columns - 5) + "… "
        val label = Label(fitted)
        val steps = if (error) {
            listOf(TextColor.ANSI.DEFAULT to TextColor.ANSI.RED, TextColor.ANSI.RED to TextColor.ANSI.DEFAULT, TextColor.ANSI.BLACK_BRIGHT to TextColor.ANSI.DEFAULT)
        } else {
            listOf(Colors.selection to Colors.selectionBackground, Colors.selectionBackground to TextColor.ANSI.DEFAULT, TextColor.ANSI.BLACK_BRIGHT to TextColor.ANSI.DEFAULT)
        }
        fun paint(step: Int) {
            val (fg, bg) = steps[step]
            label.setForegroundColor(fg).setBackgroundColor(bg)
            if (step == 0) label.addStyle(SGR.BOLD) else label.removeStyle(SGR.BOLD)
        }
        paint(0)
        val toast = BasicWindow().apply {
            setHints(listOf(Window.Hint.NO_DECORATIONS, Window.Hint.FIXED_POSITION, Window.Hint.NO_FOCUS))
            position = TerminalPosition(2, size.rows - 1 - linesBelow)
            component = label
        }
        window = toast
        val id = ++shown
        gui.addWindow(toast)
        // Bright, then dimmer, then gone (unless a newer message replaced it).
        for (step in 1..steps.size) {
            timer.schedule({
                gui.guiThread.invokeLater {
                    if (id != shown) return@invokeLater
                    if (step < steps.size) paint(step) else {
                        toast.close()
                        window = null
                    }
                }
            }, holdMillis + (step - 1) * STEP_MILLIS, TimeUnit.MILLISECONDS)
        }
    }
}
