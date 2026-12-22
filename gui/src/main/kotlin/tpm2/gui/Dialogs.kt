package tpm2.gui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.foundation.text.BasicSecureTextField
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import tpm2.app.PassphraseAnswer
import androidx.compose.ui.input.key.Key as ComposeKey

/** What's shown over the window: a question or prompt the core waits for, the busy window, an error, a text. */
@Composable
fun Dialogs(gui: Gui) {
    val ask by gui.ask.collectAsState()
    val busy by gui.busy.collectAsState()
    val problem by gui.problem.collectAsState()
    val text by gui.text.collectAsState()
    val reveal by gui.reveal.collectAsState()
    // A window first: a question it asks (Delete?) shows over it.
    val choose by gui.choose.collectAsState()
    val form by gui.form.collectAsState()
    // Each model its own window (key): nothing of the one before carries over, e.g. its last state
    // (saved, closed), which would close the next one at once.
    reveal?.let { key(it) { RevealWindow(gui, it) } }
    choose?.let { key(it) { VaultWindow(gui, it) } }
    val settingsWindow by gui.settingsWindow.collectAsState()
    settingsWindow?.let { shown ->
        key(shown) {
            when (shown) {
                is tpm2.app.VaultSettingsModel -> VaultSettingsWindow(gui, shown)
                is tpm2.app.ComputerSettingsModel -> ComputerSettingsWindow(gui, shown)
                is tpm2.app.GeneratorSettingsModel -> GeneratorWindow(gui, shown)
                is tpm2.app.SyncPlacesModel -> SyncPlacesWindow(gui, shown)
            }
        }
    }
    // A place's vaults: over the vault window, or Sync places.
    val placeChoice by gui.placeChoice.collectAsState()
    placeChoice?.let { key(it) { PlaceChoiceWindow(gui, it) } }
    val browsing by gui.browsing.collectAsState()
    browsing?.let { key(it) { BrowseWindow(gui, it) } }
    // Signing in to Google: over Sync places.
    val signIn by gui.signIn.collectAsState()
    signIn?.let { key(it) { SignInWindow(gui, it) } }
    val newVault by gui.newVault.collectAsState()
    newVault?.let { key(it) { NewVaultWindow(gui, it) } }
    val importPlan by gui.importPlan.collectAsState()
    importPlan?.let { key(it) { ImportWindow(gui, it) } }
    form?.let { shown ->
        key(shown) {
            when (shown) {
                is tpm2.app.EntryFormModel -> EntryWindow(gui, shown)
                is tpm2.app.ItemFormModel -> ItemWindow(gui, shown)
            }
        }
    }
    // A prompt first (the busy window waits behind it, as the Trezor does), then the busy window.
    when (val shown = ask) {
        is Ask.Pin -> PinDialog(shown)
        is Ask.Passphrase -> PassphraseDialog(shown)
        is Ask.Confirm -> ConfirmDialog(shown)
        is Ask.SaveAs -> SaveAsDialog(shown)
        is Ask.MergeFrom -> MergeFromDialog(shown)
        is Ask.Merge -> MergeDialog(shown, gui)
        null -> busy?.let { BusyDialog(gui, it) }
    }
    if (ask == null && busy == null) {
        problem?.let { ProblemDialog(it, gui::dismissProblem) }
        text?.let { (title, body) -> TextDialog(title, body, gui::closeText) }
    }
}

@Composable
private fun BusyDialog(gui: Gui, busy: Busy) = LookDialog(
    busy.message,
    onDismiss = { if (busy.cancellable) gui.cancel() },
    keys = if (busy.cancellable) listOf(DialogKey("Esc", "Cancel", onClick = gui::cancel)) else emptyList(),
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        Spacer(Modifier.width(12.dp))
        Text(busy.status)
    }
}

/**
 * A Trezor One's PIN: the Trezor shows the digits scrambled on a 3×3 grid; the buttons here are
 * where they are (7 8 9 at the top, as on a keypad), or the number keys.
 */
@Composable
private fun PinDialog(ask: Ask.Pin) {
    var positions by remember(ask) { mutableStateOf("") }
    LookDialog(
        "Enter the ${ask.kind.what}",
        onDismiss = { ask.answer.complete(null) },
        keys = listOf(
            DialogKey("Esc", "Cancel") { ask.answer.complete(null) },
            DialogKey("Enter", "OK", enabled = positions.isNotEmpty(), primary = true, positive = true) { ask.answer.complete(positions) },
        ),
    ) {
        Column(
            Modifier.fillMaxWidth().onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                val digit = DIGIT_KEYS.indexOf(event.key)
                when {
                    digit >= 1 -> positions += digit.toString()
                    event.key == ComposeKey.Backspace -> positions = positions.dropLast(1)
                    else -> return@onPreviewKeyEvent false
                }
                true
            },
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text("The Trezor shows where the digits are: press the buttons in those places, or the number keys.")
            Spacer(Modifier.height(12.dp))
            for (row in listOf(listOf(7, 8, 9), listOf(4, 5, 6), listOf(1, 2, 3))) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(vertical = 3.dp)) {
                    for (n in row) LookButton("  •  ", { positions += n.toString() })
                }
            }
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("•".repeat(positions.length).ifEmpty { " " }, Modifier.width(140.dp))
                LookButton("Backspace", { positions = positions.dropLast(1) }, key = "⌫", enabled = positions.isNotEmpty())
            }
        }
    }
}

/** The number keys, by their digit (index 0 unused: the grid has 1 to 9). */
private val DIGIT_KEYS = listOf(
    ComposeKey.Zero, ComposeKey.One, ComposeKey.Two, ComposeKey.Three, ComposeKey.Four,
    ComposeKey.Five, ComposeKey.Six, ComposeKey.Seven, ComposeKey.Eight, ComposeKey.Nine,
)

@Composable
private fun PassphraseDialog(ask: Ask.Passphrase) {
    val passphrase = remember(ask) { TextFieldState() }
    var shown by remember(ask) { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    val ok = { ask.answer.complete(PassphraseAnswer.Typed(passphrase.text.toString())); passphrase.clearText() }
    LookDialog(
        "Passphrase",
        onDismiss = { ask.answer.complete(null) },
        keys = listOf(
            DialogKey(null, "Enter it on the Trezor") { ask.answer.complete(PassphraseAnswer.OnDevice) },
            DialogKey("Esc", "Cancel") { ask.answer.complete(null) },
            DialogKey("Enter", "OK", primary = true, positive = true, onClick = ok),
        ),
    ) {
        Text("The passphrase of the wallet the vault is in; empty for the standard wallet.")
        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            // Secure: not copied out, and masked unless shown.
            BasicSecureTextField(
                passphrase,
                textObfuscationMode = if (shown) TextObfuscationMode.Visible else TextObfuscationMode.Hidden,
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                decorator = lookDecorator(),
                modifier = Modifier.weight(1f).focusRequester(focus),
            )
            LookButton(if (shown) "Hide" else "Show", { shown = !shown })
        }
    }
    LaunchedEffect(ask) { runCatching { focus.requestFocus() } }
}

@Composable
private fun SaveAsDialog(ask: Ask.SaveAs) {
    val name = remember(ask) { TextFieldState(ask.name, androidx.compose.ui.text.TextRange(0, ask.name.length)) }
    val folder = remember(ask) { TextFieldState(ask.folder) }
    val focus = remember { FocusRequester() }
    val ready = name.text.isNotBlank() && folder.text.isNotBlank()
    val ok = { if (ready) ask.answer.complete(name.text.toString().trim() to folder.text.toString().trim()) }
    @Composable
    fun field(state: TextFieldState, modifier: Modifier) = androidx.compose.foundation.text.BasicTextField(
        state,
        lineLimits = androidx.compose.foundation.text.input.TextFieldLineLimits.SingleLine,
        textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
        decorator = lookDecorator(),
        modifier = modifier,
    )
    LookDialog(
        "Save as",
        onDismiss = { ask.answer.complete(null) },
        keys = listOf(
            DialogKey("Esc", "Cancel") { ask.answer.complete(null) },
            DialogKey("Enter", "Save", primary = true, positive = true, enabled = ready, onClick = { ok() }),
        ),
    ) {
        Text("A copy of the whole vault, opened by the same Trezors.")
        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Name", Modifier.width(60.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            field(name, Modifier.width(420.dp).focusRequester(focus))
        }
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Folder", Modifier.width(60.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            field(folder, Modifier.width(330.dp))
            Spacer(Modifier.width(6.dp))
            LookButton("Choose…", {
                val start = java.io.File(tpm2.app.expandHome(folder.text.toString().ifBlank { "~" }))
                chooseFolder("Folder for the copy", if (start.isDirectory) start else java.io.File(System.getProperty("user.home")))
                    ?.let { path -> folder.edit { replace(0, length, path) } }
            })
        }
        Spacer(Modifier.height(4.dp))
        Text(
            "It goes in the folder's vaults/, as the vault window's Folder finds it.",
            Modifier.padding(start = 60.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
        )
    }
    LaunchedEffect(ask) { runCatching { focus.requestFocus() } }
}

/** Vault › Merge with vault: the copies of the open vault found (a click or Enter merges one), or another folder. */
@Composable
private fun MergeFromDialog(ask: Ask.MergeFrom) {
    val colors = MaterialTheme.colorScheme
    var selected by remember(ask) { mutableStateOf(0) }
    val choose = { ask.copies.getOrNull(selected)?.let { ask.answer.complete(MergePick.Copy(it)) } }
    val elsewhere = {
        chooseFolder("Folder with a vault to merge", java.io.File(System.getProperty("user.home")))
            ?.let { ask.answer.complete(MergePick.Folder(it)) }
    }
    LookDialog(
        "Merge with vault",
        onDismiss = { ask.answer.complete(null) },
        keys = listOfNotNull(
            if (ask.elsewhere) DialogKey(null, "Another folder…") { elsewhere() } else null,
            DialogKey("Esc", "Cancel") { ask.answer.complete(null) },
            DialogKey("Enter", "Choose", primary = true, positive = true, enabled = ask.copies.isNotEmpty()) { choose() },
        ),
        minWidth = 560.dp,
        maxWidth = 820.dp,
        onKey = { event ->
            when (event.key) {
                ComposeKey.DirectionDown -> selected = (selected + 1).coerceAtMost(ask.copies.lastIndex.coerceAtLeast(0))
                ComposeKey.DirectionUp -> selected = (selected - 1).coerceAtLeast(0)
                else -> return@LookDialog false
            }
            true
        },
    ) {
        Text(if (ask.copies.isEmpty()) "No copy of this vault (Vault › Save as), nor another vault of its seed, in the recent folders." else "Merge which vault into this one?")
        Spacer(Modifier.height(10.dp))
        ask.copies.forEachIndexed { i, copy ->
            Row(
                Modifier.fillMaxWidth()
                    .background(if (i == selected) colors.secondaryContainer else androidx.compose.ui.graphics.Color.Transparent)
                    .clickable { selected = i; choose() }
                    .padding(horizontal = 6.dp, vertical = 3.dp),
            ) {
                Text(copy.label.ifEmpty { copy.id.take(8) }, Modifier.width(200.dp), color = colors.onSurface)
                Text(copy.kind, Modifier.width(90.dp), color = if (copy.copy) colors.onSurfaceVariant else colors.primary)
                Text(copy.changed?.let { tpm2.app.formatTime(it) }.orEmpty(), Modifier.width(150.dp), color = colors.onSurfaceVariant)
                Text(homeShort(copy.folder), color = palette().url, maxLines = 1)
            }
        }
    }
}

/** Vault › Merge with vault, a copy chosen (see [tpm2.app.MergeModel]): a box per group to merge or not. */
@Composable
private fun MergeDialog(ask: Ask.Merge, gui: Gui) {
    val model = ask.model
    val chosen by model.state.collectAsState()
    var help by remember(ask) { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val merge = { if (model.canMerge) ask.answer.complete(true) }
    LookDialog(
        "Merge with “${model.name}”",
        onDismiss = { ask.answer.complete(false) },
        keys = listOf(
            DialogKey("F1", "Help") { help = !help },
            DialogKey("F3", "Details") { gui.showText(model.report()) },
            DialogKey("Esc", "Cancel") { ask.answer.complete(false) },
            DialogKey("Enter", "Merge", primary = true, positive = true, enabled = chosen.isNotEmpty()) { merge() },
        ),
        minWidth = 620.dp,
        maxWidth = 860.dp,
        onKey = { event ->
            when (event.key) {
                ComposeKey.F1 -> help = !help
                ComposeKey.F2 -> merge()
                ComposeKey.F3 -> gui.showText(model.report())
                ComposeKey.F10 -> ask.answer.complete(false)
                else -> return@LookDialog false
            }
            true
        },
    ) {
        Text(model.intro)
        Spacer(Modifier.height(8.dp))
        for (row in model.rows) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.testTag("merge ${row.group.name.lowercase()}")) {
                androidx.compose.material3.Checkbox(row.group in chosen, { model.toggle(row.group) }, Modifier.size(Look.controlHeight), enabled = row.enabled)
                Spacer(Modifier.width(6.dp))
                Text(row.group.title, Modifier.width(80.dp), color = if (row.enabled) colors.onSurface else colors.onSurfaceVariant)
                Text(row.count.toString(), Modifier.width(40.dp), fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
                Text(if (row.enabled) "${row.does}: ${row.names}" else "", color = colors.onSurfaceVariant, maxLines = 2)
            }
        }
        model.keptText?.let {
            Spacer(Modifier.height(8.dp))
            Text(it, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
        if (help) {
            Spacer(Modifier.height(10.dp))
            Text(model.help, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun ConfirmDialog(ask: Ask.Confirm) = LookDialog(
    ask.title,
    onDismiss = { ask.answer.complete(false) },
    keys = listOf(
        DialogKey("Esc", "No") { ask.answer.complete(false) },
        DialogKey("Enter", "Yes", primary = true) { ask.answer.complete(true) },
    ),
) { Text(ask.text) }

@Composable
private fun ProblemDialog(text: String, dismiss: () -> Unit) = LookDialog(
    "Error", onDismiss = dismiss, keys = listOf(DialogKey("Enter", "OK", primary = true, onClick = dismiss)),
) { Text(text, color = MaterialTheme.colorScheme.error) }

@Composable
private fun TextDialog(title: String, body: String, close: () -> Unit) = LookDialog(
    title, onDismiss = close, keys = listOf(DialogKey("Esc", "Close", primary = true, onClick = close)),
) { Text(body) }
