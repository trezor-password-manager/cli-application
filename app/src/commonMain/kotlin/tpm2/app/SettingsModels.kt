package tpm2.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import tpm2.vault.DeviceHint
import tpm2.vault.GeneratorSettings
import tpm2.vault.Settings
import tpm2.vault.SyncTarget
import tpm2.vault.Vault

/** This computer's settings and places, where the platform keeps them (a file, on the desktop). */
interface ComputerConfig {
    val settings: Settings
    fun saveSettings(settings: Settings)

    /** Where vaults are synced to. */
    val places: List<SyncTarget>
    fun savePlaces(places: List<SyncTarget>)

    /** Whether this computer syncs vault [vaultId]. */
    fun syncOn(vaultId: String): Boolean
    fun setSync(vaultId: String, on: Boolean)

    /** The browser extensions paired here; [unpair] one, and it can't ask any more. */
    val browsers: List<tpm2.vault.BrowserLink> get() = emptyList()
    fun unpair(id: String) {}
}

/** What a sync place is like, and what's done with its sign-in, on this platform. */
interface SyncPlaces {
    enum class Status(val text: String) {
        SIGNED_IN("signed in"),
        SIGN_IN_NEEDED("sign in needed (F7)"),
        OK("ok"),
        FOLDER_MISSING("folder missing"),
        UNKNOWN("unknown kind: update tpm2"),
    }

    fun status(place: SyncTarget): Status

    /** Whether it can be looked into now: signed in, or the folder is there. */
    fun usable(place: SyncTarget): Boolean = status(place) == Status.SIGNED_IN || status(place) == Status.OK

    /** A short ID for a new place of [type], none of [taken]. */
    fun newId(type: String, taken: Collection<String>): String

    /** Whether Google Drive can be signed in to (this build has a client for it). */
    fun hasGoogleClient(): Boolean

    /** A place just signed in to as [account]: itself, or the one of [existing] with that account (signed in again). */
    fun settle(signedIn: SyncTarget, account: String?, existing: List<SyncTarget>): SyncTarget

    /** Moves [from]'s sign-in to [to], replacing [to]'s. */
    fun adopt(from: SyncTarget, to: SyncTarget)

    /** Signs out of [place] (forgets its sign-in). */
    fun forget(place: SyncTarget)
}

/** Which settings window: the vault's, or this computer's (Tools). */
enum class SettingsPage(val title: String) {
    VAULT("Vault settings"),
    COMPUTER("This computer"),
    GENERATOR("Password generator"),
    SYNC("Sync places"),
}

/**
 * The open vault's settings window (Vault › Vault settings): its name and whether new entries are
 * protected (kept in the vault), whether this computer syncs it, and its Trezors, each armed, locked
 * or missing. Import and Change vault save first, then the front end does them ([State.next]).
 */
class VaultSettingsModel(
    private val session: AppSession,
    private val config: ComputerConfig,
    connected: List<ConnectedTrezor>,
    private val canImport: Boolean = false,
    private val canChangeVault: Boolean = false,
    /** The Trezors known to open the vault (by default, the open vault's). */
    devices: List<DeviceHint> = session.vault?.devices.orEmpty(),
) {
    enum class Action { HELP, SAVE, IMPORT, CHANGE_VAULT, CANCEL }

    enum class Next { IMPORT, CHANGE_VAULT }

    enum class TrezorState(val text: String) { ARMED("armed"), LOCKED("locked"), MISSING("missing"), UNREADABLE("can't read it") }

    data class TrezorRow(val name: String, val state: TrezorState)

    data class State(
        /** A vault is open (else there's nothing to set but which one to open). */
        val open: Boolean,
        val label: String,
        val protectNew: Boolean,
        val syncOn: Boolean,
        /** There are places to sync to. */
        val places: Boolean,
        val trezors: List<TrezorRow>,
        val error: String? = null,
        val done: Boolean = false,
        val next: Next? = null,
    )

    private val vault: Vault? = session.vault
    private val stateFlow = MutableStateFlow(
        State(
            open = vault != null,
            label = vault?.label.orEmpty(),
            protectNew = vault?.protectNew ?: true,
            syncOn = vault?.let { config.syncOn(it.id) } ?: false,
            places = config.places.isNotEmpty(),
            trezors = devices.map { d ->
                val here = connected.firstOrNull { it.hint.id == d.id }
                TrezorRow(Vault.describe(d), when {
                    here == null -> TrezorState.MISSING
                    here.problem != null -> TrezorState.UNREADABLE
                    here.unlocked == false -> TrezorState.LOCKED
                    else -> TrezorState.ARMED
                })
            },
        ),
    )
    val state: StateFlow<State> = stateFlow.asStateFlow()
    private val now get() = stateFlow.value

    val keys: List<FormKey<Action>> get() = listOfNotNull(
        FormKey(Action.HELP, 1, "Help"),
        FormKey(Action.SAVE, 2, "Save"),
        if (canImport && now.open) FormKey(Action.IMPORT, 5, "Import") else null,
        if (canChangeVault) FormKey(Action.CHANGE_VAULT, 6, "Change vault") else null,
        FormKey(Action.CANCEL, 10, "Cancel"),
    )

    fun setLabel(text: String) { stateFlow.value = now.copy(label = text, error = null) }
    fun setProtectNew(on: Boolean) { stateFlow.value = now.copy(protectNew = on) }
    fun setSyncOn(on: Boolean) { stateFlow.value = now.copy(syncOn = on) }

    /** Saves it: the name and protection in the vault, the sync on this computer (it starts or stops). */
    fun save(then: Next? = null): Boolean {
        val vault = vault
        if (vault != null) {
            try {
                val label = now.label.trim()
                if (label != vault.label) vault.rename(label)
                if (now.protectNew != vault.protectNew) vault.setProtectNew(now.protectNew)
                if (now.syncOn != config.syncOn(vault.id)) {
                    config.setSync(vault.id, now.syncOn)
                    appLog.info { "vault ${vault.id.take(8)}: sync ${if (now.syncOn) "on" else "off"}" }
                    session.restartSync() // nothing, if off
                }
            } catch (e: Exception) {
                stateFlow.value = now.copy(error = e.message ?: "Couldn't save the settings.")
                return false
            }
            session.refresh()
        }
        stateFlow.value = now.copy(done = true, next = then)
        return true
    }
}

/**
 * This computer's settings window (Tools › This computer): privacy mode, the list, the clipboard,
 * the log, browser extensions (and the ones paired: [unpair] one, at once).
 */
class ComputerSettingsModel(private val config: ComputerConfig) {
    enum class Action { HELP, SAVE, CANCEL }
    enum class Switch { PRIVACY, ASK_PASSPHRASE, SHOW_TIME, SHOW_DETAILS, SEARCH_WHOLE_WORDS, SEARCH_HISTORY, DEBUG_LOG, BROWSER }

    data class State(
        val switches: Map<Switch, Boolean>,
        /** Seconds a copied password stays in the clipboard, as typed. */
        val clipboardSeconds: String,
        /** Which date the list shows (Date to show). */
        val listDate: tpm2.vault.ListDate = tpm2.vault.ListDate.MODIFIED,
        val error: String? = null,
        val done: Boolean = false,
    ) {
        fun on(switch: Switch) = switches[switch] == true
    }

    private val stateFlow = config.settings.let { s ->
        MutableStateFlow(State(
            mapOf(
                Switch.PRIVACY to s.privacyMode, Switch.ASK_PASSPHRASE to s.askPassphrase, Switch.SHOW_TIME to s.showTime, Switch.SHOW_DETAILS to s.showDetails,
                Switch.SEARCH_WHOLE_WORDS to s.searchWholeWords, Switch.SEARCH_HISTORY to s.searchHistory,
                Switch.DEBUG_LOG to s.debugLog, Switch.BROWSER to s.browser,
            ),
            s.clipboardSeconds.toString(),
            s.listDate,
        ))
    }
    val state: StateFlow<State> = stateFlow.asStateFlow()
    private val now get() = stateFlow.value

    val keys = listOf(FormKey(Action.HELP, 1, "Help"), FormKey(Action.SAVE, 2, "Save"), FormKey(Action.CANCEL, 10, "Cancel"))

    fun set(switch: Switch, on: Boolean) { stateFlow.value = now.copy(switches = now.switches + (switch to on)) }

    /** Date to show: the choices, as named ([ListColumns.dateLabel]), in order. */
    val dates: List<tpm2.vault.ListDate> = tpm2.vault.ListDate.entries

    fun setListDate(date: tpm2.vault.ListDate) { stateFlow.value = now.copy(listDate = date) }

    /** The browser extensions paired here. */
    private val browsersFlow = MutableStateFlow(config.browsers)
    val browsers: StateFlow<List<tpm2.vault.BrowserLink>> = browsersFlow.asStateFlow()

    /** When [link] was paired, as shown beside it: `paired 22.12.2026`. */
    fun pairedText(link: tpm2.vault.BrowserLink): String = "paired " + formatDate(link.added)

    /** Unpairs browser [id] right away (not on Save): it can't ask any more. */
    fun unpair(id: String) {
        config.unpair(id)
        browsersFlow.value = config.browsers
        appLog.info { "browser $id unpaired" }
    }
    fun setClipboardSeconds(text: String) { stateFlow.value = now.copy(clipboardSeconds = text, error = null) }

    /** Checks and saves them (the front end applies them then). */
    fun save(): Boolean {
        val settings = config.settings.copy(
            privacyMode = now.on(Switch.PRIVACY), askPassphrase = now.on(Switch.ASK_PASSPHRASE), showTime = now.on(Switch.SHOW_TIME), listDate = now.listDate, showDetails = now.on(Switch.SHOW_DETAILS),
            debugLog = now.on(Switch.DEBUG_LOG), clipboardSeconds = now.clipboardSeconds.toIntOrNull() ?: 0,
            browser = now.on(Switch.BROWSER),
            searchWholeWords = now.on(Switch.SEARCH_WHOLE_WORDS), searchHistory = now.on(Switch.SEARCH_HISTORY),
        )
        return saveChecked(settings, config) { stateFlow.value = now.copy(error = it) }.also { if (it) stateFlow.value = now.copy(done = true) }
    }
}

/** The password generator's window (Tools › Password generator): the length and the kinds of characters. */
class GeneratorSettingsModel(private val config: ComputerConfig) {
    enum class Action { HELP, SAVE, CANCEL }
    enum class Kind { LOWERCASE, UPPERCASE, DIGITS, SYMBOLS, AVOID_AMBIGUOUS }

    data class State(val length: String, val kinds: Set<Kind>, val error: String? = null, val done: Boolean = false)

    private val stateFlow = config.settings.generator.let { g ->
        MutableStateFlow(State(g.length.toString(), buildSet {
            if (g.lowercase) add(Kind.LOWERCASE)
            if (g.uppercase) add(Kind.UPPERCASE)
            if (g.digits) add(Kind.DIGITS)
            if (g.symbols) add(Kind.SYMBOLS)
            if (g.avoidAmbiguous) add(Kind.AVOID_AMBIGUOUS)
        }))
    }
    val state: StateFlow<State> = stateFlow.asStateFlow()
    private val now get() = stateFlow.value

    val keys = listOf(FormKey(Action.HELP, 1, "Help"), FormKey(Action.SAVE, 2, "Save"), FormKey(Action.CANCEL, 10, "Cancel"))

    fun setLength(text: String) { stateFlow.value = now.copy(length = text, error = null) }
    fun set(kind: Kind, on: Boolean) { stateFlow.value = now.copy(kinds = if (on) now.kinds + kind else now.kinds - kind, error = null) }

    fun save(): Boolean {
        val k = now.kinds
        val generator = GeneratorSettings(
            length = now.length.toIntOrNull() ?: 0,
            lowercase = Kind.LOWERCASE in k, uppercase = Kind.UPPERCASE in k, digits = Kind.DIGITS in k,
            symbols = Kind.SYMBOLS in k, avoidAmbiguous = Kind.AVOID_AMBIGUOUS in k,
        )
        val problem = runCatching { generator.validate() }.exceptionOrNull()
        if (problem != null) return false.also { stateFlow.value = now.copy(error = problem.message ?: "Check the settings.") }
        return saveChecked(config.settings.copy(generator = generator), config) { stateFlow.value = now.copy(error = it) }
            .also { if (it) stateFlow.value = now.copy(done = true) }
    }
}

/** Saves [settings] if they're valid; else says why through [fail]. */
private fun saveChecked(settings: Settings, config: ComputerConfig, fail: (String) -> Unit): Boolean {
    val problem = runCatching { settings.validate() }.exceptionOrNull()
    if (problem != null) return false.also { fail(problem.message ?: "Invalid settings") }
    return try {
        config.saveSettings(settings)
        true
    } catch (e: Exception) {
        false.also { fail(e.message ?: "Couldn't save the settings.") }
    }
}

/**
 * Where vaults are synced to (Tools › Sync places): Google Drive accounts and folders. Signing in to
 * Google, choosing a folder, asking before removing and browsing a place are the front end's; it
 * tells the model what came of them. Saved with Save; cancelled, what was signed in to here is
 * signed out of again ([cancel]).
 */
class SyncPlacesModel(
    private val config: ComputerConfig,
    private val places: SyncPlaces,
    /** Whether the front end can list a place's vaults (Browse). */
    private val canBrowse: Boolean = true,
) {
    enum class Action { HELP, SAVE, BROWSE, ADD_GOOGLE, ADD_FOLDER, SIGN_IN, REMOVE, CANCEL }

    data class Row(val place: SyncTarget, val status: SyncPlaces.Status)

    data class State(
        val rows: List<Row>,
        val selected: Int = 0,
        val error: String? = null,
        val done: Boolean = false,
    ) {
        val place: SyncTarget? get() = rows.getOrNull(selected)?.place
    }

    private val original = config.places
    private val targets = original.toMutableList()
    private val added = mutableSetOf<String>()
    private val removed = mutableListOf<SyncTarget>()
    private val stateFlow = MutableStateFlow(State(rows()))
    val state: StateFlow<State> = stateFlow.asStateFlow()
    private val now get() = stateFlow.value

    /** The places set up here (to look there for vaults not here yet), once saved. */
    val addedPlaces: List<SyncTarget> get() = targets.filter { it.id in added }

    /** Something changed (to ask before discarding it). */
    val changed: Boolean get() = targets != original

    /** Under the list: what Enter does. */
    val hint: String get() = if (targets.isEmpty() || !canBrowse) "" else "F3 (or Enter) lists the vaults in a place, to check them out on this computer."

    val keys: List<FormKey<Action>> get() {
        val t = now.place
        return listOfNotNull(
            FormKey(Action.HELP, 1, "Help"),
            FormKey(Action.SAVE, 2, "Save"),
            if (t != null && canBrowse && places.usable(t)) FormKey(Action.BROWSE, 3, "Browse") else null,
            FormKey(Action.ADD_GOOGLE, 5, "Google"),
            FormKey(Action.ADD_FOLDER, 6, "Folder"),
            if (t?.type == SyncTarget.GOOGLE_DRIVE) FormKey(Action.SIGN_IN, 7, "Sign in") else null,
            if (t != null) FormKey(Action.REMOVE, 8, "Remove") else null,
            FormKey(Action.CANCEL, 10, "Cancel"),
        )
    }

    private fun rows() = targets.map { Row(it, places.status(it)) }

    private fun show(select: String? = now.place?.id, error: String? = null) {
        val rows = rows()
        stateFlow.value = State(rows, rows.indexOfFirst { it.place.id == select }.coerceAtLeast(0), error)
    }

    private fun replace(target: SyncTarget) {
        val i = targets.indexOfFirst { it.id == target.id }
        if (i >= 0) targets[i] = target else targets += target
    }

    fun select(index: Int) { stateFlow.value = now.copy(selected = index.coerceIn(0, (now.rows.size - 1).coerceAtLeast(0)), error = null) }

    /** Browse: the place to list (it must be usable); `null`: it can't be now (said why). */
    fun browsable(): SyncTarget? {
        val t = now.place ?: return null
        if (places.usable(t)) return t
        show(error = if (t.type == SyncTarget.GOOGLE_DRIVE) "Sign in first (F7)." else "The folder isn't there.")
        return null
    }

    /** A new Google Drive place to sign in to; `null` if this build can't (said why). */
    fun newGoogle(): SyncTarget? {
        if (!places.hasGoogleClient()) return null.also { show(error = "This build of tpm2 has no Google client (see docs/google-oauth.md).") }
        return SyncTarget(id = places.newId(SyncTarget.GOOGLE_DRIVE, (targets + removed + original).map { it.id }), type = SyncTarget.GOOGLE_DRIVE)
    }

    /** [fresh] was signed in to as [account]: a new place, or one set up already (signed in again). */
    fun googleSignedIn(fresh: SyncTarget, account: String?) {
        val settled = places.settle(fresh, account, targets)
        if (settled.id == fresh.id) added += fresh.id
        replace(settled)
        show(settled.id, if (settled.id != fresh.id) "${settled.title} was set up already; signed in to it again." else null)
    }

    /** The folder [dir] (absolute) to sync to; one set up already is just selected. */
    fun addFolder(dir: String) {
        targets.find { it.type == SyncTarget.FOLDER && it.path == dir }?.let { return show(it.id) }
        val t = SyncTarget(id = places.newId(SyncTarget.FOLDER, (targets + removed + original).map { it.id }), type = SyncTarget.FOLDER, name = "Folder $dir", path = dir)
        added += t.id
        replace(t)
        show(t.id)
    }

    /**
     * Sign in again: the highlighted Google place, and a place to sign in to aside (it keeps its
     * sign-in unless it's the same account); `null`: not a Google place (said why).
     */
    fun signInAgain(): Pair<SyncTarget, SyncTarget>? {
        val t = now.place ?: return null
        if (t.type != SyncTarget.GOOGLE_DRIVE) return null.also { show(error = "Only Google Drive needs signing in.") }
        return t to t.copy(id = "${t.id}-signing-in")
    }

    /** Signing in to [t] again (aside, as [scratch]) ended: as [account], or cancelled (`null` [signedIn]). */
    fun signedInAgain(t: SyncTarget, scratch: SyncTarget, signedIn: Boolean, account: String?) {
        if (!signedIn) {
            places.forget(scratch)
            return show()
        }
        if (account != null && t.account != null && account != t.account) {
            places.forget(scratch)
            appLog.warn { "signing in to ${t.id} as another Google account than ${t.id}'s: kept the old sign-in" }
            return show(error = "Signed in as $account, not ${t.account}: nothing changed. Another account: F5 adds it.")
        }
        try {
            places.adopt(scratch, t)
            // A place set up without knowing its account learns it.
            if (t.account == null && account != null) replace(t.copy(account = account, name = "Google Drive ($account)"))
            appLog.info { "signed in to ${t.id} again" }
            show()
        } catch (e: Exception) {
            places.forget(scratch)
            show(error = e.message ?: "Couldn't sign in.")
        }
    }

    /** Stops syncing with the highlighted place (asking first is the front end's); what's there is kept. */
    fun remove() {
        val t = now.place ?: return
        targets.remove(t)
        if (t.id in added) {
            added -= t.id
            places.forget(t)
        } else {
            removed += t
        }
        show()
    }

    /** Saves the places; the removed ones are signed out of. */
    fun save(): Boolean {
        if (changed) {
            try {
                config.savePlaces(targets.toList())
            } catch (e: Exception) {
                return false.also { show(error = e.message ?: "Couldn't save the places.") }
            }
            appLog.info {
                "sync places saved: " + targets.joinToString { t -> "${t.id} (${t.type})" }.ifEmpty { "none" } +
                    (if (added.isEmpty()) "" else "; added ${added.joinToString()}") +
                    (if (removed.isEmpty()) "" else "; removed ${removed.joinToString { it.id }}")
            }
            removed.forEach { runCatching { places.forget(it) } }
        }
        stateFlow.value = now.copy(done = true)
        return true
    }

    /** Closed without saving: what was signed in to here is signed out of again. */
    fun cancel() {
        if (now.done) return
        added.mapNotNull { id -> targets.find { it.id == id } }.forEach(places::forget)
    }
}
