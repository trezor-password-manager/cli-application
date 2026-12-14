package tpm2.gui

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
        CheckRow("Show the time in the list", s.on(ComputerSettingsModel.Switch.SHOW_TIME)) { model.set(ComputerSettingsModel.Switch.SHOW_TIME, it) }
        CheckRow("Show details under the list", s.on(ComputerSettingsModel.Switch.SHOW_DETAILS)) { model.set(ComputerSettingsModel.Switch.SHOW_DETAILS, it) }
        FormRow("Clear copied passwords after", colors.onSurface, WIDE_NAME) {
            FormField(s.clipboardSeconds, { model.setClipboardSeconds(it.filter(Char::isDigit).take(3)) }, Modifier.width(70.dp), onEnter = { gui.computerSettingsAction(ComputerSettingsModel.Action.SAVE) })
            Text("  seconds", Modifier.padding(top = 5.dp), color = colors.onSurfaceVariant)
        }
        CheckRow("Debug detail in the log", s.on(ComputerSettingsModel.Switch.DEBUG_LOG)) { model.set(ComputerSettingsModel.Switch.DEBUG_LOG, it) }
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

