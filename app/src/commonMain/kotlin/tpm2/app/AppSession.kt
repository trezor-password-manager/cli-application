package tpm2.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import tpm2.vault.ItemFields
import tpm2.vault.ItemKind
import tpm2.vault.Revealed
import tpm2.vault.Vault

/**
 * The app without its UI: the open vault, the list as shown, and what's done with them. Front ends
 * draw [list], call the actions and provide the [ports]; they keep no copy of their own. The
 * actions report what failed themselves (and return `null` or false then). (More moves here step by
 * step: see docs/gui-design.md.)
 */
class AppSession(private val ports: AppPorts) {
    /** The open vault; `null`: none. */
    var vault: Vault? = null
        private set

    /** Where the open vault's encrypted files are. */
    private var files: ItemFiles? = null

    private val listState = MutableStateFlow(ListState())

    /** The list as shown; it changes with every action below. */
    val list: StateFlow<ListState> = listState.asStateFlow()

    /** [vault] is open now, its encrypted files in [files]: the list shows it (the search and the type shown stay). */
    fun open(vault: Vault, files: ItemFiles) {
        this.vault = vault
        this.files = files
        refresh()
    }

    /** No vault open any more (closing it is the caller's). */
    fun close() {
        vault = null
        files = null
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
    fun showItem(id: String) {
        update(search = "", selectedId = id)
        if (list.value.selectedId != id) update(typeFilter = null, selectedId = id)
    }

    /** The vault changed (an item added, edited, deleted, synced): the list again, the selection kept if it's still there. */
    fun refresh() = update()

    /**
     * Copies the password (a card's number) of item [id]; revealing it asks the Trezor, unless it's
     * unprotected. Seeds are written down, not copied. Whether it was copied.
     */
    suspend fun copySecret(id: String): Boolean {
        val entry = item(id) ?: return false
        if (entry.kind == ItemKind.SEED) return false.also { ports.notices.info("Seeds aren't copied: F2 shows the words to write down.") }
        if (entry.kind == ItemKind.FILE) return false
        val card = entry.kind == ItemKind.CARD
        val what = if (card) "card number" else "password"
        val revealed = attempt { ports.tasks.run("Copying the $what of “${entry.title}”…") { vault!!.reveal(id, all = false) } } ?: return false
        try {
            val secret = revealed.latest.secret
            val status = if (card) ports.clipboard.copySecret(secret.fields[ItemFields.NUMBER].orEmpty(), "Card number")
            else ports.clipboard.copySecret(secret.password)
            appLog.info { "entry ${id.take(8)}: $what copied to the clipboard ($status)" }
            ports.notices.info(status)
            return true
        } finally {
            revealed.close()
            refresh() // the read time
        }
    }

    /**
     * Reveals item [id] to show it: its versions, the unprotected ones only unless [all] (an
     * unprotected one needs no Trezor then). The caller closes what it gets; `null`: it failed.
     */
    suspend fun reveal(id: String, all: Boolean = false): Revealed? {
        val entry = item(id) ?: return null
        val revealed = attempt { ports.tasks.run("Revealing “${entry.title}”…") { vault!!.reveal(id, all) } }
        refresh() // the read time
        revealed?.let { appLog.info { "entry ${id.take(8)}: shown (${it.versions.size} versions)" } }
        return revealed
    }

    /** Deletes item [id] (an entry with its history, or an encrypted file); asking first is the front end's. */
    fun delete(id: String): Boolean {
        val vault = vault ?: return false
        val entry = item(id) ?: return false
        val done = attempt {
            if (entry.kind == ItemKind.FILE) files!!.delete(id) else vault.remove(id)
        } != null
        if (done) appLog.info { "${if (entry.kind == ItemKind.FILE) "file" else "entry"} ${id.take(8)}: deleted" }
        refresh()
        return done
    }

    /** Item [id] among all the vault's (shown or not). */
    private fun item(id: String) = vault?.let { v -> v.entries.find { it.id == id } ?: v.files.find { it.id == id }?.asItem() }

    /** Runs [block], reporting what it throws; `null` then. */
    private inline fun <T> attempt(block: () -> T): T? = try {
        block()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        ports.notices.problem(e)
        null
    }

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
