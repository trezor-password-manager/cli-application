package tpm2.cli

import java.awt.Desktop
import java.net.URI

/** Opens [url] in the browser, if there's a way; never fails. Returns whether it (probably) did. */
internal fun openBrowser(url: String): Boolean {
    val viaDesktop = runCatching {
        // Not on Linux: the browser it starts would write to the terminal (Chrome's sandbox notes),
        // over the full-screen interface; xdg-open below gets no terminal.
        if (!System.getProperty("os.name").lowercase().contains("linux") &&
            !java.awt.GraphicsEnvironment.isHeadless() && Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
            Desktop.getDesktop().browse(URI(url))
            true
        } else {
            false
        }
    }.getOrDefault(false)
    if (viaDesktop) return true
    val os = System.getProperty("os.name").lowercase()
    val command = when {
        "win" in os -> listOf("rundll32", "url.dll,FileProtocolHandler", url)
        "mac" in os -> listOf("open", url)
        // Over SSH without a display, xdg-open would start a text browser in the terminal.
        System.getenv("DISPLAY").isNullOrEmpty() && System.getenv("WAYLAND_DISPLAY").isNullOrEmpty() -> return false
        else -> listOf("xdg-open", url)
    }
    return runCatching {
        ProcessBuilder(command).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectInput(ProcessBuilder.Redirect.from(java.io.File(if ("win" in os) "NUL" else "/dev/null"))).start()
        true
    }.getOrDefault(false)
}
