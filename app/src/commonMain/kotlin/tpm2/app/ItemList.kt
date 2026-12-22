package tpm2.app

import tpm2.vault.Entry
import tpm2.vault.EntryQuery
import tpm2.vault.FileEntry
import tpm2.vault.ItemKind
import tpm2.vault.ListDate
import kotlin.math.roundToLong

/** The list as the front ends show it: what's in it, why it's empty, what's selected. */
data class ListState(
    val vaultOpen: Boolean = false,
    /** The items shown: the matches of the search among the type shown, newest first. */
    val items: List<Entry> = emptyList(),
    /** How many items there are of the type shown (the search left aside). */
    val total: Int = 0,
    val search: String = "",
    /** A second search, its matches added ("or"); `null`: none (one search field). */
    val orSearch: String? = null,
    /** Why the search can't be read (e.g. an unknown field); nothing is shown then. */
    val searchError: String? = null,
    /** The type shown; `null`: all. */
    val typeFilter: ItemKind? = null,
    val selectedId: String? = null,
    /** The order: newest first, or by a column (a click on its heading). */
    val sort: ListSort = ListSort(),
    /** Items marked to be done at once (deleted), of those shown; empty: none. */
    val marked: Set<String> = emptySet(),
    /** The trash shown instead of the items (View › Show trash). */
    val trash: Boolean = false,
    /** Which date the first column shows (and sorts by). */
    val date: ListDate = ListDate.MODIFIED,
) {
    val selected: Entry? get() = items.find { it.id == selectedId }

    /** Where the selected item is in [items]; -1 if nothing is selected. */
    val selectedIndex: Int get() = items.indexOfFirst { it.id == selectedId }

    /** "3 of 12", or the search's error; empty with no vault open. */
    val countText: String get() = when {
        !vaultOpen -> ""
        searchError != null -> searchError
        else -> "${items.size} of $total"
    }

    /** Something is searched for (in either field). */
    val searching: Boolean get() = search.isNotBlank() || !orSearch.isNullOrBlank()

    /** What to say where the details go when nothing is selected. */
    val emptyText: String get() = when {
        !vaultOpen -> "No vault open: Vault › Open or change vault (Alt+V, O) opens one."
        trash && items.isEmpty() && !searching -> "The trash is empty. Deleted items wait here until deleted for good."
        items.isEmpty() && !searching && typeFilter == null -> "The vault is empty. Press F7 to add an item."
        items.isEmpty() && !searching -> "No ${typeFilter!!.plural.lowercase()} yet. Press F7 to add one, F6 to see the others."
        else -> "Nothing selected."
    }
}

/** The order of the list: the most recently changed first, then by title. */
val NEWEST_FIRST: Comparator<Entry> = compareByDescending<Entry> { it.modified }.thenBy { it.title.lowercase() }

/** A file's field holding its size as shown ("1.5 MB"), when it's a row of the list. */
const val FILE_SIZE_FIELD = "size"

/** A file's field holding the SHA-256 of its content (hex), when it's a row of the list; absent: not known. */
const val FILE_SHA_FIELD = "sha256"

/** A file as a row of the list: an entry of kind [ItemKind.FILE], its size in [FILE_SIZE_FIELD], its checksum in [FILE_SHA_FIELD]. */
fun FileEntry.asItem(): Entry = Entry(
    id, name, "", "", publicNote, added, added, versions = 0, kind = ItemKind.FILE,
    fields = mapOf(FILE_SIZE_FIELD to formatSize(size)) + listOfNotNull(sha256?.let { FILE_SHA_FIELD to it }), trashed = trashed,
)

/** A size for people: "512 B", "1.5 kB", "3.2 MB", "1.0 GB". */
fun formatSize(bytes: Long): String {
    fun tenths(value: Double): String = (value * 10).roundToLong().let { "${it / 10}.${it % 10}" }
    return when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "${tenths(bytes / 1024.0)} kB"
        bytes < 1024L * 1024 * 1024 -> "${tenths(bytes / (1024.0 * 1024))} MB"
        else -> "${tenths(bytes / (1024.0 * 1024 * 1024))} GB"
    }
}

/**
 * How the search matches (Settings › This computer): [wholeWords] only (`git` doesn't find
 * `github`), and in the items' previous versions too ([history]).
 */
data class SearchOptions(val wholeWords: Boolean = true, val history: Boolean = false)

/** The list's rules: which items show, in what order, and which is selected. */
internal object ItemList {
    /** The list for [items] (all the vault's, files as items), keeping the selection if it's still shown. */
    fun of(
        vaultOpen: Boolean, items: List<Entry>, search: String, typeFilter: ItemKind?, selectedId: String?,
        orSearch: String? = null, sort: ListSort = ListSort(), marked: Set<String> = emptySet(), trash: Boolean = false,
        options: SearchOptions = SearchOptions(), older: (Entry) -> List<tpm2.vault.Version> = { emptyList() },
        date: ListDate = ListDate.MODIFIED,
    ): ListState {
        if (!vaultOpen) return ListState(search = search, orSearch = orSearch, typeFilter = typeFilter, sort = sort, trash = trash, date = date)
        // The trash, or everything else: what's in the trash shows nowhere else, search included.
        val ofType = items.filter { it.trashed == trash && (typeFilter == null || it.kind == typeFilter) }
        // Each search that's filled in; an item shows if it matches any ("or"). None: all show.
        val queries = try {
            listOfNotNull(search, orSearch).filter { it.isNotBlank() }.map { EntryQuery.parse(it, wholeWords = options.wholeWords) }
        } catch (e: IllegalArgumentException) {
            return ListState(true, emptyList(), ofType.size, search, orSearch, e.message ?: "Can't read the search", typeFilter, null, sort, trash = trash, date = date)
        }
        // Previous versions too, if asked (Settings › This computer): got only when there's a search.
        val shown = ofType.filter { e ->
            if (queries.isEmpty()) return@filter true
            val versions = if (options.history && e.versions > 1) older(e) else emptyList()
            queries.any { it.matches(e, versions) }
        }.sortedWith(ListColumns.order(sort.column, sort.descending, date))
        // The selection stays if it's still shown; else the first item.
        val selected = selectedId?.takeIf { id -> shown.any { it.id == id } } ?: shown.firstOrNull()?.id
        // Marks stay only on what's shown: nothing hidden is done along unseen.
        return ListState(true, shown, ofType.size, search, orSearch, null, typeFilter, selected, sort, marked.filterTo(mutableSetOf()) { id -> shown.any { it.id == id } }, trash, date)
    }
}
