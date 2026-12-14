package tpm2.app

import tpm2.vault.Entry
import tpm2.vault.ItemKind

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
                ItemKind.FILE -> listOf("Title", "", "Size", "Note")
                else -> listOf("Title", "Username", "URL", "Note")
            }
            val values = listOf(
                e?.title ?: emptyText,
                e?.let(ItemText::who).orEmpty(),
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

    /** The version count's column and the protection's (P), by index (a front end may align or color them). */
    const val VERSIONS = 3
    const val PROTECTED = 4

    /** [e]'s cells; [showTime]: the time too, not just the day (Settings › This computer). */
    fun cells(e: Entry, showTime: Boolean): List<String> = listOf(
        if (showTime) formatTime(e.modified) else formatDate(e.modified),
        ItemText.type(e.kind),
        e.title,
        if (e.kind == ItemKind.FILE) "" else e.versions.toString(),
        // P: protected (revealing asks the Trezor); files always ask, so they show nothing.
        if (e.kind != ItemKind.FILE && e.protected) "✓" else "",
        ItemText.who(e),
        ItemText.detail(e),
        e.publicNote,
    )
}
