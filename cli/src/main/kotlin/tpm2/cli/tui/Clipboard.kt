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
/** What text fields need from a clipboard. */
internal interface TextClipboard {
    fun copy(text: String): String
    /** Copies [text] for a while; the message names it as [what]. */
    fun copySecret(text: String, what: String = "Password"): String
    fun paste(): String?
}

internal class Clipboard : TextClipboard, AutoCloseable {
    private val clipboard by lazy {
        System.setProperty("apple.awt.UIElement", "true") // no Dock icon on macOS
        runCatching { Toolkit.getDefaultToolkit().systemClipboard }.getOrNull()
    }
    private val timer = Executors.newSingleThreadScheduledExecutor { Thread(it, "tpm2-clipboard").apply { isDaemon = true } }
    private var secret: String? = null
    private var pendingClear: ScheduledFuture<*>? = null

    /** Copies a secret and schedules clearing it. Returns a status message. */
    @Synchronized
    override fun copySecret(text: String, what: String): String {
        if (!put(text)) return UNAVAILABLE
        secret = text
        pendingClear?.cancel(false)
        pendingClear = timer.schedule(::clearSecret, CLEAR_AFTER_SECONDS, TimeUnit.SECONDS)
        return "$what copied; the clipboard is cleared in $CLEAR_AFTER_SECONDS s."
    }

    /** Copies non-secret text. Returns a status message. */
    @Synchronized
    override fun copy(text: String): String = if (put(text)) "Copied." else UNAVAILABLE

    /** The clipboard's text; `null` if it holds none or there's no clipboard. */
    override fun paste(): String? = runCatching { clipboard?.getData(DataFlavor.stringFlavor) as? String }.getOrNull()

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
