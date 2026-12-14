package tpm2.gui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicSecureTextField
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import tpm2.app.CardFormModel
import tpm2.app.EntryFormModel
import tpm2.app.FormKey
import tpm2.app.ItemFormModel
import tpm2.app.SeedFormModel
import tpm2.vault.ItemFields
import tpm2.vault.PaymentCard
import tpm2.vault.seed.SeedWords
import androidx.compose.ui.input.key.Key as ComposeKey

/*
 * The forms (see EntryFormModel, ItemFormModel): each draws its model's state and sends it what's
 * typed and pressed; the model decides (what's wrong, which keys there are, what saving does).
 */

private val NAME_WIDTH = 132.dp

/**
 * A password's form, new or editing: the secrets' rows closed while editing (Change or Add opens
 * one; F4 reveals them all), the 2FA key's live code, the attached files.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun EntryWindow(gui: Gui, model: EntryFormModel) {
    val s by model.state.collectAsState()
    if (s.done) LaunchedEffect(model) { gui.formDone(model) }
    val p = palette()
    val colors = MaterialTheme.colorScheme
    val titleFocus = remember { FocusRequester() }
    val rowFocus = remember { EntryFormModel.Row.entries.associateWith { FocusRequester() } }
    fun focus(row: EntryFormModel.Row) = runCatching { rowFocus.getValue(row).requestFocus() }
    fun open(row: EntryFormModel.Row) = model.open(row)
    fun press(action: EntryFormModel.Action) {
        when (action) {
            EntryFormModel.Action.ATTACH -> chooseOpenFile("Attach a file")?.let(gui::attach)
            else -> gui.entryAction(action)
        }
    }
    val save = { press(EntryFormModel.Action.SAVE) }
    FormDialog(gui.formTitle(model), s.keys, ::press, cancel = { press(EntryFormModel.Action.CANCEL) }) {
        FormRow("Title", colors.onSurface) {
            FormField(s.value(EntryFormModel.Field.TITLE), { model.set(EntryFormModel.Field.TITLE, it) }, Modifier.weight(1f).focusRequester(titleFocus), onEnter = save)
        }
        ProtectRow(s.protect, model::setProtect)
        FormRow("Username", p.username) {
            FormField(s.value(EntryFormModel.Field.USERNAME), { model.set(EntryFormModel.Field.USERNAME, it) }, Modifier.weight(1f), onEnter = save)
        }
        FormRow("URLs", p.url) {
            FormField(s.value(EntryFormModel.Field.URL), { model.set(EntryFormModel.Field.URL, it) }, Modifier.weight(1f), lines = 2)
        }
        Hint("One per line: the same login on several sites.")
        FormRow("Public note", p.note) {
            FormField(s.value(EntryFormModel.Field.PUBLIC_NOTE), { model.set(EntryFormModel.Field.PUBLIC_NOTE, it) }, Modifier.weight(1f), lines = 2)
        }
        Spacer(Modifier.height(6.dp))
        if (EntryFormModel.Row.PASSWORD in s.open) {
            FormRow("Password", p.secret) {
                FormField(
                    s.value(EntryFormModel.Field.PASSWORD), { model.set(EntryFormModel.Field.PASSWORD, it) },
                    Modifier.weight(1f).focusRequester(rowFocus.getValue(EntryFormModel.Row.PASSWORD)), masked = s.masked, onEnter = save,
                )
            }
            // Typed twice only while hidden: a shown password can be checked by eye.
            if (s.repeatShown) {
                FormRow("Repeat", p.secret) {
                    FormField(s.value(EntryFormModel.Field.REPEAT), { model.set(EntryFormModel.Field.REPEAT, it) }, Modifier.weight(1f), masked = true, onEnter = save)
                }
            }
            Hint(s.hints[EntryFormModel.Row.PASSWORD])
        } else {
            FormRow("Password", p.secret) { Closed("saved", "Change") { open(EntryFormModel.Row.PASSWORD) } }
        }
        SecretRow("2FA key", EntryFormModel.Row.TOTP in s.open, s.hasTotp, s.hints[EntryFormModel.Row.TOTP], { open(EntryFormModel.Row.TOTP) }) {
            FormField(
                s.value(EntryFormModel.Field.TOTP), { model.set(EntryFormModel.Field.TOTP, it) },
                Modifier.weight(1f).focusRequester(rowFocus.getValue(EntryFormModel.Row.TOTP)), masked = s.masked, onEnter = save,
            )
            if (s.value(EntryFormModel.Field.TOTP).isNotBlank()) {
                Spacer(Modifier.width(10.dp))
                Row(Modifier.padding(top = 6.dp)) { TotpCode(s.value(EntryFormModel.Field.TOTP)) }
            }
        }
        SecretRow(s.noteLabel, EntryFormModel.Row.NOTE in s.open, s.hasNote, s.hints[EntryFormModel.Row.NOTE], { open(EntryFormModel.Row.NOTE) }) {
            // Masked as the password, once it's the saved one shown (F4 shows it); a second note isn't secret.
            FormField(
                s.value(EntryFormModel.Field.NOTE), { model.set(EntryFormModel.Field.NOTE, it) },
                Modifier.weight(1f).focusRequester(rowFocus.getValue(EntryFormModel.Row.NOTE)), lines = 3,
                masked = s.masked && s.revealed && s.protect,
            )
        }
        Spacer(Modifier.height(6.dp))
        FormRow("Attached files", colors.onSurface) {
            if (s.files.isEmpty() && s.pending.isEmpty()) {
                Closed("none", "Attach") { press(EntryFormModel.Action.ATTACH) }
            } else {
                FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (file in s.files) LookButton(shortName(file.name), { gui.attachedFile(file) })
                    // A new entry's files wait for Save; a click on one asks whether to drop it.
                    s.pending.zip(s.pendingNames).forEach { (source, name) ->
                        LookButton("${shortName(name)} · on Save", { gui.attachedFile(null, source) })
                    }
                }
            }
        }
        s.error?.let { Text(it, color = colors.error) }
    }
    // A row just opened (Change, Add, Generate, Reveal): its field takes the focus.
    val openBefore = remember(model) { androidx.compose.runtime.mutableStateOf(s.open) }
    LaunchedEffect(s.open) {
        (s.open - openBefore.value).firstOrNull()?.let(::focus)
        openBefore.value = s.open
    }
    LaunchedEffect(model) { runCatching { titleFocus.requestFocus() } }
}

/**
 * A card's or a seed's form: the card's number grouped as it's typed, with its brand and what looks
 * wrong; the seed's words checked as they're typed (Tab completes a word).
 */
@Composable
fun ItemWindow(gui: Gui, model: ItemFormModel) {
    val s by model.state.collectAsState()
    if (s.done) LaunchedEffect(model) { gui.formDone(model) }
    val p = palette()
    val colors = MaterialTheme.colorScheme
    val titleFocus = remember { FocusRequester() }
    val save = { gui.itemAction(ItemFormModel.Action.SAVE) }
    fun field(name: String) = s.value(name)
    val reveal = { gui.itemAction(ItemFormModel.Action.REVEAL) }
    FormDialog(gui.formTitle(model), s.keys, gui::itemAction, cancel = { gui.itemAction(ItemFormModel.Action.CANCEL) }) {
        FormRow("Title", colors.onSurface) {
            FormField(field(ItemFormModel.TITLE), { model.set(ItemFormModel.TITLE, it) }, Modifier.weight(1f).focusRequester(titleFocus), onEnter = save)
        }
        ProtectRow(s.protect, model::setProtect)
        when (model) {
            is CardFormModel -> {
                FormRow("Number", p.secret) {
                    if (!s.revealed) {
                        Closed(model.hiddenText(ItemFields.NUMBER), "Reveal", reveal)
                    } else {
                        FormField(field(ItemFields.NUMBER), { model.set(ItemFields.NUMBER, cardNumber(it)) }, Modifier.width(260.dp), masked = s.masked, onEnter = save)
                        val check = model.numberCheck()
                        Spacer(Modifier.width(10.dp))
                        Text(check.text, Modifier.padding(top = 6.dp), color = if (check.ok) p.available else p.username)
                    }
                }
                FormRow("Expires", p.username) {
                    FormField(field(ItemFields.EXPIRY), { model.set(ItemFields.EXPIRY, expiry(it)) }, Modifier.width(90.dp), onEnter = save)
                    Spacer(Modifier.width(10.dp))
                    Text(model.expiryHint(), Modifier.padding(top = 6.dp), color = colors.onSurfaceVariant)
                }
                FormRow("Holder", p.username) {
                    FormField(field(ItemFields.HOLDER), { model.set(ItemFields.HOLDER, it) }, Modifier.weight(1f), onEnter = save)
                }
                if (s.revealed) {
                    FormRow("CVC", p.secret) {
                        FormField(field(ItemFields.CVV), { model.set(ItemFields.CVV, it) }, Modifier.width(90.dp), masked = s.masked, onEnter = save)
                    }
                    FormRow("PIN", p.secret) {
                        FormField(field(ItemFields.PIN), { model.set(ItemFields.PIN, it) }, Modifier.width(90.dp), masked = s.masked, onEnter = save)
                    }
                } else {
                    FormRow("CVC, PIN", p.secret) { HiddenText() }
                }
            }
            is SeedFormModel -> {
                FormRow("Wallet", p.username) {
                    FormField(field(ItemFields.WALLET), { model.set(ItemFields.WALLET, it) }, Modifier.weight(1f), onEnter = save)
                }
                if (s.revealed) {
                    val words = rememberField(field(ItemFields.MNEMONIC)) { model.set(ItemFields.MNEMONIC, it) }
                    FormRow("Words", p.secret) { SeedWordsField(words) }
                    // While a word is typed: how to pick one (or that none fits); otherwise whether the seed checks out.
                    val suggestion = wordSuggestion(words)
                    val check = model.seedCheck()
                    Hint(
                        suggestion ?: check.text,
                        when {
                            suggestion == null && check.valid -> p.available
                            suggestion == null && !check.empty -> p.username // saved all the same, marked not valid
                            else -> colors.onSurfaceVariant
                        },
                    )
                    FormRow("Passphrase", p.secret) {
                        FormField(field(ItemFields.PASSPHRASE), { model.set(ItemFields.PASSPHRASE, it) }, Modifier.weight(1f), masked = s.masked, onEnter = save)
                    }
                } else {
                    FormRow("Words", p.secret) { Closed(model.hiddenText(ItemFields.MNEMONIC), "Reveal", reveal) }
                    FormRow("Passphrase", p.secret) { HiddenText() }
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        FormRow("Public note", p.note) {
            FormField(field(ItemFormModel.PUBLIC_NOTE), { model.set(ItemFormModel.PUBLIC_NOTE, it) }, Modifier.weight(1f), lines = 2)
        }
        FormRow(s.noteLabel, p.secret) {
            if (s.revealed) FormField(field(ItemFormModel.NOTE), { model.set(ItemFormModel.NOTE, it) }, Modifier.weight(1f), lines = 2, masked = s.masked && s.protect)
            else HiddenText()
        }
        s.error?.let { Text(it, color = colors.error) }
        if (model is SeedFormModel) {
            Spacer(Modifier.height(6.dp))
            Text(
                "The best backup is two or more Trezors, each keeping the other's seed in its vault (a vault the other Trezor opens).",
                color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
            )
        }
    }
    LaunchedEffect(model) { runCatching { titleFocus.requestFocus() } }
}

/** A form's dialog: its keys from the model (the F-keys, Esc cancels), the rows scrolling if they must. */
@Composable
private fun <A> FormDialog(title: String, keys: List<FormKey<A>>, press: (A) -> Unit, cancel: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    LookDialog(
        title,
        onDismiss = cancel,
        // F2 Save in green (not Enter's in the dialog: in a note, Enter is a new line; a field's Enter saves).
        keys = keys.map { k -> DialogKey("F${k.fKey}", k.label, danger = k.danger, positive = k.fKey == 2) { press(k.action) } },
        // The keys in one line, all of them (a password's: eight, with F5 Copy code).
        maxWidth = 1000.dp,
        minWidth = 940.dp,
        onKey = { event -> formKey(event, keys, press, cancel) },
    ) {
        ScrollingColumn(560.dp, 6.dp, content)
    }
}

internal fun <A> formKey(event: KeyEvent, keys: List<FormKey<A>>, press: (A) -> Unit, cancel: () -> Unit): Boolean {
    if (event.key == ComposeKey.Escape) {
        cancel()
        return true
    }
    val f = F_KEYS.indexOf(event.key) + 1
    val key = keys.firstOrNull { it.fKey == f } ?: return false
    press(key.action)
    return true
}

/** A row: its name (in its color, as the TUI's) and what's in it. */
@Composable
internal fun FormRow(name: String, color: Color, nameWidth: androidx.compose.ui.unit.Dp = NAME_WIDTH, content: @Composable RowScope.() -> Unit) {
    Row(verticalAlignment = Alignment.Top) {
        Text(name, Modifier.width(nameWidth).padding(top = 5.dp), color = color)
        content()
    }
}

/** A hint under a row, in line with the fields. */
@Composable
internal fun Hint(text: String?, color: Color = MaterialTheme.colorScheme.onSurfaceVariant, nameWidth: androidx.compose.ui.unit.Dp = NAME_WIDTH) {
    if (text.isNullOrEmpty()) return
    Row {
        Spacer(Modifier.width(nameWidth))
        Text(text, color = color, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun ProtectRow(protect: Boolean, set: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Protect", Modifier.width(NAME_WIDTH), color = MaterialTheme.colorScheme.onSurface)
        Checkbox(protect, set, Modifier.size(Look.controlHeight))
    }
}

/** A secret hidden (until Reveal). */
@Composable
private fun HiddenText() = Text("hidden", Modifier.padding(top = 5.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)

/** A row closed: "saved" or "none", and the button that opens it. */
@Composable
private fun Closed(text: String, button: String, open: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(10.dp))
        LookButton(button, open)
    }
}

/** A secret's row: open (its field, its hint), or closed ("saved" or "none", Change or Add). */
@Composable
private fun SecretRow(name: String, open: Boolean, saved: Boolean, hint: String?, onOpen: () -> Unit, field: @Composable RowScope.() -> Unit) {
    val color = palette().secret
    if (open) {
        FormRow(name, color, content = field)
        Hint(hint)
    } else {
        FormRow(name, color) { if (saved) Closed("saved", "Change", onOpen) else Closed("none", "Add", onOpen) }
    }
}

/** The field's text, following [value] (the model's), and telling [onChange] what's typed. */
@Composable
private fun rememberField(value: String, onChange: (String) -> Unit): TextFieldState {
    val state = remember { TextFieldState(value) }
    val change by rememberUpdatedState(onChange)
    val latest by rememberUpdatedState(value)
    // The model changed it (Generate, Reveal, a number grouped): the field shows it.
    LaunchedEffect(value) { if (state.text.toString() != value) state.setTextAndPlaceCursorAtEnd(value) }
    LaunchedEffect(state) { snapshotFlow { state.text.toString() }.collect { if (it != latest) change(it) } }
    return state
}

@Composable
internal fun FormField(
    value: String,
    onChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    masked: Boolean = false,
    lines: Int = 1,
    onEnter: (() -> Unit)? = null,
) = FormField(rememberField(value, onChange), modifier, masked, lines, onEnter = onEnter)

/**
 * A field of a form, framed as the search: [masked] (a secret, hidden and not copied out), or [lines]
 * tall. Tab moves on (in notes too; [onKey] first, which may take it); Enter [onEnter]s in a
 * one-line field (saves), and starts a new line in a note.
 */
@Composable
private fun FormField(
    state: TextFieldState,
    modifier: Modifier = Modifier,
    masked: Boolean = false,
    lines: Int = 1,
    monospace: Boolean = false,
    onEnter: (() -> Unit)? = null,
    /** Its own keys first (the seed words' list); whether it took the key. */
    onKey: ((KeyEvent) -> Boolean)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val focusManager = LocalFocusManager.current
    val style = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface, fontFamily = if (monospace) FontFamily.Monospace else null)
    val keys = modifier.onPreviewKeyEvent { event ->
        if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
        if (onKey?.invoke(event) == true) return@onPreviewKeyEvent true
        when {
            event.key == ComposeKey.Tab -> {
                focusManager.moveFocus(if (event.isShiftPressed) FocusDirection.Previous else FocusDirection.Next)
                true
            }
            event.key == ComposeKey.Enter && lines == 1 && onEnter != null -> {
                onEnter()
                true
            }
            else -> false
        }
    }
    if (masked && lines == 1) {
        BasicSecureTextField(
            state,
            textObfuscationMode = TextObfuscationMode.Hidden,
            textStyle = style,
            cursorBrush = SolidColor(colors.primary),
            decorator = lookDecorator(),
            modifier = keys,
        )
    } else {
        BasicTextField(
            state,
            // A secret note, hidden: each character a dot (its lines kept).
            outputTransformation = if (masked) DOTS else null,
            lineLimits = if (lines == 1) TextFieldLineLimits.SingleLine else TextFieldLineLimits.MultiLine(lines, lines + 6),
            textStyle = style,
            cursorBrush = SolidColor(colors.primary),
            decorator = lookDecorator(multiLine = lines > 1),
            modifier = keys,
        )
    }
}

/** Every character a dot, line breaks kept (a hidden note's lines stay where they are). */
private val DOTS = androidx.compose.foundation.text.input.OutputTransformation {
    for (i in 0 until length) if (asCharSequence()[i] != '\n') replace(i, i + 1, "•")
}

/** A card number as it's typed: its digits grouped by four (anything else typed is left as it is). */
internal fun cardNumber(text: String): String =
    if (text.all { it.isDigit() || it == ' ' }) PaymentCard.grouped(text.filter { it.isDigit() }.take(PaymentCard.MAX_DIGITS)) else text

/** An expiry as it's typed: "08/29" from "0829"; a first digit over 1 is a month on its own ("8" → "08"). */
internal fun expiry(text: String): String {
    if (!text.all { it.isDigit() || it == '/' }) return text
    val digits = text.filter { it.isDigit() }.let { if (it.isNotEmpty() && it[0] > '1') "0$it" else it }.take(4)
    return if (digits.length > 2) digits.take(2) + "/" + digits.drop(2) else digits
}

/** The seed word at the caret: where it starts, its letters so far, the words before it; `null` if none is being typed. */
private fun wordAt(state: TextFieldState): Triple<Int, String, List<String>>? {
    val text = state.text.toString()
    val selection = state.selection
    if (!selection.collapsed) return null
    val end = selection.start.coerceIn(0, text.length)
    if (end < text.length && !text[end].isWhitespace()) return null
    var start = end
    while (start > 0 && !text[start - 1].isWhitespace()) start--
    val prefix = text.substring(start, end).lowercase()
    if (prefix.isEmpty() || !prefix.all { it in 'a'..'z' }) return null
    val previous = text.substring(0, start).lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
    return Triple(start, prefix, previous)
}

/** The words the one at the caret may be: its start, its letters, the candidates; `null` if no word is being typed. */
internal fun wordCandidates(state: TextFieldState): Triple<Int, String, List<String>>? {
    val (start, prefix, previous) = wordAt(state) ?: return null
    return Triple(start, prefix, SeedWords.candidates(prefix, previous))
}

/** Under the words: how to pick one, or that none fits; `null` if no word is being typed (or it's whole). */
internal fun wordSuggestion(state: TextFieldState): String? {
    val (_, prefix, candidates) = wordCandidates(state) ?: return null
    return when {
        candidates.isEmpty() -> "No seed word starts with “$prefix”."
        candidates == listOf(prefix) -> null
        else -> "↑ ↓ and Enter (or Tab), or a click: the word. ${candidates.size} fit."
    }
}

/** Puts [word] in place of the word typed at [start] ([length] letters), and a space after it: the next one follows. */
internal fun pickWord(state: TextFieldState, start: Int, length: Int, word: String) {
    state.edit {
        replace(start, start + length, word)
        var end = start + word.length
        if (end >= this.length || !this.asCharSequence()[end].isWhitespace()) replace(end, end, " ")
        end++
        selection = TextRange(end)
    }
}

/**
 * The seed's words: while a word is typed, the words it may be drop down under the field (as many as
 * fit; ↑ ↓ move through all of them); Enter or Tab, or a click, puts the one highlighted in.
 */
@Composable
private fun RowScope.SeedWordsField(state: TextFieldState) {
    val at = wordCandidates(state)
    val candidates = at?.third.orEmpty()
    val shown = at != null && candidates.isNotEmpty() && candidates != listOf(at.second)
    var highlight by remember(at?.first, at?.second) { mutableIntStateOf(0) }
    var height by remember { mutableIntStateOf(0) }
    fun pick(word: String) = at?.let { pickWord(state, it.first, it.second.length, word) }
    Box(Modifier.weight(1f).onGloballyPositioned { height = it.size.height }) {
        FormField(
            state, Modifier.fillMaxWidth(), lines = 3, monospace = true,
            onKey = { event ->
                if (!shown) return@FormField false
                when (event.key) {
                    ComposeKey.DirectionDown -> highlight = (highlight + 1).mod(candidates.size)
                    ComposeKey.DirectionUp -> highlight = (highlight - 1).mod(candidates.size)
                    ComposeKey.Enter, ComposeKey.Tab -> pick(candidates[highlight.coerceIn(candidates.indices)])
                    else -> return@FormField false
                }
                true
            },
        )
        if (shown) {
            // Not focusable: the typing stays in the field.
            Popup(offset = IntOffset(0, height), properties = PopupProperties(focusable = false)) {
                WordList(candidates, highlight.coerceIn(candidates.indices), ::pick)
            }
        }
    }
}

/** The words a word may be: [VISIBLE] at most, around the one highlighted; a click picks one. */
@Composable
private fun WordList(words: List<String>, highlight: Int, pick: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val from = (highlight - VISIBLE / 2).coerceIn(0, (words.size - VISIBLE).coerceAtLeast(0))
    Surface(shape = Look.corner, color = colors.surfaceContainerHigh, border = BorderStroke(1.dp, colors.outline)) {
        Column(Modifier.width(220.dp).padding(vertical = 4.dp)) {
            if (from > 0) Text("  ↑ $from more", Modifier.padding(horizontal = 10.dp), color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            for (i in from until minOf(words.size, from + VISIBLE)) {
                Text(
                    words[i],
                    Modifier.fillMaxWidth()
                        .background(if (i == highlight) colors.secondaryContainer else Color.Transparent)
                        .clickable { pick(words[i]) }
                        .padding(horizontal = 10.dp, vertical = 2.dp),
                    fontFamily = FontFamily.Monospace,
                    color = colors.onSurface,
                )
            }
            val after = words.size - from - VISIBLE
            if (after > 0) Text("  ↓ $after more", Modifier.padding(horizontal = 10.dp), color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
    }
}

private const val VISIBLE = 8

/** A file's name on a button: long ones cut. */
internal fun shortName(name: String) = if (name.length > 32) name.take(31) + "…" else name
