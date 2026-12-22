package tpm2.app

import tpm2.vault.ItemKind
import tpm2.vault.ListDate

/**
 * Every action of the app, once: the TUI (and later the GUI) build their menus, the F-key bar and
 * the shortcuts from [Commands], and run a command with an exhaustive `when (id)`, so a command
 * added here doesn't compile until each front end does it. See docs/gui-design.md.
 */
enum class CommandId {
    // Vault
    OPEN_VAULT, SAVE_AS, MERGE, IMPORT, SYNC_NOW, LOCK, VAULT_SETTINGS, QUIT,
    // Import ▸: from where (its submenu)
    IMPORT_BITWARDEN, IMPORT_FIREFOX, IMPORT_CHROME,

    // New: an item of each kind; NEW (F7) opens the menu, or adds the kind the list shows
    NEW, NEW_PASSWORD, NEW_CARD, NEW_SEED, NEW_FILE,

    // Item: the selected one (also its context menu)
    REVEAL, EXPORT_FILE, COPY_PASSWORD, COPY_USERNAME, EDIT, DELETE,
    // Several items at once: Ins (or Ctrl+click) toggles one, Ctrl+A all those shown
    SELECT, SELECT_ALL, SELECT_NONE,
    // The trash: shown instead of the items; restoring, deleting for good, all of it
    SHOW_TRASH, RESTORE, EMPTY_TRASH,

    // View
    SHOW_ALL, SHOW_PASSWORDS, SHOW_CARDS, SHOW_SEEDS, SHOW_FILES, NEXT_TYPE,
    SHOW_DETAILS, SHOW_TIME, SHOW_KEY_BAR,
    DATE_MODIFIED, DATE_USED, DATE_CREATED, PRIVACY,

    // Tools: the settings of this computer, a window each
    SETTINGS, GENERATOR_SETTINGS, SYNC_PLACES, SHOW_LOG,

    // Help
    HELP, ABOUT,
}

/** The menus, left to right; [right]: at the right end of the bar (Help). [mnemonic]: Alt+it opens it. */
enum class MenuId(val title: String, val mnemonic: Char, val right: Boolean = false) {
    VAULT("Vault", 'v'),
    NEW("New", 'n'),
    ITEM("Item", 'i'),
    VIEW("View", 'w'),
    TOOLS("Tools", 't'),
    HELP("Help", 'h'),
}

/** A key, as the front ends match it and show it. */
sealed class Key(val text: String) {
    data class F(val n: Int) : Key("F$n")
    data class Ctrl(val c: Char) : Key("Ctrl+${c.uppercaseChar()}")
    data object Enter : Key("Enter")
    data object Insert : Key("Ins")
    data object Delete : Key("Del")
}

/** A key that runs a command; [listOnly]: only while the list has the focus (in a field it edits). */
data class Shortcut(val key: Key, val listOnly: Boolean = false)

/** What commands depend on: whether they're enabled, ticked, and what they're called. */
data class CommandState(
    val vaultOpen: Boolean = false,
    /** The selected item's kind; `null`: nothing selected. */
    val selected: ItemKind? = null,
    /** The type the list shows; `null`: all. */
    val typeFilter: ItemKind? = null,
    /** Whether the open vault is synced. */
    val syncOn: Boolean = false,
    val showDetails: Boolean = true,
    val showTime: Boolean = false,
    /** Which date the list shows. */
    val listDate: ListDate = ListDate.MODIFIED,
    val showKeyBar: Boolean = true,
    val privacy: Boolean = true,
    /** How many items are selected (marked) for doing at once; 0: none, the commands act on [selected]. */
    val marked: Int = 0,
    /** Whether the item at the cursor is marked. */
    val selectedMarked: Boolean = false,
    /** Whether every item shown is marked. */
    val allMarked: Boolean = false,
    /** The trash is shown (Delete deletes for good there; Restore takes items out). */
    val trash: Boolean = false,
)

class Command(
    val id: CommandId,
    /** Its menu; `null`: only a shortcut (F6 cycling the types). */
    val menu: MenuId?,
    /** Commands of one menu are grouped by this; a line separates the groups. */
    val group: Int,
    private val label: (CommandState) -> String,
    val shortcuts: List<Shortcut> = emptyList(),
    /** Its name in the F-key bar (it needs an F-key then); `null`: not there. */
    private val keyBar: ((CommandState) -> String)? = null,
    val enabled: (CommandState) -> Boolean = { true },
    /** A setting it turns on and off, or a choice it makes: ticked when on; `null`: neither. */
    val checked: ((CommandState) -> Boolean)? = null,
    /** It deletes: the front ends draw it in red. */
    val danger: Boolean = false,
    /** Why it's disabled, said when its key is pressed then; `null`: nothing to say. */
    val refusal: (CommandState) -> String? = { null },
    /** The command whose submenu it's in ([menu] `null` then); see [Commands.submenu]. */
    val parent: CommandId? = null,
) {
    fun label(state: CommandState): String = label.invoke(state)

    fun keyBarLabel(state: CommandState): String? = keyBar?.invoke(state)

    /** Its F-key, if it has one. */
    val fKey: Key.F? get() = shortcuts.map { it.key }.filterIsInstance<Key.F>().firstOrNull()

    /** The shortcuts as a menu shows them, e.g. "F3  Ctrl+C". */
    val shortcutText: String get() = shortcuts.joinToString("  ") { it.key.text }
}

/** One line of a menu, as drawn. */
sealed interface MenuLine {
    data class Item(val command: Command, val label: String, val shortcut: String, val enabled: Boolean, val checked: Boolean?) : MenuLine
    data object Separator : MenuLine
}

/** One key of the F-key bar, as drawn. */
data class BarKey(val command: CommandId, val key: Key.F, val label: String, val danger: Boolean)

object Commands {
    private fun kindChoice(id: CommandId, kind: ItemKind?, label: String) = Command(
        id, MenuId.VIEW, 0, { label },
        enabled = { it.vaultOpen }, checked = { it.typeFilter == kind },
    )

    /** View › Date: which date the list shows, one ticked. */
    private fun dateChoice(id: CommandId, date: ListDate) = Command(
        id, MenuId.VIEW, 2, { "Date: " + ListColumns.dateLabel(date) }, checked = { it.listDate == date },
    )

    /** The date [id] chooses, if it's one of View › Date. */
    fun dateOf(id: CommandId): ListDate? = when (id) {
        CommandId.DATE_MODIFIED -> ListDate.MODIFIED
        CommandId.DATE_USED -> ListDate.USED
        CommandId.DATE_CREATED -> ListDate.CREATED
        else -> null
    }

    val all: List<Command> = listOf(
        Command(CommandId.OPEN_VAULT, MenuId.VAULT, 0, { "Open or change vault…" }),
        Command(CommandId.SAVE_AS, MenuId.VAULT, 0, { "Save as…" }, enabled = { it.vaultOpen }),
        Command(CommandId.MERGE, MenuId.VAULT, 1, { "Merge with vault…" }, enabled = { it.vaultOpen }),
        // A submenu: running it opens it (Commands.submenu), beside the menu.
        Command(CommandId.IMPORT, MenuId.VAULT, 1, { "Import  ▸" }, enabled = { it.vaultOpen }),
        Command(CommandId.IMPORT_BITWARDEN, null, 0, { "Bitwarden…" }, enabled = { it.vaultOpen }, parent = CommandId.IMPORT),
        Command(CommandId.IMPORT_FIREFOX, null, 0, { "Firefox…" }, enabled = { it.vaultOpen }, parent = CommandId.IMPORT),
        Command(CommandId.IMPORT_CHROME, null, 0, { "Chrome, Edge, Brave…" }, enabled = { it.vaultOpen }, parent = CommandId.IMPORT),
        Command(CommandId.SYNC_NOW, MenuId.VAULT, 1, { "Sync now" }, enabled = { it.vaultOpen && it.syncOn }),
        Command(CommandId.LOCK, MenuId.VAULT, 2, { "Lock" }, enabled = { it.vaultOpen }),
        Command(CommandId.VAULT_SETTINGS, MenuId.VAULT, 2, { "Vault settings…" }, enabled = { it.vaultOpen }),
        Command(
            CommandId.QUIT, MenuId.VAULT, 3, { "Quit" },
            listOf(Shortcut(Key.F(10)), Shortcut(Key.Ctrl('q'))), keyBar = { "Quit" },
        ),

        // Not on the key bar: it isn't about the selected item (the bar's keys are); the New menu has it.
        Command(
            CommandId.NEW, null, 0, { "New…" }, listOf(Shortcut(Key.F(7))),
            enabled = { it.vaultOpen },
        ),
        Command(CommandId.NEW_PASSWORD, MenuId.NEW, 0, { "Password…" }, enabled = { it.vaultOpen }),
        Command(CommandId.NEW_CARD, MenuId.NEW, 0, { "Card…" }, enabled = { it.vaultOpen }),
        Command(CommandId.NEW_SEED, MenuId.NEW, 0, { "Seed…" }, enabled = { it.vaultOpen }),
        Command(CommandId.NEW_FILE, MenuId.NEW, 0, { "File…" }, enabled = { it.vaultOpen }),

        Command(
            CommandId.REVEAL, MenuId.ITEM, 0, { if (it.selected == ItemKind.FILE) "Open" else "Reveal" },
            listOf(Shortcut(Key.F(2)), Shortcut(Key.Enter, listOnly = true)),
            keyBar = { if (it.selected == ItemKind.FILE) "Open" else "Reveal" },
            enabled = { it.selected != null && it.marked == 0 },
        ),
        // A file decrypted to a file (View shows it as text, in memory only).
        Command(CommandId.EXPORT_FILE, MenuId.ITEM, 0, { "Export…" }, enabled = { it.selected == ItemKind.FILE && it.marked == 0 }),
        Command(
            CommandId.COPY_PASSWORD, MenuId.ITEM, 0, { if (it.selected == ItemKind.CARD) "Copy number" else "Copy password" },
            listOf(Shortcut(Key.F(3)), Shortcut(Key.Ctrl('c'), listOnly = true)),
            keyBar = { if (it.selected == ItemKind.CARD) "Copy number" else "Copy password" },
            enabled = { (it.selected == ItemKind.LOGIN || it.selected == ItemKind.CARD) && it.marked == 0 && !it.trash },
            refusal = { if (it.selected == ItemKind.SEED) "Seeds aren't copied: F2 shows the words to write down." else null },
        ),
        // A password's username (not secret: no Trezor), as KeePassXC's Ctrl+B. F5 is Restore in the trash (no copying there).
        Command(
            CommandId.COPY_USERNAME, MenuId.ITEM, 0, { "Copy username" }, listOf(Shortcut(Key.F(5)), Shortcut(Key.Ctrl('b'), listOnly = true)),
            keyBar = { "Copy user" },
            enabled = { it.selected == ItemKind.LOGIN && it.marked == 0 && !it.trash },
        ),
        Command(
            CommandId.EDIT, MenuId.ITEM, 1, { "Edit…" }, listOf(Shortcut(Key.F(4))), keyBar = { "Edit" },
            enabled = { it.selected != null && it.marked == 0 && !it.trash },
        ),
        // To the trash; in the trash, for good (asking first).
        Command(
            CommandId.DELETE, MenuId.ITEM, 1,
            { (if (it.trash) "Delete for good" else "Trash") + (if (it.marked > 0) " ${itemsText(it.marked)}" else "") + if (it.trash) "…" else "" },
            listOf(Shortcut(Key.F(8)), Shortcut(Key.Delete, listOnly = true)),
            keyBar = { (if (it.trash) "Delete for good" else "Trash") + if (it.marked > 0) " ${itemsText(it.marked)}" else "" },
            enabled = { it.selected != null || it.marked > 0 }, danger = true,
        ),
        Command(
            CommandId.RESTORE, MenuId.ITEM, 1, { "Restore" + if (it.marked > 0) " ${itemsText(it.marked)}" else "" },
            listOf(Shortcut(Key.F(5))), keyBar = { "Restore" + if (it.marked > 0) " ${itemsText(it.marked)}" else "" },
            enabled = { it.trash && (it.selected != null || it.marked > 0) },
        ),
        Command(
            CommandId.EMPTY_TRASH, MenuId.ITEM, 1, { "Delete all in the trash…" }, enabled = { it.trash && it.selected != null }, danger = true,
        ),
        Command(
            CommandId.SELECT, MenuId.ITEM, 2, { if (it.selectedMarked) "Unselect" else "Select" }, listOf(Shortcut(Key.Insert, listOnly = true)),
            enabled = { it.selected != null },
        ),
        Command(
            CommandId.SELECT_ALL, MenuId.ITEM, 2, { "Select all shown" }, listOf(Shortcut(Key.Ctrl('a'), listOnly = true)),
            enabled = { it.vaultOpen }, // all marked already: Ctrl+A unmarks them
        ),
        Command(CommandId.SELECT_NONE, MenuId.ITEM, 2, { "Select none" }, enabled = { it.marked > 0 }),

        kindChoice(CommandId.SHOW_ALL, null, "All items"),
        kindChoice(CommandId.SHOW_PASSWORDS, ItemKind.LOGIN, "Passwords"),
        kindChoice(CommandId.SHOW_CARDS, ItemKind.CARD, "Cards"),
        kindChoice(CommandId.SHOW_SEEDS, ItemKind.SEED, "Seeds"),
        kindChoice(CommandId.SHOW_FILES, ItemKind.FILE, "Files"),
        Command(CommandId.NEXT_TYPE, null, 0, { "Next type" }, listOf(Shortcut(Key.F(6))), enabled = { it.vaultOpen }),
        Command(CommandId.SHOW_TRASH, MenuId.VIEW, 0, { "Show trash" }, enabled = { it.vaultOpen }, checked = { it.trash }),
        Command(CommandId.SHOW_DETAILS, MenuId.VIEW, 1, { "Show details" }, checked = { it.showDetails }),
        Command(CommandId.SHOW_TIME, MenuId.VIEW, 1, { "Show the time" }, checked = { it.showTime }),
        Command(CommandId.SHOW_KEY_BAR, MenuId.VIEW, 1, { "Show the F-key bar" }, checked = { it.showKeyBar }),
        dateChoice(CommandId.DATE_MODIFIED, ListDate.MODIFIED),
        dateChoice(CommandId.DATE_USED, ListDate.USED),
        dateChoice(CommandId.DATE_CREATED, ListDate.CREATED),
        Command(CommandId.PRIVACY, MenuId.VIEW, 3, { "Privacy mode" }, checked = { it.privacy }),

        Command(CommandId.SETTINGS, MenuId.TOOLS, 0, { "This computer…" }, listOf(Shortcut(Key.F(9)))),
        Command(CommandId.GENERATOR_SETTINGS, MenuId.TOOLS, 0, { "Password generator…" }),
        Command(CommandId.SYNC_PLACES, MenuId.TOOLS, 0, { "Sync places…" }),
        Command(CommandId.SHOW_LOG, MenuId.TOOLS, 1, { "Show the log" }),

        Command(CommandId.HELP, MenuId.HELP, 0, { "Keys and search" }, listOf(Shortcut(Key.F(1)))),
        Command(CommandId.ABOUT, MenuId.HELP, 1, { "About" }),
    )

    fun get(id: CommandId): Command = all.first { it.id == id }

    /** The lines of [menu]: its commands in order, a separator between groups. */
    fun menu(menu: MenuId, state: CommandState): List<MenuLine> {
        val lines = mutableListOf<MenuLine>()
        var group: Int? = null
        // Items marked: the item menu (a row's right-click menu too) is what's done to all of them.
        // The trash's own commands only while it's shown.
        val shown = all.filter {
            it.menu == menu && (menu != MenuId.ITEM || state.marked == 0 || it.id in FOR_MARKED) && (state.trash || it.id !in TRASH_ONLY) &&
                (it.id != CommandId.EXPORT_FILE || state.selected == ItemKind.FILE) // only for a file
        }
        for (c in shown) {
            if (group != null && c.group != group) lines += MenuLine.Separator
            group = c.group
            lines += MenuLine.Item(c, c.label(state), c.shortcutText, c.enabled(state), c.checked?.invoke(state))
        }
        return lines
    }

    /** The submenu of [parent] (Import ▸): its commands in order. */
    fun submenu(parent: CommandId, state: CommandState): List<MenuLine> =
        all.filter { it.parent == parent }.map { c -> MenuLine.Item(c, c.label(state), c.shortcutText, c.enabled(state), c.checked?.invoke(state)) }

    /** Whether [id] opens a submenu (instead of running). */
    fun hasSubmenu(id: CommandId): Boolean = all.any { it.parent == id }

    /** The import source a command of Import ▸ imports from; `null`: it isn't one. */
    fun importSource(id: CommandId): ImportSource? = when (id) {
        CommandId.IMPORT_BITWARDEN -> ImportSource.BITWARDEN
        CommandId.IMPORT_FIREFOX -> ImportSource.FIREFOX
        CommandId.IMPORT_CHROME -> ImportSource.CHROME
        else -> null
    }

    /** The F-key bar: the enabled commands that have a place there, by F-key. */
    fun keyBar(state: CommandState): List<BarKey> = all
        .filter { it.enabled(state) }
        .mapNotNull { c -> c.keyBarLabel(state)?.let { label -> c.fKey?.let { BarKey(c.id, it, label, c.danger) } } }
        .sortedBy { it.key.n }

    /** What the item menu offers while items are marked. */
    private val FOR_MARKED = setOf(CommandId.DELETE, CommandId.RESTORE, CommandId.EMPTY_TRASH, CommandId.SELECT_ALL, CommandId.SELECT_NONE)

    /** Commands of the trash, in the menus only while it's shown. */
    private val TRASH_ONLY = setOf(CommandId.RESTORE, CommandId.EMPTY_TRASH)

    /** "1 item", "3 items". */
    fun itemsText(n: Int) = if (n == 1) "1 item" else "$n items"

    /** Why [key] does nothing now, if its command says (e.g. Ctrl+C on a seed); [inList] as for [forKey]. */
    fun refusal(key: Key, state: CommandState, inList: Boolean): String? =
        all.firstOrNull { c -> !c.enabled(state) && c.shortcuts.any { it.key == key && (inList || !it.listOnly) } }?.refusal?.invoke(state)

    /** The enabled command [key] runs; [inList]: the list has the focus. */
    fun forKey(key: Key, state: CommandState, inList: Boolean): CommandId? =
        all.firstOrNull { c -> c.enabled(state) && c.shortcuts.any { it.key == key && (inList || !it.listOnly) } }?.id
}

/** Where Vault › Import ▸ imports from: its name, the chooser's title, and how to get the export there. */
enum class ImportSource(val title: String, val hint: String) {
    BITWARDEN("Bitwarden", "In Bitwarden: File › Export vault, as .json (not the encrypted one) or .csv."),
    FIREFOX("Firefox", "In Firefox: about:logins › ⋯ › Export passwords… (a .csv)."),
    CHROME("Chrome", "In Chrome (Edge, Brave): Google Password Manager › Settings › Export passwords (a .csv)."),
}
