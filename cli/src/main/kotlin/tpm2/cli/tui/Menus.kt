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
import tpm2.app.MenuId
import tpm2.app.MenuLine

/** The right mouse button, as Lanterna (and our SGR decoding) numbers it: a context menu. */
internal const val RIGHT_BUTTON = 3

/** A line of a [MenuPopup]: a choice ([id] is what choosing it returns), or a line between groups. */
internal sealed interface PopupLine {
    data class Item(
        val id: Any, val label: String, val shortcut: String = "", val enabled: Boolean = true,
        val checked: Boolean? = null, val danger: Boolean = false,
    ) : PopupLine
    data object Separator : PopupLine
}

/** A menu of the command table, as popup lines (their ids are the commands' ids). */
internal fun List<MenuLine>.toPopup(): List<PopupLine> = map { line ->
    when (line) {
        MenuLine.Separator -> PopupLine.Separator
        is MenuLine.Item -> PopupLine.Item(line.command.id, line.label, line.shortcut, line.enabled, line.checked, line.command.danger)
    }
}

/**
 * The menu bar on the top line: "Vault  Item  View  Tools", Help at the right end, in the key bar's
 * colors; [open] is highlighted. A click on a title calls [onClick].
 */
internal class MenuBar(private val onClick: (MenuId) -> Unit) : AbstractComponent<MenuBar>() {
    /** The menu shown open, highlighted. */
    var open: MenuId? = null
        set(value) {
            field = value
            invalidate()
        }

    /** Where each title was drawn last, by column (relative to the bar). */
    private var drawn: Map<MenuId, IntRange> = emptyMap()

    /** The column (on the screen) a menu's popup starts at. */
    fun columnOf(menu: MenuId): Int = (drawn[menu]?.first ?: 0) + (if (textGUI != null) globalPosition.column else 0)

    /** A click on a title opens its menu; false if [key] isn't one. */
    fun handle(key: KeyStroke): Boolean {
        if (key !is MouseAction || key.actionType != MouseActionType.CLICK_DOWN || textGUI == null) return false
        val local = key.position.withRelative(-globalPosition.column, -globalPosition.row)
        if (local.row != 0) return false
        val menu = drawn.entries.firstOrNull { local.column in it.value }?.key ?: return false
        onClick(menu)
        return true
    }

    override fun createDefaultRenderer() = object : ComponentRenderer<MenuBar> {
        override fun getPreferredSize(component: MenuBar) = TerminalSize(MenuId.entries.sumOf { it.title.length + 2 }, 1)

        override fun drawComponent(graphics: TextGUIGraphics, component: MenuBar) {
            val width = graphics.size.columns
            graphics.setForegroundColor(Colors.menu).setBackgroundColor(Colors.menuBackground).fill(' ')
            val positions = mutableMapOf<MenuId, IntRange>()
            var x = 0
            for (menu in MenuId.entries.filter { !it.right }) {
                positions[menu] = x until x + menu.title.length + 2
                x += menu.title.length + 2
            }
            var right = width
            for (menu in MenuId.entries.filter { it.right }.reversed()) {
                right -= menu.title.length + 2
                positions[menu] = right until right + menu.title.length + 2
            }
            for ((menu, cols) in positions) {
                if (menu == open) graphics.setForegroundColor(Colors.focused).setBackgroundColor(Colors.focusedBackground)
                else graphics.setForegroundColor(Colors.menu).setBackgroundColor(Colors.menuBackground)
                graphics.putString(cols.first, 0, " ${menu.title} ")
                // Its Alt+letter, underlined.
                val at = menu.title.indexOfFirst { it.lowercaseChar() == menu.mnemonic }
                if (at >= 0) graphics.enableModifiers(SGR.UNDERLINE).putString(cols.first + 1 + at, 0, menu.title[at].toString()).disableModifiers(SGR.UNDERLINE)
            }
            drawn = positions
        }
    }
}

/**
 * A menu dropped down from the bar at [column] (or a context menu where it's asked for, kept on the
 * screen): its commands with their shortcuts, the ticked ones ✓, the disabled ones gray, a line
 * between groups. Up/Down choose, Enter (or a click) runs, a
 * letter runs the command starting with it (or goes to the next, if several do), Left/Right go to
 * the next menu, Esc (or F10, or a click elsewhere) closes; the click goes on to what's there.
 */
internal class MenuPopup(private val lines: List<PopupLine>, private val column: Int, private val row: Int = 1) : BasicWindow() {
    /** What closing the menu asks for. */
    sealed interface Result {
        data class Run(val command: Any) : Result
        /** Left (-1) or Right (+1): the neighbouring menu. */
        data class Move(val step: Int) : Result
        /** Alt+its letter: another menu. */
        data class Open(val menu: MenuId) : Result
    }

    private var result: Result? = null
    private val items = lines.filterIsInstance<PopupLine.Item>()
    private var selected = lines.indexOfFirst { it is PopupLine.Item && it.enabled }
    private val labelWidth = items.maxOfOrNull { it.label.length } ?: 0
    private val keyWidth = items.maxOfOrNull { it.shortcut.length } ?: 0
    /** "│ ✓ label   F3  Ctrl+C │" */
    private val width = 2 + 2 + labelWidth + (if (keyWidth > 0) 3 + keyWidth else 0) + 2

    init {
        // MENU_POPUP: a click elsewhere closes it (Lanterna sends that click to the window under it).
        setHints(listOf(Window.Hint.NO_DECORATIONS, Window.Hint.FIXED_POSITION, Window.Hint.MODAL, Window.Hint.MENU_POPUP))
        component = Body()
    }

    fun choose(gui: WindowBasedTextGUI): Result? {
        result = null
        // On the screen: moved left, or up above where it was asked for, if it would stick out.
        val screen = gui.screen.terminalSize
        val height = lines.size + 2
        val x = column.coerceAtMost(screen.columns - width).coerceAtLeast(0)
        val y = if (row + height <= screen.rows) row else (row - height - 1).coerceAtLeast(0)
        position = TerminalPosition(x, y)
        gui.addWindowAndWait(this)
        return result
    }

    private fun finish(r: Result?) {
        result = r
        close()
    }

    override fun handleInput(key: KeyStroke): Boolean {
        if (key is MouseAction) return mouse(key)
        when {
            key.keyType == KeyType.Escape || key.keyType == KeyType.F10 -> finish(null)
            key.keyType == KeyType.ArrowDown -> move(+1)
            key.keyType == KeyType.ArrowUp -> move(-1)
            key.keyType == KeyType.Home -> { selected = -1; move(+1) }
            key.keyType == KeyType.End -> { selected = lines.size; move(-1) }
            key.keyType == KeyType.ArrowLeft -> finish(Result.Move(-1))
            key.keyType == KeyType.ArrowRight -> finish(Result.Move(+1))
            key.keyType == KeyType.Enter || (key.keyType == KeyType.Character && key.character == ' ') -> runSelected()
            key.isAltDown && key.keyType == KeyType.Character ->
                MenuId.entries.firstOrNull { it.mnemonic == key.character.lowercaseChar() }?.let { finish(Result.Open(it)) }
            key.keyType == KeyType.Character && !key.isCtrlDown -> letter(key.character.lowercaseChar())
            else -> return false
        }
        invalidate()
        return true
    }

    private fun move(step: Int) {
        var i = selected
        repeat(lines.size) {
            i += step
            if (i !in lines.indices) return
            if ((lines[i] as? PopupLine.Item)?.enabled == true) {
                selected = i
                return
            }
        }
    }

    /** A letter: runs the one command starting with it, or (several do) goes to the next of them. */
    private fun letter(c: Char) {
        val matching = lines.indices.filter { (lines[it] as? PopupLine.Item)?.let { item -> item.enabled && item.label.firstOrNull()?.lowercaseChar() == c } == true }
        when (matching.size) {
            0 -> return
            1 -> { selected = matching.single(); runSelected() }
            else -> selected = matching.firstOrNull { it > selected } ?: matching.first()
        }
    }

    private fun runSelected() {
        val item = lines.getOrNull(selected) as? PopupLine.Item ?: return
        if (item.enabled) finish(Result.Run(item.id))
    }

    /** A click on a command runs it; anywhere else closes the menu. */
    private fun mouse(key: MouseAction): Boolean {
        if (key.actionType != MouseActionType.CLICK_DOWN) return true
        val local = key.position.withRelative(-position.column, -position.row)
        val line = local.row - 1
        if (local.column in 0 until width && line in lines.indices) {
            if ((lines[line] as? PopupLine.Item)?.enabled == true) {
                selected = line
                runSelected()
            }
        } else {
            finish(null)
        }
        return true
    }

    private inner class Body : AbstractComponent<Body>() {
        override fun createDefaultRenderer() = object : ComponentRenderer<Body> {
            override fun getPreferredSize(component: Body) = TerminalSize(width, lines.size + 2)

            override fun drawComponent(graphics: TextGUIGraphics, component: Body) {
                fun plain() = graphics.setForegroundColor(Colors.menu).setBackgroundColor(Colors.menuBackground)
                plain().fill(' ')
                graphics.putString(0, 0, "┌" + "─".repeat(width - 2) + "┐")
                lines.forEachIndexed { i, line ->
                    val y = i + 1
                    plain()
                    when (line) {
                        PopupLine.Separator -> graphics.putString(0, y, "├" + "─".repeat(width - 2) + "┤")
                        is PopupLine.Item -> {
                            graphics.putString(0, y, "│")
                            graphics.putString(width - 1, y, "│")
                            when {
                                i == selected -> graphics.setForegroundColor(Colors.focused).setBackgroundColor(Colors.focusedBackground)
                                !line.enabled -> graphics.setForegroundColor(DISABLED)
                                line.danger -> graphics.setForegroundColor(TextColor.ANSI.RED)
                            }
                            val check = if (line.checked == true) "✓ " else "  "
                            val text = " $check${line.label.padEnd(labelWidth)}" +
                                (if (keyWidth > 0) "   ${line.shortcut.padStart(keyWidth)}" else "") + " "
                            graphics.putString(1, y, text)
                        }
                    }
                }
                plain().putString(0, lines.size + 1, "└" + "─".repeat(width - 2) + "┘")
            }
        }
    }

    private companion object {
        val DISABLED: TextColor = TextColor.ANSI.BLACK_BRIGHT
    }
}
