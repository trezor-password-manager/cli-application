package tpm2.cli.tui

import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * The desktop clipboard. Secrets are cleared after [clearAfterSeconds] and on [close], but only if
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

    /** How long a copied secret stays (Settings › General). */
    @Volatile var clearAfterSeconds: Long = CLEAR_AFTER_SECONDS

    /** Told when the timer cleared a secret (from the timer's thread). */
    @Volatile var onCleared: (() -> Unit)? = null

    /** Copies a secret and schedules clearing it. Returns a status message. */
    @Synchronized
    override fun copySecret(text: String, what: String): String {
        if (!put(text)) return UNAVAILABLE
        secret = text
        pendingClear?.cancel(false)
        val seconds = clearAfterSeconds
        pendingClear = timer.schedule({ if (clearSecret()) onCleared?.invoke() }, seconds, TimeUnit.SECONDS)
        return "$what copied; the clipboard is cleared in $seconds s."
    }

    /** Copies non-secret text. Returns a status message. */
    @Synchronized
    override fun copy(text: String): String = if (put(text)) "Copied." else UNAVAILABLE

    /** The clipboard's text; `null` if it holds none or there's no clipboard. */
    override fun paste(): String? = runCatching { clipboard?.getData(DataFlavor.stringFlavor) as? String }.getOrNull()

    /** Clears the secret copied last, if the clipboard still holds it; whether it did. */
    @Synchronized
    fun clearSecret(): Boolean {
        val copied = secret ?: return false
        secret = null
        val current = runCatching { clipboard?.getData(DataFlavor.stringFlavor) as? String }.getOrNull()
        return current == copied && put("")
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
