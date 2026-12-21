package tpm2.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import tpm2.vault.DeviceHint
import tpm2.vault.Vault

/** A vault as found in a folder (or a sync place), before it's unlocked. */
data class VaultEntry(
    val id: String,
    val label: String,
    val devices: List<DeviceHint>,
    val size: Long? = null,
    /** When it was made, and last changed (epoch millis); `null` if not known. */
    val created: Long? = null,
    val changed: Long? = null,
)

/** The vaults in folders on this computer, as the platform finds them. */
fun interface VaultLocations {
    /** The vaults in [folder] (a path); none if it can't be read. */
    fun vaults(folder: String): List<VaultEntry>
}

/** Its Trezors as a list shows them: their names, or IDs where they gave none. */
private fun trezorNames(devices: List<DeviceHint>) = devices.joinToString { it.label.trim().ifEmpty { it.id.take(8) } }.ifEmpty { "-" }

/**
 * Choosing the vault to open (at the start, and on request): the connected Trezors on top (unlocked,
 * locked, unreadable), the folder (this one, a recent one, or another), its vaults; those a
 * connected Trezor is known to open come first. Paths are as the front end gives them (normalized).
 */
class VaultChoiceModel(
    private val locations: VaultLocations,
    start: String,
    private var recent: List<String>,
    /** The vault to highlight in a folder (the open one, or the one opened last). */
    private val highlight: (String) -> String?,
    private val trezors: () -> List<ConnectedTrezor>,
    /** What F10 says: Quit at the start, else Cancel. */
    private val cancelLabel: String = "Cancel",
    /** Forgets the recent folders (but the one in use); gives the ones left. `null`: not offered. */
    private val clearRecent: (() -> List<String>)? = null,
) {
    enum class Action { HELP, OPEN, RESCAN, GET, CLEAR_HISTORY, CREATE, CANCEL }

    /** What was chosen, in [folder]. */
    sealed interface Choice {
        val folder: String
        data class Open(override val folder: String, val vaultId: String) : Choice
        data class Create(override val folder: String) : Choice
        data class Get(override val folder: String) : Choice
    }

    /** How a Trezor's line looks; [NONE]: the line saying none is connected. */
    enum class TrezorLook { UNLOCKED, LOCKED, UNREADABLE, UNKNOWN, NONE }

    data class TrezorLine(val text: String, val look: TrezorLook)

    /** A vault in [folder] (the one shown, or a recent one); its dates as the list shows them. */
    data class Row(
        val vault: VaultEntry,
        val name: String,
        val trezors: String,
        val available: Boolean,
        val folder: String = "",
        val created: String = "",
        val changed: String = "",
    )

    data class State(
        val folder: String,
        val trezors: List<TrezorLine> = emptyList(),
        val rows: List<Row> = emptyList(),
        val selected: Int = 0,
        val hint: String = "",
        val choice: Choice? = null,
    ) {
        val row: Row? get() = rows.getOrNull(selected)
    }

    private var connected: List<ConnectedTrezor> = emptyList()
    private val stateFlow = MutableStateFlow(State(start))
    val state: StateFlow<State> = stateFlow.asStateFlow()
    private val now get() = stateFlow.value

    val keys: List<FormKey<Action>> get() = listOfNotNull(
        FormKey(Action.HELP, 1, "Help"),
        FormKey(Action.OPEN, 2, "Open"),
        FormKey(Action.RESCAN, 3, "Rescan"),
        FormKey(Action.GET, 5, "Get from sync"),
        FormKey(Action.CLEAR_HISTORY, 6, "Clear history").takeIf { clearRecent != null },
        FormKey(Action.CREATE, 7, "New vault"),
        FormKey(Action.CANCEL, 10, cancelLabel),
    )

    /** The folders to choose from: this one, then the recent ones. */
    val folders: List<String> get() = (listOf(now.folder) + recent).distinct()

    /** Whether "Clear history" does something: there are recent folders besides the one shown. */
    val canClearHistory: Boolean get() = clearRecent != null && folders.size > 1

    /** Forgets the recent folders: the list keeps only the vaults in the one shown (and the one in use). */
    fun clearHistory() {
        val clear = clearRecent ?: return
        appLog.info { "vault dialog: history cleared" }
        recent = clear()
        show()
    }

    init {
        scan()
    }

    /** Looks for connected Trezors again (one may have been plugged in), and fills everything. */
    fun scan() {
        connected = try { trezors() } catch (e: Exception) { emptyList() }
        show()
    }

    /** Shows [folder]'s vaults (unless it's the one shown). */
    fun changeFolder(folder: String) {
        if (folder == now.folder) return
        appLog.info { "vault dialog: folder $folder" }
        stateFlow.value = now.copy(folder = folder)
        show(keep = null)
    }

    fun select(index: Int) {
        stateFlow.value = now.copy(selected = index.coerceIn(0, (now.rows.size - 1).coerceAtLeast(0)))
    }

    fun open() {
        val row = now.row ?: return
        stateFlow.value = now.copy(choice = Choice.Open(row.folder, row.vault.id))
    }

    fun create() { stateFlow.value = now.copy(choice = Choice.Create(now.folder)) }

    fun get() { stateFlow.value = now.copy(choice = Choice.Get(now.folder)) }

    /** Shows the vaults in the folder shown and the recent ones; keeps [keep] (folder and ID) selected. */
    private fun show(keep: Pair<String, String>? = now.row?.let { it.folder to it.vault.id }) {
        val folder = now.folder
        val ids = connected.map { it.hint.id }.toSet()
        val found = folders.map { f -> f to (try { locations.vaults(f) } catch (e: Exception) { emptyList() }) }
        val vaults = found.flatMap { (_, vs) -> vs }
        val rows = found.flatMap { (f, vs) ->
            vs.map { v ->
                Row(
                    v, v.label.ifEmpty { "Unnamed ${v.id.take(8)}" }, trezorNames(v.devices), v.devices.any { it.id in ids }, f,
                    v.created?.let(::formatDate).orEmpty(), v.changed?.let(::formatTime).orEmpty(),
                )
            }
        }.sortedWith(compareByDescending<Row> { it.available }.thenBy { it.name.lowercase() }.thenBy { it.folder != folder })
        // A connected Trezor's label; the one the vaults remember if it gave none; else its ID.
        fun name(d: DeviceHint) = d.label.trim().ifEmpty {
            vaults.flatMap { it.devices }.firstOrNull { it.id == d.id && it.label.isNotBlank() }?.label?.trim() ?: d.id
        }
        val lines = connected.mapIndexed { i, t ->
            val note = when {
                t.problem != null -> "  (can't read it: ${t.problem.orEmpty().take(50)}; F3 tries again)"
                t.unlocked == false -> "  (locked: PIN not entered yet)"
                else -> ""
            }
            TrezorLine("  ${i + 1}: ${name(t.hint)}$note", when {
                t.problem != null -> TrezorLook.UNREADABLE
                t.unlocked == true -> TrezorLook.UNLOCKED
                t.unlocked == false -> TrezorLook.LOCKED
                else -> TrezorLook.UNKNOWN
            })
        }.ifEmpty { listOf(TrezorLine("  None connected: plug one in and unlock it (enter the PIN), then F3", TrezorLook.NONE)) }
        val wanted = keep ?: highlight(folder)?.let { folder to it }
        stateFlow.value = now.copy(
            trezors = lines,
            rows = rows,
            selected = rows.indexOfFirst { (it.folder to it.vault.id) == wanted }.coerceAtLeast(0),
            hint = when {
                rows.none { it.folder == folder } -> "No vault in this folder: F7 creates one, F5 gets one from a sync place."
                rows.none { it.available } && connected.isNotEmpty() -> "None is known to open with the connected Trezor; it may still (F1 tells why)."
                else -> ""
            },
        )
    }
}

/**
 * The vaults in a sync place: check one out (the front end asks where to keep it and copies it; it's
 * synced from then on), open one this computer has, remove one from the place (the front end asks
 * first and deletes it there). The open vault can't be removed: its sync would put it back.
 */
class BrowseModel(
    val placeTitle: String,
    vaults: List<VaultEntry>,
    /** Where a vault is on this computer (a folder path); `null` if nowhere. */
    private val localCopy: (String) -> String?,
    /** The open vault's ID. */
    private val openVault: String? = null,
) {
    enum class Action { CHECK_OUT, OPEN, REMOVE, CLOSE }

    data class Row(val vault: VaultEntry, val name: String, val size: Long?, val trezors: String, val here: String?)

    data class State(
        val rows: List<Row>,
        val selected: Int = 0,
        /** The vault to open, in the folder it's in on this computer; the front end closes then. */
        val open: Pair<String, String>? = null,
    ) {
        val row: Row? get() = rows.getOrNull(selected)
    }

    private val entries = vaults.toMutableList()
    /** Vaults checked out here, by ID: the folder each is in now. */
    private val checkedOutTo = mutableMapOf<String, String>()
    private val stateFlow = MutableStateFlow(State(rows()))
    val state: StateFlow<State> = stateFlow.asStateFlow()
    private val now get() = stateFlow.value

    private fun rows() = entries.map { v -> Row(v, v.label.ifEmpty { "(no name)" }, v.size, trezorNames(v.devices), checkedOutTo[v.id] ?: localCopy(v.id)) }

    /** The keys for the highlighted vault: no check-out for one that's here already, nothing for the open one. */
    val keys: List<FormKey<Action>> get() {
        val r = now.row
        return listOfNotNull(
            if (r != null && r.vault.id != openVault && r.here == null) FormKey(Action.CHECK_OUT, 2, "Check out") else null,
            if (r != null && r.vault.id != openVault && r.here != null) FormKey(Action.OPEN, 4, "Open") else null,
            if (r != null && r.vault.id != openVault) FormKey(Action.REMOVE, 8, "Remove", danger = true) else null,
            FormKey(Action.CLOSE, 10, "Close"),
        )
    }

    /** Under the list: what can be done with the highlighted vault; [shown] shortens a path for it. */
    fun hint(shown: (String) -> String): String {
        val r = now.row
        return when {
            entries.isEmpty() -> "No vault there yet: vaults opened here are synced there on their own."
            r?.vault?.id == openVault -> "The open vault: it's synced there (and would be put back if removed)."
            r?.here != null -> "Checked out in ${shown(r.here)}: F4 (or Enter) opens it."
            else -> "Not on this computer: F2 (or Enter) checks it out."
        }
    }

    fun select(index: Int) { stateFlow.value = now.copy(selected = index.coerceIn(0, (entries.size - 1).coerceAtLeast(0))) }

    /** Enter: opens one that's here, else checks it out ([Action] for the front end to do). */
    val enterAction: Action? get() = when {
        now.row == null || now.row?.vault?.id == openVault -> null
        now.row?.here != null -> Action.OPEN
        else -> Action.CHECK_OUT
    }

    /** Opens the highlighted vault, from where it is on this computer. */
    fun open() {
        val r = now.row ?: return
        val here = r.here ?: return
        stateFlow.value = now.copy(open = here to r.vault.id)
    }

    /** The highlighted vault was checked out into [folder] (it's here now: [open] opens it). */
    fun checkedOut(folder: String) {
        val r = now.row ?: return
        checkedOutTo[r.vault.id] = folder
        stateFlow.value = now.copy(rows = rows())
    }

    /** What to ask before removing the highlighted vault from the place; `null`: it can't be. */
    fun removeQuestion(shown: (String) -> String): String? {
        val r = now.row ?: return null
        if (r.vault.id == openVault) return null
        val name = r.vault.label.ifEmpty { r.vault.id.take(8) }
        return "Delete “$name” from $placeTitle, for good?" +
            (if (r.here == null) "\n\nIt isn't on this computer: unless another computer has it, it's gone." else "\n\nThe copy in ${shown(r.here)} stays.") +
            "\nA computer that has it, with its sync on, puts it back there when it opens it."
    }

    /** The highlighted vault was removed from the place. */
    fun removed(): String? {
        val r = now.row ?: return null
        entries.removeAll { it.id == r.vault.id }
        stateFlow.value = State(rows(), now.selected.coerceIn(0, (entries.size - 1).coerceAtLeast(0)))
        return "Removed “${r.vault.label.ifEmpty { r.vault.id.take(8) }}” from $placeTitle"
    }
}

/** A new vault's form: its name, and (with several connected) the Trezor to make it with. */
class NewVaultModel(val trezors: List<DeviceHint>) {
    enum class Action { CREATE, CANCEL }

    data class State(val label: String = "", val trezor: Int = 0, val error: String? = null, val done: Boolean = false)

    private val stateFlow = MutableStateFlow(State())
    val state: StateFlow<State> = stateFlow.asStateFlow()
    private val now get() = stateFlow.value

    val keys = listOf(FormKey(Action.CREATE, 2, "Create"), FormKey(Action.CANCEL, 10, "Cancel"))

    /** The Trezors as a choice lists them. */
    val trezorNames: List<String> get() = trezors.map { Vault.describe(it) + if (it.label.isNotEmpty()) "  ${it.id}" else "" }

    fun setLabel(text: String) { stateFlow.value = now.copy(label = text, error = null) }
    fun setTrezor(index: Int) { stateFlow.value = now.copy(trezor = index) }

    /** Checks it: a name is needed. Whether it's ready ([label] and [trezorId] then). */
    fun create(): Boolean {
        if (now.label.isBlank()) return false.also { stateFlow.value = now.copy(error = "Give the vault a name.") }
        stateFlow.value = now.copy(done = true)
        return true
    }

    val label: String get() = now.label.trim()

    /** The Trezor chosen; `null`: the only or current one. */
    val trezorId: String? get() = trezors.getOrNull(now.trezor)?.id
}
