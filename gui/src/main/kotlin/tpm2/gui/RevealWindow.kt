package tpm2.gui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.round
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import tpm2.app.RevealModel
import tpm2.app.formatTime
import tpm2.vault.Totp
import androidx.compose.ui.input.key.Key as ComposeKey

/**
 * A revealed item's window (see [RevealModel]): the version shown (the latest first; PgUp/PgDn or
 * ← → page through older ones), what changed from the one before, its rows in the list's colors,
 * the live 2FA code, the attached files; the keys at the bottom, as the TUI's.
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
fun RevealWindow(gui: Gui, model: RevealModel) {
    val state by model.state.collectAsState()
    // The model closed itself (Edit, All versions, deleted): the GUI does what's next.
    if (state.closed) LaunchedEffect(model) { gui.revealClosed(model) }
    // Read with the state they follow (Show/Hide, paging): drawn again as it changes.
    val keys = remember(state) { model.keys }
    LookDialog(
        model.title,
        onDismiss = { gui.revealAction(RevealModel.Action.CLOSE) },
        keys = keys.map { k ->
            DialogKey("F${k.fKey}", k.label, danger = k.danger, primary = k.action == RevealModel.Action.CLOSE) { gui.revealAction(k.action) }
        },
        maxWidth = 860.dp,
        minWidth = 800.dp, // the keys in one line
        onKey = { event -> revealKey(gui, model, event) },
    ) {
        // A right-click: its keys as a menu where the mouse is (Copy username among them).
        var menuAt by remember(model) { mutableStateOf<IntOffset?>(null) }
        Box(Modifier.onPointerEvent(PointerEventType.Press) { event ->
            if (event.buttons.isSecondaryPressed) menuAt = event.changes.first().position.round()
        }) {
        Column {
        VersionPager(model.version(::formatTime), model.canPage(-1), model.canPage(+1), { model.page(-1) }, { model.page(+1) })
        model.changes.takeIf { it.isNotEmpty() }?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        Spacer(Modifier.height(10.dp))
        ScrollingColumn(460.dp, 4.dp) {
            // [state] is read above, so the rows are drawn again as it changes (paging, Show/Hide).
            for (row in model.rows) RevealRow(row)
            if (state.files.isNotEmpty()) {
                Row {
                    Text("Attached files", Modifier.width(NAME_WIDTH).padding(top = 5.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    // A click opens the file's window.
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (file in state.files) LookButton(shortName(file.name), { gui.revealedFile(file) })
                    }
                }
            }
        }
        }
        menuAt?.let { at ->
            PointMenu(at, { menuAt = null }) {
                for (k in keys.filter { it.action != RevealModel.Action.CLOSE }) {
                    LookMenuItem(
                        if (k.action == RevealModel.Action.COPY_USER) "Copy username" else k.label,
                        { menuAt = null; gui.revealAction(k.action) },
                        shortcut = "F${k.fKey}" + if (k.action == RevealModel.Action.COPY_USER) "  Ctrl+B" else "",
                        danger = k.danger,
                    )
                }
            }
        }
        }
        model.leftOutText.takeIf { it.isNotEmpty() }?.let {
            Spacer(Modifier.height(8.dp))
            Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** The window's keys: its F-keys, paging; Ctrl+C copies the password (or the card's number). */
private fun revealKey(gui: Gui, model: RevealModel, event: KeyEvent): Boolean {
    when (event.key) {
        ComposeKey.PageUp, ComposeKey.DirectionLeft -> model.page(-1)
        ComposeKey.PageDown, ComposeKey.DirectionRight -> model.page(+1)
        ComposeKey.Escape -> gui.revealAction(RevealModel.Action.CLOSE)
        else -> {
            if (event.isCtrlPressed && event.key == ComposeKey.C) {
                model.keys.firstOrNull { it.action == RevealModel.Action.COPY_SECRET }?.let { gui.revealAction(it.action) }
                return true
            }
            // Ctrl+B: the username, as in the list.
            if (event.isCtrlPressed && event.key == ComposeKey.B) {
                model.keys.firstOrNull { it.action == RevealModel.Action.COPY_USER }?.let { gui.revealAction(it.action) }
                return true
            }
            val f = F_KEYS.indexOf(event.key) + 1
            val key = model.keys.firstOrNull { it.fKey == f } ?: return false
            gui.revealAction(key.action)
        }
    }
    return true
}

private val NAME_WIDTH = 120.dp

/**
 * Which version is shown ([text]), and buttons to page through them: ◀ Older (PgUp), Newer ▶ (PgDn);
 * none with one version.
 */
@Composable
internal fun VersionPager(text: String, older: Boolean, newer: Boolean, onOlder: () -> Unit, onNewer: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(text, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (older || newer) {
            Spacer(Modifier.width(10.dp))
            LookButton("◀ Older", onOlder, key = "PgUp", enabled = older)
            Spacer(Modifier.width(5.dp))
            LookButton("Newer ▶", onNewer, key = "PgDn", enabled = newer)
        }
    }
}

@Composable
private fun RevealRow(row: RevealModel.Row) {
    val p = palette()
    val colors = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.Top) {
        Text(row.name, Modifier.width(NAME_WIDTH), color = colors.onSurfaceVariant)
        when (row.look) {
            RevealModel.Look.CODE -> TotpCode(row.value)
            else -> {
                val color = when (row.look) {
                    RevealModel.Look.TITLE -> colors.onSurface
                    RevealModel.Look.USERNAME -> p.username
                    RevealModel.Look.URL -> p.url
                    RevealModel.Look.NOTE -> p.note
                    RevealModel.Look.SECRET_NOTE -> colors.onSurface
                    else -> p.secret
                }
                Text(
                    row.value,
                    color = if (row.value == "none") colors.onSurfaceVariant else color,
                    fontWeight = if (row.look == RevealModel.Look.TITLE || row.look == RevealModel.Look.SECRET_MAIN) FontWeight.Bold else null,
                    fontFamily = if (row.look == RevealModel.Look.WORDS) FontFamily.Monospace else null,
                )
            }
        }
    }
}

/** The 2FA code now, from [key], and the seconds it has left: counting down. */
@Composable
internal fun TotpCode(key: String) {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(key) {
        while (true) {
            delay(1000 - System.currentTimeMillis() % 1000)
            now = System.currentTimeMillis()
        }
    }
    val totp = remember(key) { Totp.parse(key) }
    when {
        key.isBlank() -> Text("none", color = MaterialTheme.colorScheme.onSurfaceVariant)
        totp == null -> Text("not a key", color = MaterialTheme.colorScheme.onSurfaceVariant)
        else -> Row {
            val code = totp.code(now)
            Text(code.chunked(if (code.length == 6) 3 else 4).joinToString(" "), color = palette().secret, fontWeight = FontWeight.Bold)
            Text("  · ${totp.remaining(now)} s", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

