package tpm2.gui

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.ValueLayout
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

/**
 * On Linux: fontconfig (which Skia, the GUI's graphics, brings along) gets a configuration of the
 * GUI's own: the system's fonts and rules, but a cache of its own in the user's cache folder
 * (~/.cache/tpm2/fontconfig).
 *
 * Why: the user's fontconfig cache may hold files Skia's fontconfig can't cope with (stale ones
 * written by the system's, a different version): it then hangs at the start, for minutes or for
 * good, with the Trezor already asking. Its own cache is written by itself; the first start scans
 * the fonts (about a second).
 *
 * fontconfig reads FONTCONFIG_FILE from the environment, so it's set in this process (with libc's
 * setenv: Java can't), before anything loads Skia. Nothing happens if it's set already.
 */
internal fun useOwnFontCache() {
    if (!System.getProperty("os.name").lowercase().contains("linux")) return
    if (!System.getenv("FONTCONFIG_FILE").isNullOrEmpty()) return
    runCatching {
        val home = System.getProperty("user.home")
        val cacheHome = System.getenv("XDG_CACHE_HOME")?.takeIf { it.isNotEmpty() } ?: "$home/.cache"
        val dir = Path(cacheHome, "tpm2").createDirectories()
        val conf = dir.resolve("fonts.conf")
        conf.writeText(config(dir.resolve("fontconfig")))
        setenv("FONTCONFIG_FILE", conf.toString())
    }.onFailure { log.warn(it) { "couldn't give fontconfig its own cache" } }
}

/** The usual font folders and the system's rules (/etc/fonts/conf.d), with the cache in [cache]. */
private fun config(cache: Path) = """
    <?xml version="1.0"?>
    <!DOCTYPE fontconfig SYSTEM "fonts.dtd">
    <!-- Written by tpm2's GUI: the system's fonts and rules, with a cache of its own (see Fonts.kt). -->
    <fontconfig>
      <dir>/usr/share/fonts</dir>
      <dir>/usr/local/share/fonts</dir>
      <dir prefix="xdg">fonts</dir>
      <dir>~/.fonts</dir>
      <include ignore_missing="yes">/etc/fonts/conf.d</include>
      <cachedir>$cache</cachedir>
    </fontconfig>
""".trimIndent() + "\n"

/** libc's setenv(name, value, overwrite). */
private fun setenv(name: String, value: String) {
    val linker = Linker.nativeLinker()
    val setenv = linker.downcallHandle(
        linker.defaultLookup().find("setenv").orElseThrow(),
        FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT),
    )
    Arena.ofConfined().use { arena ->
        val result = setenv.invokeWithArguments(arena.allocateFrom(name), arena.allocateFrom(value), 1) as Int
        check(result == 0) { "setenv failed" }
    }
}
