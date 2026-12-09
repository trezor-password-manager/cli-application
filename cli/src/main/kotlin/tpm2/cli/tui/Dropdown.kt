package tpm2.cli.tui

import com.googlecode.lanterna.SGR
import com.googlecode.lanterna.TerminalPosition
import com.googlecode.lanterna.TerminalSize
import com.googlecode.lanterna.TerminalTextUtils
import com.googlecode.lanterna.TextColor
import com.googlecode.lanterna.gui2.*
import com.googlecode.lanterna.input.KeyStroke
import com.googlecode.lanterna.input.KeyType

/** An item of a [Dropdown]'s list: its text, its color there (`null`: the normal one) and what choosing it does. */
internal class DropdownItem(val label: String, val color: TextColor? = null, val action: () -> Unit)

/**
 * A field showing the current choice, drawn like an editable text field with ▼ at its right edge.
 * Enter, Space, Alt+↓ or a click opens the list below it; ↓ and ↑ move on, like in a text field.
 * Every item can have its own color. Choosing an item runs its action after the list has closed.
 */
internal class Dropdown : AbstractInteractableComponent<Dropdown>() {
    /** What the field shows. */
    var text: String = ""
        set(value) {
            field = value
            invalidate()
        }

    var width: Int = 20
        set(value) {
            field = value
            invalidate()
        }

    /** Called right before the list opens, to update [items] and [selected]. */
    var onOpen: () -> Unit = {}

    var items: List<DropdownItem> = emptyList()

    /** The item the list starts on. */
    var selected: Int = 0

    fun open() {
        onOpen()
        val gui = textGUI as? WindowBasedTextGUI ?: return
        if (items.isEmpty()) return
        val shown = items
        val popup = object : BasicWindow() {
            override fun handleInput(key: KeyStroke): Boolean {
                if (key.keyType == KeyType.Escape) {
                    close()
                    return true
                }
                return super.handleInput(key)
            }
        }
        val list = ActionListBox(TerminalSize(width, shown.size.coerceAtMost(MAX_ROWS)))
        shown.forEach { item ->
            list.addItem(item.label) {
                popup.close()
                gui.guiThread.invokeLater(item.action)
            }
        }
        list.setListItemRenderer(object : AbstractListBox.ListItemRenderer<Runnable, ActionListBox>() {
            override fun drawItem(
                graphics: TextGUIGraphics, listBox: ActionListBox, index: Int, item: Runnable,
                selected: Boolean, focused: Boolean,
            ) {
                val theme = listBox.theme.getDefinition(AbstractListBox::class.java)
                graphics.applyThemeStyle(if (selected && focused) theme.selected else theme.normal)
                if (!(selected && focused)) shown[index].color?.let { graphics.setForegroundColor(it) }
                val label = TerminalTextUtils.fitString(shown[index].label, graphics.size.columns)
                graphics.putString(0, 0, label.padEnd(graphics.size.columns))
            }
        })
        list.selectedIndex = selected.coerceIn(0, shown.lastIndex)
        popup.component = list
        popup.setHints(listOf(Window.Hint.FIXED_POSITION, Window.Hint.MENU_POPUP))
        popup.position = toGlobal(TerminalPosition(0, 1))
        gui.addWindow(popup)
        gui.activeWindow = popup
    }

    override fun handleKeyStroke(key: KeyStroke): Interactable.Result = when {
        key is com.googlecode.lanterna.input.MouseAction -> {
            if (key.actionType == com.googlecode.lanterna.input.MouseActionType.CLICK_DOWN) {
                takeFocus()
                open()
            }
            Interactable.Result.HANDLED
        }
        key.keyType == KeyType.Enter || (key.keyType == KeyType.ArrowDown && key.isAltDown) ||
            (key.keyType == KeyType.Character && key.character == ' ') -> {
            open()
            Interactable.Result.HANDLED
        }
        else -> super.handleKeyStroke(key)
    }

    override fun createDefaultRenderer() = object : InteractableRenderer<Dropdown> {
        override fun getPreferredSize(component: Dropdown) = TerminalSize(width, 1)

        /** The cursor sits on the ▼ while the field has the focus, like in a text field. */
        override fun getCursorLocation(component: Dropdown): TerminalPosition? =
            TerminalPosition((component.size.columns - 1).coerceAtLeast(0), 0)

        override fun drawComponent(graphics: TextGUIGraphics, component: Dropdown) {
            val columns = graphics.size.columns
            if (component.isFocused) graphics.setBackgroundColor(Colors.focusedBackground).setForegroundColor(Colors.focused)
            else graphics.setBackgroundColor(Colors.fieldBackground).setForegroundColor(Colors.field)
            graphics.fill(' ')
            graphics.putString(0, 0, TerminalTextUtils.fitString(text, (columns - 2).coerceAtLeast(0)))
            graphics.disableModifiers(SGR.BOLD)
            if (columns > 0) graphics.putString(columns - 1, 0, "▼")
        }
    }

    private companion object {
        const val MAX_ROWS = 12
    }
}
