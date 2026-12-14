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
import tpm2.app.SystemClipboard
import tpm2.app.Tasks
import tpm2.app.UiThread
import tpm2.app.SessionDevice
import tpm2.app.UsbDevice
import tpm2.app.Workspace
import tpm2.vault.ItemKind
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

    /** Something is shown over the window (a prompt, the busy window, an error, a text): it takes the keys. */
    fun dialogShown() = askFlow.value != null || busyFlow.value != null || problemFlow.value != null || textFlow.value != null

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
    fun run(action: suspend AppSession.() -> Unit) {
        scope.launch { session.action() }
    }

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

    /** Starts: this computer's settings, then the vault opened last (choosing one comes later). */
    fun start() = scope.launch {
        workspace.error?.let { problemFlow.value = "$it\n\nUsing the default settings; changes aren't saved until the file is fixed." }
        applySettings()
        clipboard.onCleared = { say("Clipboard cleared", error = false) }
        val folder = workspace.folder(null)
        val id = workspace.lastVault(folder)
        if (id == null) {
            say("No vault opened on this computer yet: open one with tpm2 (the full-screen interface) for now.", error = false)
            return@launch
        }
        val target = folder.vault(id)
        if (session.unlock(FolderVault(target, folder) { workspace.syncTargets(target) })) {
            vaultFolder = target
            runCatching { workspace.opened(folder, id) }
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
            // Not in the GUI yet: the TUI does them.
            CommandId.OPEN_VAULT, CommandId.IMPORT, CommandId.VAULT_SETTINGS,
            CommandId.NEW, CommandId.NEW_PASSWORD, CommandId.NEW_CARD, CommandId.NEW_SEED, CommandId.NEW_FILE,
            CommandId.REVEAL, CommandId.EDIT, CommandId.DELETE,
            CommandId.SETTINGS, CommandId.GENERATOR_SETTINGS, CommandId.SYNC_PLACES,
            -> say("${Commands.get(id).label(commandState()).removeSuffix("…")}: not in the GUI yet; tpm2 (the full-screen interface) does it.", error = false)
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
            runCatching {
                executor.submit {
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

            The GUI is new: revealing, editing, adding, the settings and choosing a vault come
            next. Until then, tpm2 (the full-screen interface) does them.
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
