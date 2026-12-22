package tpm2.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import tpm2.vault.MergeGroup
import tpm2.vault.MergePlan

/**
 * Vault › Merge with vault, once a copy is chosen: what merging [copy] would do ([plan]), by group
 * (new, updated, deleted), each ticked to be merged or not. New and updated are ticked to start
 * with, deleted isn't. The front end draws [rows] and calls [toggle], then [AppSession.merge] with
 * [chosen].
 */
class MergeModel(val copy: VaultCopy, val plan: MergePlan) {
    enum class Action { HELP, MERGE, CANCEL }

    /** A group as shown: how many, which (the first few names), what merging it does. */
    data class Row(val group: MergeGroup, val count: Int, val names: String, val does: String, val checked: Boolean) {
        /** Whether there's anything in it to tick. */
        val enabled: Boolean get() = count > 0
    }

    private val checked = MutableStateFlow(
        setOf(MergeGroup.NEW, MergeGroup.UPDATED).filter { plan.count(it) > 0 }.toSet(),
    )

    /** The groups ticked (with something in them). */
    val state: StateFlow<Set<MergeGroup>> = checked.asStateFlow()

    val chosen: Set<MergeGroup> get() = checked.value

    val name: String get() = plan.fromLabel.ifEmpty { copy.id.take(8) }

    val rows: List<Row>
        get() = MergeGroup.entries.map { g ->
            val items = plan.items[g].orEmpty()
            Row(g, items.size, names(items.map { it.title }), does(g), g in checked.value)
        }

    /** What the dialog says first. */
    val intro: String
        get() = if (plan.empty) "“$name” has nothing this vault doesn't: nothing to merge."
        else "What “$name” has that this vault doesn't. Tick what to merge:"

    /** Items changed on both, here later, and another vault's items already here: they stay as they are. `null`: none. */
    val keptText: String?
        get() = listOfNotNull(
            plan.kept.takeIf { it > 0 }?.let { "${Commands.itemsText(it)} changed here later than there: kept as they are here." },
            plan.alreadyHere.takeIf { it > 0 }?.let { "${Commands.itemsText(it)} already here (the same title, username and kind): left out." },
        ).joinToString("\n").ifEmpty { null }

    /** Ticks or unticks [group] (not an empty one). */
    fun toggle(group: MergeGroup) {
        if (plan.count(group) == 0) return
        checked.value = if (group in checked.value) checked.value - group else checked.value + group
    }

    val canMerge: Boolean get() = checked.value.isNotEmpty()

    val keys: List<FormKey<Action>>
        get() = listOfNotNull(
            FormKey(Action.HELP, 1, "Help"),
            if (canMerge) FormKey(Action.MERGE, 2, "Merge") else null,
            FormKey(Action.CANCEL, 10, "Cancel"),
        )

    /** What F1 says. */
    val help: String =
        "Merging takes what a copy of this vault (Vault › Save as), or another vault of its seed\n" +
            "(made with another Trezor of the same seed, say), has that this one doesn't.\n" +
            "Items match by identity; when both changed an item, the later change wins. Another\n" +
            "vault's items are all new the first time: those already here by title, username and kind\n" +
            "are left out; merged, they keep their identity, so merging it again matches them.\n" +
            "New: items only there, added here (with their history and files).\n" +
            "Updated: changed there later than here: their versions are added, the latest current.\n" +
            "Deleted: in the trash there, or deleted for good, after the last change here:\n" +
            "moved to the trash here (restore them from there, or delete them for good).\n" +
            "The other vault isn't changed. A copy needs no confirmation on the Trezor; another vault\n" +
            "of the seed is opened with its own key: the Trezor confirms once."

    private fun does(group: MergeGroup) = when (group) {
        MergeGroup.NEW -> "added here"
        MergeGroup.UPDATED -> "the newer versions added"
        MergeGroup.DELETED -> "moved to the trash here"
    }

    private fun names(titles: List<String>) =
        if (titles.size <= 4) titles.joinToString(", ") else titles.take(4).joinToString(", ") + ", … (${titles.size - 4} more)"
}
