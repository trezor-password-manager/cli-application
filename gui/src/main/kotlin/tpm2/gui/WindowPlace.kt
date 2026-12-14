package tpm2.gui

import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.WindowState
import java.awt.GraphicsEnvironment
import java.awt.Rectangle
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties

/**
 * Where the main window was and how big, kept on this computer (next to the settings) so it opens
 * there again. A place no screen shows any more (a monitor gone) isn't used: it opens centered.
 */
internal class WindowPlace(private val file: Path) {
    fun load(): WindowState {
        val p = Properties()
        runCatching { Files.newInputStream(file).use(p::load) }
        fun num(name: String) = p.getProperty(name)?.toFloatOrNull()
        val width = num("width")?.coerceIn(600f, 4000f) ?: 1100f
        val height = num("height")?.coerceIn(400f, 3000f) ?: 720f
        val x = num("x")
        val y = num("y")
        val onScreen = x != null && y != null && runCatching {
            GraphicsEnvironment.getLocalGraphicsEnvironment().screenDevices.any {
                it.defaultConfiguration.bounds.intersects(Rectangle(x.toInt(), y.toInt(), 200, 100))
            }
        }.getOrDefault(false)
        return WindowState(
            placement = if (p.getProperty("maximized") == "true") WindowPlacement.Maximized else WindowPlacement.Floating,
            position = if (onScreen) WindowPosition(x!!.dp, y!!.dp) else WindowPosition.PlatformDefault,
            size = DpSize(width.dp, height.dp),
        )
    }

    /** Keeps where [state] is now (its size and place before it was maximized, if it is). */
    fun save(state: WindowState) {
        val p = Properties()
        p["maximized"] = (state.placement == WindowPlacement.Maximized).toString()
        if (state.placement == WindowPlacement.Floating) {
            p["width"] = state.size.width.value.toString()
            p["height"] = state.size.height.value.toString()
            (state.position as? WindowPosition.Absolute)?.let {
                p["x"] = it.x.value.toString()
                p["y"] = it.y.value.toString()
            }
        } else {
            // Maximized: the size and place it had before are kept as they were.
            runCatching { Files.newInputStream(file).use { old -> Properties().apply { load(old) } } }.getOrNull()?.let { old ->
                listOf("width", "height", "x", "y").forEach { k -> old.getProperty(k)?.let { p[k] = it } }
            }
        }
        runCatching {
            Files.createDirectories(file.parent)
            Files.newOutputStream(file).use { p.store(it, "tpm2's window: where it was, how big") }
        }.onFailure { log.warn(it) { "couldn't keep the window's place" } }
    }
}
