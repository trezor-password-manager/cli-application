package tpm2.app

import tpm2.vault.ItemKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CommandsTest {
    private val open = CommandState(vaultOpen = true, selected = ItemKind.LOGIN)

    @Test
    fun everyCommandIsDefinedOnceAndNoKeyRunsTwo() {
        assertEquals(CommandId.entries.toSet(), Commands.all.map { it.id }.toSet())
        assertEquals(Commands.all.size, Commands.all.map { it.id }.toSet().size)
        // F5 is shared: Restore in the trash, Copy username out of it (never both enabled).
        val keys = Commands.all.flatMap { c -> c.shortcuts.map { it.key } }.filter { it != Key.F(5) }
        assertEquals(keys.size, keys.toSet().size, "a key runs one command: $keys")
        assertEquals(
            setOf(CommandId.RESTORE, CommandId.COPY_USERNAME),
            Commands.all.filter { c -> c.shortcuts.any { it.key == Key.F(5) } }.map { it.id }.toSet(),
        )
        for (trash in listOf(false, true)) {
            val state = CommandState(vaultOpen = true, selected = ItemKind.LOGIN, trash = trash)
            assertEquals(1, Commands.all.count { c -> c.enabled(state) && c.shortcuts.any { it.key == Key.F(5) } })
        }
    }

    @Test
    fun menusAreGroupedAndFollowTheState() {
        val item = Commands.menu(MenuId.ITEM, open)
        assertEquals(
            listOf("Reveal", "Copy password", "Copy username", null, "Edit…", "Trash", null, "Select", "Select all shown", "Select none"),
            item.map { (it as? MenuLine.Item)?.label },
        )
        // Items marked: the menu (a row's right-click menu too) is what's done to all of them.
        val marked = Commands.menu(MenuId.ITEM, open.copy(marked = 3, allMarked = true))
        assertEquals(listOf("Trash 3 items", "Select all shown", "Select none"), marked.filterIsInstance<MenuLine.Item>().map { it.label })
        // The trash: Delete is for good there (asking first); Restore, and all of it at once.
        val trash = Commands.menu(MenuId.ITEM, open.copy(trash = true)).filterIsInstance<MenuLine.Item>().map { it.label }
        assertTrue("Delete for good…" in trash && "Restore" in trash && "Delete all in the trash…" in trash, trash.toString())
        assertTrue(Commands.menu(MenuId.VIEW, open).filterIsInstance<MenuLine.Item>().any { it.label == "Show trash" })
        // View › Date: one of three, ticked.
        val dates = Commands.menu(MenuId.VIEW, open.copy(listDate = tpm2.vault.ListDate.USED)).filterIsInstance<MenuLine.Item>().filter { it.label.startsWith("Date: ") }
        assertEquals(listOf("Date: last modified" to false, "Date: last used" to true, "Date: created" to false), dates.map { it.label to it.checked })
        assertEquals(listOf("Trash 3 items"), Commands.keyBar(open.copy(marked = 3)).filter { it.label.startsWith("Trash") }.map { it.label })
        assertTrue(Commands.keyBar(open.copy(marked = 3)).none { it.label == "Reveal" }, "the others wait till none is marked")
        val copy = item.filterIsInstance<MenuLine.Item>().single { it.command.id == CommandId.COPY_PASSWORD }
        assertEquals("F3  Ctrl+C", copy.shortcut)
        // A seed isn't copied; a file is exported.
        assertFalse(Commands.menu(MenuId.ITEM, open.copy(selected = ItemKind.SEED)).filterIsInstance<MenuLine.Item>().single { it.command.id == CommandId.COPY_PASSWORD }.enabled)
        // Import ▸: a submenu of where from.
        assertTrue(Commands.hasSubmenu(CommandId.IMPORT))
        assertEquals(listOf("Bitwarden…", "Firefox…", "Chrome, Edge, Brave…"), Commands.submenu(CommandId.IMPORT, open).filterIsInstance<MenuLine.Item>().map { it.label })
        assertEquals(ImportSource.FIREFOX, Commands.importSource(CommandId.IMPORT_FIREFOX))
        assertTrue(Commands.menu(MenuId.VAULT, open).filterIsInstance<MenuLine.Item>().none { it.command.parent != null }, "not in the menu itself")
        val fileMenu = Commands.menu(MenuId.ITEM, open.copy(selected = ItemKind.FILE)).filterIsInstance<MenuLine.Item>()
        assertEquals(listOf("Open", "Export…"), fileMenu.take(2).map { it.label })
        assertTrue(fileMenu[1].enabled)
        assertTrue(Commands.menu(MenuId.ITEM, open.copy(selected = ItemKind.LOGIN)).filterIsInstance<MenuLine.Item>().none { it.command.id == CommandId.EXPORT_FILE }, "only for a file")
        // View: the type shown is ticked, the settings show whether they're on.
        val view = Commands.menu(MenuId.VIEW, open.copy(typeFilter = ItemKind.CARD, showKeyBar = false)).filterIsInstance<MenuLine.Item>()
        assertEquals(listOf("Cards"), view.filter { it.checked == true && it.command.id.name.startsWith("SHOW_") && it.command.group == 0 }.map { it.label })
        assertEquals(false, view.single { it.command.id == CommandId.SHOW_KEY_BAR }.checked)
        assertNull(Commands.menu(MenuId.VAULT, open).filterIsInstance<MenuLine.Item>().first().checked, "not a setting")
    }

    @Test
    fun newIsAMenuOfItsOwnAndTheSettingsAreWindowsInTools() {
        assertEquals(listOf("Password…", "Card…", "Seed…", "File…"), Commands.menu(MenuId.NEW, open).map { (it as MenuLine.Item).label })
        assertEquals(listOf("This computer…", "Password generator…", "Sync places…", "-", "Show the log"), Commands.menu(MenuId.TOOLS, open).map { (it as? MenuLine.Item)?.label ?: "-" })
        assertEquals(listOf(MenuId.VAULT, MenuId.NEW, MenuId.ITEM, MenuId.VIEW, MenuId.TOOLS, MenuId.HELP), MenuId.entries)
        assertEquals(CommandId.NEW, Commands.forKey(Key.F(7), open, inList = false))
    }

    @Test
    fun theKeyBarHasTheEnabledCommandsByFKey() {
        assertEquals(
            listOf("F2 Reveal", "F3 Copy password", "F4 Edit", "F5 Copy user", "F8 Trash", "F10 Quit"),
            Commands.keyBar(open).map { "${it.key.text} ${it.label}" },
        )
        assertTrue(Commands.keyBar(open).single { it.command == CommandId.DELETE }.danger)
        assertEquals(listOf("F10 Quit"), Commands.keyBar(CommandState()).map { "${it.key.text} ${it.label}" }, "no vault open")
    }

    @Test
    fun keysFindTheirCommandWhereTheyApply() {
        assertEquals(CommandId.EDIT, Commands.forKey(Key.F(4), open, inList = false))
        // F5: the username, but Restore in the trash.
        assertEquals(CommandId.COPY_USERNAME, Commands.forKey(Key.F(5), open, inList = false))
        assertEquals(CommandId.RESTORE, Commands.forKey(Key.F(5), open.copy(trash = true), inList = false))
        assertEquals(CommandId.COPY_PASSWORD, Commands.forKey(Key.Ctrl('c'), open, inList = true))
        assertNull(Commands.forKey(Key.Ctrl('c'), open, inList = false), "in a field Ctrl+C copies its text")
        assertNull(Commands.forKey(Key.Delete, open, inList = false))
        assertNull(Commands.forKey(Key.F(4), CommandState(vaultOpen = true), inList = true), "nothing selected")
        assertEquals(CommandId.QUIT, Commands.forKey(Key.Ctrl('q'), CommandState(), inList = false))
    }
}
