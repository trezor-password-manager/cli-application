package tpm2.gui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.input.key.key
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier

import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import tpm2.app.ComputerSettingsModel
import tpm2.app.FormKey
import tpm2.app.GeneratorSettingsModel
import tpm2.app.VaultSettingsModel
import tpm2.vault.GeneratorSettings
import java.nio.file.Path

/*
 * The settings windows (see SettingsModels.kt in :app): each draws its model and sends it what's
 * typed and pressed; Save and Cancel go through the Gui (on the app thread).
 */

private val WIDE_NAME = 270.dp

/** A settings window: its keys from the model (F2 Save in green), Esc cancels. */
@Composable
private fun <A> SettingsDialog(title: String, keys: List<FormKey<A>>, press: (A) -> Unit, cancel: () -> Unit, content: @Composable () -> Unit) {
    LookDialog(
        title,
        onDismiss = cancel,
        keys = keys.map { k -> DialogKey("F${k.fKey}", k.label, danger = k.danger, positive = k.fKey == 2) { press(k.action) } },
        maxWidth = 760.dp,
        minWidth = 620.dp,
        onKey = { event -> formKey(event, keys, press, cancel) },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) { content() }
    }
}

/** A check box with its name before it, in line with the fields. */
@Composable
private fun CheckRow(name: String, checked: Boolean, nameWidth: Dp = WIDE_NAME, after: String? = null, set: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(name, Modifier.width(nameWidth), color = MaterialTheme.colorScheme.onSurface)
        Checkbox(checked, set, Modifier.size(Look.controlHeight))
        after?.let {
            Spacer(Modifier.width(8.dp))
            Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
    }
}

/** A choice among [choices], [chosen] shown on a button that drops them down, with its name before it. */
@Composable
private fun ChoiceRow(name: String, choices: List<String>, chosen: Int, nameWidth: Dp = WIDE_NAME, choose: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(name, Modifier.width(nameWidth), color = MaterialTheme.colorScheme.onSurface)
        androidx.compose.foundation.layout.Box {
            LookButton(choices[chosen] + "  ▾", { open = true })
            androidx.compose.material3.DropdownMenu(open, onDismissRequest = { open = false }, shape = Look.corner) { Scaled { Column {
                choices.forEachIndexed { i, choice ->
                    androidx.compose.material3.DropdownMenuItem(
                        text = { Text(choice, fontWeight = if (i == chosen) FontWeight.Bold else null) },
                        onClick = { open = false; choose(i) },
                        modifier = Modifier.height(32.dp),
                    )
                }
            } } }
        }
    }
}

/** A path, as text that can be selected and copied. */
@Composable
private fun PathRow(name: String, path: Path, nameWidth: Dp = WIDE_NAME) {
    FormRow(name, MaterialTheme.colorScheme.onSurface, nameWidth) {
        androidx.compose.foundation.text.selection.SelectionContainer {
            Text(homeShort(path.toString()), Modifier.padding(top = 5.dp), color = palette().url)
        }
    }
}

@Composable
private fun ErrorText(error: String?) {
    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
}

/** Vault › Vault settings. */
@Composable
fun VaultSettingsWindow(gui: Gui, model: VaultSettingsModel) {
    val s by model.state.collectAsState()
    val p = palette()
    val colors = MaterialTheme.colorScheme
    SettingsDialog("Vault settings", model.keys, gui::vaultSettingsAction, { gui.vaultSettingsAction(VaultSettingsModel.Action.CANCEL) }) {
        if (!s.open) {
            Text("No vault open: Vault › Open or change vault (Alt+V, O) opens one.", color = colors.onSurfaceVariant)
            return@SettingsDialog
        }
        FormRow("Name", colors.onSurface, WIDE_NAME) {
            FormField(s.label, model::setLabel, Modifier.weight(1f), onEnter = { gui.vaultSettingsAction(VaultSettingsModel.Action.SAVE) })
        }
        CheckRow("Protect new entries", s.protectNew, set = model::setProtectNew)
        CheckRow(
            "Sync", s.syncOn,
            after = if (!s.places) "no places yet: Tools › Sync places" else "to every place in Tools › Sync places",
            set = model::setSyncOn,
        )
        PathRow("Folder", gui.vaultsPath)
        FormRow("Trezors", colors.onSurface, WIDE_NAME) {
            Column(Modifier.padding(top = 5.dp)) {
                if (s.trezors.isEmpty()) Text("-")
                for (t in s.trezors) {
                    Row {
                        Text(t.name, Modifier.width(220.dp))
                        Text(
                            t.state.text,
                            color = when (t.state) {
                                VaultSettingsModel.TrezorState.ARMED -> p.available
                                VaultSettingsModel.TrezorState.UNREADABLE -> colors.error
                                else -> colors.onSurfaceVariant
                            },
                            fontWeight = if (t.state == VaultSettingsModel.TrezorState.ARMED || t.state == VaultSettingsModel.TrezorState.LOCKED) FontWeight.Bold else null,
                        )
                    }
                }
            }
        }
        ErrorText(s.error)
    }
}

/** Tools › This computer. */
@Composable
fun ComputerSettingsWindow(gui: Gui, model: ComputerSettingsModel) {
    val s by model.state.collectAsState()
    val colors = MaterialTheme.colorScheme
    SettingsDialog("This computer", model.keys, gui::computerSettingsAction, { gui.computerSettingsAction(ComputerSettingsModel.Action.CANCEL) }) {
        CheckRow("Privacy mode", s.on(ComputerSettingsModel.Switch.PRIVACY)) { model.set(ComputerSettingsModel.Switch.PRIVACY, it) }
        CheckRow(
            "Ask for the passphrase", s.on(ComputerSettingsModel.Switch.ASK_PASSPHRASE),
            after = "off: the standard wallet, not asked",
        ) { model.set(ComputerSettingsModel.Switch.ASK_PASSPHRASE, it) }
        CheckRow("Show the time in the list", s.on(ComputerSettingsModel.Switch.SHOW_TIME)) { model.set(ComputerSettingsModel.Switch.SHOW_TIME, it) }
        ChoiceRow("Date to show", model.dates.map(tpm2.app.ListColumns::dateLabel), model.dates.indexOf(s.listDate)) { model.setListDate(model.dates[it]) }
        CheckRow("Show details under the list", s.on(ComputerSettingsModel.Switch.SHOW_DETAILS)) { model.set(ComputerSettingsModel.Switch.SHOW_DETAILS, it) }
        CheckRow("Search whole words only", s.on(ComputerSettingsModel.Switch.SEARCH_WHOLE_WORDS)) { model.set(ComputerSettingsModel.Switch.SEARCH_WHOLE_WORDS, it) }
        CheckRow("Search previous versions too", s.on(ComputerSettingsModel.Switch.SEARCH_HISTORY)) { model.set(ComputerSettingsModel.Switch.SEARCH_HISTORY, it) }
        FormRow("Clear copied passwords after", colors.onSurface, WIDE_NAME) {
            FormField(s.clipboardSeconds, { model.setClipboardSeconds(it.filter(Char::isDigit).take(3)) }, Modifier.width(70.dp), onEnter = { gui.computerSettingsAction(ComputerSettingsModel.Action.SAVE) })
            Text("  seconds", Modifier.padding(top = 5.dp), color = colors.onSurfaceVariant)
        }
        CheckRow("Debug detail in the log", s.on(ComputerSettingsModel.Switch.DEBUG_LOG)) { model.set(ComputerSettingsModel.Switch.DEBUG_LOG, it) }
        CheckRow(
            "Browser extensions", s.on(ComputerSettingsModel.Switch.BROWSER),
            after = "may pair, then fill in logins (tpm2 browser install)",
        ) { model.set(ComputerSettingsModel.Switch.BROWSER, it) }
        // The paired browsers, each with Remove (at once: it can't ask any more).
        val browsers by model.browsers.collectAsState()
        if (browsers.isNotEmpty()) {
            FormRow("Paired browsers", colors.onSurface, WIDE_NAME) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (b in browsers) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(b.name, Modifier.width(220.dp))
                            Text(model.pairedText(b), Modifier.width(160.dp), color = colors.onSurfaceVariant)
                            LookButton("Remove", { model.unpair(b.id) }, labelColor = colors.error)
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        PathRow("Settings", gui.configPath)
        PathRow("Log", gui.logPath)
        ErrorText(s.error)
    }
}

/** Tools › Password generator. */
@Composable
fun GeneratorWindow(gui: Gui, model: GeneratorSettingsModel) {
    val s by model.state.collectAsState()
    val colors = MaterialTheme.colorScheme
    SettingsDialog("Password generator", model.keys, gui::generatorAction, { gui.generatorAction(GeneratorSettingsModel.Action.CANCEL) }) {
        FormRow("Length", colors.onSurface, WIDE_NAME) {
            FormField(s.length, { model.setLength(it.filter(Char::isDigit).take(3)) }, Modifier.width(70.dp), onEnter = { gui.generatorAction(GeneratorSettingsModel.Action.SAVE) })
            Text("  ${GeneratorSettings.MIN_LENGTH}–${GeneratorSettings.MAX_LENGTH}", Modifier.padding(top = 5.dp), color = colors.onSurfaceVariant)
        }
        fun on(kind: GeneratorSettingsModel.Kind) = kind in s.kinds
        CheckRow("Lowercase letters", on(GeneratorSettingsModel.Kind.LOWERCASE), after = "a-z") { model.set(GeneratorSettingsModel.Kind.LOWERCASE, it) }
        CheckRow("Uppercase letters", on(GeneratorSettingsModel.Kind.UPPERCASE), after = "A-Z") { model.set(GeneratorSettingsModel.Kind.UPPERCASE, it) }
        CheckRow("Digits", on(GeneratorSettingsModel.Kind.DIGITS), after = "0-9") { model.set(GeneratorSettingsModel.Kind.DIGITS, it) }
        CheckRow("Symbols", on(GeneratorSettingsModel.Kind.SYMBOLS), after = GeneratorSettings.SYMBOLS) { model.set(GeneratorSettingsModel.Kind.SYMBOLS, it) }
        CheckRow(
            "Avoid look-alikes", on(GeneratorSettingsModel.Kind.AVOID_AMBIGUOUS),
            after = GeneratorSettings.AMBIGUOUS.toList().joinToString(" "),
        ) { model.set(GeneratorSettingsModel.Kind.AVOID_AMBIGUOUS, it) }
        ErrorText(s.error)
    }
}


/** Tools › Sync places: the places and how each is (signed in, the folder there); ↑ ↓ or a click chooses one. */
@Composable
fun SyncPlacesWindow(gui: Gui, model: tpm2.app.SyncPlacesModel) {
    val s by model.state.collectAsState()
    val p = palette()
    val colors = MaterialTheme.colorScheme
    // Read with the state they follow (the place chosen): drawn again as it changes, not later.
    val keys = androidx.compose.runtime.remember(s) { model.keys }
    LookDialog(
        "Sync places",
        onDismiss = { gui.syncPlacesAction(tpm2.app.SyncPlacesModel.Action.CANCEL) },
        keys = keys.map { k -> DialogKey("F${k.fKey}", k.label, danger = k.danger, positive = k.fKey == 2) { gui.syncPlacesAction(k.action) } },
        maxWidth = 900.dp,
        minWidth = 760.dp,
        onKey = { event ->
            when (event.key) {
                androidx.compose.ui.input.key.Key.DirectionDown -> model.select(s.selected + 1)
                androidx.compose.ui.input.key.Key.DirectionUp -> model.select(s.selected - 1)
                else -> return@LookDialog formKey(event, keys, gui::syncPlacesAction) { gui.syncPlacesAction(tpm2.app.SyncPlacesModel.Action.CANCEL) }
            }
            true
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row {
                Text("Where vaults are synced", fontWeight = FontWeight.Bold)
                Text("  (this computer)", color = colors.onSurfaceVariant)
            }
            Spacer(Modifier.height(4.dp))
            Row(Modifier.padding(horizontal = 8.dp)) {
                Text("Place", Modifier.weight(0.65f), fontWeight = FontWeight.Bold)
                Text("Status", Modifier.weight(0.35f), fontWeight = FontWeight.Bold)
            }
            androidx.compose.material3.HorizontalDivider()
            if (s.rows.isEmpty()) {
                Text("Nothing yet: F5 adds Google Drive, F6 a folder.", Modifier.padding(8.dp), color = colors.onSurfaceVariant)
            }
            s.rows.forEachIndexed { i, row ->
                Row(
                    Modifier.fillMaxWidth()
                        .background(if (i == s.selected) colors.secondaryContainer else androidx.compose.ui.graphics.Color.Transparent, Look.corner)
                        .clickable { model.select(i) }
                        .padding(horizontal = 8.dp, vertical = 5.dp),
                ) {
                    Text(row.place.title, Modifier.weight(0.65f))
                    Text(
                        row.status.text, Modifier.weight(0.35f),
                        color = when (row.status) {
                            tpm2.app.SyncPlaces.Status.SIGNED_IN, tpm2.app.SyncPlaces.Status.OK -> p.available
                            tpm2.app.SyncPlaces.Status.UNKNOWN -> colors.error
                            else -> p.username
                        },
                    )
                }
            }
            model.hint.takeIf { it.isNotEmpty() }?.let { Text(it, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall) }
            ErrorText(s.error)
        }
    }
}

/**
 * Signing in to Google: the browser opens Google's page; the address is shown (and copied) to open
 * elsewhere; if the browser runs on another computer, the address its last page has is pasted here.
 */
@Composable
fun SignInWindow(gui: Gui, signIn: GoogleSignIn) {
    val status by signIn.status.collectAsState()
    val error by signIn.error.collectAsState()
    val colors = MaterialTheme.colorScheme
    val pasted = androidx.compose.foundation.text.input.rememberTextFieldState()
    val go = { signIn.paste(pasted.text.toString()) }
    val copy = { gui.copyText(signIn.url, "Address copied.") }
    LookDialog(
        "Sign in to Google",
        onDismiss = gui::cancelSignIn,
        keys = listOf(
            DialogKey("F2", "Continue", positive = true, onClick = go),
            DialogKey("F3", "Copy address", onClick = copy),
            DialogKey("F10", "Cancel", onClick = gui::cancelSignIn),
        ),
        maxWidth = 760.dp,
        minWidth = 640.dp,
        onKey = { event ->
            when (event.key) {
                androidx.compose.ui.input.key.Key.F2 -> go()
                androidx.compose.ui.input.key.Key.F3 -> copy()
                androidx.compose.ui.input.key.Key.F10, androidx.compose.ui.input.key.Key.Escape -> gui.cancelSignIn()
                else -> return@LookDialog false
            }
            true
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Sign in in the browser and allow tpm2 to use its own files in your Google Drive (it can't see anything else there).")
            Spacer(Modifier.height(4.dp))
            Text("If no browser opened, open this address (F3 copies it):", color = colors.onSurfaceVariant)
            androidx.compose.foundation.text.selection.SelectionContainer {
                Text(signIn.url, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, color = palette().url, style = MaterialTheme.typography.bodySmall)
            }
            Spacer(Modifier.height(4.dp))
            Text("If the browser runs on another computer, its last page won't load: paste that page's address here, then F2:", color = colors.onSurfaceVariant)
            androidx.compose.foundation.text.BasicTextField(
                pasted,
                lineLimits = androidx.compose.foundation.text.input.TextFieldLineLimits.SingleLine,
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface),
                cursorBrush = androidx.compose.ui.graphics.SolidColor(colors.primary),
                decorator = lookDecorator(),
                modifier = Modifier.fillMaxWidth(),
            )
            Text(status, color = colors.onSurfaceVariant)
            ErrorText(error)
        }
    }
}
