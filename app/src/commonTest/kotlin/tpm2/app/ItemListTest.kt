package tpm2.app

import tpm2.vault.Entry
import tpm2.vault.FileEntry
import tpm2.vault.ItemKind
import tpm2.vault.ListDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ItemListTest {
    private fun entry(id: String, title: String, modified: Long, kind: ItemKind = ItemKind.LOGIN) =
        Entry(id, title, "me", "", "", 0, modified, kind = kind)

    private val github = entry("g", "GitHub", 30)
    private val bank = entry("b", "Bank", 20)
    private val visa = entry("v", "Visa", 40, ItemKind.CARD)
    private val scan = FileEntry("f", "scan.pdf", 1536, "", 10).asItem()
    private val all = listOf(github, bank, visa, scan)

    @Test
    fun newestFirstWithTheFirstSelected() {
        val list = ItemList.of(true, all, "", null, null)
        assertEquals(listOf("Visa", "GitHub", "Bank", "scan.pdf"), list.items.map { it.title })
        assertEquals("v", list.selectedId)
        assertEquals("4 of 4", list.countText)
        assertEquals("1.5 kB", scan.fields[FILE_SIZE_FIELD])
        assertEquals(ItemKind.FILE, scan.kind)
    }

    @Test
    fun theDateCanBeWhenLastUsedOrCreated() {
        // Bank read (copied, revealed) after everything else changed: on top; never read: when changed.
        val read = bank.copy(readAt = 50, created = 1)
        val items = listOf(github.copy(created = 5), read, visa.copy(created = 3), scan)
        assertEquals(listOf("Visa", "GitHub", "Bank", "scan.pdf"), ItemList.of(true, items, "", null, null).items.map { it.title }, "by change")
        val byUse = ItemList.of(true, items, "", null, null, date = ListDate.USED)
        assertEquals(ListDate.USED, byUse.date)
        assertEquals(listOf("Bank", "Visa", "GitHub", "scan.pdf"), byUse.items.map { it.title })
        // Created: a file's is when it was added (10).
        assertEquals(listOf("scan.pdf", "GitHub", "Visa", "Bank"), ItemList.of(true, items, "", null, null, date = ListDate.CREATED).items.map { it.title })
        assertEquals(listOf("Modified", "Used", "Created"), ListDate.entries.map { ListColumns.names(it).first() })
        assertEquals(formatDate(50), ListColumns.cells(read, showTime = false, ListDate.USED).first())
        assertEquals(formatDate(1), ListColumns.cells(read, showTime = false, ListDate.CREATED).first())
        assertEquals(formatDate(20), ListColumns.cells(read, showTime = false).first())
        // Oldest first, a click on the heading: by use too.
        assertEquals(listOf("scan.pdf", "GitHub", "Visa", "Bank"), ItemList.of(true, items, "", null, null, sort = ListSort(0, false), date = ListDate.USED).items.map { it.title })
    }

    @Test
    fun theSearchAndTheTypeNarrowItAndTheSelectionStaysWhileShown() {
        val logins = ItemList.of(true, all, "", ItemKind.LOGIN, "b")
        assertEquals(listOf("GitHub", "Bank"), logins.items.map { it.title })
        assertEquals("b", logins.selectedId, "still shown: kept")
        assertEquals("2 of 2", logins.countText)
        val searched = ItemList.of(true, all, "github", ItemKind.LOGIN, "b")
        assertEquals(listOf("GitHub"), searched.items.map { it.title })
        assertEquals("g", searched.selectedId, "hidden: the first instead")
        assertEquals("1 of 2", searched.countText)
        val none = ItemList.of(true, all, "nothing", null, "g")
        assertNull(none.selectedId)
        assertEquals("Nothing selected.", none.emptyText)
    }

    @Test
    fun aClickOnAHeadingSortsByItAndASecondTheOtherWay() {
        val title = ListSort().next(2)
        assertEquals(ListSort(2, descending = false), title, "text: A to Z first")
        assertEquals(listOf("Bank", "GitHub", "scan.pdf", "Visa"), ItemList.of(true, all, "", null, null, sort = title).items.map { it.title })
        assertEquals(listOf("Visa", "scan.pdf", "GitHub", "Bank"), ItemList.of(true, all, "", null, null, sort = title.next(2)).items.map { it.title })
        // The date: newest first on the first click (as by default); a second click: oldest first.
        assertEquals(ListSort(0, descending = true), title.next(0))
        assertEquals(listOf("scan.pdf", "Bank", "GitHub", "Visa"), ItemList.of(true, all, "", null, null, sort = ListSort(0, false)).items.map { it.title })
        // Empty cells last, either way: only the file has no username.
        val byUser = ItemList.of(true, all, "", null, null, sort = ListSort(5, descending = true)).items
        assertEquals("scan.pdf", byUser.last().title)
    }

    @Test
    fun marksStayOnlyOnWhatsShown() {
        val list = ItemList.of(true, all, "", null, null, marked = setOf("g", "v"))
        assertEquals(setOf("g", "v"), list.marked)
        // A search hides Visa: its mark goes (nothing hidden is deleted unseen).
        assertEquals(setOf("g"), ItemList.of(true, all, "github", null, null, marked = setOf("g", "v")).marked)
    }

    @Test
    fun aSecondSearchAddsItsMatches() {
        val either = ItemList.of(true, all, "github", null, null, orSearch = "type:card")
        assertEquals(listOf("Visa", "GitHub"), either.items.map { it.title }, "either one's matches, once each")
        assertEquals(listOf("GitHub"), ItemList.of(true, all, "github", null, null, orSearch = "  ").items.map { it.title }, "an empty second: just the first")
        assertEquals(listOf("Bank"), ItemList.of(true, all, "", null, null, orSearch = "bank").items.map { it.title }, "an empty first: just the second")
        assertEquals("type:card", either.orSearch)
        assertTrue(ItemList.of(true, all, "github", null, null, orSearch = "nosuchfield:x").searchError != null, "either can't be read: said")
    }

    @Test
    fun aSearchThatCantBeReadSaysWhy() {
        val list = ItemList.of(true, all, "nosuchfield:x", null, "g")
        assertTrue(list.items.isEmpty())
        assertEquals(list.searchError, list.countText)
        assertTrue(!list.searchError.isNullOrEmpty())
    }

    @Test
    fun emptyTextsSayWhatToDo() {
        assertEquals("", ItemList.of(false, all, "", null, null).countText)
        assertTrue("No vault open" in ItemList.of(false, all, "", null, null).emptyText)
        assertTrue("The vault is empty" in ItemList.of(true, emptyList(), "", null, null).emptyText)
        assertEquals("No cards yet. Press F7 to add one, F6 to see the others.", ItemList.of(true, listOf(github), "", ItemKind.CARD, null).emptyText)
    }

    @Test
    fun sizesForPeople() {
        assertEquals(listOf("512 B", "1.0 kB", "1.5 MB", "2.0 GB"), listOf(512L, 1024L, 1572864L, 2147483648L).map(::formatSize))
    }
}
