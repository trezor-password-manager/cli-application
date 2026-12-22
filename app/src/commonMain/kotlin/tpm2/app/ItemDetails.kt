package tpm2.app

import tpm2.vault.Entry
import tpm2.vault.ItemKind
import tpm2.vault.ListDate

/** A date as the lists show it (2026-12-14), in this computer's time zone. */
expect fun formatDate(millis: Long): String

/** A date and time to the minute (2026-12-14 09:38), in this computer's time zone. */
expect fun formatTime(millis: Long): String

/**
 * What the details under the list show of the selected item: [heading] names its kind (Password,
 * Card, Seed, File; Item if nothing's selected), then two columns of rows, each a name and a value
 * (a name may be empty: a gap). The first left row is the title (or, with nothing selected, what to
 * do). The same rows for each kind, so a front end can lay them out once.
 */
data class ItemDetails(
    val heading: String,
    val left: List<Pair<String, String>>,
    val right: List<Pair<String, String>>,
) {
    companion object {
        /** [e]'s details; with nothing selected, [emptyText] (from [ListState.emptyText]) where the title goes. */
        fun of(e: Entry?, emptyText: String): ItemDetails {
            val kind = e?.kind
            val names = when (kind) {
                ItemKind.CARD -> listOf("Title", "Holder", "Card", "Note")
                ItemKind.SEED -> listOf("Title", "Wallet", "Seed", "Note")
                ItemKind.FILE -> listOf("Title", "SHA-256", "Size", "Note")
                else -> listOf("Title", "Username", "URL", "Note")
            }
            val values = listOf(
                e?.title ?: emptyText,
                if (kind == ItemKind.FILE) e.fields[FILE_SHA_FIELD] ?: "not known" else e?.let(ItemText::who).orEmpty(),
                e?.let(ItemText::detail).orEmpty(),
                e?.publicNote?.lines()?.joinToString(" ").orEmpty(),
            )
            val right = if (kind == ItemKind.FILE) {
                listOf("Added" to formatTime(e.modified), "" to "", "" to "", "" to "")
            } else {
                listOf(
                    "Modified" to e?.let { formatTime(it.modified) }.orEmpty(),
                    "Versions" to e?.let { if (it.versions == 1) "1" else "${it.versions} (F2 shows them)" }.orEmpty(),
                    "Protected" to when (e?.protected) { null -> ""; true -> "yes"; false -> "no" },
                    "Last read" to e?.let { if (it.readAt == 0L) "not recorded" else formatTime(it.readAt) }.orEmpty(),
                )
            }
            return ItemDetails(kind?.title ?: "Item", names.zip(values), right)
        }
    }
}

/** The list's columns, left to right, and what an item shows in each. */
object ListColumns {
    val names = listOf("Modified", "Type", "Title", "Ver", "P", "Username", "URL, details", "Note")

    /** The headings, the date's named after what it shows. */
    fun names(date: ListDate): List<String> = listOf(heading(date)) + names.drop(1)

    private fun heading(date: ListDate) = when (date) {
        ListDate.MODIFIED -> "Modified"
        ListDate.USED -> "Used"
        ListDate.CREATED -> "Created"
    }

    /** What a choice of the date is called (Tools › This computer › Date to show). */
    fun dateLabel(date: ListDate) = when (date) {
        ListDate.MODIFIED -> "last modified"
        ListDate.USED -> "last used"
        ListDate.CREATED -> "created"
    }

    /** When [e] was last used: revealed, copied or filled in (see [Entry.readAt]), or changed, whichever is later. */
    fun used(e: Entry): Long = maxOf(e.readAt, e.modified)

    /** [e]'s date as the list shows it ([date]); a file's is when it was added, whichever. */
    fun dateOf(e: Entry, date: ListDate): Long = when (date) {
        ListDate.MODIFIED -> e.modified
        ListDate.USED -> used(e)
        ListDate.CREATED -> if (e.kind == ItemKind.FILE) e.modified else e.created
    }

    /** The version count's column and the protection's (P), by index (a front end may align or color them). */
    const val VERSIONS = 3
    const val PROTECTED = 4

    /** [e]'s cells; [showTime]: the time too, not just the day; [date]: which date (Settings › This computer). */
    fun cells(e: Entry, showTime: Boolean, date: ListDate = ListDate.MODIFIED): List<String> = listOf(
        dateOf(e, date).let { if (showTime) formatTime(it) else formatDate(it) },
        ItemText.type(e.kind),
        e.title,
        if (e.kind == ItemKind.FILE) "" else e.versions.toString(),
        // P: protected (revealing asks the Trezor); files always ask, so they show nothing.
        if (e.kind != ItemKind.FILE && e.protected) "✓" else "",
        ItemText.who(e),
        ItemText.detail(e),
        e.publicNote,
    )

    /**
     * The list's order by [column] (ascending; the front end reverses it): by what the column shows,
     * empty cells last either way, then newest first. [date]: which date the first column is.
     */
    fun order(column: Int, descending: Boolean, date: ListDate = ListDate.MODIFIED): Comparator<Entry> {
        fun text(of: (Entry) -> String) = Comparator<Entry> { a, b ->
            val x = of(a).trim().lowercase()
            val y = of(b).trim().lowercase()
            when {
                x.isEmpty() && y.isEmpty() -> 0
                x.isEmpty() -> 1 // empty last, whichever way
                y.isEmpty() -> -1
                else -> if (descending) y.compareTo(x) else x.compareTo(y)
            }
        }
        fun <T : Comparable<T>> value(of: (Entry) -> T) = Comparator<Entry> { a, b -> if (descending) of(b).compareTo(of(a)) else of(a).compareTo(of(b)) }
        val by: Comparator<Entry> = when (column) {
            0 -> value { dateOf(it, date) }
            1 -> value { it.kind.ordinal }
            2 -> text { it.title }
            VERSIONS -> value { if (it.kind == ItemKind.FILE) -1 else it.versions }
            PROTECTED -> value { it.kind != ItemKind.FILE && it.protected }
            5 -> text(ItemText::who)
            6 -> text(ItemText::detail)
            7 -> text { it.publicNote }
            else -> value { it.modified }
        }
        return by.then(NEWEST_FIRST)
    }
}

/** How the list is sorted: by [column] (one of [ListColumns.names]), [descending] or not. Newest first by default. */
data class ListSort(val column: Int = 0, val descending: Boolean = true) {
    /** A click on [clicked]'s heading: the other way round if it's this one; else by it (the newest, the most, first; text A to Z). */
    fun next(clicked: Int): ListSort = if (clicked == column) copy(descending = !descending) else ListSort(clicked, descending = clicked in FIRST_DESCENDING)

    private companion object {
        /** Columns sorted the most first on the first click: the date, the versions, protected. */
        val FIRST_DESCENDING = setOf(0, ListColumns.VERSIONS, ListColumns.PROTECTED)
    }
}
