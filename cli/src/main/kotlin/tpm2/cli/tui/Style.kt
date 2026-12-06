package tpm2.cli.tui

import com.googlecode.lanterna.SGR
import com.googlecode.lanterna.TerminalPosition
import com.googlecode.lanterna.TerminalSize
import com.googlecode.lanterna.TextColor
import com.googlecode.lanterna.gui2.*
import com.googlecode.lanterna.input.KeyStroke
import com.googlecode.lanterna.input.KeyType
import com.googlecode.lanterna.input.MouseAction
import com.googlecode.lanterna.input.MouseActionType
import com.googlecode.lanterna.gui2.table.Table

/** One color per kind of field, used the same way in the list, the details panel and every dialog. */
internal object Colors {
    // Normal (not bright) ANSI colors: terminal themes tune these to their own background, so they
    // stay readable on dark and light terminals alike.
    val date: TextColor = TextColor.ANSI.BLACK_BRIGHT
    /** The terminal's own text color. */
    val title: TextColor = TextColor.ANSI.DEFAULT
    val username: TextColor = TextColor.ANSI.YELLOW
    val url: TextColor = TextColor.ANSI.GREEN
    val note: TextColor = TextColor.ANSI.MAGENTA
    val secret: TextColor = TextColor.ANSI.RED
    val hint: TextColor = TextColor.ANSI.CYAN
    /** In the vault list: a connected Trezor is known to open it, or not. */
    val available: TextColor = TextColor.ANSI.GREEN
    val unavailable: TextColor = TextColor.ANSI.RED

    /** Fields that take input, like the theme's editable text fields. */
    val field: TextColor = TextColor.ANSI.BLACK
    val fieldBackground: TextColor = TextColor.ANSI.CYAN
    val heading: TextColor = TextColor.ANSI.DEFAULT // headings are bold

    val keyName: TextColor = TextColor.ANSI.WHITE_BRIGHT
    val keyBackground: TextColor = TextColor.ANSI.BLACK
    val keyLabel: TextColor = TextColor.ANSI.BLACK
    val keyLabelBackground: TextColor = TextColor.ANSI.CYAN
}

internal fun hint(text: String): Label = Label(text).setForegroundColor(Colors.hint)

internal fun heading(text: String): Label = Label(text).setForegroundColor(Colors.heading).addStyle(SGR.BOLD)

/** A label for a field's name ("Title", "Username", …) in the field's color. */
internal fun fieldName(text: String, color: TextColor): Label = Label(text).setForegroundColor(color).addStyle(SGR.BOLD)

/** An error line: hidden while empty, white on red otherwise. */
internal class ErrorLabel : Label("") {
    init {
        setForegroundColor(TextColor.ANSI.WHITE_BRIGHT)
        setBackgroundColor(TextColor.ANSI.RED)
        addStyle(SGR.BOLD)
    }

    override fun setText(text: String?) {
        super.setText(if (text.isNullOrEmpty()) "" else " $text ")
    }
}

/** A function key shown in a [KeyBar]: `name` is e.g. "F2", `label` what it does. */
internal class Key(val type: KeyType, val label: String, val action: () -> Unit) {
    val name: String = "F" + (type.ordinal - KeyType.F1.ordinal + 1)
}

/**
 * Midnight Commander–style function key bar. It stretches over the whole width it's given, splitting
 * it evenly between the keys. While [hidden] returns true it draws an empty bar.
 */
internal class KeyBar(keys: List<Key> = emptyList(), private val hidden: () -> Boolean = { false }) :
    AbstractComponent<KeyBar>() {
    var keys: List<Key> = keys
        set(value) {
            field = value
            invalidate()
        }

    private var drawnHidden = false

    /** Where each key was drawn last, by column. */
    private var drawnCells: List<Pair<IntRange, Key>> = emptyList()

    /**
     * Runs the action bound to [key], a function key or a click on the bar; returns false if no key
     * in the bar matches.
     */
    fun handle(key: KeyStroke): Boolean {
        if (key is MouseAction) {
            if (key.actionType != MouseActionType.CLICK_DOWN || drawnHidden || !isVisible || textGUI == null) return false
            val local = key.position.withRelative(-globalPosition.column, -globalPosition.row)
            if (local.row != 0) return false
            val match = drawnCells.firstOrNull { local.column in it.first }?.second ?: return false
            match.action()
            return true
        }
        val match = keys.firstOrNull { it.type == key.keyType } ?: return false
        match.action()
        return true
    }

    override fun isInvalid(): Boolean = super.isInvalid() || hidden() != drawnHidden

    override fun createDefaultRenderer() = object : ComponentRenderer<KeyBar> {
        override fun getPreferredSize(component: KeyBar) =
            TerminalSize(keys.sumOf { it.name.length + it.label.length + 1 }, 1)

        override fun drawComponent(graphics: TextGUIGraphics, component: KeyBar) {
            drawnHidden = hidden()
            val width = graphics.size.columns
            if (drawnHidden || keys.isEmpty()) {
                drawnCells = emptyList()
                graphics.applyThemeStyle(component.themeDefinition.normal).fill(' ')
                return
            }
            val drawn = mutableListOf<Pair<IntRange, Key>>()
            graphics.setBackgroundColor(Colors.keyBackground).fill(' ')
            // A space between key and label only if every key gets room for it, so the bar looks even.
            val spaced = keys.sumOf { it.name.length + it.label.length + 2 } <= width
            val cells = cellWidths(width, keys.map { it.name.length + it.label.length + if (spaced) 2 else 0 })
            var x = 0
            keys.forEachIndexed { i, key ->
                val cell = cells[i]
                graphics.setForegroundColor(Colors.keyName).setBackgroundColor(Colors.keyBackground)
                    .enableModifiers(SGR.BOLD)
                    .putString(x, 0, key.name.take(cell))
                graphics.disableModifiers(SGR.BOLD)
                val labelWidth = cell - key.name.length
                if (labelWidth > 0) {
                    val text = if (spaced) " ${key.label}" else key.label
                    graphics.setForegroundColor(Colors.keyLabel).setBackgroundColor(Colors.keyLabelBackground)
                        .putString(x + key.name.length, 0, text.padEnd(labelWidth).take(labelWidth))
                }
                drawn += (x until x + cell) to key
                x += cell
            }
            drawnCells = drawn
        }
    }
}

/**
 * A table for the mouse too: a click selects a row, a double click (or Enter) runs the select
 * action, the wheel scrolls. (Lanterna's own table runs the action on every click that changes
 * the row, which would ask the Trezor on a mere click.) [onMove] runs whenever the selection may
 * have changed, by key or by mouse.
 */
internal open class ClickableTable(vararg columns: String, private val onMove: () -> Unit = {}) : Table<String>(*columns) {
    private var lastClick = 0L
    private var lastRow = -1
    private var action: Runnable? = null

    override fun setSelectAction(selectAction: Runnable?): Table<String> {
        action = selectAction
        return super.setSelectAction(selectAction)
    }

    override fun handleKeyStroke(keyStroke: KeyStroke): Interactable.Result {
        if (keyStroke !is MouseAction) return super.handleKeyStroke(keyStroke).also { onMove() }
        val rows = tableModel.rowCount
        when (keyStroke.actionType) {
            MouseActionType.SCROLL_UP -> if (rows > 0) selectedRow = (selectedRow - SCROLL_ROWS).coerceAtLeast(0)
            MouseActionType.SCROLL_DOWN -> if (rows > 0) selectedRow = (selectedRow + SCROLL_ROWS).coerceAtMost(rows - 1)
            MouseActionType.CLICK_DOWN -> {
                if (!isFocused) takeFocus()
                val row = firstViewedRowIndex + keyStroke.position.row - globalPosition.row - 1 // the header takes a line
                if (row !in 0 until rows || row > lastViewedRowIndex) return Interactable.Result.HANDLED
                val now = System.currentTimeMillis()
                val double = row == lastRow && now - lastClick < DOUBLE_CLICK_MS
                selectedRow = row
                lastRow = row
                lastClick = if (double) 0 else now
                onMove()
                invalidate()
                if (double) action?.run()
                return Interactable.Result.HANDLED
            }
            else -> return Interactable.Result.HANDLED
        }
        onMove()
        invalidate()
        return Interactable.Result.HANDLED
    }

    private companion object {
        const val SCROLL_ROWS = 3
        const val DOUBLE_CLICK_MS = 400L
    }
}

/**
 * Sections stacked in one frame, joined by T-shaped separators, so neighbouring sections share a
 * single line:
 * ```
 * ┌title───┐
 * │section │
 * ├title───┤
 * │section │
 * └────────┘
 * ```
 * [titles] are for the lines from the top: the top border, then the separator above each further
 * section. Sections added with `grow = true` share the spare height.
 */
internal class FramePanel(titles: List<String?>) : Panel() {
    private val titles = titles.toMutableList()
    private val growing = mutableSetOf<Component>()
    private var lineRows = listOf<Int>()

    /**
     * Whether the sections changed since the last layout. Lanterna treats a layout that reports a
     * change as needing a redraw, so this must not stay true, or the screen is redrawn nonstop.
     * Resizes and changes inside the sections trigger a new layout on their own.
     */
    private var sectionsChanged = true

    init {
        layoutManager = object : LayoutManager {
            override fun getPreferredSize(components: List<Component>) = TerminalSize(
                (components.maxOfOrNull { it.preferredSize.columns } ?: 0) + 2,
                components.sumOf { it.preferredSize.rows } + components.size + 1,
            )

            override fun doLayout(area: TerminalSize, components: List<Component>) {
                val width = (area.columns - 2).coerceAtLeast(0)
                val fixed = components.filter { it !in growing }.sumOf { it.preferredSize.rows }
                val growCount = components.count { it in growing }
                var spare = (area.rows - components.size - 1 - fixed).coerceAtLeast(0)
                val rows = mutableListOf(0)
                var y = 1
                components.forEachIndexed { i, c ->
                    val height = if (c in growing) {
                        val share = spare / growCount + if (i == components.indexOfFirst { it in growing }) spare % growCount else 0
                        share
                    } else {
                        c.preferredSize.rows
                    }
                    c.position = TerminalPosition(1, y)
                    c.size = TerminalSize(width, height)
                    y += height
                    rows += y
                    y += 1
                }
                lineRows = rows
                sectionsChanged = false
            }

            override fun hasChanged() = sectionsChanged
        }
    }

    fun setTitle(line: Int, title: String?) {
        while (titles.size <= line) titles += null
        titles[line] = title
        invalidate()
    }

    fun section(component: Component, grow: Boolean = false): FramePanel {
        if (grow) growing += component
        sectionsChanged = true
        addComponent(component)
        return this
    }

    override fun createDefaultRenderer(): ComponentRenderer<Panel> {
        val base = super.createDefaultRenderer()
        return object : ComponentRenderer<Panel> {
            override fun getPreferredSize(component: Panel): TerminalSize = base.getPreferredSize(component)

            override fun drawComponent(graphics: TextGUIGraphics, component: Panel) {
                base.drawComponent(graphics, component)
                drawFrame(graphics)
            }
        }
    }

    private fun drawFrame(g: TextGUIGraphics) {
        val width = g.size.columns
        val height = g.size.rows
        if (width < 2 || height < 2) return
        g.applyThemeStyle(themeDefinition.normal)
        val lines = lineRows.filter { it < height }.ifEmpty { listOf(0) } + listOf(height - 1)
        for (y in 0 until height) {
            if (y !in lines) {
                g.setCharacter(0, y, '│')
                g.setCharacter(width - 1, y, '│')
            }
        }
        lines.distinct().forEachIndexed { i, y ->
            val (left, right) = when (y) {
                0 -> '┌' to '┐'
                height - 1 -> '└' to '┘'
                else -> '├' to '┤'
            }
            g.setCharacter(0, y, left)
            g.drawLine(1, y, width - 2, y, '─')
            g.setCharacter(width - 1, y, right)
            val title = titles.getOrNull(i)
            if (!title.isNullOrEmpty() && title.length <= width - 2) {
                g.enableModifiers(SGR.BOLD).putString(1, y, title)
                g.disableModifiers(SGR.BOLD)
            }
        }
    }
}

/**
 * Splits [width] between cells: evenly if every cell's [needs] fit that way (the classic look),
 * otherwise each cell gets what it needs plus an even share of what's left.
 */
internal fun cellWidths(width: Int, needs: List<Int>): List<Int> {
    val n = needs.size
    val even = List(n) { i -> width / n + if (i < width % n) 1 else 0 }
    if (needs.indices.all { needs[it] <= even[it] } || needs.sum() > width) return even
    val spare = width - needs.sum()
    return needs.mapIndexed { i, need -> need + spare / n + if (i < spare % n) 1 else 0 }
}

internal val FILL = LinearLayout.createLayoutData(LinearLayout.Alignment.Fill)
internal val FILL_GROW = LinearLayout.createLayoutData(LinearLayout.Alignment.Fill, LinearLayout.GrowPolicy.CanGrow)
internal val GRID_FILL: LayoutData =
    GridLayout.createLayoutData(GridLayout.Alignment.FILL, GridLayout.Alignment.BEGINNING, true, false)
