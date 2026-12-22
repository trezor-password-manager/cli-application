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
        val onScreen = x != null && y != null && screenAt(x.toInt() + 100, y.toInt() + 50) != null
        val maximized = p.getProperty("maximized") == "true"
        // Maximized: on the screen it was maximized on (where it was before may be another one).
        val maxScreen = if (!maximized) null else {
            val sx = num("screenX")
            val sy = num("screenY")
            if (sx != null && sy != null) screenAt(sx.toInt(), sy.toInt()) else null
        }
        val position = when {
            maxScreen != null && !(onScreen && maxScreen.contains(x!!.toInt() + 100, y!!.toInt() + 50)) ->
                WindowPosition((maxScreen.x + 60).dp, (maxScreen.y + 60).dp)
            onScreen -> WindowPosition(x!!.dp, y!!.dp)
            else -> WindowPosition.PlatformDefault
        }
        return WindowState(
            placement = if (maximized) WindowPlacement.Maximized else WindowPlacement.Floating,
            position = position,
            size = DpSize(width.dp, height.dp),
        )
    }

    /** The screen (its bounds) showing the point ([x], [y]); `null`: none does (a monitor gone). */
    private fun screenAt(x: Int, y: Int): Rectangle? = runCatching {
        GraphicsEnvironment.getLocalGraphicsEnvironment().screenDevices.map { it.defaultConfiguration.bounds }.firstOrNull { it.contains(x, y) }
    }.getOrNull()

    /** Where the file chooser was, and how big; `null`: not kept yet (or on no screen now). */
    fun chooserBounds(): Rectangle? {
        val p = read() ?: return null
        fun num(name: String) = p.getProperty(name)?.toIntOrNull()
        val r = Rectangle(num("chooserX") ?: return null, num("chooserY") ?: return null, num("chooserWidth") ?: return null, num("chooserHeight") ?: return null)
        if (r.width < 300 || r.height < 200) return null
        return r.takeIf { screenAt(it.x + 100, it.y + 50) != null }
    }

    /** Keeps where the file chooser was, and how big. */
    fun saveChooserBounds(r: Rectangle) {
        val p = read() ?: Properties()
        p["chooserX"] = r.x.toString()
        p["chooserY"] = r.y.toString()
        p["chooserWidth"] = r.width.toString()
        p["chooserHeight"] = r.height.toString()
        write(p)
    }

    /** The text size chosen (Tools › Text size); 1 if none was. */
    fun textScale(): Float = read()?.getProperty("textScale")?.toFloatOrNull()?.coerceIn(TEXT_SCALES.first(), TEXT_SCALES.last()) ?: 1f

    /** Keeps the text size chosen. */
    fun saveTextScale(scale: Float) {
        val p = read() ?: Properties()
        p["textScale"] = scale.toString()
        write(p)
    }

    /** The list's columns dragged to a width (column → dp); none: as they start. */
    fun columnWidths(): Map<Int, Float> = read()?.getProperty("columns").orEmpty().split(',').mapNotNull { part ->
        val (column, width) = part.split(':').takeIf { it.size == 2 } ?: return@mapNotNull null
        val c = column.toIntOrNull() ?: return@mapNotNull null
        val w = width.toFloatOrNull()?.takeIf { it in MIN_COLUMN..MAX_COLUMN } ?: return@mapNotNull null
        c to w
    }.toMap()

    /** Keeps the columns' widths. */
    fun saveColumnWidths(widths: Map<Int, Float>) {
        val p = read() ?: Properties()
        if (widths.isEmpty()) p.remove("columns") else p["columns"] = widths.entries.sortedBy { it.key }.joinToString(",") { "${it.key}:${it.value}" }
        write(p)
    }

    private fun read(): Properties? = runCatching { Files.newInputStream(file).use { Properties().apply { load(it) } } }.getOrNull()

    private fun write(p: Properties) {
        runCatching {
            Files.createDirectories(file.parent)
            Files.newOutputStream(file).use { p.store(it, "tpm2's window: where it was, how big, its text size, the list's column widths") }
        }.onFailure { log.warn(it) { "couldn't keep the window's place" } }
    }

    /**
     * Keeps where [state] is now (its size and place before it was maximized, if it is; and, from
     * [bounds], the window as it is: which screen it's maximized on).
     */
    fun save(state: WindowState, bounds: Rectangle? = null) {
        val p = Properties()
        read()?.let { old -> KEPT.forEach { k -> old.getProperty(k)?.let { p[k] = it } } }
        p["maximized"] = (state.placement == WindowPlacement.Maximized).toString()
        if (state.placement == WindowPlacement.Maximized && bounds != null) {
            p["screenX"] = bounds.centerX.toInt().toString()
            p["screenY"] = bounds.centerY.toInt().toString()
        }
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
        write(p)
    }
}

/** What saving the window's place keeps as it was: the text size, the columns, the file chooser's place. */
private val KEPT = listOf("textScale", "columns", "chooserX", "chooserY", "chooserWidth", "chooserHeight")

/** How narrow and how wide a column can be dragged (dp). */
internal const val MIN_COLUMN = 24f
internal const val MAX_COLUMN = 2000f
