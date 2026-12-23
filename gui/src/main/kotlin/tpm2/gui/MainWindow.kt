package tpm2.gui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.clickable
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.material3.LocalTextStyle
import androidx.compose.ui.platform.LocalDensity
import tpm2.app.ItemText
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.DropdownMenu
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.material3.VerticalDivider
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.round
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.ApplicationScope
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.rememberWindowState
import kotlinx.coroutines.delay
import tpm2.app.CommandState
import tpm2.app.Commands
import tpm2.app.ItemDetails
import tpm2.app.Key
import tpm2.app.ListColumns
import tpm2.app.ListState
import tpm2.app.MenuId
import tpm2.app.VaultState
import tpm2.vault.ItemKind
import androidx.compose.ui.input.key.Key as ComposeKey
import tpm2.app.FileScreenModel
import androidx.compose.runtime.key
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.foundation.rememberScrollState

/** The main window: the menus, the search, the types, the list, the details, the F-key bar. */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
fun ApplicationScope.MainWindow(gui: Gui) {
    val opened by gui.session.opened.collectAsState()
    val list by gui.session.list.collectAsState()
    val settings by gui.settings.collectAsState()
    val quitting by gui.quitting.collectAsState()
    // Where the window was, and how big: it opens there again.
    val place = remember { WindowPlace(gui.workspace.configPath.resolveSibling("window.properties")) }
    val windowState = remember { place.load() }
    // The window itself, once shown: where it is, maximized too (which screen).
    val awtWindow = remember { arrayOfNulls<java.awt.Window>(1) }
    remember { chooserPlace = place }
    // The text size chosen, kept there too.
    remember { gui.setTextScale(place.textScale()) }
    val textScale by gui.textScale.collectAsState()
    LaunchedEffect(textScale) { if (textScale != place.textScale()) place.saveTextScale(textScale) }
    // The list's column widths, dragged: kept there too (once the dragging pauses).
    remember { gui.setColumnWidths(place.columnWidths()) }
    val columnWidths by gui.columnWidths.collectAsState()
    LaunchedEffect(columnWidths) {
        kotlinx.coroutines.delay(400)
        if (columnWidths != place.columnWidths()) place.saveColumnWidths(columnWidths)
    }
    // Closing the window (✕, F10, Vault › Quit) ends the app; main() then lets the Trezor go and exits.
    val quit = {
        place.save(windowState, awtWindow[0]?.bounds)
        exitApplication()
    }
    if (quitting) LaunchedEffect(Unit) { quit() }
    // What the commands depend on: drawn again when any of it changes.
    val state = remember(opened, list, settings) { gui.commandState() }
    var listFocused by remember { mutableStateOf(false) }

    // An error in the window (drawing it, a click) is logged and shown, not the end of the app.
    androidx.compose.runtime.CompositionLocalProvider(
        androidx.compose.ui.window.LocalWindowExceptionHandlerFactory provides androidx.compose.ui.window.WindowExceptionHandlerFactory { _ ->
            androidx.compose.ui.window.WindowExceptionHandler { e ->
                log.error(e) { "error in the window: ${e.message ?: e.javaClass.simpleName}" }
                gui.showProblem("Something went wrong: ${e.message ?: e.javaClass.simpleName}\n\nIt's in the log (${tpm2.app.AppLog.file}).")
            }
        },
    ) {
    Window(
        onCloseRequest = quit,
        title = title(opened),
        icon = appIcon,
        state = windowState,
        onPreviewKeyEvent = { event -> handleKey(gui, event, state, listFocused) },
    ) {
        awtWindow[0] = window
        MainContent(gui) { listFocused = it }
        // Once the window shows: the vault, whose Trezor prompts it shows.
        LaunchedEffect(Unit) { gui.start() }
    }
    // Texts to read (the log, what a merge would do): a window each.
    val texts by gui.texts.collectAsState()
    for (text in texts) {
        key(text) {
            Window(
                onCloseRequest = { gui.textAction(text, tpm2.app.TextViewModel.Action.CLOSE) },
                title = text.title + " · Trezor Password Manager",
                icon = appIcon,
                state = androidx.compose.ui.window.rememberWindowState(width = 1000.dp, height = 720.dp),
                onPreviewKeyEvent = { event -> textKey(gui, text, event) },
            ) {
                Themed(gui) { TextScreen(gui, text, Modifier.fillMaxSize().padding(top = 4.dp)) }
            }
        }
    }
    // A file's screen, detached (F9 To Window): a window of its own.
    val fileShown by gui.file.collectAsState()
    val detached by gui.fileDetached.collectAsState()
    fileShown?.takeIf { detached }?.let { model ->
        key(model) {
            Window(
                onCloseRequest = { gui.fileAction(FileScreenModel.Action.CLOSE) },
                title = model.state.value.file.name + " · Trezor Password Manager",
                icon = appIcon,
                state = androidx.compose.ui.window.rememberWindowState(width = 900.dp, height = 700.dp),
                onPreviewKeyEvent = { event -> fileKey(gui, model, event) },
            ) {
                Themed(gui) { FileScreen(gui, model, Modifier.fillMaxSize().padding(top = 4.dp), detached = true) }
            }
        }
    }
    }
}

/** tpm2's icon, on each window (drawn by browser/icons/make-icons.py). */
private val appIcon: androidx.compose.ui.graphics.painter.Painter? by lazy {
    Gui::class.java.getResourceAsStream("/tpm2/gui/icon.png")?.use { file ->
        androidx.compose.ui.graphics.painter.BitmapPainter(org.jetbrains.skia.Image.makeFromEncoded(file.readBytes()).toComposeImageBitmap())
    }
}

/** The theme and text size of the main window, for another window. */
@Composable
private fun Themed(gui: Gui, content: @Composable () -> Unit) {
    val textScale by gui.textScale.collectAsState()
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
        androidx.compose.runtime.CompositionLocalProvider(
            LocalTextScale provides textScale,
            androidx.compose.foundation.LocalContextMenuRepresentation provides LookContextMenu,
        ) {
            Scaled { Surface(Modifier.fillMaxSize()) { content() } }
        }
    }
}

/** A key for a text's window: F7 (Ctrl+F) Find, Esc closes the find bar, then (as F10) the window. */
private fun textKey(gui: Gui, model: tpm2.app.TextViewModel, event: KeyEvent): Boolean {
    if (event.type != KeyEventType.KeyDown) return false
    val action = when {
        event.key == ComposeKey.Escape && model.state.value.findOpen -> return true.also { model.closeFind() }
        event.key == ComposeKey.Escape || event.key == ComposeKey.F10 -> tpm2.app.TextViewModel.Action.CLOSE
        event.key == ComposeKey.F7 || (event.isCtrlPressed && event.key == ComposeKey.F) -> tpm2.app.TextViewModel.Action.FIND
        else -> return false
    }
    gui.textAction(model, action)
    return true
}

/** A key for the file's screen: its F-keys, and Esc (as F10). Others go to the fields. */
private fun fileKey(gui: Gui, model: FileScreenModel, event: KeyEvent): Boolean {
    if (event.type != KeyEventType.KeyDown) return false
    // Esc closes the find bar first; Ctrl+F opens it.
    if (event.key == ComposeKey.Escape && model.state.value.findOpen) return true.also { model.closeFind() }
    if (event.isCtrlPressed && event.key == ComposeKey.F) return true.also { gui.fileAction(FileScreenModel.Action.FIND) }
    val n = if (event.key == ComposeKey.Escape) 10 else F_KEYS.indexOf(event.key) + 1
    if (n <= 0 || event.isShiftPressed) return false
    val key = model.keys.firstOrNull { it.fKey == n } ?: return n in 1..12 // an F-key it hasn't: nothing
    gui.fileAction(key.action)
    return true
}


/** What the window shows: the menu bar and the rest; [listFocused] tells whether the list has the focus. */
@Composable
fun MainContent(gui: Gui, listFocused: (Boolean) -> Unit = {}) {
    val list by gui.session.list.collectAsState()
    val settings by gui.settings.collectAsState()
    val opened by gui.session.opened.collectAsState()
    val state = remember(opened, list, settings) { gui.commandState() }
    val dark = isSystemInDarkTheme()
    darkSystem = { dark } // the file choosers follow it
    val textScale by gui.textScale.collectAsState()
    MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
        // Text fields' right-click menu in the menus' look.
        androidx.compose.runtime.CompositionLocalProvider(
            LocalTextScale provides textScale,
            androidx.compose.foundation.LocalContextMenuRepresentation provides LookContextMenu,
            // Scroll bars in the theme's colors, rounded as the rest.
            androidx.compose.foundation.LocalScrollbarStyle provides androidx.compose.foundation.ScrollbarStyle(
                minimalHeight = 24.dp, thickness = 8.dp, shape = Look.corner, hoverDurationMillis = 300,
                unhoverColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.25f),
                hoverColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
            ),
        ) {
        Scaled {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize()) {
                MenuBar(gui, state)
                // A submenu (Import ▸): beside the menu it's in.
                val submenu by gui.submenu.collectAsState()
                submenu?.let { parent ->
                    val at = with(LocalDensity.current) { IntOffset(170.dp.roundToPx(), 110.dp.roundToPx()) }
                    PointMenu(at, gui::closeSubmenu, Commands.submenu(parent, state).toPointItems(gui::command))
                }
                // Another vault, or none: the file shown goes.
                LaunchedEffect(opened.id, opened.open) { gui.vaultShown(opened.id, opened.open) }
                val fileShown by gui.file.collectAsState()
                val detached by gui.fileDetached.collectAsState()
                // A file's screen: in place of the search and the list, with its own keys.
                val inPlace = fileShown?.takeIf { !detached }
                if (inPlace != null) {
                    key(inPlace) { FileScreen(gui, inPlace, Modifier.weight(1f)) }
                } else {
                    SearchRow(gui, list)
                    TypeRow(gui, list)
                    ItemTable(gui, list, settings.showTime, Modifier.weight(1f), listFocused)
                    if (settings.showDetails) Details(list)
                    KeyBar(gui, state, keysShown = settings.showKeyBar)
                }
            }
            Dialogs(gui)
        }
        }
        }
    }
}

/** The window's title: the app, the vault, its Trezor and how syncing goes, as the TUI's frame shows them. */
private fun title(opened: VaultState) = listOfNotNull(
    "Trezor Password Manager",
    if (opened.open) opened.label.ifEmpty { "Unnamed ${opened.id?.take(8)}" } else null,
    opened.trezor.ifEmpty { null },
    opened.sync.ifEmpty { null },
).joinToString(" · ")

/**
 * A key the window gets first: Alt+letter opens that menu; a command's key runs it (the list's own,
 * Enter, Ctrl+C, Del, Ins, only while it has the focus), or says why it doesn't. Not while a dialog
 * or a menu is open: they take the keys.
 */
private fun handleKey(gui: Gui, event: KeyEvent, state: CommandState, inList: Boolean): Boolean {
    if (event.type != KeyEventType.KeyDown || gui.dialogShown()) return false
    // Shift+F10: the list's menu (it takes it), not F10 Quit.
    if (event.isShiftPressed && event.key == ComposeKey.F10) return false
    if (gui.openMenu.value != null) {
        val menuKey = when (event.key) {
            ComposeKey.DirectionUp -> MenuKey.UP
            ComposeKey.DirectionDown -> MenuKey.DOWN
            ComposeKey.DirectionLeft -> MenuKey.LEFT
            ComposeKey.DirectionRight -> MenuKey.RIGHT
            ComposeKey.Enter -> MenuKey.ENTER
            ComposeKey.Escape -> MenuKey.ESCAPE
            else -> null
        }
        // The menu's keys; others (Alt+letter: another menu) go on.
        if (menuKey != null) return gui.menuKey(menuKey)
    }
    // The text size, as in a browser: Ctrl+plus, Ctrl+minus, Ctrl+0.
    if (event.isCtrlPressed && !event.isAltPressed) {
        when (event.key) {
            ComposeKey.Equals, ComposeKey.Plus, ComposeKey.NumPadAdd -> return true.also { gui.stepTextScale(+1) }
            ComposeKey.Minus, ComposeKey.NumPadSubtract -> return true.also { gui.stepTextScale(-1) }
            ComposeKey.Zero, ComposeKey.NumPad0 -> return true.also { gui.setTextScale(1f) }
            else -> {}
        }
    }
    if (event.isAltPressed && !event.isCtrlPressed) {
        val menu = MenuId.entries.firstOrNull { LETTER_KEYS[it.mnemonic.lowercaseChar()] == event.key } ?: return false
        gui.openMenu(menu, byKey = true)
        return true
    }
    gui.file.value?.takeIf { gui.fileInPlace() }?.let { return fileKey(gui, it, event) }
    val key = keyOf(event) ?: return false
    return gui.key(key, inList)
}

/** The core's key for a key pressed, if it's one the commands use. */
private fun keyOf(event: KeyEvent): Key? {
    F_KEYS.indexOf(event.key).takeIf { it >= 0 }?.let { return Key.F(it + 1) }
    return when {
        event.key == ComposeKey.Enter -> Key.Enter
        event.key == ComposeKey.Insert -> Key.Insert
        event.key == ComposeKey.Delete -> Key.Delete
        event.isCtrlPressed -> LETTER_KEYS.entries.firstOrNull { it.value == event.key }?.let { Key.Ctrl(it.key) }
        else -> null
    }
}

internal val F_KEYS = listOf(
    ComposeKey.F1, ComposeKey.F2, ComposeKey.F3, ComposeKey.F4, ComposeKey.F5, ComposeKey.F6,
    ComposeKey.F7, ComposeKey.F8, ComposeKey.F9, ComposeKey.F10, ComposeKey.F11, ComposeKey.F12,
)

/** The letter keys, by their letter. */
private val LETTER_KEYS: Map<Char, ComposeKey> = listOf(
    ComposeKey.A, ComposeKey.B, ComposeKey.C, ComposeKey.D, ComposeKey.E, ComposeKey.F, ComposeKey.G,
    ComposeKey.H, ComposeKey.I, ComposeKey.J, ComposeKey.K, ComposeKey.L, ComposeKey.M, ComposeKey.N,
    ComposeKey.O, ComposeKey.P, ComposeKey.Q, ComposeKey.R, ComposeKey.S, ComposeKey.T, ComposeKey.U,
    ComposeKey.V, ComposeKey.W, ComposeKey.X, ComposeKey.Y, ComposeKey.Z,
).mapIndexed { i, key -> 'a' + i to key }.toMap()

@Composable
private fun SearchRow(gui: Gui, list: ListState) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        // Its name before it, as a form's fields have theirs, with what it searches: all, or a type
        // (F6 the next; a click, the types to choose from); in the trash, the trash.
        Text("Search", color = colors.onSurface)
        Spacer(Modifier.width(6.dp))
        if (list.trash) Text("trash", color = colors.error, fontWeight = FontWeight.Bold) else TypeChoice(gui, list)
        Spacer(Modifier.width(10.dp))
        SearchField(list.search, list.vaultOpen, Modifier.weight(1f)) { text -> gui.run { if (this.list.value.search != text) search(text) } }
        Spacer(Modifier.width(8.dp))
        val or = list.orSearch
        if (or == null) {
            // "or": a second field, its matches added.
            LookButton("or", { gui.run { searchOr("") } }, enabled = list.vaultOpen)
        } else {
            Text("or", color = colors.primary, fontWeight = FontWeight.Bold)
            Spacer(Modifier.width(8.dp))
            SearchField(or, list.vaultOpen, Modifier.weight(1f), focusAtStart = true) { text ->
                gui.run { if (this.list.value.orSearch != null && this.list.value.orSearch != text) searchOr(text) }
            }
            Spacer(Modifier.width(6.dp))
            LookButton("✕", { gui.run { searchOr(null) } })
        }
        Spacer(Modifier.width(12.dp))
        Text(list.countText, color = if (list.searchError != null) colors.error else colors.onSurface)
    }
}

/** What the list shows, all or a type: a button, its menu the types (the one shown ticked). */
@Composable
private fun TypeChoice(gui: Gui, list: ListState) {
    var open by remember { mutableStateOf(false) }
    val types = listOf(null to tpm2.app.CommandId.SHOW_ALL) + listOf(
        ItemKind.LOGIN to tpm2.app.CommandId.SHOW_PASSWORDS, ItemKind.CARD to tpm2.app.CommandId.SHOW_CARDS,
        ItemKind.SEED to tpm2.app.CommandId.SHOW_SEEDS, ItemKind.FILE to tpm2.app.CommandId.SHOW_FILES,
    )
    fun name(kind: ItemKind?) = kind?.plural?.lowercase() ?: "all"
    Box {
        LookButton(
            name(list.typeFilter) + "  ▾", { open = !open }, enabled = list.vaultOpen,
            labelColor = MaterialTheme.colorScheme.primary,
        )
        DropdownMenu(expanded = open, onDismissRequest = { open = false }, shape = Look.corner) {
            Scaled { Column {
                for ((kind, command) in types) {
                    LookMenuItem(
                        name(kind), { open = false; gui.command(command) },
                        checked = list.typeFilter == kind, shortcut = if (kind == null) "F6 next" else "",
                    )
                }
            } }
        }
    }
}

/**
 * A search field: what's typed goes to [search] (on the app thread, in turn); the session may
 * clear it ([value] empty: an item added, shown), and the field follows then (only then: while
 * typing, the session is a step behind what's typed).
 */
@Composable
private fun SearchField(value: String, enabled: Boolean, modifier: Modifier, focusAtStart: Boolean = false, search: (String) -> Unit) {
    val field = rememberTextFieldState(value)
    val focus = remember { FocusRequester() }
    LaunchedEffect(field) { snapshotFlow { field.text.toString() }.collect { search(it) } }
    LaunchedEffect(value) { if (value.isEmpty() && field.text.isNotEmpty()) field.clearText() }
    if (focusAtStart) LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    val colors = MaterialTheme.colorScheme
    BasicTextField(
        field,
        enabled = enabled, lineLimits = TextFieldLineLimits.SingleLine,
        textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface),
        cursorBrush = SolidColor(colors.primary),
        modifier = modifier.height(Look.controlHeight).focusRequester(focus),
        // Something typed: a small ✕ inside, at the end, clears it.
        decorator = lookDecorator(trailing = if (field.text.isEmpty()) null else ({
            Text(
                "✕",
                Modifier.padding(start = 6.dp)
                    .pointerHoverIcon(PointerIcon.Hand)
                    .clickable(enabled = enabled) { field.clearText(); runCatching { focus.requestFocus() } }
                    .padding(horizontal = 2.dp)
                    .testTag("clear search"),
                color = colors.onSurfaceVariant, fontSize = MaterialTheme.typography.bodySmall.fontSize,
            )
        })),
    )
}

/**
 * The trash shown: said above the list, a click on it shows the items again. (The types are in the
 * View menu, F6 the next one.)
 */
@Composable
private fun TypeRow(gui: Gui, list: ListState) {
    if (!list.trash) return
    Row(Modifier.padding(horizontal = 8.dp, vertical = 2.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        LookButton("Trash ✕", { gui.command(tpm2.app.CommandId.SHOW_TRASH) }, selected = true, labelColor = MaterialTheme.colorScheme.error)
    }
}

/** The colors by meaning: dark or light, as the window is. */
@Composable
internal fun palette() = if (isSystemInDarkTheme()) Look.dark else Look.light

/**
 * The list's columns (see [ListColumns]): the date, the type, the versions and P fixed, as wide as
 * the widest of their heading and what they hold (measured in the font in use); the others share
 * what's left. With the time, the date column is wider.
 */
@Composable
private fun widths(showTime: Boolean): List<Width> {
    val measurer = rememberTextMeasurer()
    val style = LocalTextStyle.current.copy(fontWeight = FontWeight.Bold)
    val density = LocalDensity.current
    fun fit(vararg samples: String) = Width.Fixed(
        with(density) { samples.maxOf { measurer.measure(it, style).size.width }.toDp() } + CELL_PADDING * 2 + 2.dp,
    )
    return remember(showTime, style, density) {
        listOf(
            // Room for the heading with its sort arrow, too.
            fit("Modified ▼", if (showTime) "2026-12-31 23:59" else "2026-12-31"),
            fit("Type ▼", *ItemKind.entries.map { ItemText.type(it) }.toTypedArray()),
            Width.Share(2f),
            fit("Ver ▼", "999"),
            fit("P ▼", "✓"),
            Width.Share(1.4f), Width.Share(2f), Width.Share(1.6f),
        )
    }
}

private val CELL_PADDING = 6.dp

/** Each column's color, by what it holds (as the TUI's). */
@Composable
private fun columnColors(): List<Color> {
    val p = palette()
    return listOf(p.date, p.type, MaterialTheme.colorScheme.onSurface, p.date, p.available, p.username, p.url, p.note)
}

@Composable
private fun RowScope.widthOf(width: Width): Modifier = when (width) {
    is Width.Fixed -> Modifier.width(width.dp)
    is Width.Share -> Modifier.weight(width.weight)
}

@Composable
private fun RowScope.Cell(text: String, width: Width, color: Color, bold: Boolean = false, end: Boolean = false, modifier: Modifier = Modifier) = Text(
    text,
    widthOf(width).then(modifier).padding(horizontal = CELL_PADDING),
    color = color, maxLines = 1, overflow = TextOverflow.Ellipsis,
    fontWeight = if (bold) FontWeight.Bold else null,
    textAlign = if (end) TextAlign.End else null,
)

/** The items, a row each; ↑ ↓ PgUp PgDn Home End choose, a click too (a double click reveals). */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
private fun ItemTable(gui: Gui, list: ListState, showTime: Boolean, modifier: Modifier, focused: (Boolean) -> Unit) {
    val scroll = rememberLazyListState()
    val focus = remember { FocusRequester() }
    val items = list.items
    val selected = list.selectedIndex
    val dragged by gui.columnWidths.collectAsState()
    val widths = widths(showTime).mapIndexed { i, w -> dragged[i]?.takeIf { i != ListColumns.names.lastIndex }?.let { Width.Fixed(it.dp) } ?: w }
    /** Each heading's width as laid out (px): where a drag starts from. */
    val laidOut = remember { IntArray(ListColumns.names.size) }
    val density = LocalDensity.current
    val colors = columnColors()
    /** A row's menu open: the row, and where (in the row). */
    var context by remember { mutableStateOf<Pair<String, IntOffset>?>(null) }
    // The selection stays in sight: scrolled there at the next layout (asked, not done now: scrolling
    // at once can land in the middle of one, which Compose refuses).
    LaunchedEffect(selected) {
        if (selected >= 0) {
            val visible = scroll.layoutInfo.visibleItemsInfo.map { it.index }
            when {
                visible.isNotEmpty() && selected < visible.first() -> scroll.requestScrollToItem(selected)
                selected !in visible.dropLast(1) -> scroll.requestScrollToItem((selected - (visible.size - 2).coerceAtLeast(0)).coerceAtLeast(0).coerceAtMost(selected))
            }
        }
    }
    /** Selects the row at [index]; with [range] (Shift), marking the rows from where the range started. */
    fun select(index: Int, range: Boolean = false) {
        if (items.isEmpty()) return
        val id = items[index.coerceIn(0, items.lastIndex)].id
        val from = list.selectedId
        gui.run {
            if (range) markRange(from, id) else endRange()
            select(id)
        }
    }
    Column(
        modifier
            .focusRequester(focus)
            .onFocusChanged { focused(it.hasFocus) }
            .focusable()
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                val page = (scroll.layoutInfo.visibleItemsInfo.size - 1).coerceAtLeast(1)
                // With Shift: the rows passed marked, from where the selection was.
                val range = event.isShiftPressed
                when (event.key) {
                    ComposeKey.DirectionDown -> select(selected + 1, range)
                    ComposeKey.DirectionUp -> select(selected - 1, range)
                    ComposeKey.PageDown -> select(selected + page, range)
                    ComposeKey.PageUp -> select(selected - page, range)
                    ComposeKey.MoveHome -> select(0, range)
                    ComposeKey.MoveEnd -> select(items.lastIndex, range)
                    // Shift+F10: the selected row's menu, as a right-click on it.
                    ComposeKey.F10 -> {
                        if (!event.isShiftPressed) return@onPreviewKeyEvent false
                        items.getOrNull(selected)?.let { context = it.id to IntOffset(40, 8) }
                    }
                    else -> return@onPreviewKeyEvent false
                }
                true
            },
    ) {
        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp).padding(end = SCROLLBAR_WIDTH)) {
            // A click on a heading sorts by that column; another, the other way round (▲ ▼ say which).
            // Its right edge dragged: the column wider or narrower (a double click: as it was); the
            // last one takes what's left.
            ListColumns.names(list.date).forEachIndexed { i, name ->
                val arrow = if (i != list.sort.column) "" else if (list.sort.descending) " ▼" else " ▲"
                Box(widthOf(widths[i]).onSizeChanged { laidOut[i] = it.width }) {
                    Text(
                        name + arrow,
                        Modifier.fillMaxWidth().clickable(enabled = list.vaultOpen) { gui.run { sortBy(i) } }.padding(horizontal = CELL_PADDING),
                        color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        fontWeight = FontWeight.Bold, textAlign = if (i == ListColumns.VERSIONS) TextAlign.End else null,
                    )
                    if (i < ListColumns.names.lastIndex) {
                        var width by remember { mutableStateOf(0f) }
                        Box(
                            Modifier.align(Alignment.CenterEnd).width(8.dp).height(22.dp).testTag("edge $i")
                                .pointerHoverIcon(PointerIcon(java.awt.Cursor(java.awt.Cursor.E_RESIZE_CURSOR)))
                                .pointerInput(i) {
                                    detectHorizontalDragGestures(onDragStart = { width = laidOut[i].toFloat() }) { change, dx ->
                                        change.consume()
                                        width += dx
                                        gui.setColumnWidth(i, (width / density.density).coerceIn(MIN_COLUMN, MAX_COLUMN))
                                    }
                                }
                                .pointerInput(i) { detectTapGestures(onDoubleTap = { gui.setColumnWidth(i, null) }) },
                        ) {
                            VerticalDivider(Modifier.align(Alignment.Center).height(14.dp), color = MaterialTheme.colorScheme.outlineVariant)
                        }
                    }
                }
            }
        }
        HorizontalDivider()
        // The rows, and a scroll bar at the right (shown when they don't all fit).
        Box(Modifier.fillMaxSize()) {
        LazyColumn(state = scroll, modifier = Modifier.fillMaxSize().padding(end = SCROLLBAR_WIDTH)) {
            itemsIndexed(items, key = { _, e -> e.id }) { i, e ->
                val isSelected = i == selected
                Box {
                Row(
                    Modifier.fillMaxWidth()
                        .background(
                            when {
                                isSelected -> MaterialTheme.colorScheme.secondaryContainer
                                // Marked (Ins, Ctrl+click, Ctrl+A): tinted, to be done at once.
                                e.id in list.marked -> MaterialTheme.colorScheme.tertiaryContainer
                                else -> MaterialTheme.colorScheme.surface
                            },
                        )
                        // A right-click: the row selected, and its menu (the Item menu) where the mouse is.
                        // Ctrl+click: the row marked or unmarked (as Ins); Shift+click: the rows from
                        // the one selected (or where the range started) to this one marked.
                        .onPointerEvent(PointerEventType.Press) { event ->
                            if (event.buttons.isPrimaryPressed) {
                                val from = list.selectedId
                                when {
                                    event.keyboardModifiers.isCtrlPressed -> gui.run { toggleMark(e.id) }
                                    event.keyboardModifiers.isShiftPressed -> gui.run { markRange(from, e.id) }
                                    else -> gui.run { endRange() }
                                }
                            }
                            if (event.buttons.isSecondaryPressed) {
                                focus.requestFocus()
                                gui.run { select(e.id) }
                                context = e.id to event.changes.first().position.round()
                            }
                        }
                        .pointerInput(e.id) {
                            detectTapGestures(
                                // At once on the press: onTap would wait out the double-click time.
                                onPress = { focus.requestFocus(); gui.run { select(e.id) } },
                                onDoubleTap = { gui.command(tpm2.app.CommandId.REVEAL) },
                            )
                        }
                        .padding(vertical = 3.dp),
                ) {
                    val marked = e.id in list.marked
                    ListColumns.cells(e, showTime, list.date).forEachIndexed { c, cell ->
                        // A marked row: ▶ before its title too (the selected one's tint hides its own).
                        Cell(if (c == TITLE_COLUMN && marked) "▶ $cell" else cell, widths[c], colors[c], bold = c == TITLE_COLUMN, end = c == ListColumns.VERSIONS)
                    }
                }
                context?.takeIf { it.first == e.id }?.let { (_, at) ->
                    PointMenu(at, { context = null }, Commands.menu(MenuId.ITEM, gui.commandState()).toPointItems(gui::command))
                }
                }
            }
        }
        VerticalScrollbar(
            rememberScrollbarAdapter(scroll),
            Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(SCROLLBAR_WIDTH),
        )
        }
    }
    // The list has the focus at the start, as in the TUI.
    LaunchedEffect(list.vaultOpen) { if (list.vaultOpen) runCatching { focus.requestFocus() } }
}

private const val TITLE_COLUMN = 2

private val SCROLLBAR_WIDTH = 10.dp

/** The selected item's details, under the list: names and values in the list's colors. */
@Composable
private fun Details(list: ListState) {
    val details = ItemDetails.of(list.selected, list.emptyText)
    val p = palette()
    val onSurface = MaterialTheme.colorScheme.onSurface
    HorizontalDivider()
    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp)) {
        Text(details.heading, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        Row(Modifier.fillMaxWidth()) {
            DetailColumn(details.left, listOf(onSurface, p.username, p.url, p.note), Modifier.weight(2f), firstBold = true)
            DetailColumn(details.right, List(4) { onSurface }, Modifier.weight(1f))
        }
    }
}

@Composable
private fun DetailColumn(rows: List<Pair<String, String>>, colors: List<Color>, modifier: Modifier, firstBold: Boolean = false) = Column(modifier) {
    rows.forEachIndexed { i, (name, value) ->
        Row {
            Text(name, Modifier.width(90.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, color = colors[i], maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = if (firstBold && i == 0) FontWeight.Bold else null)
        }
    }
}

/** The last message, for a few seconds (in the F-key bar's free room, or a line of its own without it). */
@Composable
internal fun RowScope.KeyBarMessage(gui: Gui) {
    val message by gui.message.collectAsState()
    val shown = message
    LaunchedEffect(shown?.id) {
        if (shown != null) {
            delay(4000)
            gui.dismissMessage(shown.id)
        }
    }
    Text(
        shown?.text.orEmpty(), Modifier.weight(1f).padding(horizontal = 8.dp),
        color = if (shown?.error == true) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
        maxLines = 1, overflow = TextOverflow.Ellipsis,
    )
}

/**
 * The bottom line: the enabled commands with an F-key, a button each, F10 at the right end, and the
 * last message between (View › Show the F-key bar hides the keys; the message stays).
 */
@Composable
private fun KeyBar(gui: Gui, state: CommandState, keysShown: Boolean) {
    val message by gui.message.collectAsState()
    if (!keysShown && message == null) return
    HorizontalDivider()
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        val keys = if (keysShown) Commands.keyBar(state) else emptyList()
        val error = MaterialTheme.colorScheme.error
        for (key in keys.filter { it.key.n != 10 }) {
            LookButton(key.label, { gui.command(key.command) }, key = key.key.text, labelColor = if (key.danger) error else Color.Unspecified)
        }
        KeyBarMessage(gui)
        keys.firstOrNull { it.key.n == 10 }?.let { key -> LookButton(key.label, { gui.command(key.command) }, key = key.key.text) }
    }
}
