package tpm2.cli.tui

import com.googlecode.lanterna.SGR
import com.googlecode.lanterna.TerminalPosition
import com.googlecode.lanterna.TerminalSize
import com.googlecode.lanterna.gui2.*
import com.googlecode.lanterna.input.KeyStroke
import com.googlecode.lanterna.input.KeyType
import com.googlecode.lanterna.input.MouseAction
import com.googlecode.lanterna.input.MouseActionType

/**
 * A row of tab titles: the current one stands out (in the focus color while the row has the focus).
 * ←/→ switch while it has the focus; a click on a title switches to it. [onSelect] gets the index.
 */
internal class TabBar(private val titles: List<String>, private val onSelect: (Int) -> Unit) :
    AbstractInteractableComponent<TabBar>() {
    var selected = 0
        private set

    fun select(index: Int) {
        if (index !in titles.indices || index == selected) return
        selected = index
        invalidate()
        onSelect(index)
    }

    /** Where each title starts: " Title " cells, one apart. */
    private fun starts(): List<Int> = titles.runningFold(0) { at, title -> at + title.length + 3 }.dropLast(1)

    override fun handleKeyStroke(key: KeyStroke): Interactable.Result {
        if (key is MouseAction) {
            if (key.actionType == MouseActionType.CLICK_DOWN) {
                val x = key.position.column - globalPosition.column
                starts().withIndex().lastOrNull { x >= it.value }?.let { select(it.index) }
            }
            return Interactable.Result.HANDLED
        }
        return when (key.keyType) {
            KeyType.ArrowLeft -> Interactable.Result.HANDLED.also { select(selected - 1) }
            KeyType.ArrowRight -> Interactable.Result.HANDLED.also { select(selected + 1) }
            else -> super.handleKeyStroke(key)
        }
    }

    override fun createDefaultRenderer() = object : InteractableRenderer<TabBar> {
        override fun getPreferredSize(component: TabBar) = TerminalSize(titles.sumOf { it.length + 3 }, 1)

        override fun getCursorLocation(component: TabBar): TerminalPosition? = null

        override fun drawComponent(graphics: TextGUIGraphics, component: TabBar) {
            graphics.applyThemeStyle(component.themeDefinition.normal)
            graphics.fill(' ')
            for ((i, at) in starts().withIndex()) {
                val current = i == selected
                when {
                    current && isFocused -> graphics.setForegroundColor(Colors.focused).setBackgroundColor(Colors.focusedBackground)
                    current -> graphics.setForegroundColor(Colors.menu).setBackgroundColor(Colors.menuBackground)
                    else -> graphics.setForegroundColor(Colors.hint).setBackgroundColor(com.googlecode.lanterna.TextColor.ANSI.DEFAULT)
                }
                if (current) graphics.enableModifiers(SGR.BOLD) else graphics.disableModifiers(SGR.BOLD)
                graphics.putString(at, 0, " ${titles[i]} ")
            }
        }
    }
}

/**
 * Shows one of [pages] at a time, as big as the biggest, so the dialog doesn't change size when
 * switching.
 */
internal class TabPages(private val pages: List<Component>) : Panel(LinearLayout(Direction.VERTICAL)) {
    init {
        addComponent(pages.first(), LinearLayout.createLayoutData(LinearLayout.Alignment.Fill, LinearLayout.GrowPolicy.CanGrow))
    }

    fun show(index: Int) {
        removeAllComponents()
        addComponent(pages[index], LinearLayout.createLayoutData(LinearLayout.Alignment.Fill, LinearLayout.GrowPolicy.CanGrow))
    }

    override fun calculatePreferredSize(): TerminalSize {
        val theme = theme
        if (theme != null) pages.filter { it.parent == null }.forEach { it.theme = theme } // to measure the hidden ones
        return pages.fold(TerminalSize.ZERO) { size, page -> size.max(page.preferredSize) }
    }
}
