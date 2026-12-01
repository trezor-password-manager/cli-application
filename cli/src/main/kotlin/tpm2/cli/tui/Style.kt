package tpm2.cli.tui

import com.googlecode.lanterna.SGR
import com.googlecode.lanterna.TerminalSize
import com.googlecode.lanterna.TextColor
import com.googlecode.lanterna.gui2.*
import com.googlecode.lanterna.input.KeyStroke
import com.googlecode.lanterna.input.KeyType

/** One color per kind of field, used the same way in the list, the details panel and every dialog. */
internal object Colors {
    val title: TextColor = TextColor.ANSI.WHITE_BRIGHT
    val username: TextColor = TextColor.ANSI.YELLOW_BRIGHT
    val url: TextColor = TextColor.ANSI.GREEN_BRIGHT
    val note: TextColor = TextColor.ANSI.MAGENTA_BRIGHT
    val secret: TextColor = TextColor.ANSI.RED_BRIGHT
    val hint: TextColor = TextColor.ANSI.CYAN
    val heading: TextColor = TextColor.ANSI.YELLOW_BRIGHT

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

    /** Runs the action bound to [key]; returns false if no key in the bar matches. */
    fun handle(key: KeyStroke): Boolean {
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
            graphics.setBackgroundColor(Colors.keyBackground).fill(' ')
            if (drawnHidden || keys.isEmpty()) return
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
                x += cell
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
