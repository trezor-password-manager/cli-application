package tpm2.gui

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import tpm2.app.asBrowserLinks
import tpm2.app.AppLog
import tpm2.app.TextFileModel
import tpm2.app.AppPorts
import tpm2.app.AppSession
import tpm2.app.CommandId
import tpm2.app.CommandState
import tpm2.app.Commands
import tpm2.app.DesktopFiles
import tpm2.app.DevicePrompts
import tpm2.app.FolderVault
import tpm2.app.Key
import tpm2.app.MenuId
import tpm2.app.Notices
import tpm2.app.PassphraseAnswer
import tpm2.app.PinKind
import tpm2.app.Progress
import tpm2.app.Questions
import tpm2.app.RevealModel
import tpm2.app.BrowseModel
import tpm2.app.PlaceVaults
import tpm2.vault.SyncTarget
import kotlinx.coroutines.CompletableDeferred
import tpm2.app.SyncPlacesModel
import tpm2.app.DesktopSyncPlaces
import tpm2.app.openBrowser
import tpm2.sync.GoogleAuth
import tpm2.sync.GoogleDriveProvider
import tpm2.sync.SyncCancelledException
import tpm2.sync.SyncTargets
import tpm2.app.NewVaultModel
import tpm2.app.ImportPreview
import tpm2.app.SettingsPage
import tpm2.app.VaultSettingsModel
import tpm2.app.ComputerSettingsModel
import tpm2.app.GeneratorSettingsModel
import tpm2.app.asComputerConfig
import tpm2.app.FileFormModel
import tpm2.vault.FileEntry
import tpm2.app.EntryFormModel
import tpm2.app.ItemFormModel
import tpm2.app.CardFormModel
import tpm2.app.SeedFormModel
import tpm2.app.SystemClipboard
import tpm2.app.Tasks
import tpm2.app.UiThread
import tpm2.app.SessionDevice
import tpm2.app.UsbDevice
import tpm2.app.askingPassphrase
import tpm2.app.VaultChoiceModel
import tpm2.app.FolderLocations
import tpm2.vault.AppFolder
import java.nio.file.Path
import tpm2.app.Workspace
import tpm2.vault.Entry
import tpm2.vault.ItemKind
import tpm2.vault.Revealed
import tpm2.vault.Settings
import tpm2.vault.VaultFolder
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** The app's log (see tpm2.app.AppLog). Never passwords, notes, keys, PINs, passphrases or tokens. */
internal val log = io.github.oshai.kotlinlogging.KotlinLogging.logger("tpm2.app")

/** What the app thread waits for an answer to; the window shows it and completes [answer]. */
sealed interface Ask {
    class Pin(val kind: PinKind, val answer: CompletableFuture<String?>) : Ask
    class Passphrase(val answer: CompletableFuture<PassphraseAnswer?>) : Ask
    class Confirm(val title: String, val text: String, val answer: CompletableFuture<Boolean>) : Ask

    /** Vault › Save as: the copy's name and the (data) folder it goes in; `null`: cancelled. */
    class SaveAs(val name: String, val folder: String, val answer: CompletableFuture<Pair<String, String>?>) : Ask

    /**
     * Vault › Merge with vault: which of [copies] to merge, or ([elsewhere]) a folder to look in;
     * `null`: cancelled.
     */
    class MergeFrom(val copies: List<tpm2.app.VaultCopy>, val elsewhere: Boolean, val answer: CompletableFuture<MergePick?>) : Ask

    /** Vault › Merge with vault, a copy chosen: the groups to merge ticked in [model]; whether to merge. */
    class Merge(val model: tpm2.app.MergeModel, val answer: CompletableFuture<Boolean>) : Ask
}

/** What [Ask.MergeFrom] answers: a copy, or a folder to look for copies in. */
sealed interface MergePick {
    data class Copy(val copy: tpm2.app.VaultCopy) : MergePick
    data class Folder(val path: String) : MergePick
}

/** A long action running: what it is, how it goes, whether it can be stopped. */
data class Busy(val message: String, val status: String = "", val cancellable: Boolean = false)

/** A short message at the bottom of the window ([id] tells two equal ones apart). */
data class Message(val text: String, val error: Boolean, val id: Long)

/**
 * The GUI without its drawing: the session (the core) and the ports it reaches the user through.
 *
 * The session runs on one thread of its own (the app thread), one action at a time, as the TUI runs
 * it on its single thread: so a question or a Trezor prompt (which the core asks and waits for)
 * blocks that thread, not the window, which shows it ([ask]) and answers. Everything the window
 * draws is a [StateFlow].
 */
class Gui(
    val workspace: Workspace,
    /** The Trezor, reached through these prompts (a stand-in in the tests). */
    newDevice: (DevicePrompts, Progress) -> SessionDevice = ::UsbDevice,
) : AutoCloseable {
    private val executor = Executors.newSingleThreadExecutor { Thread(it, "tpm2-app").apply { isDaemon = true } }
    private val scope = CoroutineScope(SupervisorJob() + executor.asCoroutineDispatcher())

    private val busyFlow = MutableStateFlow<Busy?>(null)
    val busy: StateFlow<Busy?> = busyFlow.asStateFlow()

    private val askFlow = MutableStateFlow<Ask?>(null)
    val ask: StateFlow<Ask?> = askFlow.asStateFlow()

    private val messageFlow = MutableStateFlow<Message?>(null)
    val message: StateFlow<Message?> = messageFlow.asStateFlow()
    private val messages = AtomicLong()

    /** Something failed: shown until dismissed. */
    private val problemFlow = MutableStateFlow<String?>(null)
    val problem: StateFlow<String?> = problemFlow.asStateFlow()

    private val settingsFlow = MutableStateFlow(workspace.settings)
    val settings: StateFlow<Settings> = settingsFlow.asStateFlow()

    /** Tools › Text size: how much larger everything is drawn (1: as the system draws it); kept with the window's place. */
    private val textScaleFlow = MutableStateFlow(1f)
    val textScale: StateFlow<Float> = textScaleFlow.asStateFlow()

    fun setTextScale(scale: Float) {
        textScaleFlow.value = scale.coerceIn(TEXT_SCALES.first(), TEXT_SCALES.last())
    }

    /**
     * The list's columns dragged to a width (by column, in dp); the others as wide as they start.
     * Kept with the window's place.
     */
    private val columnWidthsFlow = MutableStateFlow<Map<Int, Float>>(emptyMap())
    val columnWidths: StateFlow<Map<Int, Float>> = columnWidthsFlow.asStateFlow()

    fun setColumnWidths(widths: Map<Int, Float>) {
        columnWidthsFlow.value = widths
    }

    /** Column [column] dragged to [dp] wide; `null`: back to its own width (a double click on its edge). */
    fun setColumnWidth(column: Int, dp: Float?) {
        columnWidthsFlow.value = if (dp == null) columnWidthsFlow.value - column else columnWidthsFlow.value + (column to dp)
    }

    /** Ctrl+plus, Ctrl+minus: the next size up or down. */
    fun stepTextScale(step: Int) {
        val now = TEXT_SCALES.indexOfFirst { it >= textScaleFlow.value - 0.001f }.takeIf { it >= 0 } ?: TEXT_SCALES.lastIndex
        setTextScale(TEXT_SCALES[(now + step).coerceIn(TEXT_SCALES.indices)])
    }

    /** Help or About, shown until closed: its title and text. */
    private val textFlow = MutableStateFlow<Pair<String, String>?>(null)
    val text: StateFlow<Pair<String, String>?> = textFlow.asStateFlow()

    /** The menu open; `null`: none. */
    private val openMenuFlow = MutableStateFlow<MenuId?>(null)
    val openMenu: StateFlow<MenuId?> = openMenuFlow.asStateFlow()

    /** The open menu's highlighted line (by the keys), an index into [Commands.menu]; -1: none. */
    private val highlightFlow = MutableStateFlow(-1)
    val highlight: StateFlow<Int> = highlightFlow.asStateFlow()

    /** Opens [menu] (closes the menus, if `null`); [byKey]: its first item highlighted. */
    fun openMenu(menu: MenuId?, byKey: Boolean = false) {
        openMenuFlow.value = menu
        highlightFlow.value = -1
        if (menu != null && byKey) moveHighlight(1)
    }

    /**
     * A key while a menu is open: ↑ ↓ move between its items (the enabled ones), Enter runs the one
     * highlighted, Esc closes it, ← → open the menu beside it. Whether the key was one of those.
     */
    fun menuKey(key: MenuKey): Boolean {
        val menu = openMenuFlow.value ?: return false
        when (key) {
            MenuKey.UP -> moveHighlight(-1)
            MenuKey.DOWN -> moveHighlight(1)
            MenuKey.LEFT, MenuKey.RIGHT -> {
                val menus = MenuId.entries
                openMenu(menus[(menus.indexOf(menu) + if (key == MenuKey.LEFT) -1 else 1).mod(menus.size)], byKey = true)
            }
            MenuKey.ENTER -> {
                val line = Commands.menu(menu, commandState()).getOrNull(highlightFlow.value) as? tpm2.app.MenuLine.Item
                openMenu(null)
                if (line != null && line.enabled) command(line.command.id)
            }
            MenuKey.ESCAPE -> openMenu(null)
        }
        return true
    }

    private fun moveHighlight(step: Int) {
        val menu = openMenuFlow.value ?: return
        val lines = Commands.menu(menu, commandState())
        val usable = lines.indices.filter { (lines[it] as? tpm2.app.MenuLine.Item)?.enabled == true }
        if (usable.isEmpty()) return
        val now = usable.indexOf(highlightFlow.value)
        highlightFlow.value = usable[if (now < 0) (if (step > 0) 0 else usable.lastIndex) else (now + step).mod(usable.size)]
    }

    /** Something is shown over the window (a prompt, the busy window, an error, a text, a window): it takes the keys. */
    fun dialogShown() = askFlow.value != null || busyFlow.value != null || problemFlow.value != null || textFlow.value != null ||
        revealFlow.value != null || chooseFlow.value != null || formFlow.value != null || fileFlow.value != null ||
        settingsWindowFlow.value != null || newVaultFlow.value != null || importFlow.value != null || signInFlow.value != null ||
        browseFlow.value != null || placeChoiceFlow.value != null

    /** A sync place's vaults shown (to check out, open, remove); `null`: none. */
    private val browseFlow = MutableStateFlow<Browsing?>(null)
    val browsing: StateFlow<Browsing?> = browseFlow.asStateFlow()

    /** Which sync place to get a vault from (when there are several); `null`: not asking. */
    private val placeChoiceFlow = MutableStateFlow<PlaceChoice?>(null)
    val placeChoice: StateFlow<PlaceChoice?> = placeChoiceFlow.asStateFlow()

    /** Chooses a folder (the system's chooser; the tests give one). */
    internal var pickFolder: (String, java.io.File) -> String? = ::chooseFolder

    /** Getting vaults from sync places. */
    private val placeVaults by lazy { PlaceVaults(workspace, tasks, prompts, notices) }

    /** Signing in to Google (in the browser); `null`: not now. */
    private val signInFlow = MutableStateFlow<GoogleSignIn?>(null)
    val signIn: StateFlow<GoogleSignIn?> = signInFlow.asStateFlow()

    /** The sync places as this computer reaches them. */
    internal var syncPlaces: tpm2.app.SyncPlaces = DesktopSyncPlaces()

    /** A new vault's form, and the folder it goes in; `null`: none. */
    private val newVaultFlow = MutableStateFlow<NewVaultModel?>(null)
    val newVault: StateFlow<NewVaultModel?> = newVaultFlow.asStateFlow()
    @Volatile private var newVaultIn: AppFolder? = null

    /** What an import will do, to go ahead or not; `null`: none. */
    private val importFlow = MutableStateFlow<ImportPreview?>(null)
    val importPlan: StateFlow<ImportPreview?> = importFlow.asStateFlow()

    /** A settings window shown (a VaultSettingsModel, ComputerSettingsModel or GeneratorSettingsModel); `null`: none. */
    private val settingsWindowFlow = MutableStateFlow<Any?>(null)
    val settingsWindow: StateFlow<Any?> = settingsWindowFlow.asStateFlow()

    /** The settings window's state when shown: Cancel asks if it changed since. */
    @Volatile private var settingsBase: Any? = null

    /** This computer's settings and places, as the core's settings windows reach them. */
    private val config = workspace.asComputerConfig { vaultFolder }

    /** An encrypted file's window; `null`: none. */
    private val fileFlow = MutableStateFlow<FileFormModel?>(null)
    val file: StateFlow<FileFormModel?> = fileFlow.asStateFlow()

    /** The file window was opened from its item's window ([fileFromOwner]): it tells it what changed there. */
    @Volatile private var fileOpener: ((old: String, now: FileEntry?) -> Unit)? = null
    @Volatile var fileFromOwner = false
        private set

    /** The reveal window shows the file window's item (Belongs to): its files aren't opened from there. */
    @Volatile private var revealForFile: FileFormModel? = null

    /** The form shown (an [EntryFormModel] or an [ItemFormModel]); `null`: none. */
    private val formFlow = MutableStateFlow<Any?>(null)
    val form: StateFlow<Any?> = formFlow.asStateFlow()

    /** The form's state when it was shown (and its secrets revealed): Cancel asks if it changed since. */
    @Volatile private var formBase: Any? = null

    /** Revealed by the reveal window (F4 Edit there): the form's, wiped when it closes. */
    @Volatile private var formRevealed: Revealed? = null

    /** Choosing the vault to open; `null`: not now. */
    private val chooseFlow = MutableStateFlow<VaultChoiceModel?>(null)
    val choose: StateFlow<VaultChoiceModel?> = chooseFlow.asStateFlow()

    /** The data folder the vault is in (or will be, once one is chosen). */
    @Volatile private var folder: AppFolder = workspace.folder(null)

    /** The revealed item's window; `null`: none. Its secrets are [revealed]'s, wiped when it closes. */
    private val revealFlow = MutableStateFlow<RevealModel?>(null)
    val reveal: StateFlow<RevealModel?> = revealFlow.asStateFlow()
    @Volatile private var revealed: Revealed? = null

    /** The open vault's folder. */
    @Volatile private var vaultFolder: VaultFolder? = null

    @Volatile private var cancelled = false
    @Volatile private var onCancel: (() -> Unit)? = null

    private val clipboard = SystemClipboard()

    /** The Trezor's prompts and how waiting for it goes. */
    private val prompts = object : DevicePrompts, Progress {
        override fun pin(kind: PinKind): String? = waitFor { Ask.Pin(kind, it) }
        override fun passphrase(): PassphraseAnswer? = waitFor { Ask.Passphrase(it) }
        override fun status(text: String, cancellable: Boolean, onCancel: (() -> Unit)?) {
            this@Gui.onCancel = onCancel
            busyFlow.value = (busyFlow.value ?: Busy("")).copy(status = text, cancellable = cancellable)
        }
        override val isCancelled get() = cancelled
    }

    private val notices = object : Notices {
        override fun info(text: String) = say(text, error = false)
        override fun error(text: String) = say(text, error = true)
        override fun problem(error: Throwable) {
            if (error is tpm2.app.CancelledException) return // the user knows
            log.warn(error) { "error shown: ${error.message ?: error.javaClass.simpleName}" }
            // Another tpm2 holds the Trezor: it can be stopped from here (on the app thread, after what runs now).
            if (error is tpm2.app.TrezorInUseException) {
                scope.launch { stopOther(error) }
                return
            }
            problemFlow.value = error.message ?: error.javaClass.simpleName
        }
    }

    private val tasks = object : Tasks {
        override suspend fun <T> run(message: String, task: () -> T): T {
            val before = busyFlow.value
            cancelled = false
            busyFlow.value = Busy(message)
            try {
                return task()
            } finally {
                busyFlow.value = before
                onCancel = null
            }
        }
    }

    private val questions = object : Questions {
        override fun confirm(title: String, text: String): Boolean = waitFor { Ask.Confirm(title, text, it) }
    }

    /** What the session learns in the background (a sync) is handled on the app thread too. */
    private val uiThread = object : UiThread {
        override fun post(block: () -> Unit) {
            scope.launch { block() }
        }
    }

    // Ask for the passphrase off (This computer): the standard wallet, not asked.
    val device = newDevice(prompts.askingPassphrase { workspace.settings.askPassphrase }, prompts)
    val session = AppSession(AppPorts(tasks, notices, clipboard, device, prompts, questions, uiThread, DesktopFiles()))

    /** Runs [action] on the app thread (after what runs there now). */
    fun run(action: suspend AppSession.() -> Unit) = scope.launch { session.action() }

    /** Asks the window and waits for the answer: on the app thread only. */
    private fun <T> waitFor(make: (CompletableFuture<T>) -> Ask): T {
        val answer = CompletableFuture<T>()
        val ask = make(answer)
        if (closing) giveUp(ask) // no one will answer
        askFlow.value = ask
        try {
            return answer.get()
        } finally {
            askFlow.value = null
        }
    }

    private fun say(text: String, error: Boolean) {
        messageFlow.value = Message(text, error, messages.incrementAndGet())
    }

    fun dismissMessage(id: Long) {
        messageFlow.compareAndSet(messageFlow.value?.takeIf { it.id == id }, null)
    }

    /** Says which tpm2 holds the Trezor, and stops it if asked; then the action can be tried again. */
    private suspend fun stopOther(e: tpm2.app.TrezorInUseException) {
        if (!questions.confirm("Trezor in use", "${e.message}\n\nStop it now? Whatever it hasn't saved is lost.")) return
        val stopped = tasks.run("Stopping the other tpm2…") { tpm2.app.OtherTpm2.stop(e.others) }
        if (stopped) say("Stopped. Try again: the Trezor is free now.", error = false)
        else problemFlow.value = "It didn't stop: close it yourself, or end its process (${e.others.joinToString { it.pid.toString() }})."
    }

    /** Shows [text] as an error (until dismissed). */
    fun showProblem(text: String) {
        problemFlow.value = text
    }

    fun dismissProblem() {
        problemFlow.value = null
    }

    fun closeText() {
        textFlow.value = null
    }

    /** The busy window's Cancel. */
    fun cancel() {
        cancelled = true
        onCancel?.invoke()
    }

    /** Starts: this computer's settings, then the vault window. */
    fun start() = scope.launch {
        workspace.error?.let { problemFlow.value = "$it\n\nUsing the default settings; changes aren't saved until the file is fixed." }
        applySettings()
        clipboard.onCleared = { say("Clipboard cleared", error = false) }
        // The vault window, as the TUI starts: the vault opened last highlighted, Enter opens it.
        session.chooseVault()
    }

    /** Opens vault [id] in [inFolder] (one confirmation on the Trezor), with [trezor] if given; whether it opened. */
    private suspend fun AppSession.unlockIn(inFolder: AppFolder, id: String, trezor: String? = null): Boolean {
        val target = inFolder.vault(id)
        if (!unlock(FolderVault(target, inFolder) { workspace.syncTargets(target) }, trezor)) return false
        folder = inFolder
        vaultFolder = target
        runCatching { workspace.opened(inFolder, id) }
        return true
    }

    /** Shows the vault window: the connected Trezors, the folder, its vaults. */
    private fun AppSession.chooseVault() {
        val openIn = folder.path.toAbsolutePath().normalize()
        val open = vaultFolder?.id
        chooseFlow.value = VaultChoiceModel(
            FolderLocations(), openIn.toString(), workspace.recentFolders.map { it.toAbsolutePath().normalize().toString() },
            highlight = { f -> if (Path.of(f) == openIn && open != null) open else runCatching { workspace.lastVault(AppFolder(Path.of(f))) }.getOrNull() },
            trezors = { device.connectedTrezors() },
            cancelLabel = if (vault == null) "Quit" else "Cancel",
            clearRecent = { workspace.clearRecent(AppFolder(openIn)).map { it.toAbsolutePath().normalize().toString() } },
        )
    }

    /** A key or button in the vault window. */
    fun chooseAction(action: VaultChoiceModel.Action) {
        val model = chooseFlow.value ?: return
        when (action) {
            VaultChoiceModel.Action.HELP -> textFlow.value = "Which Trezor opens which vault" to VAULT_HELP
            VaultChoiceModel.Action.OPEN -> model.open()
            VaultChoiceModel.Action.RESCAN -> run { model.scan() }
            VaultChoiceModel.Action.GET -> model.get()
            VaultChoiceModel.Action.CLEAR_HISTORY -> model.clearHistory()
            VaultChoiceModel.Action.CREATE -> model.create()
            VaultChoiceModel.Action.CANCEL -> run {
                if (chooseFlow.value !== model) return@run
                chooseFlow.value = null
                if (vault == null) quit() // nothing open, nothing chosen: as the TUI, Quit
            }
        }
    }

    /** Shows the vaults in [path] (a folder) in the vault window. */
    fun chooseFolder(path: String) {
        val model = chooseFlow.value ?: return
        run { model.changeFolder(Path.of(path).toAbsolutePath().normalize().toString()) }
    }

    /** The vault window chose ([VaultChoiceModel.State.choice]): opens that vault; asks again if it doesn't. */
    fun vaultChosen(model: VaultChoiceModel) = run {
        if (chooseFlow.value !== model) return@run
        chooseFlow.value = null
        when (val choice = model.state.value.choice) {
            is VaultChoiceModel.Choice.Open -> {
                val chosen = AppFolder(Path.of(choice.folder))
                // The open vault itself: nothing to do.
                if (choice.vaultId == vaultFolder?.id && Path.of(choice.folder) == folder.path.toAbsolutePath().normalize()) return@run
                if (!unlockIn(chosen, choice.vaultId)) chooseVault()
            }
            is VaultChoiceModel.Choice.Create -> {
                val trezors = try {
                    tasks.run("Looking for Trezors…") { device.connectedDevices() }
                } catch (e: Exception) {
                    notices.problem(e)
                    return@run chooseVault()
                }
                newVaultIn = AppFolder(Path.of(choice.folder))
                newVaultFlow.value = NewVaultModel(trezors)
            }
            is VaultChoiceModel.Choice.Get -> if (!getVault()) chooseVault()
            null -> {}
        }
    }

    /**
     * Gets a vault from a sync place: the place (if there are several), its vaults to check one out,
     * and opens the one chosen. Whether it opened (none set up: offers to set one up).
     */
    private suspend fun AppSession.getVault(): Boolean {
        val places = workspace.config.sync
        if (places.isEmpty()) {
            if (questions.confirm("No sync places", "Vaults are got from a sync place (Google Drive, a folder), and none is set up yet.\n\nSet one up now (Tools › Sync places)?")) {
                showSettings(SettingsPage.SYNC)
                return true // Sync places instead of the vault window
            }
            return false
        }
        val place = places.singleOrNull() ?: choosePlace(places) ?: return false
        val (inFolder, id) = browse(place) ?: return false
        return unlockIn(inFolder, id)
    }

    /** Asks which of [places] to look in; `null`: none. */
    private suspend fun choosePlace(places: List<SyncTarget>): SyncTarget? {
        val asking = PlaceChoice(places)
        placeChoiceFlow.value = asking
        return asking.answer.await().also { placeChoiceFlow.value = null }
    }

    /**
     * Shows the vaults in [place] ([known] if listed already): check one out (asking where), open one
     * that's here, remove one there. The vault chosen to open (its folder and ID), once it's closed.
     */
    private suspend fun AppSession.browse(place: SyncTarget, known: PlaceVaults.Listing? = null): Pair<AppFolder, String>? {
        val listing = known ?: placeVaults.list(place) ?: return null
        val model = BrowseModel(
            place.title, listing.entries,
            localCopy = { id -> placeVaults.localCopy(id, folder.path)?.toString() }, openVault = vault?.id,
        )
        val shown = Browsing(listing, model)
        browseFlow.value = shown
        return shown.done.await().also { if (browseFlow.value === shown) browseFlow.value = null }
    }

    /** A key or button in the browse window. */
    fun browseAction(action: BrowseModel.Action) {
        val shown = browseFlow.value ?: return
        val model = shown.model
        // Only what the highlighted row offers now (a key drawn a moment late mustn't act on another).
        if (action != BrowseModel.Action.CLOSE && model.keys.none { it.action == action }) return
        val row = model.state.value.row
        when (action) {
            BrowseModel.Action.CHECK_OUT -> {
                row ?: return
                val name = row.vault.label.ifEmpty { row.vault.id.take(8) }
                val dir = pickFolder("Where to keep “$name” on this computer", folder.path.toAbsolutePath().toFile()) ?: return
                run {
                    val destination = Path.of(dir).toAbsolutePath().normalize()
                    if (!placeVaults.checkOut(shown.listing, row.vault.id, destination)) return@run
                    model.checkedOut(destination.toString())
                    if (questions.confirm("Checked out", "“$name” is in ${homeShort(destination.toString())} now, and synced from here on.\n\nOpen it?")) {
                        model.open()
                        browseOpened(shown)
                    }
                }
            }
            BrowseModel.Action.OPEN -> {
                model.open()
                browseOpened(shown)
            }
            BrowseModel.Action.REMOVE -> run {
                row ?: return@run
                val question = model.removeQuestion(::homeShort) ?: return@run
                if (!questions.confirm("Remove from ${model.placeTitle}", question)) return@run
                if (placeVaults.remove(shown.listing, row.vault.id)) model.removed()?.let { say(it, error = false) }
            }
            BrowseModel.Action.CLOSE -> shown.done.complete(null)
        }
    }

    /** The browse window chose a vault to open ([BrowseModel.State.open]): it closes with it. */
    private fun browseOpened(shown: Browsing) {
        val (dir, id) = shown.model.state.value.open ?: return
        shown.done.complete(AppFolder(Path.of(dir)) to id)
    }

    /** The place chosen to look in, or none ([place] `null`). */
    fun placeChosen(place: SyncTarget?) {
        placeChoiceFlow.value?.answer?.complete(place)
    }

    /** A key or button in the new vault's form: Create makes it (the Trezor confirms) and opens it; Cancel goes back. */
    fun newVaultAction(action: NewVaultModel.Action) {
        val model = newVaultFlow.value ?: return
        when (action) {
            NewVaultModel.Action.CREATE -> run {
                if (newVaultFlow.value !== model || !model.create()) return@run
                newVaultFlow.value = null
                val inFolder = newVaultIn ?: folder
                if (!create(model.label, model.trezorId, FolderVault.maker(inFolder) { workspace.syncTargets(it) })) return@run chooseVault()
                val id = vault?.id ?: return@run
                folder = inFolder
                vaultFolder = inFolder.vault(id)
                runCatching { workspace.opened(inFolder, id) }
            }
            NewVaultModel.Action.CANCEL -> run {
                if (newVaultFlow.value !== model) return@run
                newVaultFlow.value = null
                chooseVault() // back to choosing
            }
        }
    }

    /** Vault › Import: an export from Bitwarden chosen, what importing it will do shown first. */
    private fun import() {
        if (session.vault == null) return
        val home = java.io.File(System.getProperty("user.home"))
        val start = java.io.File(home, "Downloads").takeIf { it.isDirectory } ?: home
        val path = chooseOpenFile("Import from Bitwarden (File › Export vault, as .json or .csv)", start) ?: return
        importFrom(path)
    }

    /** What importing the export at [path] will do: shown, to go ahead or not. */
    internal fun importFrom(path: String) = run { previewImport(path)?.let { importFlow.value = it } }

    /** The import's plan answered: go ahead, or not. */
    fun importAnswer(go: Boolean) {
        val preview = importFlow.value ?: return
        run {
            if (importFlow.value !== preview) return@run
            importFlow.value = null
            if (go) applyImport(preview) else log.info { "import cancelled" }
        }
    }

    /** What the commands depend on, now. */
    fun commandState(): CommandState {
        val list = session.list.value
        val settings = settingsFlow.value
        return CommandState(
            vaultOpen = list.vaultOpen,
            selected = list.selected?.kind,
            typeFilter = list.typeFilter,
            syncOn = vaultFolder?.let { workspace.syncOn(it) } ?: false,
            showDetails = settings.showDetails,
            showTime = settings.showTime,
            listDate = settings.listDate,
            showKeyBar = settings.showKeyBar,
            privacy = settings.privacyMode,
            marked = list.marked.size,
            selectedMarked = list.selectedId in list.marked,
            allMarked = list.items.isNotEmpty() && list.marked.size == list.items.size,
            trash = list.trash,
        )
    }

    /** A key pressed in the list: runs its command, or says why it doesn't. Whether it was one. */
    fun key(key: Key, inList: Boolean): Boolean {
        val state = commandState()
        Commands.forKey(key, state, inList)?.let { command(it); return true }
        Commands.refusal(key, state, inList)?.let { say(it, error = false); return true }
        return false
    }

    /** Runs a command (from the menus, the F-key bar, a key). Each front end does every one. */
    fun command(id: CommandId) {
        when (id) {
            CommandId.QUIT -> quit()
            CommandId.LOCK -> run { lock(); vaultFolder = null }
            CommandId.SYNC_NOW -> run { syncNow() }
            CommandId.COPY_PASSWORD -> run { list.value.selectedId?.let { copySecret(it) } }
            CommandId.COPY_USERNAME -> run { list.value.selectedId?.let { copyUsername(it) } }
            CommandId.SHOW_ALL -> run { showType(null) }
            CommandId.SHOW_PASSWORDS -> run { showType(ItemKind.LOGIN) }
            CommandId.SHOW_CARDS -> run { showType(ItemKind.CARD) }
            CommandId.SHOW_SEEDS -> run { showType(ItemKind.SEED) }
            CommandId.SHOW_FILES -> run { showType(ItemKind.FILE) }
            CommandId.NEXT_TYPE -> run { nextType() }
            CommandId.SHOW_DETAILS -> changeSettings { it.copy(showDetails = !it.showDetails) }
            CommandId.SHOW_TIME -> changeSettings { it.copy(showTime = !it.showTime) }
            CommandId.DATE_MODIFIED, CommandId.DATE_USED, CommandId.DATE_CREATED ->
                changeSettings { it.copy(listDate = tpm2.app.Commands.dateOf(id)!!) }
            CommandId.SHOW_KEY_BAR -> changeSettings { it.copy(showKeyBar = !it.showKeyBar) }
            CommandId.PRIVACY -> changeSettings { it.copy(privacyMode = !it.privacyMode) }
            CommandId.HELP -> textFlow.value = "Keys and search" to HELP
            CommandId.ABOUT -> textFlow.value = "About" to ABOUT
            CommandId.OPEN_VAULT -> { run { chooseVault() } }
            CommandId.REVEAL -> {
                // A file: shown as text in place of the list (decrypted into memory; the Trezor confirms).
                val file = selectedFile()
                if (file != null) {
                    run { viewFile(file, detached = false) }
                } else {
                    run { list.value.selected?.let { showRevealed(it, all = false) } }
                }
            }
            CommandId.EXPORT_FILE -> {
                val file = selectedFile() ?: return
                exportTarget(file)?.let { target -> run { exportFile(file, target) } }
            }
            // F7: a new item of the type shown, or (showing all) the New menu.
            CommandId.NEW -> session.list.value.typeFilter?.let { add(it) } ?: openMenu(MenuId.NEW, byKey = true)
            CommandId.NEW_PASSWORD -> add(ItemKind.LOGIN)
            CommandId.NEW_CARD -> add(ItemKind.CARD)
            CommandId.NEW_SEED -> add(ItemKind.SEED)
            CommandId.EDIT -> run { list.value.selected?.let { edit(it, null) } }
            // To the trash, no question (it can be restored); in the trash, for good, asking first.
            CommandId.DELETE -> run {
                val marked = list.value.marked
                val inTrash = list.value.trash
                if (marked.isNotEmpty()) {
                    val n = Commands.itemsText(marked.size)
                    if (!inTrash) return@run say("Moved ${Commands.itemsText(trashMarked())} to the trash (View › Show trash)", error = false)
                    if (!questions.confirm("Delete for good", "Delete $n for good (their histories, the encrypted files)?\nThis cannot be undone.")) return@run
                    return@run say("Deleted ${Commands.itemsText(deleteMarked())} for good", error = false)
                }
                val entry = list.value.selected ?: return@run
                if (!inTrash) {
                    if (trash(entry.id)) say("“${entry.title}” moved to the trash (View › Show trash)", error = false)
                    return@run
                }
                if (!questions.confirm("Delete for good", "Delete “${entry.title}” for good?\nThis cannot be undone.")) return@run
                if (delete(entry.id)) say("Deleted “${entry.title}” for good", error = false)
            }
            CommandId.RESTORE -> run {
                if (list.value.marked.isNotEmpty()) return@run say("Restored ${Commands.itemsText(trashMarked(restoring = true))}", error = false)
                val entry = list.value.selected ?: return@run
                if (restore(entry.id)) say("“${entry.title}” restored", error = false)
            }
            CommandId.EMPTY_TRASH -> run {
                if (!questions.confirm("Delete all", "Delete everything in the trash for good?\nThis cannot be undone.")) return@run
                say("Deleted ${Commands.itemsText(emptyTrash())} for good", error = false)
            }
            CommandId.SHOW_TRASH -> run { showTrash(!list.value.trash) }
            // Ins: the item marked, and on to the next (as in Midnight Commander); Ctrl+A: all shown.
            CommandId.SELECT -> run {
                val id = list.value.selectedId ?: return@run
                toggleMark(id)
                val items = list.value.items
                items.getOrNull(items.indexOfFirst { it.id == id } + 1)?.let { select(it.id) }
            }
            CommandId.SELECT_ALL -> run { markAll() }
            CommandId.SELECT_NONE -> run { clearMarks() }
            CommandId.NEW_FILE -> add(ItemKind.FILE)
            CommandId.VAULT_SETTINGS -> showSettings(SettingsPage.VAULT)
            CommandId.SETTINGS -> showSettings(SettingsPage.COMPUTER)
            CommandId.GENERATOR_SETTINGS -> showSettings(SettingsPage.GENERATOR)
            CommandId.IMPORT -> import()
            CommandId.SAVE_AS -> run {
                val (name, folder) = waitFor<Pair<String, String>?> { Ask.SaveAs(copyName, dataFolder.orEmpty(), it) } ?: return@run
                saveAs(name, folder) ?: return@run
                // The folder among the recent ones: the vault window shows it.
                workspace.known(AppFolder(Path.of(tpm2.app.expandHome(folder)).toAbsolutePath().normalize()))
            }
            CommandId.MERGE -> run { mergeCopy() }
            CommandId.SYNC_PLACES -> showSettings(SettingsPage.SYNC)
        }
    }

    /**
     * Vault › Merge with vault: a copy of the open vault chosen (in its folder and the recent ones,
     * or another folder), what merging it would do shown by group, the groups ticked merged.
     */
    private suspend fun AppSession.mergeCopy() {
        val recent = workspace.recentFolders.map { it.toAbsolutePath().normalize().toString() }
        val copies = mergeCopies(recent) ?: return
        val copy = when (val pick = waitFor<MergePick?> { Ask.MergeFrom(copies, elsewhere = true, it) } ?: return) {
            is MergePick.Copy -> pick.copy
            is MergePick.Folder -> {
                val found = mergeCopies(listOf(pick.path), withOwn = false) ?: return
                when (found.size) {
                    0 -> return notices.problem(Exception("No copy of this vault in ${pick.path}.\n\nOnly copies made with Vault › Save as (or copies of those) can be merged."))
                    1 -> found.single()
                    else -> (waitFor<MergePick?> { Ask.MergeFrom(found, elsewhere = false, it) } as? MergePick.Copy)?.copy ?: return
                }
            }
        }
        val plan = previewMerge(copy) ?: return
        val model = tpm2.app.MergeModel(copy, plan)
        if (!waitFor<Boolean> { Ask.Merge(model, it) }) return log.info { "merge cancelled" }
        merge(copy, plan, model.chosen)
    }

    /** Reveals [entry] and shows it (an unprotected one without the Trezor; [all]: its older, protected versions too). */
    private suspend fun AppSession.showRevealed(entry: Entry, all: Boolean) {
        if (entry.kind == ItemKind.FILE) {
            say("A file's window: not in the GUI yet; tpm2 (the full-screen interface) does it.", error = false)
            return
        }
        val shown = reveal(entry.id, all) ?: return
        revealed = shown
        revealFlow.value = RevealModel(this, entry, shown, settingsFlow.value.privacyMode, vault?.attachedFiles(entry.id).orEmpty())
    }

    /** A key or button in the revealed item's window. */
    fun revealAction(action: RevealModel.Action) {
        val model = revealFlow.value ?: return
        when (action) {
            RevealModel.Action.SHOW, RevealModel.Action.HIDE -> model.toggleHidden()
            RevealModel.Action.COPY_SECRET -> run { model.copySecret() }
            RevealModel.Action.COPY_SECOND -> run { model.copySecond() }
            RevealModel.Action.COPY_USER -> run { model.copyUser() }
            RevealModel.Action.EDIT -> model.then(RevealModel.Next.EDIT)
            RevealModel.Action.ALL_VERSIONS -> model.then(RevealModel.Next.ALL)
            RevealModel.Action.DELETE -> run {
                // To the trash: no question; in the trash, for good: asked first.
                val question = model.deleteQuestion
                if (question != null && !questions.confirm("Delete for good", question)) return@run
                if (model.delete()) say(if (question != null) "“${model.entry.title}” deleted for good" else "“${model.entry.title}” moved to the trash", error = false)
            }
            RevealModel.Action.CLOSE -> run { closeRevealed(model) }
        }
    }

    /** The revealed item's window closed itself ([RevealModel.State.closed]): what's next. */
    fun revealClosed(model: RevealModel) = run { closeRevealed(model) }


    private suspend fun AppSession.closeRevealed(model: RevealModel) {
        if (revealFlow.value !== model) return
        revealFlow.value = null
        revealForFile?.let { it.ownerChanged(); revealForFile = null }
        if (model.state.value.next != RevealModel.Next.EDIT) {
            revealed?.close() // the secrets, wiped
            revealed = null
        }
        when (model.state.value.next) {
            RevealModel.Next.ALL -> showRevealed(model.entry, all = true)
            RevealModel.Next.EDIT -> {
                // Revealed already: the form opens with the secrets, and wipes them when it closes.
                val shown = revealed
                revealed = null
                edit(model.entry, shown)
                return
            }
            RevealModel.Next.DELETED, null -> {}
        }
    }

    /** New › Password, Card or Seed. */
    private fun addItem(kind: ItemKind) = run {
        val vault = vault ?: return@run
        val s = settingsFlow.value
        when (kind) {
            ItemKind.LOGIN -> showForm(EntryFormModel(this, null, s.privacyMode, s.generator, vault.protectNew), null)
            ItemKind.CARD, ItemKind.SEED -> showForm(itemForm(kind, null, vault.protectNew, null), null)
            ItemKind.FILE -> {}
        }
    }

    /** New › File: encrypts a file chosen into the vault; the original stays where it is. */
    private fun add(kind: ItemKind) {
        if (kind != ItemKind.FILE) {
            addItem(kind)
            return
        }
        if (session.vault == null) return
        val source = chooseOpenFile("Encrypt a file") ?: return
        run { addFile(source) }
    }

    /** F4: edits [entry]; [already] revealed (the form wipes it when it closes): its secrets open right away. */
    private suspend fun AppSession.edit(entry: Entry, already: Revealed?) {
        val vault = vault ?: run { already?.close(); return }
        when (entry.kind) {
            ItemKind.LOGIN -> showForm(EntryFormModel(this, entry, settingsFlow.value.privacyMode, settingsFlow.value.generator, already = already), already)
            ItemKind.CARD, ItemKind.SEED -> showForm(itemForm(entry.kind, entry, vault.protectNew, already), already)
            ItemKind.FILE -> {
                already?.close()
                vault.files.find { it.id == entry.id }?.let { file ->
                    showFile(file, fromOwner = false) { _, now -> if (now != null) showItem(now.id) }
                }
            }
        }
    }

    /** A card's or seed's form model; today's date tells an expired card. */
    private fun AppSession.itemForm(kind: ItemKind, entry: Entry?, protectNew: Boolean, already: Revealed?): ItemFormModel {
        val today = java.time.LocalDate.now()
        val privacy = settingsFlow.value.privacyMode
        return if (kind == ItemKind.CARD) CardFormModel(this, entry, privacy, protectNew, today.year, today.monthValue, already)
        else SeedFormModel(this, entry, privacy, already)
    }

    /** Gets [model] ready (revealing, editing a card or seed) and shows it; nothing if it can't be. */
    private suspend fun showForm(model: Any, already: Revealed?) {
        val started = when (model) {
            is EntryFormModel -> model.start()
            is ItemFormModel -> model.start()
            else -> false
        }
        if (!started) {
            closeModel(model)
            already?.close()
            return
        }
        formRevealed = already
        formBase = formState(model)
        formFlow.value = model
    }

    private fun formState(model: Any): Any? = when (model) {
        is EntryFormModel -> model.state.value
        is ItemFormModel -> model.state.value
        else -> null
    }

    private fun closeModel(model: Any) = when (model) {
        is EntryFormModel -> model.close()
        is ItemFormModel -> model.close()
        else -> {}
    }

    /** Whether the form shown was changed since it was shown: typed, Protect, files picked to attach. */
    private fun formChanged(model: Any): Boolean = when (model) {
        is EntryFormModel -> {
            val base = formBase as EntryFormModel.State
            val now = model.state.value
            // A clone isn't saved yet: closing it asks too.
            now.copyOf != null || now.pending.isNotEmpty() || now.protect != base.protect ||
                EntryFormModel.Field.entries.any { now.value(it) != base.value(it) }
        }
        is ItemFormModel -> {
            val base = formBase as ItemFormModel.State
            val now = model.state.value
            now.copyOf != null || now.protect != base.protect || (now.values.keys + base.values.keys).any { now.value(it) != base.value(it) }
        }
        else -> false
    }

    /** A key or button in the password's form ([attach]: a file chosen to attach). */
    fun entryAction(action: EntryFormModel.Action) {
        val model = formFlow.value as? EntryFormModel ?: return
        when (action) {
            EntryFormModel.Action.HELP -> textFlow.value = "Help: ${formTitle(model)}" to entryHelp(model.entry != null)
            EntryFormModel.Action.SAVE -> run { model.save() }
            EntryFormModel.Action.GENERATE -> run {
                // Editing, it's saved right away as a new version: asked first.
                model.generateQuestion()?.let { if (!questions.confirm("Generate a password", it)) return@run }
                model.generate()
            }
            EntryFormModel.Action.PURGE -> run {
                val question = model.purgeQuestion() ?: return@run
                if (questions.confirm("Purge older versions", question)) model.purge()
            }
            EntryFormModel.Action.REVEAL -> run {
                if (!model.reveal()) return@run
                // Revealed, not changed: the secrets as they are now are the ones to compare with.
                val base = formBase as EntryFormModel.State
                val secrets = listOf(EntryFormModel.Field.PASSWORD, EntryFormModel.Field.REPEAT, EntryFormModel.Field.NOTE, EntryFormModel.Field.TOTP)
                formBase = base.copy(values = base.values + secrets.associateWith { model.state.value.value(it) })
            }
            EntryFormModel.Action.HIDE, EntryFormModel.Action.SHOW -> model.toggleMask()
            EntryFormModel.Action.COPY_CODE -> model.copyCode()
            EntryFormModel.Action.COPY_PASSWORD -> model.copyPassword()
            EntryFormModel.Action.ATTACH -> {} // the window chooses the file: see attach
            EntryFormModel.Action.DELETE -> run {
                val entry = model.entry ?: return@run
                if (model.delete()) say("“${entry.title}” moved to the trash", error = false)
            }
            EntryFormModel.Action.CLONE -> run {
                // The copy's form in this one's place (what was typed here goes with it).
                val copy = model.clone() ?: return@run
                closeForm(model)
                showForm(copy, null)
            }
            EntryFormModel.Action.CANCEL -> run { cancelForm(model) }
        }
    }

    /** Attaches the file at [path] to the password in the form (a new one's: when it's saved). */
    fun attach(path: String) {
        val model = formFlow.value as? EntryFormModel ?: return
        run { model.attach(path) }
    }

    /** A click on an attached file in the form: its window; a pending one asks whether to drop it. */
    fun attachedFile(file: FileEntry?, pending: String? = null) {
        val model = formFlow.value as? EntryFormModel ?: return
        if (file != null) {
            run {
                showFile(file, fromOwner = true) { old, now -> if (now == null) model.fileDeleted(old) else model.fileSaved(old, now) }
            }
            return
        }
        if (pending == null) return
        run {
            if (questions.confirm("Attached files", "Don't attach “${pending.substringAfterLast('/').substringAfterLast('\\')}” after all?")) model.dropPending(pending)
        }
    }

    /** A key or button in a card's or seed's form. */
    fun itemAction(action: ItemFormModel.Action) {
        val model = formFlow.value as? ItemFormModel ?: return
        when (action) {
            ItemFormModel.Action.HELP -> textFlow.value = "Help: ${formTitle(model)}" to itemHelp(model)
            ItemFormModel.Action.SAVE -> run { model.save() }
            ItemFormModel.Action.REVEAL -> run {
                if (!model.reveal()) return@run
                // Revealed, not changed: the secrets as they are now are the ones to compare with.
                val base = formBase as ItemFormModel.State
                formBase = base.copy(values = base.values + (model.secretFields + ItemFormModel.NOTE).associateWith { model.state.value.value(it) })
            }
            ItemFormModel.Action.SHOW, ItemFormModel.Action.HIDE -> model.toggleMask()
            ItemFormModel.Action.COPY_SECRET -> model.copySecret()
            ItemFormModel.Action.COPY_SECOND -> model.copySecond()
            ItemFormModel.Action.PURGE -> run {
                val question = model.purgeQuestion() ?: return@run
                if (questions.confirm("Purge older versions", question)) model.purge()
            }
            ItemFormModel.Action.DELETE -> run {
                val entry = model.entry ?: return@run
                if (model.delete()) say("“${entry.title}” moved to the trash", error = false)
            }
            ItemFormModel.Action.CLONE -> run {
                val copy = model.clone() ?: return@run
                closeForm(model)
                showForm(copy, null)
            }
            ItemFormModel.Action.CANCEL -> run { cancelForm(model) }
        }
    }

    /** Cancel (Esc, F10): asks first if something was changed. */
    private fun cancelForm(model: Any) {
        if (formFlow.value !== model) return
        if (formChanged(model) && !questions.confirm("Discard changes?", "Close without saving what you changed?")) return
        closeForm(model)
    }

    /** The form saved or deleted ([EntryFormModel.State.done]): it closes. */
    fun formDone(model: Any) = run { closeForm(model) }

    private fun closeForm(model: Any) {
        if (formFlow.value !== model) return
        formFlow.value = null
        closeModel(model)
        formRevealed?.close()
        formRevealed = null
    }


    /** Opening [model]'s form: its title. */
    fun formTitle(model: Any): String = when (model) {
        is EntryFormModel -> if (model.entry == null) "New entry" else "Edit entry"
        is CardFormModel -> if (model.entry == null) "New card" else "Edit card"
        is SeedFormModel -> if (model.entry == null) "New seed" else "Edit seed"
        else -> ""
    }

    /** The file window for [file]; [opened] hears what changed there (imported again: a new ID; deleted: `null`). */
    private fun showFile(file: FileEntry, fromOwner: Boolean, opened: ((old: String, now: FileEntry?) -> Unit)?) {
        val model = FileFormModel(session, file)
        model.start() // how the file where it came from compares: may read it whole
        fileOpener = opened
        fileFromOwner = fromOwner
        startId[model] = file.id
        fileFlow.value = model
    }

    /** A click on an attached file in the reveal window: shown as text, in a window of its own (the reveal window stays). */
    fun revealedFile(file: FileEntry) {
        val reveal = revealFlow.value ?: return
        if (revealForFile != null) return say("Its window is open already, under this one.", error = false)
        run { viewFile(file, detached = true, fromOwner = true) { old, now -> reveal.fileChanged(old, now) } }
    }

    private fun selectedFile(): FileEntry? =
        session.list.value.selected?.takeIf { it.kind == ItemKind.FILE }?.let { e -> session.vault?.files?.find { it.id == e.id } }

    /** A file shown as text ([TextFileModel]): in place of the list, or in a window of its own ([textDetached]); `null`: none. */
    private val textFileFlow = MutableStateFlow<TextFileModel?>(null)
    val textFile: StateFlow<TextFileModel?> = textFileFlow.asStateFlow()
    private val textDetachedFlow = MutableStateFlow(false)
    val textDetached: StateFlow<Boolean> = textDetachedFlow.asStateFlow()
    private var textOpener: ((old: String, now: FileEntry?) -> Unit)? = null
    private var textFromOwner = false

    /** Shown in place of the list (not in its own window), taking the F-keys. */
    fun textInPlace(): Boolean = textFileFlow.value != null && !textDetachedFlow.value

    /**
     * [file] decrypted into memory and shown as text ([detached]: in its own window); one that isn't
     * text is exported instead, if wanted. [opened] hears what was saved (a new ID).
     */
    private suspend fun AppSession.viewFile(
        file: FileEntry, detached: Boolean, fromOwner: Boolean = false, opened: ((old: String, now: FileEntry?) -> Unit)? = null,
    ) {
        textFileFlow.value?.let { open ->
            if (open.state.value.editing && open.state.value.changed) return say("“${open.state.value.file.name}” is being edited: save or cancel it first.", error = false)
            closeText(open)
        }
        val model = TextFileModel(this, file, canDetach = true)
        when (model.open()) {
            TextFileModel.Opened.NOTHING -> {}
            // The file chooser on the window's thread.
            TextFileModel.Opened.EXPORT -> javax.swing.SwingUtilities.invokeLater {
                exportTarget(file)?.let { target -> this@Gui.run { exportFile(file, target) } }
            }
            TextFileModel.Opened.TEXT -> {
                textOpener = opened
                textFromOwner = fromOwner
                textVault = vault?.id
                textDetachedFlow.value = detached
                textFileFlow.value = model
            }
        }
    }

    /** A key or button of the file shown as text. */
    fun textAction(action: TextFileModel.Action) {
        val model = textFileFlow.value ?: return
        when (action) {
            TextFileModel.Action.HELP -> textFlow.value = "Help: View file" to TEXT_HELP
            TextFileModel.Action.EDIT -> model.edit()
            TextFileModel.Action.SAVE -> run {
                val old = model.state.value.file
                if (!model.save()) return@run
                val now = model.state.value.file
                textOpener?.invoke(old.id, now) ?: select(now.id)
            }
            TextFileModel.Action.DETACH -> textDetachedFlow.value = true
            // Its window instead (title, note, export, re-import).
            TextFileModel.Action.FILE -> run {
                val file = model.state.value.file
                val opener = textOpener
                val fromOwner = textFromOwner
                model.close()
                closeText(model)
                showFile(file, fromOwner, opener)
            }
            TextFileModel.Action.CLOSE -> run {
                model.cancelQuestion?.let { question -> if (!questions.confirm("Discard changes?", question)) return@run }
                model.cancel()
                if (model.state.value.done) closeText(model)
            }
        }
    }

    /** The vault of the file shown. */
    @Volatile private var textVault: String? = null

    /** Vault [id] is open now ([open]; `false`: none): a file shown of another vault goes (a change in it dropped). */
    fun vaultShown(id: String?, open: Boolean) {
        val model = textFileFlow.value ?: return
        if (open && id == textVault) return
        model.close()
        closeText(model)
    }

    private fun closeText(model: TextFileModel) {
        if (textFileFlow.value !== model) return
        textFileFlow.value = null
        textOpener = null
        textDetachedFlow.value = false
    }

    /** A key or button in the file window. */
    fun fileAction(action: FileFormModel.Action) {
        val model = fileFlow.value ?: return
        val file = model.state.value.file
        when (action) {
            FileFormModel.Action.HELP -> textFlow.value = "Help: Edit file" to FILE_HELP
            FileFormModel.Action.SAVE -> run { model.save() }
            FileFormModel.Action.EXPORT -> exportTarget(file)?.let { target -> run { model.export(target) } }
            FileFormModel.Action.REIMPORT -> {
                val start = file.path?.let { Path.of(it).parent?.toFile() }?.takeIf { it.isDirectory }
                chooseOpenFile("Import “${file.name}” again", start)?.let { source -> run { model.reimport(source) } }
            }
            FileFormModel.Action.RESTORE -> run { model.restore() }
            FileFormModel.Action.UPDATE -> run { model.reimport(null) }
            FileFormModel.Action.DELETE -> run {
                // To the trash: no question; in the trash, for good: asked first.
                val question = model.deleteQuestion
                if (question != null && !questions.confirm("Delete for good", question)) return@run
                if (model.delete()) say(if (question != null) "“${file.name}” deleted for good" else "“${file.name}” moved to the trash", error = false)
            }
            // Shown as text, this window closed (asking first if the title or note changed): in
            // place of the list, or in its own window if another (a form, a reveal window) would hide it.
            FileFormModel.Action.VIEW -> run {
                if (fileFlow.value !== model) return@run
                val s = model.state.value
                if ((s.title != s.file.name || s.note != s.file.publicNote) &&
                    !questions.confirm("Discard changes?", "Close without saving what you changed?")
                ) return@run
                val opener = fileOpener
                val fromOwner = fileFromOwner
                closeFile(model)
                viewFile(model.state.value.file, detached = dialogShown(), fromOwner = fromOwner, opened = opener)
            }
            FileFormModel.Action.CANCEL -> run {
                if (fileFlow.value !== model) return@run
                val s = model.state.value
                val changed = s.title != s.file.name || s.note != s.file.publicNote
                if (changed && !questions.confirm("Discard changes?", "Close without saving what you changed?")) return@run
                closeFile(model)
            }
        }
    }

    /** "Belongs to": the item's reveal window, over the file window. */
    fun fileOwner() {
        val model = fileFlow.value ?: return
        val id = model.state.value.file.entryId ?: return
        run {
            val entry = vault?.entries?.find { it.id == id } ?: return@run model.ownerChanged()
            revealForFile = model
            showRevealed(entry, all = false)
            if (revealFlow.value == null) revealForFile = null
        }
    }

    /** The file window saved or deleted ([FileFormModel.State.done]): it closes. */
    fun fileDone(model: FileFormModel) = run { closeFile(model) }

    private fun AppSession.closeFile(model: FileFormModel) {
        if (fileFlow.value !== model) return
        fileFlow.value = null
        val s = model.state.value
        val old = startId.remove(model) ?: s.file.id
        val opener = fileOpener
        fileOpener = null
        refresh()
        // What changed, for the window it was opened from (or the list).
        opener?.invoke(old, if (s.deleted) null else s.file)
    }

    /** The file each file window started with (re-importing gives it a new ID). */
    private val startId = java.util.concurrent.ConcurrentHashMap<FileFormModel, String>()

    /** Where to export [file] to: the name it was imported as suggested, not its title. */
    private fun exportTarget(file: FileEntry): String? {
        val name = file.path?.let { Path.of(it).fileName?.toString() } ?: file.name
        return chooseSaveFile("Export “${file.name}”", name)
    }

    /** A settings window: the vault's (Vault › Vault settings) or this computer's (Tools; F9 is This computer). */
    private fun showSettings(page: SettingsPage) = run {
        val model: Any = when (page) {
            SettingsPage.VAULT -> {
                val connected = if (vault != null) runCatching { device.connectedTrezors() }.getOrDefault(emptyList()) else emptyList()
                VaultSettingsModel(this, config, connected, canImport = vault != null, canChangeVault = true)
            }
            SettingsPage.COMPUTER -> ComputerSettingsModel(config)
            SettingsPage.GENERATOR -> GeneratorSettingsModel(config)
            SettingsPage.SYNC -> SyncPlacesModel(config, syncPlaces)
        }
        settingsBase = settingsState(model)
        settingsWindowFlow.value = model
    }

    /** A settings window's state, what was set only (to tell a change). */
    private fun settingsState(model: Any): Any? = when (model) {
        is VaultSettingsModel -> model.state.value.copy(error = null, done = false, next = null)
        is ComputerSettingsModel -> model.state.value.copy(error = null, done = false)
        is GeneratorSettingsModel -> model.state.value.copy(error = null, done = false)
        is SyncPlacesModel -> model.changed
        else -> null
    }

    fun vaultSettingsAction(action: VaultSettingsModel.Action) {
        val model = settingsWindowFlow.value as? VaultSettingsModel ?: return
        when (action) {
            VaultSettingsModel.Action.HELP -> textFlow.value = "Help: Vault settings" to VAULT_SETTINGS_HELP
            VaultSettingsModel.Action.SAVE -> run { if (model.save()) settingsSaved(model) }
            VaultSettingsModel.Action.IMPORT -> run {
                if (!model.save(VaultSettingsModel.Next.IMPORT)) return@run
                settingsSaved(model)
                javax.swing.SwingUtilities.invokeLater { import() } // the file chooser: on the window's thread
            }
            VaultSettingsModel.Action.CHANGE_VAULT -> run { if (model.save(VaultSettingsModel.Next.CHANGE_VAULT)) settingsSaved(model) }
            VaultSettingsModel.Action.CANCEL -> run { cancelSettings(model) }
        }
    }

    fun computerSettingsAction(action: ComputerSettingsModel.Action) {
        val model = settingsWindowFlow.value as? ComputerSettingsModel ?: return
        when (action) {
            ComputerSettingsModel.Action.HELP -> textFlow.value = "Help: This computer" to COMPUTER_HELP
            ComputerSettingsModel.Action.SAVE -> run { if (model.save()) settingsSaved(model) }
            ComputerSettingsModel.Action.CANCEL -> run { cancelSettings(model) }
        }
    }

    fun generatorAction(action: GeneratorSettingsModel.Action) {
        val model = settingsWindowFlow.value as? GeneratorSettingsModel ?: return
        when (action) {
            GeneratorSettingsModel.Action.HELP -> textFlow.value = "Help: Password generator" to GENERATOR_HELP
            GeneratorSettingsModel.Action.SAVE -> run { if (model.save()) settingsSaved(model) }
            GeneratorSettingsModel.Action.CANCEL -> run { cancelSettings(model) }
        }
    }

    private fun cancelSettings(model: Any) {
        if (settingsWindowFlow.value !== model) return
        if (settingsState(model) != settingsBase && !questions.confirm("Discard changes?", "Close without saving what you changed?")) return
        settingsWindowFlow.value = null
        if (model is SyncPlacesModel) model.cancel() // what was signed in to here is signed out of
    }

    /** A key or button in Sync places. */
    fun syncPlacesAction(action: SyncPlacesModel.Action) {
        val model = settingsWindowFlow.value as? SyncPlacesModel ?: return
        // Only what the highlighted place offers now.
        if (action != SyncPlacesModel.Action.CANCEL && model.keys.none { it.action == action }) return
        when (action) {
            SyncPlacesModel.Action.HELP -> textFlow.value = "Help: Sync places" to SYNC_HELP
            SyncPlacesModel.Action.SAVE -> run { if (model.save()) settingsSaved(model) }
            SyncPlacesModel.Action.BROWSE -> run {
                val place = model.browsable() ?: return@run
                val (inFolder, id) = browse(place) ?: return@run
                // A vault to open: the places saved first, then it opens.
                if (!model.save()) return@run
                settingsSaved(model, offerVaults = false)
                unlockIn(inFolder, id)
            }
            SyncPlacesModel.Action.ADD_GOOGLE -> run {
                val fresh = model.newGoogle() ?: return@run
                val auth = try { SyncTargets.googleAuth(fresh) } catch (e: Exception) { return@run notices.problem(e) }
                startSignIn(auth, null) { ok, account -> if (ok) model.googleSignedIn(fresh, account) }
            }
            SyncPlacesModel.Action.ADD_FOLDER -> {
                val dir = pickFolder("Folder to sync to", folder.path.toAbsolutePath().toFile()) ?: return
                run { model.addFolder(Path.of(dir).toAbsolutePath().normalize().toString()) }
            }
            SyncPlacesModel.Action.SIGN_IN -> run {
                val (place, scratch) = model.signInAgain() ?: return@run
                val auth = try { SyncTargets.googleAuth(scratch) } catch (e: Exception) { return@run notices.problem(e) }
                startSignIn(auth, place.account) { ok, account -> model.signedInAgain(place, scratch, ok, account) }
            }
            SyncPlacesModel.Action.REMOVE -> run {
                val place = model.state.value.place ?: return@run
                if (questions.confirm("Remove", "Stop syncing with ${place.title}?\nWhat's there is kept.")) model.remove()
            }
            SyncPlacesModel.Action.CANCEL -> run { cancelSettings(model) }
        }
    }

    /**
     * Signs in to Google with [auth]: the browser opens Google's page (the address shown too, to open
     * elsewhere, or the page it ends on pasted back); [finished] hears, on the app thread, whether it
     * did and as which account.
     */
    private fun startSignIn(auth: GoogleAuth, loginHint: String?, finished: suspend AppSession.(Boolean, String?) -> Unit) {
        val session = try { auth.startSignIn(loginHint) } catch (e: Exception) { return notices.problem(e) }
        val shown = GoogleSignIn(session)
        signInFlow.value = shown
        Thread({
            val copied = clipboard.copy(session.url) == "Copied."
            val opened = openBrowser(session.url)
            shown.status.value = when {
                opened && copied -> "Waiting for Google… (the address is in the clipboard too)"
                opened -> "Waiting for Google…"
                copied -> "No browser here: the address is in the clipboard. Waiting for Google…"
                else -> "No browser here: open the address above elsewhere. Waiting for Google…"
            }
        }, "tpm2-browser").apply { isDaemon = true }.start()
        Thread({
            val outcome = runCatching {
                session.await(java.time.Duration.ofMinutes(15))
                GoogleDriveProvider(auth).account()
            }
            session.close()
            run {
                if (signInFlow.value === shown) signInFlow.value = null
                outcome.fold(
                    { finished(true, it) },
                    { e ->
                        if (e !is SyncCancelledException) notices.problem(e)
                        finished(false, null)
                    },
                )
            }
        }, "tpm2-sign-in").apply { isDaemon = true }.start()
    }

    /** Copies [text] (not a secret: not cleared later) and says so. */
    fun copyText(text: String, said: String) {
        val result = clipboard.copy(text)
        say(if (result == "Copied.") said else result, error = false)
    }

    /** The sign-in window's Cancel: stops waiting for Google. */
    fun cancelSignIn() {
        signInFlow.value?.cancel()
    }

    /** Saved: the window closes; this computer's settings apply; the vault's next step (Change vault). */
    private suspend fun AppSession.settingsSaved(model: Any, offerVaults: Boolean = true) {
        if (settingsWindowFlow.value !== model) return
        settingsWindowFlow.value = null
        if (model is SyncPlacesModel) {
            restartSync() // where the open vault is synced now
            if (offerVaults) offerVaults(model.addedPlaces)
        }
        else if (model !is VaultSettingsModel) {
            settingsFlow.value = workspace.settings
            applySettings()
        }
        say("Settings saved", error = false)
        if (model is VaultSettingsModel && model.state.value.next == VaultSettingsModel.Next.CHANGE_VAULT) chooseVault()
    }

    /** Offers the vaults in newly added places that this computer doesn't have yet. */
    private suspend fun AppSession.offerVaults(places: List<SyncTarget>) {
        for (place in places) {
            val listing = placeVaults.list(place) ?: continue
            val missing = placeVaults.notHere(listing, folder.path)
            if (missing.isEmpty()) continue
            val text = "${place.title} has ${missing.size} vault${if (missing.size == 1) "" else "s"} this computer doesn't have.\n\nSee them, to check one out?"
            if (!questions.confirm("Vaults found", text)) continue
            val (inFolder, id) = browse(place, listing) ?: continue
            unlockIn(inFolder, id)
            return
        }
    }

    /** Where things are kept, shown in the settings: this computer's settings file, the log, the vaults' folder. */
    val configPath: Path get() = workspace.configPath
    val logPath: Path get() = AppLog.file
    val vaultsPath: Path get() = folder.path.toAbsolutePath().normalize()

    /** Set when the window should close (Quit). */
    private val quitFlow = MutableStateFlow(false)
    val quitting: StateFlow<Boolean> = quitFlow.asStateFlow()

    private fun quit() {
        quitFlow.value = true
    }

    /** A setting switched from the View menu: saved on this computer and applied. */
    private fun changeSettings(change: (Settings) -> Settings) = scope.launch {
        val changed = change(settingsFlow.value)
        try {
            workspace.saveSettings(changed)
        } catch (e: Exception) {
            notices.problem(e)
            return@launch
        }
        settingsFlow.value = changed
        applySettings()
    }

    private fun applySettings() {
        val settings = settingsFlow.value
        clipboard.clearAfterSeconds = settings.clipboardSeconds.toLong()
        AppLog.debug(settings.debugLog)
        serveBrowsers(settings.browser)
        session.searchWith(tpm2.app.SearchOptions(settings.searchWholeWords, settings.searchHistory))
        session.listDate(settings.listDate)
    }

    /** Where browser extensions connect, while Tools › This computer › Browser extensions is on. */
    @Volatile private var browserSocket: tpm2.app.BrowserSocket? = null

    /** Where the socket is (the tests give their own). */
    internal var browserSocketPath: Path = tpm2.app.BrowserSocket.defaultPath()

    private fun serveBrowsers(on: Boolean) {
        if (!on || closing) {
            browserSocket?.close()
            browserSocket = null
            return
        }
        if (browserSocket != null) return
        val socket = tpm2.app.BrowserSocket(browserSocketPath) {
            tpm2.app.BrowserSession(
                workspace.asBrowserLinks(),
                // On the app thread, as the rest of the session (a Trezor prompt shows from there).
                onApp = { block -> scope.async { session.block() }.await() },
                allow = { name ->
                    questions.confirm(
                        "Browser extension",
                        "“$name” asks to connect to tpm2. Once paired, it can ask for the logins of the page shown and " +
                            "fill one in when you choose (a protected one asks the Trezor).\n\nAllow it?",
                    )
                },
                now = System::currentTimeMillis,
            )
        }
        try {
            if (socket.start()) browserSocket = socket
            else say("Browser extensions: another tpm2 answers them already.", error = false)
        } catch (e: Exception) {
            notices.problem(e)
        }
    }

    /** Locks the vault and lets the Trezor and the clipboard go (waiting a little for what runs). */
    override fun close() {
        if (closing) return
        closing = true
        // Off the caller's thread (the window's): stopping a wait on the Trezor may itself wait for it.
        val shutdown = Thread({
            runCatching { cancel() }
            askFlow.value?.let(::giveUp)
            revealFlow.value = null
            chooseFlow.value = null
            val form = formFlow.value
            formFlow.value = null
            fileFlow.value = null
            textFileFlow.value = null
            settingsWindowFlow.value = null
            newVaultFlow.value = null
            importFlow.value = null
            signInFlow.value?.cancel()
            signInFlow.value = null
            browseFlow.value?.done?.complete(null)
            browseFlow.value = null
            placeChoiceFlow.value?.answer?.complete(null)
            placeChoiceFlow.value = null
            runCatching {
                executor.submit {
                    runCatching { revealed?.close() }
                    runCatching { form?.let(::closeModel); formRevealed?.close() }
                    runCatching { browserSocket?.close() }
                    runCatching { session.lock() }
                    runCatching { device.close() }
                    clipboard.close()
                }.get(3, TimeUnit.SECONDS)
            }
            executor.shutdownNow()
        }, "tpm2-close").apply { isDaemon = true }
        shutdown.start()
        shutdown.join(4_000)
    }

    /** Closing: questions asked from now on are given up at once (see [waitFor]). */
    @Volatile private var closing = false

    /** Answers a question no one will (the window is closing). */
    private fun giveUp(ask: Ask) = when (ask) {
        is Ask.Pin -> ask.answer.complete(null)
        is Ask.Passphrase -> ask.answer.complete(null)
        is Ask.Confirm -> ask.answer.complete(false)
        is Ask.SaveAs -> ask.answer.complete(null)
        is Ask.MergeFrom -> ask.answer.complete(null)
        is Ask.Merge -> ask.answer.complete(false)
    }

    private companion object {
        val HELP = """
            The list: ↑ ↓ choose, Enter reveals, Ctrl+C (F3) copies the password, Del (F8) moves it to
            the trash. Ins or Ctrl+click marks items, Shift+click or Shift+↑ ↓ a range, Ctrl+A all
            shown: F8 then acts on all of them; Item › Select none unmarks them.
            View › Show trash: F5 restores, F8 deletes for good.
            View shows one type at a time: all, passwords, cards, seeds, files (F6 the next).
            A heading's right edge dragged: the column wider or narrower; a double click there: as it was.

            Search: words match the title, username, URL and notes; type:card shows one type,
            unused:12 what hasn't been read in 12 months. "or" beside it adds a second search: what
            matches either shows; ✕ drops it again.

            Enter (F2) or a double click reveals an item: PgUp/PgDn page through its versions.
            F4 edits it (a change adds a version: nothing is overwritten); F7 adds one: of the type
            shown, or (showing all) the New menu asks which. Alt+V, O chooses another vault.

            Files: New › File encrypts one; Enter decrypts a copy to a place chosen; F4 opens its
            window (title, note, export, import again, restore, delete).

            The GUI is new: the sync places and getting a vault from one come next. Until then,
            tpm2 (the full-screen interface) does them.
        """.trimIndent()

        val VAULT_HELP = """
            A vault opens with every Trezor that has the same seed (the recovery words) and the
            same passphrase as the one that created it: a backup Trezor, or a new one restored
            from the words. Nothing else is needed.

            A vault in green: a connected Trezor is known to open it (it has before). Others: none
            of the connected Trezors has opened it yet. One with the same seed and passphrase still
            does, and is remembered from then on; another one is told apart before you confirm
            anything.

            A Trezor in green is unlocked (its PIN entered); in gray, locked: it asks for the PIN
            when the vault opens. F3 looks for Trezors again, after plugging one in.

            The list shows the vaults in the folder shown and in the folders used recently, with
            where each one is (Path). F6 Clear history forgets the recent folders: then only the
            folder shown (and the one in use) are listed.
        """.trimIndent()

        val TEXT_HELP = """
            The file decrypted into memory only: nothing is written to the disk. It's shown to read.

            F4  edit the text; F2 saves it (encrypted again; the Trezor isn't asked)
            F6  detach: in a window of its own, the list back in this one
            F7  the file's window: title, note, export, re-import
            F10, Esc  editing: cancel (asks if changed); reading: close
            Item › Export… (in the list) decrypts a copy to a file.
        """.trimIndent()

        val FILE_HELP = """
            Title: the Trezor shows it when decrypting; not the file name. A new one asks once.
            Note: not secret; searchable.
            Imported from: where it was imported from, on this computer.
            SHA-256: the checksum of the content in the vault.
            Content: the file there, by checksum: the same, changed since imported, or missing.
            Belongs to: the password it's attached to; its button shows it.

            F2  save the title and note
            F3  export: decrypt a copy to a place you choose (confirm)
            F4  re-import: a file you choose becomes the content (saved at once, a new ID)
            F5  restore: decrypt it back to where it came from (confirm)
            F6  update: import the changed file there again
            F7  view: shown as text (decrypted into memory), to edit too
            F8  move it to the trash; in the trash, delete it for good (asks first)
            F10, Esc  close
        """.trimIndent()

        val VAULT_SETTINGS_HELP = """
            Kept in the vault, the same on every computer (Sync: this computer only).

            Name: shown in the vault list and the title; not secret.
            Protect new entries: on, new entries' secrets are sealed to their own key and revealing
            one asks the Trezor; off, for passwords that matter less: shown without asking. Each
            entry can be changed in its form (Protect).
            Sync: this computer syncs it to every place in Tools › Sync places; off, it stays here.
            Folder: where the vault is on this computer.
            Trezors: the ones that opened it (any with the same seed and passphrase does). Armed:
            connected and unlocked; locked: connected, PIN not entered; missing: not connected.

            F5 Import: from Bitwarden into this vault; saves the settings first.
            F6 Change vault: another vault, folder or Trezor; saves the settings first.
        """.trimIndent()

        val COMPUTER_HELP = """
            These settings stay on this computer.

            Privacy mode: on, passwords are masked, typed twice and shown on request; off, typed
            once and shown when revealed.
            Ask for the passphrase: opening a vault asks for the Trezor's passphrase; off, none is
            asked: the standard wallet (a vault of a hidden wallet then doesn't open).
            Show the time: the list's date column to the minute.
            Date to show: the list's date, and its order (newest first): when last modified; last
            used (revealed, copied, filled in or changed: the ones used often come on top); or created.
            Show details: the selected item under the list; off, the list takes the room.
            Search whole words only: git doesn't find github; off, parts of words match too.
            Search previous versions: an item shows if an older version matches (its title,
            username, URLs, public note); handy for a renamed login or an old address.
            Clear copied passwords: seconds a copied password stays in the clipboard (${Settings.MIN_CLIPBOARD_SECONDS}–${Settings.MAX_CLIPBOARD_SECONDS}).
            Debug detail: more in the log, to find a problem; never secrets.
            Browser extensions: an extension may pair (you allow it), then ask for the logins of the
            page shown; a password goes only to its own site, through the Trezor if protected.
            Run tpm2 browser install once. Paired browsers: when each was paired; Remove, and it
            can't ask any more.
        """.trimIndent()

        val GENERATOR_HELP = """
            Password generator: F3 in a password's form. Kept on this computer.

            Length: ${tpm2.vault.GeneratorSettings.MIN_LENGTH}–${tpm2.vault.GeneratorSettings.MAX_LENGTH} characters.
            Kinds: at least one of each kind chosen is used.
            Avoid look-alikes: leaves out ${tpm2.vault.GeneratorSettings.AMBIGUOUS.toList().joinToString(" ")}.
        """.trimIndent()

        val SYNC_HELP = """
            Where vaults are copied, kept on this computer. Every vault whose sync is on (Vault ›
            Vault settings) goes to every place, right after a change is saved and every minute;
            copies merge without conflicts.

            F5 Google: add a Google Drive account (signing in in the browser); tpm2 sees only its own
            files there.
            F6 Folder: a folder another app syncs (Dropbox, Proton Drive, a USB stick).
            F7 Sign in: sign in to Google again (the same account).
            F8 Remove: stop syncing there; what's there is kept.
            F3 Browse (or Enter): the vaults in a place, to check one out on this computer, open one,
            or remove one there.
        """.trimIndent()

        val ABOUT = """
            Trezor Password Manager

            Passwords, cards, seeds and files, encrypted with a key that only your Trezor can
            unlock. Free software.
        """.trimIndent()
    }
}

/** F1 in the password's form. */
private fun entryHelp(editing: Boolean) = buildString {
    appendLine("Protect: on, the password, 2FA key and secret note are sealed to the entry's key:")
    appendLine("showing them asks the Trezor. Off, for passwords that matter less: shown and copied")
    appendLine("without asking, and the note (Second note then) is searchable.")
    appendLine("2FA key: the key a site shows for an authenticator app (otpauth:// address or secret).")
    appendLine("Secret note: recovery codes, PINs, answers to questions…")
    appendLine()
    appendLine("F2  save (a change adds a version; nothing is overwritten)")
    appendLine(
        if (editing) "F3  generate a password, saved right away (the old one stays in the history): not lost if you cancel"
        else "F3  generate a password: the entry is saved right away, so it isn't lost if you cancel; F2 saves the rest",
    )
    if (editing) appendLine("F4  reveal the secrets (confirm, if protected); show, hide")
    appendLine("F5  copy the 2FA code (it shows next to the key)")
    if (editing) appendLine("PgUp, PgDn  the older versions, read-only (select and copy; their secrets after F4 Reveal;")
    if (editing) appendLine("            F3 copies the password); PgDn back to the latest to edit and save")
    if (editing) appendLine("F6  purge: the older versions go with the old item to the trash; a new one keeps the latest")
    if (editing) appendLine("F7  attach a file: encrypted into the vault right away")
    else appendLine("F7  attach a file: encrypted into the vault when you save (a click on it: don't)")
    if (editing) appendLine("F8  move the entry, with its history, to the trash")
    if (editing) appendLine("F9  clone: a new entry, filled in from this one (no history, no files); saved when you save it")
    append("F10, Esc  cancel")
}

/** F1 in a card's or seed's form. */
private fun itemHelp(model: ItemFormModel) = buildString {
    val privacy = model.state.value.privacy
    if (model is CardFormModel) {
        appendLine("Number: any card's; its brand shows, and a warning if the length or the check digit")
        appendLine("looks wrong (it's kept anyway). Expires: MM/YY, as on the card. CVC, PIN: optional.")
        appendLine("Title: left empty, the brand and the last four digits.")
        appendLine("Protect: on, showing the number asks the Trezor; off, it doesn't, and the second")
        appendLine("note isn't secret either.")
    } else {
        appendLine("Words: BIP39, 12, 18 or 24 words; or Shamir (SLIP39) shares of 20 or 33 words, one")
        appendLine("after another. Each word is checked, and the checksum: a typo shows. While a word is")
        appendLine("typed, the words it may be show under it, and Tab completes it. One that doesn't")
        appendLine("check out is saved all the same, marked not valid.")
        appendLine("Wallet: which Trezor it's of; Passphrase: if the wallet uses one. Both optional.")
        appendLine("Seeds start protected: showing them asks the Trezor.")
    }
    appendLine("Editing, the public fields change right away; the secrets stay hidden until F4 Reveal.")
    appendLine()
    appendLine("F2  save (hidden secrets are kept as they are)")
    if (model.entry != null) appendLine("F4  reveal the secrets to change them (confirm, if protected); then show, hide")
    else if (privacy) appendLine(if (model is CardFormModel) "F4  show or hide the number, CVC and PIN" else "F4  show or hide the passphrase")
    if (model.entry != null) {
        appendLine("PgUp, PgDn  the older versions, read-only (select and copy; their secrets after F4 Reveal;")
        appendLine(if (model is CardFormModel) "            F3 copies the number, F5 the CVC); PgDn back to the latest to edit and save" else "            PgDn back to the latest to edit and save")
        appendLine("F6  purge: the older versions go with the old item to the trash; a new one keeps the latest")
    }
    if (model.entry != null) appendLine("F8  move it to the trash")
    if (model.entry != null) appendLine("F9  clone: a new one, filled in from this one (no history); saved when you save it")
    append("F10, Esc  cancel")
}

/** The keys an open menu takes. */
enum class MenuKey { UP, DOWN, LEFT, RIGHT, ENTER, ESCAPE }

/** Signing in to Google, as its window shows it: the address, how it goes, what's wrong with an address pasted. */
class GoogleSignIn internal constructor(private val session: GoogleAuth.SignIn) {
    val url: String = session.url
    val status = MutableStateFlow("Opening the browser…")
    val error = MutableStateFlow<String?>(null)

    /** The address the browser ended on, pasted (the browser on another computer): signs in with it. */
    fun paste(text: String) {
        if (text.isBlank()) {
            error.value = "Paste the address the browser ended on, or finish signing in in the browser."
            return
        }
        try {
            session.complete(text.trim())
            error.value = null
            status.value = "Signing in…"
        } catch (e: tpm2.sync.SyncException) {
            error.value = e.message ?: "Not the right address"
        }
    }

    fun cancel() = session.cancel()
}

/** A sync place's vaults shown: the place's listing, the window's model; [done] gets the vault to open, or `null`. */
class Browsing internal constructor(val listing: PlaceVaults.Listing, val model: BrowseModel) {
    internal val done = CompletableDeferred<Pair<AppFolder, String>?>()
}

/** Which of [places] to get a vault from; [answer] gets it, or `null`. */
class PlaceChoice internal constructor(val places: List<SyncTarget>) {
    internal val answer = CompletableDeferred<SyncTarget?>()
}
