package tpm2.gui

import androidx.compose.foundation.background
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
                    ) {
                        for ((index, line) in Commands.menu(menu, state).withIndex()) {
                            when (line) {
                                MenuLine.Separator -> HorizontalDivider()
                                is MenuLine.Item -> DropdownMenuItem(
                                    text = {
                                        Text(
                                            line.label,
                                            color = if (line.command.danger && line.enabled) MaterialTheme.colorScheme.error else androidx.compose.ui.graphics.Color.Unspecified,
                                        )
                                    },
                                    onClick = {
                                        gui.openMenu(null)
                                        gui.command(line.command.id)
                                    },
                                    enabled = line.enabled,
                                    // Desktop-dense, not touch-sized.
                                    modifier = Modifier.height(32.dp)
                                        .then(if (index == highlight) Modifier.background(MaterialTheme.colorScheme.secondaryContainer) else Modifier),
                                    // A tick for a setting that's on (or the type shown); room for one either way.
                                    leadingIcon = line.checked?.let { on -> { Text(if (on) "✓" else "", Modifier.width(16.dp)) } },
                                    trailingIcon = line.shortcut.takeIf { it.isNotEmpty() }?.let { keys ->
                                        { Text(keys, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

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
