package tpm2.cli.tui

import com.googlecode.lanterna.SGR
import com.googlecode.lanterna.gui2.Label
import tpm2.vault.Totp
import kotlin.concurrent.thread

/**
 * The live 2FA code of the TOTP key [key] gives (e.g. the field it's typed in): "287 082 · 17 s",
 * refreshed every second while its window is open; "not a key" if it isn't one. With [width] the
 * text is right-aligned in that many columns (so it stays put while the field next to it changes).
 */
internal class TotpCode(private val width: Int = 0, private val key: () -> String) : Label("") {

    init {
        setForegroundColor(Colors.secret)
        addStyle(SGR.BOLD)
        update()
        thread(isDaemon = true, name = "tpm2-totp") {
            var shown = false
            while (true) {
                Thread.sleep(1000)
                val gui = textGUI
                if (gui == null) {
                    if (shown) break // the window closed
                    continue
                }
                shown = true
                gui.guiThread.invokeLater { update() }
            }
        }
    }

    /** The code now (for copying); `null` if there's no valid key. */
    val code: String? get() = Totp.parse(key())?.code()

    fun update() {
        val text = key()
        val totp = Totp.parse(text)
        val shownText = when {
            text.isBlank() -> ""
            totp == null -> "not a key"
            else -> "${group(totp.code())} · ${totp.remaining()} s"
        }.padStart(width)
        setForegroundColor(if (totp == null) Colors.hint else Colors.secret)
        if (this.text != shownText) this.text = shownText else invalidate()
    }

    companion object {
        /** 287082 → "287 082" (easier to read and type). */
        fun group(code: String) = if (code.length == 6) code.chunked(3).joinToString(" ") else code.chunked(4).joinToString(" ")
    }
}
