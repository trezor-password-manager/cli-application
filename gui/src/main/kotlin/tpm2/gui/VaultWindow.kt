package tpm2.gui

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import tpm2.app.VaultChoiceModel
import androidx.compose.material3.RadioButton
import tpm2.app.NewVaultModel
import androidx.compose.ui.input.key.Key as ComposeKey

/**
 * Choosing the vault to open (see [VaultChoiceModel]), as the TUI's: the connected Trezors (green:
 * unlocked), the folder, its vaults (green: a connected Trezor is known to open it). Enter or a
 * double click opens the one highlighted.
 */
@Composable
fun VaultWindow(gui: Gui, model: VaultChoiceModel) {
    val state by model.state.collectAsState()
    if (state.choice != null) LaunchedEffect(model) { gui.vaultChosen(model) }
    val colors = MaterialTheme.colorScheme
    val p = palette()
    LookDialog(
        "Open a vault",
        onDismiss = { gui.chooseAction(VaultChoiceModel.Action.CANCEL) },
        keys = model.keys.map { k ->
            DialogKey("F${k.fKey}", k.label, enabled = when (k.action) {
                VaultChoiceModel.Action.OPEN -> state.row != null
                VaultChoiceModel.Action.CLEAR_HISTORY -> model.canClearHistory
                else -> true
            },
                primary = k.action == VaultChoiceModel.Action.OPEN, positive = k.action == VaultChoiceModel.Action.OPEN) { gui.chooseAction(k.action) }
        },
        maxWidth = 1100.dp,
        minWidth = 940.dp, // the keys in one line
        onKey = { event -> vaultKey(gui, model, event) },
    ) {
        Text("Trezors", fontWeight = FontWeight.Bold)
        for (line in state.trezors) {
            Text(
                line.text.trim(),
                color = when (line.look) {
                    VaultChoiceModel.TrezorLook.UNLOCKED -> p.available
                    VaultChoiceModel.TrezorLook.LOCKED, VaultChoiceModel.TrezorLook.UNREADABLE, VaultChoiceModel.TrezorLook.NONE -> colors.onSurfaceVariant
                    VaultChoiceModel.TrezorLook.UNKNOWN -> colors.onSurface
                },
                fontWeight = if (line.look == VaultChoiceModel.TrezorLook.UNLOCKED || line.look == VaultChoiceModel.TrezorLook.UNKNOWN) FontWeight.Bold else null,
            )
        }
        Spacer(Modifier.height(12.dp))
        Row {
            Text("Folder", Modifier.width(70.dp).padding(top = 6.dp), fontWeight = FontWeight.Bold)
            FolderChooser(gui, model, state.folder)
        }
        Spacer(Modifier.height(12.dp))
        VaultTable(gui, model, state)
        if (state.hint.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Text(state.hint, color = colors.onSurfaceVariant)
        }
    }
}

/** The window's keys: its F-keys, ↑ ↓ choose a vault, Esc cancels (or quits, at the start). */
private fun vaultKey(gui: Gui, model: VaultChoiceModel, event: KeyEvent): Boolean {
    val state = model.state.value
    when (event.key) {
        ComposeKey.DirectionUp -> model.select(state.selected - 1)
        ComposeKey.DirectionDown -> model.select(state.selected + 1)
        ComposeKey.Escape -> gui.chooseAction(VaultChoiceModel.Action.CANCEL)
        else -> {
            val f = F_KEYS.indexOf(event.key) + 1
            val key = model.keys.firstOrNull { it.fKey == f } ?: return false
            gui.chooseAction(key.action)
        }
    }
    return true
}

/** The folder shown, as a button: it lists this one, the recent ones, and another one to choose. */
@Composable
private fun FolderChooser(gui: Gui, model: VaultChoiceModel, folder: String) {
    var open by remember { mutableStateOf(false) }
    Box {
        LookButton(shortPath(folder), { open = true })
        DropdownMenu(open, onDismissRequest = { open = false }, shape = Look.corner) { Scaled { androidx.compose.foundation.layout.Column {
            for (path in model.folders) {
                DropdownMenuItem(text = { Text(shortPath(path)) }, onClick = { open = false; gui.chooseFolder(path) }, modifier = Modifier.height(32.dp))
            }
            DropdownMenuItem(
                text = { Text("Another folder…", color = MaterialTheme.colorScheme.onSurfaceVariant) },
                onClick = {
                    open = false
                    chooseFolder("Open a folder with vaults", java.io.File(folder))?.let(gui::chooseFolder)
                },
                modifier = Modifier.height(32.dp),
            )
        } } }
    }
}

/** ~ for the home folder. */
private fun shortPath(path: String): String {
    val home = System.getProperty("user.home")
    return if (path == home || path.startsWith("$home/")) "~" + path.removePrefix(home) else path
}

/** The folder's vaults: the name (green: a connected Trezor opens it), the Trezors it's known to open with. */
@Composable
private fun VaultTable(gui: Gui, model: VaultChoiceModel, state: VaultChoiceModel.State) {
    val colors = MaterialTheme.colorScheme
    val p = palette()
    val listState = rememberLazyListState()
    LaunchedEffect(state.selected) { if (state.rows.isNotEmpty()) listState.animateScrollToItem(state.selected) }
    Column(Modifier.fillMaxWidth().border(1.dp, colors.outlineVariant, Look.corner).padding(4.dp)) {
        Row(Modifier.padding(horizontal = 6.dp, vertical = 2.dp)) {
            Text("Vault", Modifier.width(200.dp), fontWeight = FontWeight.Bold)
            Text("ID", Modifier.width(80.dp), fontWeight = FontWeight.Bold)
            Text("Trezors", Modifier.width(140.dp), fontWeight = FontWeight.Bold)
            Text("Created", Modifier.width(95.dp), fontWeight = FontWeight.Bold)
            Text("Changed", Modifier.width(135.dp), fontWeight = FontWeight.Bold)
            Text("Path", Modifier.weight(1f), fontWeight = FontWeight.Bold)
        }
        LazyColumn(Modifier.fillMaxWidth().heightIn(min = 60.dp, max = 240.dp), state = listState) {
            itemsIndexed(state.rows) { i, row ->
                Row(
                    Modifier.fillMaxWidth()
                        .background(if (i == state.selected) colors.secondaryContainer else Color.Transparent, Look.corner)
                        .pointerInput(row) {
                            detectTapGestures(
                                onPress = { model.select(i) },
                                onDoubleTap = { model.select(i); gui.chooseAction(VaultChoiceModel.Action.OPEN) },
                            )
                        }
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                ) {
                    Text(row.name, Modifier.width(200.dp).padding(end = 8.dp), color = if (row.available) p.available else colors.onSurface,
                        fontWeight = if (row.available) FontWeight.Bold else null, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(row.vault.id.take(8), Modifier.width(80.dp), color = p.date)
                    Text(row.trezors, Modifier.width(140.dp).padding(end = 8.dp), color = p.username, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(row.created, Modifier.width(95.dp), color = p.date, maxLines = 1)
                    Text(row.changed, Modifier.width(135.dp), color = p.date, maxLines = 1)
                    // The data folder: its start cut off if it's long (the end tells most).
                    Text(shortPath(row.folder), Modifier.weight(1f), color = colors.onSurfaceVariant, maxLines = 1,
                        overflow = TextOverflow.StartEllipsis)
                }
            }
        }
    }
}

/** A new vault's form (see [NewVaultModel]): its name, and the Trezor to make it with (if several are connected). */
@Composable
fun NewVaultWindow(gui: Gui, model: NewVaultModel) {
    val s by model.state.collectAsState()
    val colors = MaterialTheme.colorScheme
    val create = { gui.newVaultAction(NewVaultModel.Action.CREATE) }
    val cancel = { gui.newVaultAction(NewVaultModel.Action.CANCEL) }
    LookDialog(
        "New vault",
        onDismiss = cancel,
        keys = model.keys.map { k ->
            DialogKey("F${k.fKey}", k.label, positive = k.action == NewVaultModel.Action.CREATE) { gui.newVaultAction(k.action) }
        },
        minWidth = 560.dp,
        onKey = { event -> formKey(event, model.keys, gui::newVaultAction, cancel) },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            FormRow("Name", colors.onSurface) { FormField(s.label, model::setLabel, Modifier.weight(1f), onEnter = create) }
            Hint("e.g. Personal, Work, Family; shown in the vault list.")
            when (model.trezors.size) {
                0 -> {}
                1 -> FormRow("Trezor", colors.onSurface) { Text(model.trezorNames.single(), Modifier.padding(top = 5.dp)) }
                else -> {
                    FormRow("Trezor", colors.onSurface) {
                        Column {
                            model.trezorNames.forEachIndexed { i, name ->
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    RadioButton(s.trezor == i, { model.setTrezor(i) }, Modifier.size(Look.controlHeight))
                                    Text(name)
                                }
                            }
                        }
                    }
                    Hint("Only Trezors with this one's seed (and passphrase) open the vault.")
                }
            }
            s.error?.let { Text(it, color = colors.error) }
        }
    }
}

/** What an import will do (see [ImportPreview]): new, changed, unchanged, skipped; F2 goes ahead. */
@Composable
fun ImportWindow(gui: Gui, preview: tpm2.app.ImportPreview) {
    val plan = preview.plan
    val nothing = plan.added + plan.updated == 0
    val colors = MaterialTheme.colorScheme
    val p = palette()
    fun names(action: tpm2.vault.ImportAction) = plan.items.filter { it.action == action }.map { it.entry.title }.let { t ->
        if (t.size <= 6) t.joinToString(", ") else t.take(6).joinToString(", ") + ", … (${t.size - 6} more)"
    }
    LookDialog(
        "Import",
        onDismiss = { gui.importAnswer(false) },
        keys = listOf(
            DialogKey("F2", if (nothing) "OK" else "Import", positive = true, primary = true) { gui.importAnswer(!nothing) },
            DialogKey("F10", "Cancel") { gui.importAnswer(false) },
        ),
        minWidth = 560.dp,
        onKey = { event ->
            when (event.key) {
                androidx.compose.ui.input.key.Key.F2 -> gui.importAnswer(!nothing)
                androidx.compose.ui.input.key.Key.F10, androidx.compose.ui.input.key.Key.Escape -> gui.importAnswer(false)
                else -> return@LookDialog false
            }
            true
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            @Composable
            fun line(name: String, color: androidx.compose.ui.graphics.Color, count: Int, details: String) = Row {
                Text(name, Modifier.width(110.dp), color = color)
                Text(count.toString(), Modifier.width(50.dp), fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
                Text(details, color = colors.onSurfaceVariant)
            }
            line("New", p.url, plan.added, names(tpm2.vault.ImportAction.ADD))
            line("Changed", p.username, plan.updated, names(tpm2.vault.ImportAction.UPDATE))
            line("Unchanged", colors.onSurface, plan.unchanged, "")
            if (preview.skipped.isNotEmpty()) line("Skipped", p.secret, preview.skipped.size, preview.skipped.take(3).joinToString("; "))
            Text(
                if (nothing) "The vault is already up to date." else "Changed entries get a new version; the old one stays in the history.",
                Modifier.padding(top = 8.dp),
            )
        }
    }
}

/**
 * A sync place's vaults (see [tpm2.app.BrowseModel]): each one's name, size, Trezors and where it is
 * on this computer; F2 (or Enter) checks one out, F4 (or Enter) opens one that's here, F8 removes
 * one from the place.
 */
@Composable
fun BrowseWindow(gui: Gui, shown: Browsing) {
    val model = shown.model
    val s by model.state.collectAsState()
    val colors = MaterialTheme.colorScheme
    val p = palette()
    // Read with the state they follow (the row chosen): drawn again as it changes, not later.
    val keys = remember(s) { model.keys }
    val close = { gui.browseAction(tpm2.app.BrowseModel.Action.CLOSE) }
    LookDialog(
        "Vaults in ${model.placeTitle}",
        onDismiss = close,
        keys = keys.map { k ->
            DialogKey("F${k.fKey}", k.label, danger = k.danger, positive = k.action == tpm2.app.BrowseModel.Action.CHECK_OUT || k.action == tpm2.app.BrowseModel.Action.OPEN) {
                gui.browseAction(k.action)
            }
        },
        maxWidth = 980.dp,
        minWidth = 820.dp,
        onKey = { event ->
            when (event.key) {
                androidx.compose.ui.input.key.Key.DirectionDown -> model.select(s.selected + 1)
                androidx.compose.ui.input.key.Key.DirectionUp -> model.select(s.selected - 1)
                androidx.compose.ui.input.key.Key.Enter -> model.enterAction?.let(gui::browseAction)
                else -> return@LookDialog formKey(event, keys, gui::browseAction, close)
            }
            true
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(Modifier.padding(horizontal = 8.dp)) {
                Text("Vault", Modifier.weight(0.3f), fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
                Text("Size", Modifier.width(80.dp), fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
                Text("Trezors", Modifier.weight(0.3f), fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
                Text("Here", Modifier.weight(0.4f), fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
            }
            androidx.compose.material3.HorizontalDivider()
            ScrollingColumn(360.dp) {
                s.rows.forEachIndexed { i, row ->
                    Row(
                        Modifier.fillMaxWidth()
                            .background(if (i == s.selected) colors.secondaryContainer else androidx.compose.ui.graphics.Color.Transparent, Look.corner)
                            .pointerInput(row.vault.id) {
                                detectTapGestures(
                                    onPress = { model.select(i) },
                                    onDoubleTap = { model.enterAction?.let(gui::browseAction) },
                                )
                            }
                            .padding(horizontal = 8.dp, vertical = 5.dp),
                    ) {
                        Text(row.name, Modifier.weight(0.3f), fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
                        Text(row.size?.let { tpm2.app.formatSize(it) }.orEmpty(), Modifier.width(80.dp), color = colors.onSurfaceVariant)
                        Text(row.trezors, Modifier.weight(0.3f), color = colors.onSurfaceVariant)
                        Text(row.here?.let(::homeShort) ?: "not here", Modifier.weight(0.4f), color = if (row.here != null) p.url else colors.onSurfaceVariant)
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(model.hint(::homeShort), color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
    }
}

/** Which sync place to get a vault from: ↑ ↓ or a click, Enter (or a double click) looks there. */
@Composable
fun PlaceChoiceWindow(gui: Gui, choice: PlaceChoice) {
    var selected by remember(choice) { mutableIntStateOf(0) }
    val colors = MaterialTheme.colorScheme
    val choose = { gui.placeChosen(choice.places[selected]) }
    LookDialog(
        "Get a vault",
        onDismiss = { gui.placeChosen(null) },
        keys = listOf(
            DialogKey("Enter", "Look there", primary = true, positive = true, onClick = choose),
            DialogKey("Esc", "Cancel") { gui.placeChosen(null) },
        ),
        minWidth = 480.dp,
        onKey = { event ->
            when (event.key) {
                androidx.compose.ui.input.key.Key.DirectionDown -> selected = (selected + 1).coerceAtMost(choice.places.lastIndex)
                androidx.compose.ui.input.key.Key.DirectionUp -> selected = (selected - 1).coerceAtLeast(0)
                androidx.compose.ui.input.key.Key.Escape -> gui.placeChosen(null)
                else -> return@LookDialog false
            }
            true
        },
    ) {
        Text("Which place to look in?", color = colors.onSurfaceVariant)
        Spacer(Modifier.height(8.dp))
        choice.places.forEachIndexed { i, place ->
            Text(
                place.title,
                Modifier.fillMaxWidth()
                    .background(if (i == selected) colors.secondaryContainer else androidx.compose.ui.graphics.Color.Transparent, Look.corner)
                    .pointerInput(place.id) { detectTapGestures(onPress = { selected = i }, onDoubleTap = { gui.placeChosen(place) }) }
                    .padding(horizontal = 8.dp, vertical = 5.dp),
            )
        }
    }
}
