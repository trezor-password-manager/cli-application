package tpm2.cli.tui

import com.googlecode.lanterna.SGR
import com.googlecode.lanterna.TerminalTextUtils
import com.googlecode.lanterna.TerminalPosition
import com.googlecode.lanterna.TerminalSize
import com.googlecode.lanterna.TextColor
import com.googlecode.lanterna.graphics.SimpleTheme
import com.googlecode.lanterna.gui2.*
import com.googlecode.lanterna.input.KeyStroke
import com.googlecode.lanterna.input.KeyType
import com.googlecode.lanterna.input.MouseAction
import com.googlecode.lanterna.input.MouseActionType
import com.googlecode.lanterna.gui2.table.DefaultTableCellRenderer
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
    /** Something to check that doesn't stop anything (e.g. a card number's check digit). */
    val warning: TextColor = TextColor.ANSI.YELLOW_BRIGHT
    /** In the vault list: a connected Trezor is known to open it, or not. */
    val available: TextColor = TextColor.ANSI.GREEN
    val unavailable: TextColor = TextColor.ANSI.RED

    // Backgrounds, each meaning one thing only:
    /** Fields that take input (text, choices, check boxes), without the focus. */
    val field: TextColor = TextColor.ANSI.WHITE_BRIGHT
    val fieldBackground: TextColor = TextColor.ANSI.BLUE
    /** The selected row of a list (or dropdown) that has the focus. */
    val selection: TextColor = TextColor.ANSI.BLACK
    val selectionBackground: TextColor = TextColor.ANSI.CYAN
    /** The field (or button) that has the focus: like a list's selection, so the focus always looks the same. */
    val focused: TextColor = selection
    val focusedBackground: TextColor = selectionBackground
    /** The selected row of a list without the focus. */
    val inactiveSelection: TextColor = TextColor.ANSI.WHITE_BRIGHT
    val inactiveSelectionBackground: TextColor = TextColor.ANSI.BLACK_BRIGHT
    /** Selected text in a field. */
    val textSelection: TextColor = TextColor.ANSI.WHITE_BRIGHT
    val textSelectionBackground: TextColor = TextColor.ANSI.BLACK
    /** The function key bar. */
    val menu: TextColor = TextColor.ANSI.BLACK
    val menuBackground: TextColor = TextColor.ANSI.WHITE

    val heading: TextColor = TextColor.ANSI.DEFAULT // headings are bold
}

/** Lanterna's theme in [Colors]: the terminal's own colors, and one background per meaning. */
internal fun tuiTheme(): SimpleTheme {
    val base = TextColor.ANSI.DEFAULT
    return SimpleTheme.makeTheme(
        true, base, base,
        Colors.field, Colors.fieldBackground, // editable
        Colors.selection, Colors.selectionBackground, // selected
        base, // GUI background
    ).apply {
        // Without this the dialogs' shadow is drawn in the base colors and just blanks what's below.
        addOverride(WindowShadowRenderer::class.java, TextColor.ANSI.BLACK_BRIGHT, TextColor.ANSI.BLACK)
        // (Looked up by the exact class: the subclass needs it too.)
        for (field in listOf(TextBox::class.java, EditField::class.java)) {
            addOverride(field, Colors.field, Colors.fieldBackground)
                .setActive(Colors.focused, Colors.focusedBackground)
                .setSelected(Colors.focused, Colors.focusedBackground)
        }
        // A path to copy: plain text, like the focus while focused.
        addOverride(PathField::class.java, base, base)
            .setActive(Colors.focused, Colors.focusedBackground)
            .setSelected(Colors.focused, Colors.focusedBackground)
        // A check box's [x] is a field; its label is plain text. (Focused: active for the label, pre-light for the box.)
        addOverride(CheckBox::class.java, base, base)
            .setActive(base, base, SGR.BOLD)
            .setRenderer(CheckBox::class.java) { FieldCheckBoxRenderer() }
        // Radio boxes: the chosen item like a field, the one under the cursor (when focused) like the focus.
        addOverride(RadioBoxList::class.java, base, base)
            .setActive(Colors.field, Colors.fieldBackground)
            .setSelected(Colors.focused, Colors.focusedBackground)
            .setInsensitive(base, base)
        // A drop-down (Enter or Space opens it, arrows choose): like a field; focused, like the focus.
        addOverride(ComboBox::class.java, Colors.field, Colors.fieldBackground)
            .setActive(Colors.focused, Colors.focusedBackground)
            .setSelected(Colors.focused, Colors.focusedBackground)
            .setPreLight(Colors.focused, Colors.focusedBackground)
        addOverride(Button::class.java, base, base)
            .setActive(Colors.focused, Colors.focusedBackground, SGR.BOLD)
            .setSelected(Colors.focused, Colors.focusedBackground, SGR.BOLD)
        // Lists: the selected row; the list's own focus shows by that row's color.
        // (Looked up by the exact class: the subclasses need it too. The gaps between columns use Table's.)
        for (table in listOf(Table::class.java, ClickableTable::class.java, FileList::class.java)) {
            addOverride(table, base, base)
                .setActive(Colors.selection, Colors.selectionBackground)
                .setSelected(Colors.inactiveSelection, Colors.inactiveSelectionBackground)
        }
        addOverride(AbstractListBox::class.java, base, base)
            .setSelected(Colors.selection, Colors.selectionBackground)
    }
}

/** The theme for a dialog showing revealed secrets: like [tuiTheme], with a red frame and title. */
internal fun secretTheme(): SimpleTheme = tuiTheme().apply {
    val red = TextColor.ANSI.RED_BRIGHT
    val base = TextColor.ANSI.DEFAULT
    addOverride(DefaultWindowDecorationRenderer::class.java, red, base)
        .setPreLight(red, base)
        .setActive(red, base, SGR.BOLD)
        .setInsensitive(red, base)
}

/**
 * A check box whose "[x]" is a field (the focus color while focused) and whose label is plain text;
 * the space between them is plain too. (Lanterna's own colors the space like the box.)
 */
internal class FieldCheckBoxRenderer : CheckBox.CheckBoxRenderer() {
    override fun getCursorLocation(component: CheckBox): TerminalPosition = TerminalPosition(1, 0)

    override fun getPreferredSize(component: CheckBox) =
        TerminalSize(if (component.label.isEmpty()) 3 else 4 + TerminalTextUtils.getColumnWidth(component.label), 1)

    override fun drawComponent(graphics: TextGUIGraphics, component: CheckBox) {
        val theme = component.themeDefinition
        graphics.applyThemeStyle(if (component.isFocused) theme.active else theme.normal)
        graphics.fill(' ')
        graphics.putString(4, 0, component.label)
        if (component.isFocused) graphics.setForegroundColor(Colors.focused).setBackgroundColor(Colors.focusedBackground)
        else graphics.setForegroundColor(Colors.field).setBackgroundColor(Colors.fieldBackground)
        graphics.disableModifiers(SGR.BOLD)
        graphics.putString(0, 0, if (component.isChecked) "[x]" else "[ ]")
    }
}

/**
 * Draws a list's cells in their own colors, the selected row too: there the color becomes the
 * background (black text), so it still shows; cells without a color of their own get the usual
 * selection colors. [color] gives a cell's color (`null`: the terminal's own); [bold] which
 * columns are bold.
 */
internal class ColoredCellRenderer(
    private val color: (row: Int, column: Int) -> TextColor?,
    private val bold: (column: Int) -> Boolean = { false },
) : DefaultTableCellRenderer<String>() {
    override fun applyStyle(
        table: Table<String>, cell: String?, columnIndex: Int, rowIndex: Int, isSelected: Boolean,
        textGUIGraphics: TextGUIGraphics,
    ) {
        super.applyStyle(table, cell, columnIndex, rowIndex, isSelected, textGUIGraphics)
        val c = color(rowIndex, columnIndex)?.takeIf { it != TextColor.ANSI.DEFAULT }
        when {
            !isSelected -> if (c != null) textGUIGraphics.setForegroundColor(c)
            c == null -> {}
            table.isFocused -> textGUIGraphics.setForegroundColor(if (c == TextColor.ANSI.BLACK_BRIGHT) TextColor.ANSI.WHITE_BRIGHT else TextColor.ANSI.BLACK)
                .setBackgroundColor(c)
            // Without the focus: the color, brighter, on the gray of an unfocused selection.
            else -> textGUIGraphics.setForegroundColor(brighter(c))
        }
        if (bold(columnIndex)) textGUIGraphics.enableModifiers(SGR.BOLD)
    }

    private fun brighter(c: TextColor): TextColor = when (c) {
        TextColor.ANSI.BLACK_BRIGHT -> Colors.inactiveSelection
        is TextColor.ANSI -> runCatching { TextColor.ANSI.valueOf(c.name + "_BRIGHT") }.getOrDefault(c)
        else -> c
    }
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
/** A function key in a [KeyBar]; a [danger] one (it deletes) is drawn in red. */
internal class Key(val type: KeyType, val label: String, val action: () -> Unit) {
    var danger = false
        private set

    /** Marks it as one that deletes. */
    fun danger(): Key = apply { danger = true }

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
        // Shift+F10 is a context menu, not F10.
        if (key.isShiftDown || key.isCtrlDown || key.isAltDown) return false
        val match = keys.firstOrNull { it.type == key.keyType } ?: return false
        match.action()
        return true
    }

    override fun isInvalid(): Boolean = super.isInvalid() || hidden() != drawnHidden

    /**
     * Each key's text for a bar [width] wide: " F1 Help " if they all fit with a space between,
     * else without the padding, else with the labels cut evenly.
     */
    private fun keyTexts(width: Int): List<String> {
        val gaps = keys.size - 1
        val padded = keys.map { " ${it.name} ${it.label} " }
        if (padded.sumOf { it.length } + gaps <= width) return padded
        val plain = keys.map { "${it.name} ${it.label}" }
        if (plain.sumOf { it.length } + gaps <= width) return plain
        var room = keys.maxOf { it.label.length }
        while (room > 0 && keys.sumOf { it.name.length + minOf(it.label.length, room) } + gaps > width) room--
        return keys.map { it.name + it.label.take(room) }
    }

    override fun createDefaultRenderer() = object : ComponentRenderer<KeyBar> {
        override fun getPreferredSize(component: KeyBar) =
            TerminalSize(keys.sumOf { it.name.length + it.label.length + 2 }, 1)

        override fun drawComponent(graphics: TextGUIGraphics, component: KeyBar) {
            drawnHidden = hidden()
            val width = graphics.size.columns
            if (drawnHidden || keys.isEmpty()) {
                drawnCells = emptyList()
                graphics.applyThemeStyle(component.themeDefinition.normal).fill(' ')
                return
            }
            graphics.applyThemeStyle(component.themeDefinition.normal).fill(' ')
            val drawn = mutableListOf<Pair<IntRange, Key>>()
            val texts = keyTexts(width)
            // Each key as wide as its text, one space apart; the last one (F10) at the right edge.
            var x = 0
            texts.forEachIndexed { i, text ->
                val key = keys[i]
                val start = if (i == keys.lastIndex) (width - text.length).coerceAtLeast(x) else x
                if (key.danger) graphics.setForegroundColor(TextColor.ANSI.WHITE_BRIGHT).setBackgroundColor(TextColor.ANSI.RED)
                else graphics.setForegroundColor(Colors.menu).setBackgroundColor(Colors.menuBackground)
                graphics.putString(start, 0, text)
                val nameAt = start + text.indexOf(key.name)
                if (nameAt >= start) graphics.enableModifiers(SGR.BOLD).putString(nameAt, 0, key.name).disableModifiers(SGR.BOLD)
                drawn += (start until start + text.length) to key
                x = start + text.length + 1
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

    /** A click on the header line, at this many columns from the table's left edge (e.g. to sort by a column). */
    var onHeaderClick: ((Int) -> Unit)? = null

    override fun setSelectAction(selectAction: Runnable?): Table<String> {
        action = selectAction
        return super.setSelectAction(selectAction)
    }

    /** The row under a screen position; `null` if it's not on one (e.g. the header). */
    fun rowAt(screen: TerminalPosition): Int? {
        val row = firstViewedRowIndex + screen.row - globalPosition.row - 1 // the header takes a line
        val inside = screen.column >= globalPosition.column && screen.column < globalPosition.column + size.columns
        return row.takeIf { inside && screen.row > globalPosition.row && it in 0 until tableModel.rowCount && it <= lastViewedRowIndex }
    }

    /** Where the selected row is on the screen; `null` if none is shown. */
    fun selectedOnScreen(): TerminalPosition? {
        if (selectedRow !in firstViewedRowIndex..lastViewedRowIndex) return null
        return globalPosition.withRelative(0, selectedRow - firstViewedRowIndex + 1)
    }

    override fun handleKeyStroke(keyStroke: KeyStroke): Interactable.Result {
        if (keyStroke !is MouseAction) return super.handleKeyStroke(keyStroke).also { onMove() }
        val rows = tableModel.rowCount
        when (keyStroke.actionType) {
            MouseActionType.SCROLL_UP -> if (rows > 0) selectedRow = (selectedRow - SCROLL_ROWS).coerceAtLeast(0)
            MouseActionType.SCROLL_DOWN -> if (rows > 0) selectedRow = (selectedRow + SCROLL_ROWS).coerceAtMost(rows - 1)
            MouseActionType.CLICK_DOWN -> {
                if (!isFocused) takeFocus()
                if (keyStroke.position.row == globalPosition.row) {
                    onHeaderClick?.invoke(keyStroke.position.column - globalPosition.column)
                    return Interactable.Result.HANDLED
                }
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

    /** Text at the right end of the bottom line (e.g. that a sync runs); `null`: none. */
    var footer: String? = null
        set(value) {
            field = value
            invalidate()
        }

    fun setTitle(line: Int, title: String?) {
        while (titles.size <= line) titles += null
        titles[line] = title
        invalidate()
    }

    /** One piece of a [strip]: its text, colors and what a click on it does. */
    class Segment(val text: String, val fg: TextColor, val bg: TextColor, val bold: Boolean = false, val action: (() -> Unit)? = null)

    /** Segments drawn on a line in place of its title, e.g. buttons; empty: the title. */
    private val strips = mutableMapOf<Int, List<Segment>>()

    /** Where each segment was drawn last: line row, columns. */
    private var drawnSegments: List<Triple<Int, IntRange, Segment>> = emptyList()

    fun setStrip(line: Int, segments: List<Segment>) {
        strips[line] = segments
        invalidate()
    }

    /** A click on a strip's segment runs its action; false if [key] isn't one. */
    fun click(key: KeyStroke): Boolean {
        if (key !is MouseAction || key.actionType != MouseActionType.CLICK_DOWN || textGUI == null) return false
        val local = key.position.withRelative(-globalPosition.column, -globalPosition.row)
        val hit = drawnSegments.firstOrNull { (row, cols, _) -> row == local.row && local.column in cols }?.third ?: return false
        hit.action?.invoke() ?: return false
        return true
    }

    fun section(component: Component, grow: Boolean = false): FramePanel {
        if (grow) growing += component
        sectionsChanged = true
        addComponent(component)
        return this
    }

    /** Takes a section out (its line goes with it); [section] puts one back. */
    fun removeSection(component: Component) {
        growing -= component
        sectionsChanged = true
        removeComponent(component)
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
        val drawn = mutableListOf<Triple<Int, IntRange, Segment>>()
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
            val strip = strips[i].orEmpty()
            val title = titles.getOrNull(i)
            if (strip.isNotEmpty()) {
                var x = 1
                for (seg in strip) {
                    if (x + seg.text.length > width - 1) break
                    g.setForegroundColor(seg.fg).setBackgroundColor(seg.bg)
                    if (seg.bold) g.enableModifiers(SGR.BOLD)
                    g.putString(x, y, seg.text)
                    g.disableModifiers(SGR.BOLD)
                    drawn += Triple(y, x until x + seg.text.length, seg)
                    x += seg.text.length
                }
                g.applyThemeStyle(themeDefinition.normal)
            } else if (!title.isNullOrEmpty() && title.length <= width - 2) {
                g.enableModifiers(SGR.BOLD).putString(1, y, title)
                g.disableModifiers(SGR.BOLD)
            }
        }
        drawnSegments = drawn
        val footer = footer
        if (!footer.isNullOrEmpty() && footer.length <= width - 4) {
            g.setForegroundColor(Colors.selection).setBackgroundColor(Colors.selectionBackground)
            g.putString(width - 2 - footer.length, height - 1, footer)
        }
    }
}

internal val FILL = LinearLayout.createLayoutData(LinearLayout.Alignment.Fill)
internal val FILL_GROW = LinearLayout.createLayoutData(LinearLayout.Alignment.Fill, LinearLayout.GrowPolicy.CanGrow)
internal val GRID_FILL: LayoutData =
    GridLayout.createLayoutData(GridLayout.Alignment.FILL, GridLayout.Alignment.BEGINNING, true, false)

/**
 * A button drawn like a key in the [KeyBar]: " text " in the bar's colors, in the focus colors when
 * it has the focus. [text] longer than [maxWidth] is cut in the middle, keeping its end (a file's
 * extension): "a-very-long-cert…ate.pem".
 */
internal class KeyButton(text: String, private val maxWidth: Int = 24, action: () -> Unit) : Button(fit(text, maxWidth), action) {
    /** The whole text (the button may show it cut). */
    var text: String = text
        set(value) {
            field = value
            label = fit(value, maxWidth)
        }

    init {
        setRenderer(object : ButtonRenderer {
            override fun getCursorLocation(component: Button): TerminalPosition? = null

            override fun getPreferredSize(component: Button) = TerminalSize(TerminalTextUtils.getColumnWidth(component.label) + 2, 1)

            override fun drawComponent(graphics: TextGUIGraphics, button: Button) {
                if (button.isFocused) graphics.setForegroundColor(Colors.focused).setBackgroundColor(Colors.focusedBackground)
                else graphics.setForegroundColor(Colors.menu).setBackgroundColor(Colors.menuBackground)
                graphics.fill(' ')
                graphics.putString(1, 0, button.label)
            }
        })
    }

    companion object {
        fun fit(text: String, max: Int): String {
            if (text.length <= max) return text
            val end = minOf(6, (max - 1) / 3)
            return text.take(max - 1 - end) + "…" + text.takeLast(end)
        }
    }
}
