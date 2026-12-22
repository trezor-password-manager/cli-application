package tpm2.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import tpm2.vault.DeviceHint
import tpm2.vault.FileEntry
import tpm2.vault.FileStatus
import tpm2.vault.ImportPlan
import tpm2.vault.importer.Imports
import tpm2.vault.ItemFields
import tpm2.vault.ItemKind
import tpm2.vault.MergeGroup
import tpm2.vault.MergePlan
import tpm2.vault.Revealed
import tpm2.vault.Secret
import tpm2.vault.Vault
import tpm2.vault.VaultCryptoException
import tpm2.vault.VaultException
import tpm2.vault.VaultInfo
import tpm2.vault.WrongDeviceException

/** A new item as its form gives it: a password (login), a card or a seed. */
data class NewItem(
    val kind: ItemKind,
    val title: String,
    val secret: Secret,
    val username: String = "",
    val url: String = "",
    val publicNote: String = "",
    /** Seal the secrets to its own key, so revealing them asks the Trezor. */
    val protect: Boolean = true,
    /** A card's or seed's public fields. */
    val fields: Map<String, String> = emptyMap(),
)

/** What changed in an item; `null`: kept as it is (unchanged values are fine too: no version is added then). */
data class ItemChanges(
    val title: String? = null,
    val username: String? = null,
    val url: String? = null,
    val publicNote: String? = null,
    val password: String? = null,
    val note: String? = null,
    /** The 2FA key; empty: none. */
    val totp: String? = null,
    val protect: Boolean? = null,
    /** A card's or seed's public fields, all of them. */
    val fields: Map<String, String>? = null,
    /** Its secret fields, all of them. */
    val secretFields: Map<String, String>? = null,
)

/** What importing the export at [path] would do, to show before it's done: [skipped] says what it can't import. */
class ImportPreview(val path: String, val plan: ImportPlan, val skipped: List<String>)

/** What a password's form needs to know of its secrets without revealing them: whether there's a note and a 2FA key. */
data class LoginSecrets(val hasNote: Boolean, val hasTotp: Boolean)

/** The open vault as the front ends show it (in a title): its name, its Trezor, how syncing goes. */
data class VaultState(
    val open: Boolean = false,
    val id: String? = null,
    /** Its name; empty if it has none. */
    val label: String = "",
    /** The Trezor in use, e.g. Trezor “Black belt”. */
    val trezor: String = "",
    /** How syncing goes: "⇅ 14:02", "⇅ gdrive: failed"; empty if it isn't synced. */
    val sync: String = "",
    /** A sync runs right now. */
    val syncing: Boolean = false,
)

/**
 * The app without its UI: the open vault, the list as shown, and what's done with them. Front ends
 * draw [list], call the actions and provide the [ports]; they keep no copy of their own. The
 * actions report what failed themselves (and return `null` or false then). (More moves here step by
 * step: see docs/gui-design.md.)
 */
class AppSession(private val ports: AppPorts) {
    /** For the dialogs' models (this module): what they say, and the clipboard. */
    internal val notices: Notices get() = ports.notices
    internal val questions: Questions get() = ports.questions
    internal val clipboard: Clipboard get() = ports.clipboard
    internal val localFiles: LocalFiles get() = ports.localFiles

    /** The open vault; `null`: none. */
    var vault: Vault? = null
        private set

    /** Where the open vault's encrypted files are. */
    private var files: ItemFiles? = null

    /** Where the open vault is kept, and its sync while it's open. */
    private var source: VaultSource? = null
    private var syncer: VaultSyncer? = null

    private val vaultState = MutableStateFlow(VaultState())

    /** The open vault, for a title: its name, its Trezor, how syncing goes. */
    val opened: StateFlow<VaultState> = vaultState.asStateFlow()

    private val listState = MutableStateFlow(ListState())

    /** The list as shown; it changes with every action below. */
    val list: StateFlow<ListState> = listState.asStateFlow()

    /**
     * Opens the vault in [source] (one confirmation on the Trezor), replacing the open one: with the
     * Trezor [trezor] (its ID) if given, else one known to open it (or, of several, the one whose
     * seed matches). If it fails, asks whether to try again; the open one stays open meanwhile.
     * Whether it opened.
     */
    suspend fun unlock(source: VaultSource, trezor: String? = null): Boolean {
        val device = ports.device
        val info = try { source.info() } catch (e: Exception) { null }
        val name = info?.label?.takeIf { it.isNotEmpty() }?.let { "“$it”" } ?: "the vault"
        while (true) {
            try {
                val (opened, hint) = ports.tasks.run("Unlocking $name…") {
                    if (trezor != null) device.prefer(listOf(trezor)) else chooseDevice(info)
                    source.open(device) to device.current()
                }
                install(source, opened, hint)
                return true
            } catch (e: CancelledException) {
                device.disconnect()
                return false // cancelled on purpose: no error, no "try again?"
            } catch (e: VaultException) {
                if (e !is VaultCryptoException) {
                    ports.notices.problem(e) // e.g. a damaged file: retrying won't help
                    return false
                }
                device.disconnect() // so a retry can use another Trezor, and asks for the passphrase again
                ports.notices.problem(e)
                val retry = if (e is WrongDeviceException) "Connect the right Trezor (or use the right passphrase).\n\nTry again?" else "Try again?"
                if (!ports.questions.confirm("Vault locked", retry)) return false
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                device.disconnect() // so a retry asks for the passphrase again
                ports.notices.problem(e)
                if (!ports.questions.confirm("Vault locked", "Try again?")) return false
            }
        }
    }

    /** Makes a vault named [label] with [maker], with the Trezor [trezor] (its ID; `null`: the one connected), and opens it. */
    suspend fun create(label: String, trezor: String?, maker: VaultMaker): Boolean {
        val device = ports.device
        val (created, made) = attempt {
            ports.tasks.run("Creating the vault…") {
                trezor?.let { device.prefer(listOf(it)) }
                maker.make(device, label) to device.current()
            }
        } ?: return false
        install(created.second, created.first, made)
        ports.notices.info("Created the vault" + (created.first.label.takeIf { it.isNotEmpty() }?.let { " “$it”" } ?: ""))
        return true
    }

    /** What Vault › Save as suggests for the copy's name. */
    val copyName: String get() = vault?.label?.takeIf { it.isNotEmpty() }?.let { "$it copy" } ?: "Vault copy"

    /**
     * Vault › Save as: a copy of the whole open vault as a new one named [label] (its entries with
     * their history, the trash, the files), next to it; the same Trezors open it, so nothing asks the
     * Trezor. In the data folder [folder] (`null`: the open vault's). Not synced anywhere until set
     * up there. The open vault stays open. The copy's ID.
     */
    suspend fun saveAs(label: String, folder: String? = null): String? {
        val vault = vault ?: return null
        val source = source ?: return null
        val name = label.trim().ifEmpty { copyName }
        val where = folder?.trim()?.takeIf { it.isNotEmpty() && it != source.dataFolder }
        val id = attempt { ports.tasks.run("Saving a copy as “$name”…") { source.saveAs(vault, name, where) } } ?: return null
        appLog.info { "vault ${vault.id.take(8)}: saved as ${id.take(8)}" + (where?.let { " in $it" } ?: "") }
        ports.notices.info("Saved a copy as “$name”" + (where?.let { " in $it" } ?: "") + ": Vault › Open or change vault opens it")
        return id
    }

    /**
     * Vault › Merge with vault: the copies of the open vault (made with Save as, or copies of those)
     * and the other vaults of its seed (made with another Trezor of the same seed, say), in the data
     * folders [folders] and ([withOwn]) the open vault's own; no confirmation. `null`: none open, or
     * failed.
     */
    suspend fun mergeCopies(folders: List<String>, withOwn: Boolean = true): List<VaultCopy>? {
        val vault = vault ?: return null
        val source = source ?: return null
        val all = ((if (withOwn) listOfNotNull(source.dataFolder) else emptyList()) + folders).distinct()
        return attempt { ports.tasks.run("Looking for vaults to merge…") { source.copies(vault, all) } }
    }

    /** What merging [copy] into the open vault would do (nothing changes yet); `null` if it can't be read. */
    suspend fun previewMerge(copy: VaultCopy): MergePlan? {
        val vault = vault ?: return null
        val source = source ?: return null
        val plan = attempt { ports.tasks.run("Comparing “${copy.label.ifEmpty { copy.id.take(8) }}” with this vault…" + if (copy.copy) "" else " (confirm on the Trezor: it has its own key)") { source.planMerge(vault, copy) } } ?: return null
        appLog.info {
            "merge preview from ${copy.id.take(8)}: " + MergeGroup.entries.joinToString { "${plan.count(it)} ${it.name.lowercase()}" } + ", ${plan.kept} kept"
        }
        return plan
    }

    /** Merges the [groups] of [plan] from [copy] into the open vault (written once). Whether it did. */
    suspend fun merge(copy: VaultCopy, plan: MergePlan, groups: Set<MergeGroup>): Boolean {
        val vault = vault ?: return false
        val source = source ?: return false
        val chosen = groups.filter { plan.count(it) > 0 }.toSet()
        if (chosen.isEmpty()) return false
        val name = plan.fromLabel.ifEmpty { copy.id.take(8) }
        attempt { ports.tasks.run("Merging “$name”…") { source.merge(vault, copy, plan, chosen) } } ?: return false
        refresh()
        ports.notices.info("Merged from “$name”: " + MergeGroup.entries.filter { it in chosen }.joinToString { "${plan.count(it)} ${it.title.lowercase()}" })
        return true
    }

    /** Where the open vault is: its data folder (Save as offers it); `null`: none open. */
    val dataFolder: String? get() = source?.dataFolder

    /** Closes the open vault, wiping its keys (a change waiting to be synced is pushed first). */
    fun lock() {
        stopSync()
        vault?.let { v ->
            appLog.info { "vault ${v.id.take(8)} locked (its keys wiped from memory)" }
            v.close()
        }
        vault = null
        files = null
        source = null
        vaultState.value = VaultState()
        refresh()
    }

    /** Vault › Sync now. */
    fun syncNow() {
        val syncer = syncer ?: return
        syncer.request()
        ports.notices.info("Syncing…")
    }

    /** The places to sync with changed (or whether this vault is synced): its sync starts again. */
    fun restartSync() {
        val vault = vault ?: return
        stopSync()
        startSync(vault)
    }

    /** [opened] (from [source]) is the open vault now, the previous one locked. */
    private fun install(source: VaultSource, opened: Vault, trezor: DeviceHint?) {
        lock()
        vault = opened
        files = source.files(opened)
        this.source = source
        vaultState.value = VaultState(open = true, id = opened.id, label = opened.label, trezor = trezor?.let { Vault.describe(it) } ?: "")
        startSync(opened)
        update(search = "", orSearch = null)
    }

    /**
     * Makes the session use a Trezor that opens the vault described by [info]: one known to open it
     * if connected; else, with several connected, the first whose seed matches (each may ask for its
     * PIN and passphrase). Runs as a task (off the UI thread).
     */
    private fun chooseDevice(info: VaultInfo?) {
        val device = ports.device
        val known = info?.devices?.map { it.id }.orEmpty()
        val connected = device.connectedIds()
        if (info == null || info.seeds.isEmpty() || connected.size <= 1 || connected.any { it in known }) {
            device.prefer(known)
            return
        }
        for (id in connected) {
            device.prefer(listOf(id))
            ports.progress.status("Checking which Trezor opens the vault: ${device.deviceHint()?.let(Vault::describe) ?: id}")
            if (Vault.seedId(device) in info.seeds) return
        }
        throw WrongDeviceException("None of the connected Trezors opens this vault (a different seed or passphrase).", info.devices)
    }

    /** Syncs [vault] in the background while it's open, if it's synced anywhere: after every change, and now and then. */
    private fun startSync(vault: Vault) {
        val syncer = source?.sync() ?: return
        this.syncer = syncer
        vaultState.value = vaultState.value.copy(sync = "⇅ …")
        vault.onCommit = { syncer.request() }
        syncer.start(
            onStart = { ports.ui.post { if (this.syncer === syncer) vaultState.value = vaultState.value.copy(syncing = true) } },
            onDone = { outcome -> ports.ui.post { synced(syncer, outcome) } },
        )
    }

    private fun stopSync() {
        val syncer = syncer ?: return
        this.syncer = null
        vault?.onCommit = null
        vaultState.value = vaultState.value.copy(sync = "", syncing = false)
        syncer.close() // pushes a change still waiting
    }

    /** After a sync (on the UI thread): what came in, squashing now and then, the status. */
    private fun synced(syncer: VaultSyncer, outcome: SyncOutcome) {
        if (syncer !== this.syncer) return // locked meanwhile
        val vault = vault ?: return
        val changed = try { vault.refresh() } catch (e: Exception) { false }
        if (changed) {
            try { files?.deleteRemoved() } catch (e: Exception) { appLog.warn(e) { "deleting removed files' content failed" } }
            refresh()
        }
        if (vault.squashDue) {
            syncer.ifIdle {
                val squashed = try { vault.squash() } catch (e: Exception) { false }
                if (squashed) syncer.request()
            }
        }
        val failed = outcome.failures.firstOrNull()
        vaultState.value = vaultState.value.copy(
            label = vault.label,
            syncing = false,
            sync = when {
                failed == null -> "⇅ ${outcome.time}"
                failed.signIn -> "⇅ ${failed.placeId}: sign in (Tools › Sync places)"
                else -> "⇅ ${failed.placeId}: failed"
            },
        )
        if (failed != null && !changed) ports.notices.error("Sync with ${failed.placeTitle}: ${failed.message}")
    }

    fun search(text: String) = update(search = text)

    /** How the search matches (Settings › This computer). */
    private var searchOptions = SearchOptions()

    /** The search to match as [options] say from now on (the list again, if they changed). */
    fun searchWith(options: SearchOptions) {
        if (options == searchOptions) return
        searchOptions = options
        update()
    }

    /** Which date the list shows (Settings › This computer). */
    private var listDate = tpm2.vault.ListDate.MODIFIED

    /** The list's date (and its order by it) as [date] says from now on. */
    fun listDate(date: tpm2.vault.ListDate) {
        if (date == listDate) return
        listDate = date
        update()
    }

    /** Marks or unmarks item [id] (Ins, Ctrl+click), to be done with others at once. */
    fun toggleMark(id: String) {
        endRange()
        val marked = list.value.marked
        update(marked = if (id in marked) marked - id else marked + id)
    }

    /** Where a Shift range started ([markRange]), and what was marked before it; `null`: none started. */
    private var rangeAnchor: String? = null
    private var rangeBase: Set<String> = emptySet()

    /**
     * Shift+click, Shift+arrow: marks the items shown from where the range started to [to]; the
     * first time, it starts at [from] (the item selected before). Moving on with Shift grows or
     * shrinks it (what was marked before it stays); [endRange] starts the next one afresh.
     */
    fun markRange(from: String?, to: String) {
        val l = list.value
        val ids = l.items.map { it.id }
        val anchor = rangeAnchor?.takeIf { it in ids } ?: (from?.takeIf { it in ids } ?: to).also {
            rangeAnchor = it
            rangeBase = l.marked
        }
        val a = ids.indexOf(anchor)
        val b = ids.indexOf(to).takeIf { it >= 0 } ?: return
        update(marked = rangeBase + ids.subList(minOf(a, b), maxOf(a, b) + 1))
    }

    /** A move without Shift: the next range starts afresh, where the selection is then. */
    fun endRange() {
        rangeAnchor = null
    }

    /** Marks every item shown (Ctrl+A); all marked already: none. */
    fun markAll() {
        endRange()
        val shown = list.value.items.map { it.id }.toSet()
        update(marked = if (shown.isNotEmpty() && list.value.marked == shown) emptySet() else shown)
    }

    /** No item marked. */
    fun clearMarks() {
        endRange()
        update(marked = emptySet())
    }

    /** The trash shown instead of the items ([on] `false`: the items again); nothing marked. */
    fun showTrash(on: Boolean) = update(trash = on, marked = emptySet(), selectedId = null)

    /**
     * Moves item [id] to the trash (an entry with its history, or a file; a password's attached
     * files stay where they are): hidden until restored. No Trezor needed. Whether it was moved.
     */
    fun trash(id: String): Boolean = setTrashed(id, true)

    /** Takes item [id] out of the trash. Whether it was. */
    fun restore(id: String): Boolean = setTrashed(id, false)

    private fun setTrashed(id: String, trash: Boolean): Boolean {
        val vault = vault ?: return false
        val entry = item(id) ?: return false
        val done = attempt { if (entry.kind == ItemKind.FILE) vault.setFileTrashed(id, trash) else vault.setTrashed(id, trash) } != null
        if (done) appLog.info { "${if (entry.kind == ItemKind.FILE) "file" else "entry"} ${id.take(8)}: ${if (trash) "moved to the trash" else "restored"}" }
        refresh()
        return done
    }

    /** Moves the marked items to the trash (out of it, while it's shown: [restoring]); how many were. */
    fun trashMarked(restoring: Boolean = false): Int = forMarked { if (restoring) restore(it) else trash(it) }
        .also { if (it > 0) appLog.info { "${if (restoring) "restored" else "moved to the trash"}: ${Commands.itemsText(it)} at once" } }

    /** Deletes the marked items for good (asking first is the front end's); how many were. */
    fun deleteMarked(): Int = forMarked(::delete).also { if (it > 0) appLog.info { "deleted ${Commands.itemsText(it)} at once" } }

    /** Deletes everything in the trash for good (asking first is the front end's); how many. */
    fun emptyTrash(): Int {
        val vault = vault ?: return 0
        val ids = (vault.entries.filter { it.trashed }.map { it.id } + vault.files.filter { it.trashed }.map { it.id })
        var done = 0
        for (id in ids) if (delete(id)) done++
        if (done > 0) appLog.info { "the trash emptied: ${Commands.itemsText(done)}" }
        update(marked = emptySet())
        return done
    }

    private fun forMarked(action: (String) -> Boolean): Int {
        val ids = list.value.marked.toList()
        var done = 0
        for (id in ids) if (action(id)) done++
        update(marked = list.value.marked - ids.toSet())
        return done
    }

    /** A click on column [column]'s heading: sorted by it, or the other way round if it was already. */
    fun sortBy(column: Int) = update(sort = list.value.sort.next(column))

    /** The second search, whose matches are added ("or"); `null`: none. */
    fun searchOr(text: String?) = update(orSearch = text)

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
        val inTrash = item(id)?.trashed == true
        update(search = "", orSearch = null, selectedId = id, trash = inTrash)
        if (list.value.selectedId != id) update(typeFilter = null, selectedId = id, trash = inTrash)
    }

    /**
     * The vault changed (an item added, edited, deleted, synced, renamed): the list again, the
     * selection kept if it's still there; and its name.
     */
    fun refresh() {
        val label = vault?.label
        if (label != null && vaultState.value.open && vaultState.value.label != label) vaultState.value = vaultState.value.copy(label = label)
        update()
    }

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

    /** Copies the username of password [id] (not secret: no Trezor, not cleared later). Whether it was copied. */
    fun copyUsername(id: String): Boolean {
        val entry = item(id) ?: return false
        if (entry.kind != ItemKind.LOGIN) return false
        if (entry.username.isEmpty()) return false.also { ports.notices.info("“${entry.title}” has no username.") }
        val status = ports.clipboard.copy(entry.username)
        ports.notices.info(if (status == "Copied.") "Username copied." else status)
        if (status == "Copied.") used(id)
        return status == "Copied."
    }

    /** Records that login [id] was used now, without the Trezor (its username filled in or copied). */
    fun used(id: String) {
        val v = vault ?: return
        if (v.entries.none { it.id == id }) return
        v.markUsed(id)
        refresh()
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

    /** Item [id]'s versions, oldest first, their public fields only (no Trezor); empty if it can't be read. */
    fun publicHistory(id: String): List<tpm2.vault.Version> =
        runCatching { vault?.publicHistory(id) }.getOrNull().orEmpty()

    /** What to ask before [purgeHistory] of [entry]. */
    fun purgeQuestion(entry: tpm2.vault.Entry): String = buildString {
        val older = entry.versions - 1
        append("“${entry.title}” starts afresh with only its latest version: a new item, with its attached files.\n")
        append("The old one, with its ${if (older == 1) "older version" else "$older older versions"}, goes to the trash (restore it from there, or delete it for good).")
        if (entry.protected) append("\nThe latest secrets are copied: confirm on the Trezor if they aren't revealed yet.")
    }

    /**
     * Purges item [id]'s history ([Vault.purgeHistory]): a new item with its latest version, the old
     * one to the trash. [revealed]: its secrets, if revealed already (else they're revealed now: the
     * Trezor confirms, if protected). The new item's ID, shown selected; `null` if it didn't happen.
     */
    suspend fun purgeHistory(id: String, revealed: Revealed?): String? {
        val vault = vault ?: return null
        val entry = item(id) ?: return null
        val latest = publicHistory(id).lastOrNull() ?: return null
        var own: Revealed? = null
        val secrets = revealed?.takeIf { it.versions.lastOrNull()?.modified == latest.modified }
            ?: reveal(id).also { own = it }
            ?: return null
        try {
            val fresh = attempt { ports.tasks.run("Purging the history of “${entry.title}”…") { vault.purgeHistory(id, secrets) } } ?: return null
            appLog.info { "entry ${id.take(8)}: history purged (${entry.versions} versions): now ${fresh.id.take(8)}" }
            showItem(fresh.id)
            ports.notices.info("“${entry.title}” starts afresh; the old one, with its history, is in the trash")
            return fresh.id
        } finally {
            own?.close()
        }
    }

    /** Deletes item [id] for good (an entry with its history, or an encrypted file); asking first is the front end's. */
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

    /** Adds [item] (no confirmation on the Trezor) and shows it selected; its ID, `null` if it failed. */
    suspend fun add(item: NewItem): String? {
        val vault = vault ?: return null
        val entry = attempt {
            ports.tasks.run("Saving “${item.title}”…") {
                vault.add(item.title, item.username, item.url, item.secret, item.publicNote, item.protect, item.kind, item.fields)
            }
        } ?: return null
        appLog.info { "entry ${entry.id.take(8)}: added (${item.kind.id})" }
        showItem(entry.id)
        return entry.id
    }

    /**
     * Saves [changes] to item [id] (a new version, if anything differs). [revealed]: its secrets, if
     * they're revealed already (unprotecting needs them; a new title re-wraps the key without
     * asking again). Whether it saved.
     */
    suspend fun edit(id: String, changes: ItemChanges, revealed: Revealed? = null): Boolean {
        val vault = vault ?: return false
        val title = changes.title ?: item(id)?.title ?: return false
        val saved = attempt {
            ports.tasks.run("Saving “$title”…") {
                vault.edit(
                    id, changes.title, changes.username, changes.url, changes.password, changes.note, changes.publicNote,
                    revealed = revealed, totp = changes.totp, protected = changes.protect,
                    fields = changes.fields, secretFields = changes.secretFields,
                )
            }
        } != null
        if (saved) appLog.info { "entry ${id.take(8)}: saved" }
        refresh()
        return saved
    }

    /** Whether password [id] has a secret note and a 2FA key (its form shows "saved" or "none"); `null` if it failed. */
    suspend fun openLogin(id: String): LoginSecrets? {
        val vault = vault ?: return null
        val title = item(id)?.title ?: return null
        return attempt { ports.tasks.run("Opening “$title”…") { LoginSecrets(vault.hasSecretNote(id), vault.hasTotp(id)) } }
    }

    /**
     * Encrypts the file at [source] into the vault (attached to entry [entryId], if given): no
     * confirmation; the original stays where it is. A file of its own is shown selected. The file,
     * `null` if it failed.
     */
    suspend fun addFile(source: String, entryId: String? = null): FileEntry? {
        val files = files ?: return null
        val name = fileName(source)
        val file = attempt {
            ports.tasks.run("Encrypting “$name”…") { files.add(source, entryId, progress(files.sizeOf(source))) }
        } ?: return null
        if (entryId == null) {
            appLog.info { "file ${file.id.take(8)}: added" }
            showItem(file.id)
            ports.notices.info("Encrypted “${file.name}”; the original is still at ${files.shown(source, 40)}")
        } else {
            appLog.info { "entry ${entryId.take(8)}: file ${file.id.take(8)} attached" }
            refresh()
        }
        return file
    }

    /** Decrypts [file] to [target] (the Trezor confirms). Whether it did. */
    suspend fun exportFile(file: FileEntry, target: String): Boolean {
        val files = files ?: return false
        attempt { ports.tasks.run("Decrypting “${file.name}”…") { files.export(file.id, target, progress(file.size)) } } ?: return false
        appLog.info { "file ${file.id.take(8)} decrypted to a file (${file.size} B)" }
        appLog.debug { "file ${file.id.take(8)} decrypted to $target" }
        ports.notices.info("Saved to ${files.shown(target, 50)}")
        return true
    }

    /** Decrypts [file] into memory only (the Trezor confirms): its content; `null` if it failed (said why). */
    suspend fun readFile(file: FileEntry, max: Long): ByteArray? {
        val files = files ?: return null
        val content = attempt { ports.tasks.run("Decrypting “${file.name}”…") { files.read(file.id, max, progress(file.size)) } } ?: return null
        appLog.info { "file ${file.id.take(8)} decrypted into memory (${content.size} B)" }
        return content
    }

    /** Saves [content] as [file]'s content: it gets a new ID. The file as it is now; `null` if it failed. */
    suspend fun writeFile(file: FileEntry, content: ByteArray): FileEntry? {
        val files = files ?: return null
        val new = attempt { ports.tasks.run("Saving “${file.name}”…") { files.write(file.id, content, progress(content.size.toLong())) } } ?: return null
        appLog.info { "file ${file.id.take(8)}: edited, saved as ${new.id.take(8)} (${content.size} B)" }
        refresh()
        return new
    }

    /** Imports [file]'s content again from [source] (`null`: where it came from): saved right away, with a new ID. The file as it is now. */
    suspend fun reimportFile(file: FileEntry, source: String?): FileEntry? {
        val files = files ?: return null
        val size = (source ?: file.path)?.let(files::sizeOf) ?: 0
        val new = attempt { ports.tasks.run("Encrypting “${file.name}”…") { files.reimport(file.id, source, progress(size)) } } ?: return null
        appLog.info { "file ${file.id.take(8)}: imported again as ${new.id.take(8)}" }
        refresh()
        return new
    }

    /** Decrypts [file] back to where it came from (asking first if the file there changed). Whether it did. */
    suspend fun restoreFile(file: FileEntry, status: FileStatus): Boolean {
        val files = files ?: return false
        val path = file.path ?: return false
        if (status == FileStatus.CHANGED &&
            !ports.questions.confirm("Restore?", "${files.shown(path, 50)} differs from the vault’s (changed since imported, or edited here).\nReplace it with the vault's?")
        ) return false
        attempt { ports.tasks.run("Decrypting “${file.name}”…") { files.restore(file.id, progress(file.size)) } } ?: return false
        appLog.info { "file ${file.id.take(8)} restored to where it came from" }
        ports.notices.info("Restored to ${files.shown(path, 50)}")
        return true
    }

    /** Gives [file] a new title or note (a new title asks the Trezor once: it shows it when decrypting). The file as saved. */
    suspend fun editFile(file: FileEntry, title: String, note: String): FileEntry? {
        val vault = vault ?: return null
        val saved = attempt { ports.tasks.run("Saving “$title”…") { vault.editFile(file.id, title, note) } } ?: return null
        refresh()
        return saved
    }

    /** How the file where [file] came from compares with the vault's. */
    fun fileStatus(file: FileEntry): FileStatus = files?.status(file) ?: FileStatus.UNKNOWN

    /** Progress for encrypting or decrypting [total] bytes: shown at most once per percent; stopping throws. */
    private fun progress(total: Long): (Long) -> Unit {
        var shownPercent = -1
        return { done ->
            if (ports.progress.isCancelled) throw CancelledException()
            val percent = if (total <= 0) 100 else (done * 100 / total).toInt()
            if (percent != shownPercent) {
                shownPercent = percent
                ports.progress.status("$percent %  (${formatSize(done)} of ${formatSize(total)})", cancellable = true)
            }
        }
    }

    /**
     * Reads the export at [path] (Bitwarden's .json, not the encrypted one, or .csv; Firefox's or
     * Chrome's passwords .csv: see [Imports]) and works out what
     * importing it would do: new entries, changed ones (they get a version), unchanged ones. No
     * confirmation on the Trezor. `null` if it can't be read (said why).
     */
    suspend fun previewImport(path: String, source: ImportSource? = null): ImportPreview? {
        val vault = vault ?: return null
        val name = path.substringAfterLast('/').substringAfterLast('\\')
        val result = attempt {
            val text = ports.localFiles.readText(path)
            when (source) {
                ImportSource.BITWARDEN -> tpm2.vault.importer.BitwardenImport.parse(text, name)
                ImportSource.FIREFOX -> tpm2.vault.importer.BrowserImport.parseFirefox(text)
                ImportSource.CHROME -> tpm2.vault.importer.BrowserImport.parseChrome(text)
                null -> Imports.parse(text, name)
            }
        } ?: return null
        if (result.entries.isEmpty()) return null.also { ports.notices.problem(IllegalArgumentException("$path contains no entries to import.")) }
        val plan = attempt { ports.tasks.run("Comparing ${result.entries.size} entries with the vault…") { vault.planImport(result.entries) } } ?: return null
        appLog.info { "import from a ${result.source} export: ${result.entries.size} entries read, ${result.skipped.size} skipped; plan: ${plan.added} new, ${plan.updated} updated, ${plan.unchanged} unchanged" }
        return ImportPreview(path, plan, result.skipped)
    }

    /** Imports what [preview] says (the vault is written once, at the end), then offers to delete the export. Whether it imported. */
    suspend fun applyImport(preview: ImportPreview): Boolean {
        val vault = vault ?: return false
        val plan = preview.plan
        if (plan.added + plan.updated > 0) {
            val total = plan.items.size
            attempt { ports.tasks.run("Importing…") { vault.applyImport(plan) { done -> ports.progress.status("$done of $total") } } } ?: return false
            update(search = "", orSearch = null)
        }
        appLog.info { "imported: ${plan.added} new, ${plan.updated} updated" }
        ports.notices.info("Imported: ${plan.added} new, ${plan.updated} updated, ${plan.unchanged} unchanged")
        if (ports.questions.confirm("Delete the export?", "The export holds all your passwords unencrypted.\nDelete it now?\n\n${preview.path}")) {
            attempt { ports.localFiles.delete(preview.path) }?.also { appLog.info { "the export was deleted" } }
        }
        return true
    }

    /** Item [id] among all the vault's (shown or not). */
    private fun item(id: String) = vault?.let { v -> v.entries.find { it.id == id } ?: v.files.find { it.id == id }?.asItem() }

    /** Runs [block], reporting what it throws (not that the user cancelled); `null` then. */
    private inline fun <T> attempt(block: () -> T): T? = try {
        block()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: CancelledException) {
        appLog.info { "cancelled by the user" }
        null
    } catch (e: Exception) {
        ports.notices.problem(e)
        null
    }

    private fun update(
        search: String = list.value.search,
        typeFilter: ItemKind? = list.value.typeFilter,
        selectedId: String? = list.value.selectedId,
        orSearch: String? = list.value.orSearch,
        sort: ListSort = list.value.sort,
        marked: Set<String> = list.value.marked,
        trash: Boolean = list.value.trash,
    ) {
        val vault = vault
        val items = vault?.let { v -> v.entries + v.files.map { it.asItem() } }.orEmpty()
        listState.value = ItemList.of(
            vault != null, items, search, typeFilter, selectedId, orSearch, sort, marked, trash, searchOptions,
            older = { e -> vault?.let { v -> runCatching { v.publicHistory(e.id).dropLast(1) }.getOrNull() }.orEmpty() },
            date = listDate,
        )
    }
}
