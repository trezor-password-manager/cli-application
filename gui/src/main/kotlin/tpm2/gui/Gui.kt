package tpm2.gui

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import tpm2.app.AppLog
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
import tpm2.app.SystemClipboard
import tpm2.app.Tasks
import tpm2.app.UiThread
import tpm2.app.SessionDevice
import tpm2.app.UsbDevice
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
        revealFlow.value != null || chooseFlow.value != null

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

    val device = newDevice(prompts, prompts)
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
        )
    }

    /** A key or button in the vault window. */
    fun chooseAction(action: VaultChoiceModel.Action) {
        val model = chooseFlow.value ?: return
        when (action) {
            VaultChoiceModel.Action.HELP -> textFlow.value = "Which Trezor opens which vault" to VAULT_HELP
            VaultChoiceModel.Action.OPEN -> model.open()
            VaultChoiceModel.Action.RESCAN -> run { model.scan() }
            VaultChoiceModel.Action.GET -> say("Get from sync: not in the GUI yet; tpm2 (the full-screen interface) does it.", error = false)
            VaultChoiceModel.Action.CREATE -> say("New vault: not in the GUI yet; tpm2 (the full-screen interface) does it.", error = false)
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
            else -> {}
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
            showKeyBar = settings.showKeyBar,
            privacy = settings.privacyMode,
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
            CommandId.SHOW_ALL -> run { showType(null) }
            CommandId.SHOW_PASSWORDS -> run { showType(ItemKind.LOGIN) }
            CommandId.SHOW_CARDS -> run { showType(ItemKind.CARD) }
            CommandId.SHOW_SEEDS -> run { showType(ItemKind.SEED) }
            CommandId.SHOW_FILES -> run { showType(ItemKind.FILE) }
            CommandId.NEXT_TYPE -> run { nextType() }
            CommandId.SHOW_DETAILS -> changeSettings { it.copy(showDetails = !it.showDetails) }
            CommandId.SHOW_TIME -> changeSettings { it.copy(showTime = !it.showTime) }
            CommandId.SHOW_KEY_BAR -> changeSettings { it.copy(showKeyBar = !it.showKeyBar) }
            CommandId.PRIVACY -> changeSettings { it.copy(privacyMode = !it.privacyMode) }
            CommandId.HELP -> textFlow.value = "Keys and search" to HELP
            CommandId.ABOUT -> textFlow.value = "About" to ABOUT
            CommandId.OPEN_VAULT -> { run { chooseVault() } }
            CommandId.REVEAL -> { run { list.value.selected?.let { showRevealed(it, all = false) } } }
            // Not in the GUI yet: the TUI does them.
            CommandId.IMPORT, CommandId.VAULT_SETTINGS,
            CommandId.NEW, CommandId.NEW_PASSWORD, CommandId.NEW_CARD, CommandId.NEW_SEED, CommandId.NEW_FILE,
            CommandId.EDIT, CommandId.DELETE,
            CommandId.SETTINGS, CommandId.GENERATOR_SETTINGS, CommandId.SYNC_PLACES,
            -> say("${Commands.get(id).label(commandState()).removeSuffix("…")}: not in the GUI yet; tpm2 (the full-screen interface) does it.", error = false)
        }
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
                val entry = model.entry
                val who = if (entry.username.isEmpty()) "" else " (${entry.username})"
                if (questions.confirm("Delete", "Delete “${entry.title}”$who?\nThis cannot be undone.")) model.delete()
            }
            RevealModel.Action.CLOSE -> run { closeRevealed(model) }
        }
    }

    /** The revealed item's window closed itself ([RevealModel.State.closed]): what's next. */
    fun revealClosed(model: RevealModel) = run { closeRevealed(model) }


    private suspend fun AppSession.closeRevealed(model: RevealModel) {
        if (revealFlow.value !== model) return
        revealFlow.value = null
        revealed?.close() // the secrets, wiped
        revealed = null
        when (model.state.value.next) {
            RevealModel.Next.ALL -> showRevealed(model.entry, all = true)
            RevealModel.Next.EDIT -> say("Edit: not in the GUI yet; tpm2 (the full-screen interface) does it.", error = false)
            RevealModel.Next.DELETED, null -> {}
        }
    }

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
            runCatching {
                executor.submit {
                    runCatching { revealed?.close() }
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
    }

    private companion object {
        val HELP = """
            The list: ↑ ↓ choose, Enter reveals, Ctrl+C (F3) copies the password, Del (F8) deletes.
            F6 shows one type at a time: all, passwords, cards, seeds, files.

            Search: words match the title, username, URL and notes; type:card shows one type,
            unused:12 what hasn't been read in 12 months.

            Enter (F2) or a double click reveals an item: PgUp/PgDn page through its versions.
            Alt+V, O chooses another vault.

            The GUI is new: editing, adding and the settings come next. Until then, tpm2 (the
            full-screen interface) does them.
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
        """.trimIndent()

        val ABOUT = """
            Trezor Password Manager

            Passwords, cards, seeds and files, encrypted with a key that only your Trezor can
            unlock. Free software.
        """.trimIndent()
    }
}

/** The keys an open menu takes. */
enum class MenuKey { UP, DOWN, LEFT, RIGHT, ENTER, ESCAPE }
