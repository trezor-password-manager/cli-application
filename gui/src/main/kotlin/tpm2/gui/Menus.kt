package tpm2.gui

import androidx.compose.foundation.background
import androidx.compose.foundation.ContextMenuItem
import androidx.compose.foundation.ContextMenuRepresentation
import androidx.compose.foundation.ContextMenuState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.material3.MenuDefaults
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.window.Popup
import androidx.compose.ui.input.key.Key as ComposeKey
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.PopupProperties
import androidx.compose.ui.layout.onGloballyPositioned
import tpm2.app.CommandState
import tpm2.app.Commands
import tpm2.app.MenuId
import tpm2.app.MenuLine

/**
 * The menu bar, from the command table, drawn like the rest of the window (Help at the right end, as
 * in the TUI). Alt+the underlined letter opens a menu (see the window's keys), a click too; ← → move
 * to the next menu; each item shows its keys, a tick for what's on.
 */
@Composable
fun MenuBar(gui: Gui, state: CommandState) {
    val open by gui.openMenu.collectAsState()
    val highlight by gui.highlight.collectAsState()
    // A click on the open menu's title closes it: the click first dismisses it (outside the menu),
    // and the title then mustn't open it again.
    var dismissed by remember { mutableStateOf<Pair<MenuId, Long>?>(null) }
    Surface(tonalElevation = 2.dp) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 3.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            for (menu in MenuId.entries) {
                if (menu.right) Spacer(Modifier.weight(1f))
                Box {
                    LookButton(
                        withMnemonic(menu.title, menu.mnemonic),
                        onClick = {
                            val justClosed = dismissed?.let { (m, at) -> m == menu && System.currentTimeMillis() - at < 500 } == true
                            gui.openMenu(if (open == menu || justClosed) null else menu)
                        },
                        selected = open == menu, plain = true,
                    )
                    DropdownMenu(
                        expanded = open == menu,
                        onDismissRequest = {
                            if (gui.openMenu.value == menu) {
                                dismissed = menu to System.currentTimeMillis()
                                gui.openMenu(null)
                            }
                        },
                        // Not focusable: a click beside it closes it and goes on where it lands (another
                        // menu's title opens that menu); the window's keys move through it (see Gui.menuKey).
                        properties = PopupProperties(focusable = false),
                        shape = Look.corner,
                    ) { Scaled { Column {
                        for ((index, line) in Commands.menu(menu, state).withIndex()) {
                            MenuLineItem(line, highlighted = index == highlight) { id ->
                                gui.openMenu(null)
                                gui.command(id)
                            }
                        }
                        // The GUI's own: how large it's drawn (the TUI's size is the terminal's).
                        if (menu == MenuId.TOOLS) {
                            HorizontalDivider()
                            TextSizeItem(gui)
                        }
                    } } }
                }
            }
        }
    }
}

/**
 * Tools › Text size: the sizes in a menu beside it, the one chosen ticked; Ctrl+plus, Ctrl+minus
 * and Ctrl+0 too.
 */
@Composable
private fun TextSizeItem(gui: Gui) {
    val scale by gui.textScale.collectAsState()
    var open by remember { mutableStateOf(false) }
    var width by remember { mutableStateOf(0) }
    val density = androidx.compose.ui.platform.LocalDensity.current
    Box(Modifier.onGloballyPositioned { width = it.size.width }) {
        LookMenuItem("Text size", { open = !open }, shortcut = "${percent(scale)}  ▸", checked = false)
        DropdownMenu(
            expanded = open,
            onDismissRequest = { open = false },
            // Beside the item, its top in line with it.
            offset = with(density) { androidx.compose.ui.unit.DpOffset(width.toDp(), (-32).dp) },
            properties = PopupProperties(focusable = false),
            shape = Look.corner,
        ) { Scaled { Column {
            for (size in TEXT_SCALES) {
                LookMenuItem(
                    percent(size), { open = false; gui.openMenu(null); gui.setTextScale(size) },
                    checked = size == scale, shortcut = if (size == 1f) "Ctrl+0" else "",
                )
            }
        } } }
    }
}

/** A line of a menu from the command table: an item ([run] gets its command), or a separator. */
@Composable
internal fun MenuLineItem(line: MenuLine, highlighted: Boolean = false, run: (tpm2.app.CommandId) -> Unit) {
    when (line) {
        MenuLine.Separator -> HorizontalDivider()
        is MenuLine.Item -> LookMenuItem(
            line.label, { run(line.command.id) }, enabled = line.enabled, shortcut = line.shortcut,
            danger = line.command.danger, highlighted = highlighted, checked = line.checked,
        )
    }
}

/**
 * A menu's line, the same everywhere (the menu bar's, a row's, a text field's): its [label], its
 * keys at the right, a tick for what's on ([checked]; `null`: no room for one).
 */
@Composable
internal fun LookMenuItem(
    label: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    shortcut: String = "",
    danger: Boolean = false,
    highlighted: Boolean = false,
    checked: Boolean? = null,
) = DropdownMenuItem(
    text = { Text(label, color = if (danger && enabled) MaterialTheme.colorScheme.error else androidx.compose.ui.graphics.Color.Unspecified) },
    onClick = onClick,
    enabled = enabled,
    // Desktop-dense, not touch-sized.
    modifier = Modifier.height(32.dp)
        .then(if (highlighted) Modifier.background(MaterialTheme.colorScheme.secondaryContainer) else Modifier),
    leadingIcon = checked?.let { on -> { Text(if (on) "✓" else "", Modifier.width(16.dp)) } },
    trailingIcon = shortcut.takeIf { it.isNotEmpty() }?.let { keys -> { Text(keys, color = MaterialTheme.colorScheme.onSurfaceVariant) } },
)

/** A line of a [PointMenu]: a choice ([run] chooses it; the menu is closed first), or `null`, a line between groups. */
internal class PointItem(
    val label: String,
    val shortcut: String = "",
    val enabled: Boolean = true,
    val danger: Boolean = false,
    val checked: Boolean? = null,
    val run: () -> Unit,
)

/** A menu of the command table as [PointItem]s, [run] getting the chosen command. */
internal fun List<MenuLine>.toPointItems(run: (tpm2.app.CommandId) -> Unit): List<PointItem?> = map { line ->
    when (line) {
        MenuLine.Separator -> null
        is MenuLine.Item -> PointItem(line.label, line.shortcut, line.enabled, line.command.danger, line.checked) { run(line.command.id) }
    }
}

/**
 * A menu where the mouse was right-clicked ([at], in the parent's coordinates), looking as the menu
 * bar's. The keys work in it as in the menu bar's: ↑ ↓ (Home, End) move, Enter chooses, Esc closes.
 */
@Composable
internal fun PointMenu(at: IntOffset, onDismiss: () -> Unit, lines: List<PointItem?>) {
    val choices = lines.indices.filter { lines[it]?.enabled == true }
    var highlight by remember(lines.size) { mutableStateOf(choices.firstOrNull() ?: -1) }
    fun move(step: Int) {
        if (choices.isEmpty()) return
        val at = choices.indexOf(highlight)
        highlight = choices[if (at < 0) 0 else (at + step + choices.size) % choices.size]
    }
    fun choose(item: PointItem) {
        onDismiss()
        item.run()
    }
    Popup(
        offset = at,
        onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = true),
        onKeyEvent = { event ->
            if (event.type != KeyEventType.KeyDown) {
                event.key in MENU_KEYS
            } else {
                when (event.key) {
                    ComposeKey.Escape -> onDismiss()
                    ComposeKey.DirectionDown, ComposeKey.Tab -> move(+1)
                    ComposeKey.DirectionUp -> move(-1)
                    ComposeKey.MoveHome, ComposeKey.PageUp -> choices.firstOrNull()?.let { highlight = it }
                    ComposeKey.MoveEnd, ComposeKey.PageDown -> choices.lastOrNull()?.let { highlight = it }
                    ComposeKey.Enter, ComposeKey.NumPadEnter, ComposeKey.Spacebar -> lines.getOrNull(highlight)?.let(::choose)
                    else -> return@Popup false
                }
                true
            }
        },
    ) {
        Scaled {
            Surface(
                shape = Look.corner,
                color = MenuDefaults.containerColor,
                tonalElevation = MenuDefaults.TonalElevation,
                shadowElevation = MenuDefaults.ShadowElevation,
            ) {
                Column(Modifier.width(IntrinsicSize.Max).padding(vertical = 8.dp)) {
                    lines.forEachIndexed { i, item ->
                        if (item == null) {
                            HorizontalDivider()
                        } else {
                            LookMenuItem(
                                item.label, { choose(item) }, enabled = item.enabled, shortcut = item.shortcut,
                                danger = item.danger, highlighted = i == highlight, checked = item.checked,
                            )
                        }
                    }
                }
            }
        }
    }
}

/** Text fields' right-click menu (Cut, Copy, Paste, Select all) in the menus' look, with their keys. */
object LookContextMenu : ContextMenuRepresentation {
    private val keys = mapOf("Cut" to "Ctrl+X", "Copy" to "Ctrl+C", "Paste" to "Ctrl+V", "Select All" to "Ctrl+A")

    @Composable
    override fun Representation(state: ContextMenuState, items: () -> List<ContextMenuItem>) {
        val status = state.status as? ContextMenuState.Status.Open ?: return
        val close = { state.status = ContextMenuState.Status.Closed }
        PointMenu(
            IntOffset(status.rect.left.toInt(), status.rect.top.toInt()), close,
            items().map { item -> PointItem(item.label, keys[item.label].orEmpty()) { item.onClick() } },
        )
    }
}

private val MENU_KEYS = setOf(
    ComposeKey.Escape, ComposeKey.DirectionDown, ComposeKey.DirectionUp, ComposeKey.Tab, ComposeKey.MoveHome,
    ComposeKey.MoveEnd, ComposeKey.PageUp, ComposeKey.PageDown, ComposeKey.Enter, ComposeKey.NumPadEnter, ComposeKey.Spacebar,
)

/** [title] with its [mnemonic] letter underlined (Alt+it opens the menu). */
private fun withMnemonic(title: String, mnemonic: Char): AnnotatedString = buildAnnotatedString {
    val at = title.indexOfFirst { it.equals(mnemonic, ignoreCase = true) }
    if (at < 0) {
        append(title)
        return@buildAnnotatedString
    }
    append(title.substring(0, at))
    withStyle(SpanStyle(textDecoration = TextDecoration.Underline)) { append(title[at]) }
    append(title.substring(at + 1))
}
