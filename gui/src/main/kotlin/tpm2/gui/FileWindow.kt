package tpm2.gui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.HorizontalDivider
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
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
import tpm2.app.FileScreenModel
import tpm2.app.TextViewModel
import tpm2.vault.FileStatus
import androidx.compose.ui.input.key.Key as ComposeKey

private val NAME_WIDTH = 132.dp

/**
 * A file's screen (see [FileScreenModel]): its title and note, where it came from and how the file
 * there compares, the item it belongs to (a button showing it, unless opened from there), and its
 * text in a fixed-width font, decrypted into memory. Shown to read; F4 makes the title, the note and
 * the text editable, F2 saves. Its keys at the bottom, as the F-key bar ([detached]: in its own
 * window, without To Window).
 */
@Composable
internal fun FileScreen(gui: Gui, model: FileScreenModel, modifier: Modifier, detached: Boolean = false) {
    val s by model.state.collectAsState()
    val p = palette()
    val colors = MaterialTheme.colorScheme
    val text = rememberTextFieldState(s.text)
    val textFocus = remember { FocusRequester() }
    // What's typed goes to the model; its text back here when it changes otherwise (cancelled, re-imported).
    LaunchedEffect(text) { snapshotFlow { text.text.toString() }.collect { model.setText(it) } }
    LaunchedEffect(s.text) { if (text.text.toString() != s.text) text.setTextAndPlaceCursorAtEnd(s.text) }
    LaunchedEffect(s.editing) { if (s.notShown == null) runCatching { textFocus.requestFocus() } }
    val scroll = rememberScrollState()
    var layout by remember { mutableStateOf<(() -> androidx.compose.ui.text.TextLayoutResult?)?>(null) }
    // The match shown: selected in the text, scrolled into sight.
    LaunchedEffect(s.found, s.findOpen) {
        val found = s.found ?: return@LaunchedEffect
        if (found.last >= text.text.length) return@LaunchedEffect
        text.edit { selection = androidx.compose.ui.text.TextRange(found.first, found.last + 1) }
        val result = layout?.invoke() ?: return@LaunchedEffect
        val top = result.getLineTop(result.getLineForOffset(found.first)).toInt()
        val bottom = result.getLineBottom(result.getLineForOffset(found.last)).toInt()
        if (top < scroll.value || bottom > scroll.value + scroll.viewportSize) scroll.animateScrollTo((top - scroll.viewportSize / 3).coerceAtLeast(0))
    }
    val highlight = colors.tertiary.copy(alpha = 0.45f)
    Column(modifier.padding(horizontal = 8.dp)) {
        Column(Modifier.padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            FileRow("Title", colors.onSurface) {
                if (s.editing) TextInput(s.title, model::setTitle, Modifier.weight(1f), lines = 1, focus = s.notShown != null)
                else Text(s.title, fontWeight = FontWeight.Bold)
            }
            FileRow("Note", p.note) {
                if (s.editing) TextInput(s.note, model::setNote, Modifier.weight(1f), lines = 2)
                else Text(s.note, color = p.note)
            }
            FileRow("Imported from", p.url) {
                Text(s.file.path?.let(::homeShort) ?: "not known", color = if (s.file.path == null) colors.onSurfaceVariant else p.url)
                if (s.file.path != null) {
                    Spacer(Modifier.width(16.dp))
                    Text(
                        s.status.text,
                        color = when (s.status) {
                            FileStatus.SAME -> p.available
                            FileStatus.CHANGED, FileStatus.MISSING -> p.username
                            FileStatus.UNKNOWN -> colors.onSurfaceVariant
                        },
                    )
                }
            }
            FileRow("SHA-256", colors.onSurface) {
                Text(s.file.sha256 ?: "not known", fontFamily = FontFamily.Monospace, color = colors.onSurfaceVariant)
            }
            s.owner?.let { owner ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Belongs to", Modifier.width(NAME_WIDTH), color = colors.onSurface)
                    // Opened from the item itself: its name only (a button would open it over itself).
                    if (gui.fileFromOwner || owner == "deleted") Text(owner, color = colors.onSurface)
                    else LookButton(shortName(owner), gui::fileOwner)
                    Spacer(Modifier.weight(1f))
                    Text(s.info, color = colors.onSurfaceVariant)
                }
            } ?: Row { Spacer(Modifier.weight(1f)); Text(s.info, color = colors.onSurfaceVariant) }
        }
        if (s.findOpen) FindBar(s.findQuery, s.findText, s.matches.isNotEmpty(), { model.state.value.findQuery to model.state.value.matches.isEmpty() }, model::find, model::findNext, model::closeFind)
        Box(Modifier.weight(1f).fillMaxWidth().border(1.dp, if (s.editing) colors.primary else colors.outlineVariant, Look.corner)) {
            if (s.notShown != null) {
                Text(s.notShownText, Modifier.padding(12.dp), color = colors.onSurfaceVariant)
            } else {
                BasicTextField(
                    text,
                    readOnly = !s.editing,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface, fontFamily = FontFamily.Monospace),
                    cursorBrush = SolidColor(if (s.editing) colors.primary else Color.Transparent),
                    lineLimits = TextFieldLineLimits.MultiLine(),
                    scrollState = scroll,
                    onTextLayout = { getResult -> layout = getResult },
                    modifier = Modifier.fillMaxSize().padding(start = 8.dp, top = 6.dp, bottom = 6.dp, end = 14.dp)
                        // The match shown, marked behind the text (a selection shows only with the focus).
                        .drawBehind {
                            val found = s.found?.takeIf { s.findOpen } ?: return@drawBehind
                            val result = layout?.invoke() ?: return@drawBehind
                            if (found.last >= result.layoutInput.text.length) return@drawBehind
                            val path = result.getPathForRange(found.first, found.last + 1)
                            clipRect { translate(0f, -scroll.value.toFloat()) { drawPath(path, highlight) } }
                        }
                        .focusRequester(textFocus).testTag("text file"),
                )
                VerticalScrollbar(rememberScrollbarAdapter(scroll), Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(10.dp))
            }
        }
        s.error?.let { Text(it, color = colors.error) }
        HorizontalDivider(Modifier.padding(top = 6.dp))
        Row(
            Modifier.fillMaxWidth().padding(vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            val keys = model.keys.filter { !(detached && it.action == FileScreenModel.Action.DETACH) }
            for (k in keys.filter { it.fKey != 10 }) {
                LookButton(k.label, { gui.fileAction(k.action) }, key = "F${k.fKey}", labelColor = if (k.danger) colors.error else Color.Unspecified)
            }
            if (detached) Spacer(Modifier.weight(1f)) else KeyBarMessage(gui)
            keys.firstOrNull { it.fKey == 10 }?.let { k -> LookButton(k.label, { gui.fileAction(k.action) }, key = "F10") }
        }
    }
}

/** F7, Ctrl+F: what to find, how many there are; Enter (↓) the next, Shift+Enter (↑) the one before, Esc closes it. */
@Composable
internal fun FindBar(
    findQuery: String, findText: String, hasMatches: Boolean,
    /** What's looked for now, and whether nothing's found (as the model has it now). */
    current: () -> Pair<String, Boolean>,
    find: (String) -> Unit, next: (Int) -> Unit, close: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val query = rememberTextFieldState(findQuery, initialSelection = androidx.compose.ui.text.TextRange(0, findQuery.length))
    val focus = remember { FocusRequester() }
    LaunchedEffect(query) { snapshotFlow { query.text.toString() }.collect { val (now, none) = current(); if (it != now || none) find(it) } }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    Row(Modifier.fillMaxWidth().padding(bottom = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Find", Modifier.width(NAME_WIDTH - 6.dp), color = colors.primary)
        BasicTextField(
            query,
            lineLimits = TextFieldLineLimits.SingleLine,
            textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface),
            cursorBrush = SolidColor(colors.primary),
            decorator = lookDecorator(),
            modifier = Modifier.width(320.dp).focusRequester(focus).testTag("find").onPreviewKeyEvent { event ->
                if (event.type != androidx.compose.ui.input.key.KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (event.key) {
                    ComposeKey.Enter, ComposeKey.NumPadEnter -> next(if (event.isShiftPressed) -1 else +1)
                    ComposeKey.DirectionDown -> next(+1)
                    ComposeKey.DirectionUp -> next(-1)
                    ComposeKey.Escape -> close()
                    else -> return@onPreviewKeyEvent false
                }
                true
            },
        )
        Text(findText, color = if (findText == "not found") colors.error else colors.onSurface)
        LookButton("↑", { next(-1) }, enabled = hasMatches)
        LookButton("↓", { next(+1) }, enabled = hasMatches)
        LookButton("✕", close)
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
private fun TextInput(value: String, onChange: (String) -> Unit, modifier: Modifier, lines: Int, focus: Boolean = false) {
    val state = rememberTextFieldState(value)
    val requester = remember { FocusRequester() }
    LaunchedEffect(state) { snapshotFlow { state.text.toString() }.collect(onChange) }
    if (focus) LaunchedEffect(Unit) { runCatching { requester.requestFocus() } }
    val colors = MaterialTheme.colorScheme
    BasicTextField(
        state,
        lineLimits = if (lines == 1) TextFieldLineLimits.SingleLine else TextFieldLineLimits.MultiLine(lines, lines + 4),
        textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface),
        cursorBrush = SolidColor(colors.primary),
        decorator = lookDecorator(multiLine = lines > 1),
        modifier = modifier.focusRequester(requester),
    )
}

/** A path, the home folder as ~. */
internal fun homeShort(path: String): String {
    val home = System.getProperty("user.home")
    return if (path.startsWith(home)) "~" + path.removePrefix(home) else path
}

/**
 * A text to read (see [TextViewModel]): the log, what a merge would do. In a fixed-width font, to
 * select and copy; F7 (Ctrl+F) finds in it. In a window of its own.
 */
@Composable
internal fun TextScreen(gui: Gui, model: TextViewModel, modifier: Modifier) {
    val s by model.state.collectAsState()
    val colors = MaterialTheme.colorScheme
    val text = rememberTextFieldState(model.text, initialSelection = androidx.compose.ui.text.TextRange(if (model.fromEnd) model.text.length else 0))
    val scroll = rememberScrollState()
    var layout by remember { mutableStateOf<(() -> androidx.compose.ui.text.TextLayoutResult?)?>(null) }
    val highlight = colors.tertiary.copy(alpha = 0.45f)
    LaunchedEffect(s.found, s.findOpen) {
        val found = s.found ?: return@LaunchedEffect
        val result = layout?.invoke() ?: return@LaunchedEffect
        val top = result.getLineTop(result.getLineForOffset(found.first)).toInt()
        val bottom = result.getLineBottom(result.getLineForOffset(found.last)).toInt()
        if (top < scroll.value || bottom > scroll.value + scroll.viewportSize) scroll.animateScrollTo((top - scroll.viewportSize / 3).coerceAtLeast(0))
    }
    // A log from its end: its latest lines in sight.
    if (model.fromEnd) LaunchedEffect(Unit) { kotlinx.coroutines.delay(50); scroll.scrollTo(scroll.maxValue) }
    Column(modifier.padding(horizontal = 8.dp)) {
        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(model.title, fontWeight = FontWeight.Bold)
            Spacer(Modifier.width(16.dp))
            Text(model.info, color = colors.onSurfaceVariant, maxLines = 1)
        }
        if (s.findOpen) FindBar(s.findQuery, s.findText, s.matches.isNotEmpty(), { model.state.value.findQuery to model.state.value.matches.isEmpty() }, model::find, model::findNext, model::closeFind)
        Box(Modifier.weight(1f).fillMaxWidth().border(1.dp, colors.outlineVariant, Look.corner)) {
            BasicTextField(
                text,
                readOnly = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface, fontFamily = FontFamily.Monospace),
                cursorBrush = SolidColor(Color.Transparent),
                lineLimits = TextFieldLineLimits.MultiLine(),
                scrollState = scroll,
                onTextLayout = { getResult -> layout = getResult },
                modifier = Modifier.fillMaxSize().padding(start = 8.dp, top = 6.dp, bottom = 6.dp, end = 14.dp).testTag("text view")
                    .drawBehind {
                        val found = s.found?.takeIf { s.findOpen } ?: return@drawBehind
                        val result = layout?.invoke() ?: return@drawBehind
                        if (found.last >= result.layoutInput.text.length) return@drawBehind
                        clipRect { translate(0f, -scroll.value.toFloat()) { drawPath(result.getPathForRange(found.first, found.last + 1), highlight) } }
                    },
            )
            VerticalScrollbar(rememberScrollbarAdapter(scroll), Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(10.dp))
        }
        HorizontalDivider(Modifier.padding(top = 6.dp))
        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            for (k in model.keys.filter { it.fKey != 10 }) LookButton(k.label, { gui.textAction(model, k.action) }, key = "F${k.fKey}")
            Spacer(Modifier.weight(1f))
            model.keys.firstOrNull { it.fKey == 10 }?.let { k -> LookButton(k.label, { gui.textAction(model, k.action) }, key = "F10") }
        }
    }
}
