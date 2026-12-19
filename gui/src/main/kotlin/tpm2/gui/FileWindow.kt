package tpm2.gui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.key
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import tpm2.app.FileFormModel
import tpm2.vault.FileStatus
import androidx.compose.ui.input.key.Key as ComposeKey

private val NAME_WIDTH = 132.dp

/**
 * An encrypted file's window (see [FileFormModel]): its title and note; where it came from, its
 * checksum, how the file there compares; the item it belongs to (a button showing it, unless the
 * window was opened from there); export, import again, restore, update, delete.
 */
@Composable
fun FileWindow(gui: Gui, model: FileFormModel) {
    val s by model.state.collectAsState()
    if (s.done) LaunchedEffect(model) { gui.fileDone(model) }
    val p = palette()
    val colors = MaterialTheme.colorScheme
    val titleFocus = remember { FocusRequester() }
    val cancel = { gui.fileAction(FileFormModel.Action.CANCEL) }
    LookDialog(
        "Edit file",
        onDismiss = cancel,
        keys = s.keys.map { k -> DialogKey("F${k.fKey}", k.label, danger = k.danger, positive = k.action == FileFormModel.Action.SAVE) { gui.fileAction(k.action) } },
        maxWidth = 860.dp,
        minWidth = 760.dp,
        onKey = { event ->
            if (event.key == ComposeKey.Escape) {
                cancel()
                return@LookDialog true
            }
            val f = F_KEYS.indexOf(event.key) + 1
            val key = s.keys.firstOrNull { it.fKey == f } ?: return@LookDialog false
            gui.fileAction(key.action)
            true
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            FileRow("Title", colors.onSurface) {
                TextInput(s.title, { model.set(FileFormModel.Field.TITLE, it) }, Modifier.weight(1f).focusRequester(titleFocus), lines = 1)
            }
            FileRow("Note", p.note) {
                TextInput(s.note, { model.set(FileFormModel.Field.NOTE, it) }, Modifier.weight(1f), lines = 3)
            }
            Row {
                Spacer(Modifier.width(NAME_WIDTH))
                Text("A new title asks the Trezor once: it's shown when decrypting.", color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
            Spacer(Modifier.height(6.dp))
            FileRow("Imported from", p.url) {
                Text(s.file.path?.let(::homeShort) ?: "not known", color = if (s.file.path == null) colors.onSurfaceVariant else p.url)
            }
            FileRow("SHA-256", colors.onSurface) {
                Text(s.file.sha256?.chunked(32)?.joinToString("\n") ?: "not known", fontFamily = FontFamily.Monospace, color = colors.onSurfaceVariant)
            }
            FileRow("Content", colors.onSurface) {
                Text(
                    s.status.text,
                    color = when (s.status) {
                        FileStatus.SAME -> p.available
                        FileStatus.CHANGED, FileStatus.MISSING -> p.username
                        FileStatus.UNKNOWN -> colors.onSurfaceVariant
                    },
                )
            }
            s.owner?.let { owner ->
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Text("Belongs to", Modifier.width(NAME_WIDTH), color = colors.onSurface)
                    // Opened from the item itself: its name only (a button would open it over itself).
                    if (gui.fileFromOwner || owner == "deleted") Text(owner, color = colors.onSurface)
                    else LookButton(shortName(owner), gui::fileOwner)
                }
            }
            s.error?.let { Text(it, color = colors.error) }
        }
        // Requested in here, where the field is (out there, it isn't yet: Compose warns).
        LaunchedEffect(model) { titleFocus.requestFocus() }
    }
}

@Composable
private fun FileRow(name: String, color: Color, content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit) {
    Row {
        Text(name, Modifier.width(NAME_WIDTH).padding(top = 5.dp), color = color)
        Column(Modifier.padding(top = 5.dp)) { Row(content = content) }
    }
}

/** A field following [value] and telling [onChange] what's typed. */
@Composable
private fun TextInput(value: String, onChange: (String) -> Unit, modifier: Modifier, lines: Int) {
    val state = rememberTextFieldState(value)
    LaunchedEffect(state) { snapshotFlow { state.text.toString() }.collect(onChange) }
    val colors = MaterialTheme.colorScheme
    BasicTextField(
        state,
        lineLimits = if (lines == 1) TextFieldLineLimits.SingleLine else TextFieldLineLimits.MultiLine(lines, lines + 4),
        textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface),
        cursorBrush = SolidColor(colors.primary),
        decorator = lookDecorator(multiLine = lines > 1),
        modifier = modifier,
    )
}

/** A path, the home folder as ~. */
internal fun homeShort(path: String): String {
    val home = System.getProperty("user.home")
    return if (path.startsWith(home)) "~" + path.removePrefix(home) else path
}
