package tpm2.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import tpm2.vault.ItemKind
import tpm2.vault.Vault

/**
 * The app without its UI: the open vault and the list as shown. Front ends draw [list] and call the
 * actions; they keep no copy of their own. (More moves here step by step: see docs/gui-design.md.)
 */
class AppSession {
    /** The open vault; `null`: none. */
    var vault: Vault? = null
        private set

    private val listState = MutableStateFlow(ListState())

    /** The list as shown; it changes with every action below. */
    val list: StateFlow<ListState> = listState.asStateFlow()

    /** [vault] is open now: the list shows it (the search and the type shown stay). */
    fun open(vault: Vault) {
        this.vault = vault
        refresh()
    }

    /** No vault open any more (closing it is the caller's). */
    fun close() {
        vault = null
        refresh()
    }

    fun search(text: String) = update(search = text)

    /** Shows items of [kind] only; `null`: all. */
    fun showType(kind: ItemKind?) = update(typeFilter = kind)

    /** The next type: all, passwords, cards, seeds, files, all again. */
    fun nextType() {
        val order = listOf(null) + ItemKind.entries
        showType(order[(order.indexOf(list.value.typeFilter) + 1) % order.size])
    }

    /** Selects the item [id] among those shown (`null`: none). */
    fun select(id: String?) {
        listState.value = list.value.copy(selectedId = id?.takeIf { i -> list.value.items.any { it.id == i } })
    }

    /** Shows the item [id] selected: the search cleared, and the type too if it hides it. */
    fun reveal(id: String) {
        update(search = "", selectedId = id)
        if (list.value.selectedId != id) update(typeFilter = null, selectedId = id)
    }

    /** The vault changed (an item added, edited, deleted, synced): the list again, the selection kept if it's still there. */
    fun refresh() = update()

    private fun update(
        search: String = list.value.search,
        typeFilter: ItemKind? = list.value.typeFilter,
        selectedId: String? = list.value.selectedId,
    ) {
        val vault = vault
        val items = vault?.let { v -> v.entries + v.files.map { it.asItem() } }.orEmpty()
        listState.value = ItemList.of(vault != null, items, search, typeFilter, selectedId)
    }
}
