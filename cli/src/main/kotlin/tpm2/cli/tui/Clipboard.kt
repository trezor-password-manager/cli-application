package tpm2.cli.tui

import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * The desktop clipboard. Secrets are cleared after [CLEAR_AFTER_SECONDS] and on [close], but only if
 * the clipboard still holds what we put there. Unavailable without a display (e.g. over SSH).
 *
 * Clipboard managers may still keep a copy in their history.
 */
internal class Clipboard : AutoCloseable {
    private val clipboard by lazy {
        System.setProperty("apple.awt.UIElement", "true") // no Dock icon on macOS
        runCatching { Toolkit.getDefaultToolkit().systemClipboard }.getOrNull()
    }
    private val timer = Executors.newSingleThreadScheduledExecutor { Thread(it, "tpm2-clipboard").apply { isDaemon = true } }
    private var secret: String? = null
    private var pendingClear: ScheduledFuture<*>? = null

    /** Copies a secret and schedules clearing it. Returns a status message. */
    @Synchronized
    fun copySecret(text: String): String {
        if (!put(text)) return UNAVAILABLE
        secret = text
        pendingClear?.cancel(false)
        pendingClear = timer.schedule(::clearSecret, CLEAR_AFTER_SECONDS, TimeUnit.SECONDS)
        return "Password copied; the clipboard is cleared in $CLEAR_AFTER_SECONDS s."
    }

    /** Copies non-secret text. Returns a status message. */
    @Synchronized
    fun copy(text: String): String = if (put(text)) "Copied." else UNAVAILABLE

    @Synchronized
    fun clearSecret() {
        val copied = secret ?: return
        secret = null
        val current = runCatching { clipboard?.getData(DataFlavor.stringFlavor) as? String }.getOrNull()
        if (current == copied) put("")
    }

    override fun close() {
        clearSecret()
        timer.shutdownNow()
    }

    private fun put(text: String): Boolean {
        val clipboard = clipboard ?: return false
        return runCatching { clipboard.setContents(StringSelection(text), null) }.isSuccess
    }

    companion object {
        const val CLEAR_AFTER_SECONDS = 30L
        private const val UNAVAILABLE = "No clipboard available (no graphical display?)."
    }
}
