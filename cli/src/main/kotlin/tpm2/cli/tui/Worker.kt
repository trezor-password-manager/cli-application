package tpm2.cli.tui

import com.googlecode.lanterna.TerminalSize
import com.googlecode.lanterna.gui2.*
import com.googlecode.lanterna.input.KeyType
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Runs blocking work (Trezor calls) off the GUI thread while a modal "busy" window keeps the screen
 * alive. The GUI thread stays inside [run] processing events, so the worker can update the status
 * line and ask questions through dialogs ([ask]) in the meantime.
 */
internal class Worker(val gui: WindowBasedTextGUI) {
    private val label = Label("")
    private val keyBar = KeyBar(listOf(Key(KeyType.F10, "Cancel") { cancel() }))
    /** What cancelling does besides setting [isCancelled], e.g. telling the Trezor to stop waiting. */
    @Volatile private var onCancel: (() -> Unit)? = null
    private var message = ""
    private val cancelled = AtomicBoolean(false)

    /** Set when the user pressed Esc; long waits (like waiting for a device) should check it. */
    val isCancelled: Boolean get() = cancelled.get()

    /** Runs [task] on a background thread and returns its result; rethrows its exception. */
    fun <T> run(message: String, task: () -> T): T {
        this.message = message
        label.text = message
        keyBar.setVisible(false)
        cancelled.set(false)
        onCancel = null
        val window = BasicWindow().apply {
            setHints(listOf(Window.Hint.CENTERED, Window.Hint.MODAL))
            component = Panel(LinearLayout(Direction.VERTICAL).setSpacing(0)).apply {
                addComponent(EmptySpace(TerminalSize(MIN_WIDTH, 1)))
                addComponent(Panel(BorderLayout()).apply {
                    addComponent(EmptySpace(TerminalSize(1, 1)), BorderLayout.Location.LEFT)
                    addComponent(label, BorderLayout.Location.CENTER)
                }, FILL)
                addComponent(EmptySpace(TerminalSize(1, 1)))
                addComponent(keyBar, FILL)
            }
            addWindowListener(object : WindowListenerAdapter() {
                override fun onInput(basePane: Window, keyStroke: com.googlecode.lanterna.input.KeyStroke, deliverEvent: AtomicBoolean) {
                    if (keyStroke.keyType == KeyType.Escape || keyStroke.keyType == KeyType.F10) cancel()
                    else keyBar.handle(keyStroke) // a click on Cancel
                    deliverEvent.set(false)
                }
            })
        }
        var outcome: Result<T>? = null
        gui.addWindow(window)
        thread(isDaemon = true, name = "tpm2-worker") {
            val result = runCatching(task)
            gui.guiThread.invokeLater {
                outcome = result
                window.close()
            }
        }
        window.waitUntilClosed()
        return outcome!!.getOrThrow()
    }

    /** Replaces the status text under the operation's message. Callable from the worker thread. */
    fun status(text: String, cancellable: Boolean = false, onCancel: (() -> Unit)? = null) {
        this.onCancel = onCancel
        gui.guiThread.invokeLater {
            label.text = if (text.isEmpty()) message else "$message\n\n$text"
            keyBar.setVisible(cancellable)
        }
    }

    private fun cancel() {
        if (cancelled.getAndSet(true)) return
        onCancel?.let { action -> thread(isDaemon = true, name = "tpm2-cancel") { runCatching(action) } }
    }

    /** Runs [block] (usually a dialog) on the GUI thread and waits for its result. */
    fun <T> ask(block: () -> T): T {
        var result: Result<T>? = null
        gui.guiThread.invokeAndWait { result = runCatching(block) }
        return result!!.getOrThrow()
    }

    private companion object {
        const val MIN_WIDTH = 50
    }
}
