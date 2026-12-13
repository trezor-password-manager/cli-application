package tpm2.app

import tpm2.vault.DeviceCipher
import tpm2.vault.DeviceHint

/*
 * Ports: what the core needs from the platform and its front end, as interfaces. The front end
 * provides them (the TUI with its dialogs, a GUI with its own); the desktop's device and clipboard
 * are shared (jvmMain). Paths are plain strings, so the core stays free of java.*.
 */

/** What the Trezor asks for, answered by the front end (in a dialog). */
interface DevicePrompts {
    /**
     * PIN entry on a Trezor One: the device shows a scrambled 3×3 matrix and the user enters the
     * positions of their digits, numbered like a numeric keypad (7 8 9 / 4 5 6 / 1 2 3). `null`
     * cancels.
     */
    fun pin(kind: PinKind): String?

    /** The passphrase, or [PassphraseAnswer.OnDevice] to type it on the Trezor; `null` cancels. */
    fun passphrase(): PassphraseAnswer?
}

/** Which PIN the Trezor asks for. */
enum class PinKind(val what: String) {
    CURRENT("PIN"),
    NEW("new PIN"),
    NEW_AGAIN("new PIN again"),
}

sealed interface PassphraseAnswer {
    class Typed(val passphrase: String) : PassphraseAnswer
    data object OnDevice : PassphraseAnswer
}

/** How a long operation goes (e.g. waiting for the Trezor), shown by the front end while it runs. */
interface Progress {
    /** What it's doing now (empty: just what it is); [cancellable] offers to stop it, [onCancel] then runs. */
    fun status(text: String, cancellable: Boolean = false, onCancel: (() -> Unit)? = null)

    /** Whether the user asked to stop; long waits check it. */
    val isCancelled: Boolean
}

/** The clipboard. Each returns what to tell the user ("Copied.", or why it couldn't). */
interface Clipboard {
    fun copy(text: String): String

    /** Copies [text] for a while only; the message names it as [what]. */
    fun copySecret(text: String, what: String = "Password"): String

    /** Its text; `null` if it holds none or there's no clipboard. */
    fun paste(): String?
}

/** Choosing files and folders (absolute paths); `null`: cancelled. */
interface FilePicker {
    /** A file to read, starting in [start]; [hint] says what's wanted (e.g. which export). */
    fun openFile(title: String, start: String, hint: String = ""): String?

    /** Where to write a file, starting in [start] with [suggestedName]; replacing one asks first. */
    fun saveFile(title: String, start: String, suggestedName: String): String?

    fun folder(title: String, start: String): String?
}

/** Short feedback that fades ("Copied.", "Saved."); errors in red. */
interface Notices {
    fun info(text: String)
    fun error(text: String)

    /** Something failed: shown so it's seen and dismissed (an error dialog). */
    fun problem(error: Throwable)
}

/** Runs blocking work (a Trezor or disk call) off the UI thread, showing that it's busy. */
interface Tasks {
    /** Runs [task] while showing [message]; returns its result, or throws what it threw. */
    suspend fun <T> run(message: String, task: () -> T): T
}

/** The open vault's encrypted files, where they're kept (the vault's folder, on the desktop). */
interface ItemFiles {
    /** Forgets the file and deletes its encrypted content. */
    fun delete(id: String)
}

/** The ports a session works with; the front end provides them. */
class AppPorts(
    val tasks: Tasks,
    val notices: Notices,
    val clipboard: Clipboard,
)

/** The Trezor for a whole session: connects when first needed, keeps the passphrase, reconnects if unplugged. */
interface SessionDevice : DeviceCipher, AutoCloseable {
    /** Ends the device session; the next call reconnects. */
    fun disconnect()

    /** With several Trezors connected, use one with an ID from [ids] (switching if needed). */
    fun prefer(ids: Collection<String>) {}

    /** The Trezor in use, if connected. */
    fun current(): DeviceHint? = null

    /** The IDs of the connected Trezors, without opening them. */
    fun connectedIds(): List<String> = emptyList()

    /** The connected Trezors with their labels. */
    fun connectedDevices(): List<DeviceHint> = connectedIds().map { DeviceHint(it) }

    /** The connected Trezors with whether each is unlocked (its PIN entered; `null`: unknown). */
    fun connectedTrezors(): List<ConnectedTrezor> = connectedDevices().map { ConnectedTrezor(it) }
}

/**
 * A connected Trezor, and whether it's unlocked (its PIN entered); `null`: it didn't say.
 * [problem]: why it couldn't be read (e.g. still starting, or in use by another app).
 */
data class ConnectedTrezor(val hint: DeviceHint, val unlocked: Boolean? = null, val problem: String? = null)
