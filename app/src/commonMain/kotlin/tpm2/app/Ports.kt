package tpm2.app

import tpm2.vault.DeviceCipher
import tpm2.vault.DeviceHint
import tpm2.vault.FileEntry
import tpm2.vault.FileStatus
import tpm2.vault.MergeGroup
import tpm2.vault.MergePlan
import tpm2.vault.Vault
import tpm2.vault.VaultInfo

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

/**
 * These prompts, but the passphrase is asked only while [ask] says so (Tools › This computer › Ask
 * for the passphrase); otherwise the empty one is given at once: the standard wallet.
 */
fun DevicePrompts.askingPassphrase(ask: () -> Boolean): DevicePrompts {
    val prompts = this
    return object : DevicePrompts by prompts {
        override fun passphrase(): PassphraseAnswer? =
            if (ask()) prompts.passphrase() else PassphraseAnswer.Typed("").also { appLog.info { "passphrase not asked: the standard wallet" } }
    }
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

/**
 * The open vault's encrypted files, where they're kept (the vault's folder, on the desktop). Paths
 * are this platform's; [progress] gets the bytes done so far (and may throw to stop).
 */
interface ItemFiles {
    /** Encrypts the file at [source] into the vault (attached to entry [entryId], if given). No confirmation. */
    fun add(source: String, entryId: String?, progress: (Long) -> Unit): FileEntry

    /** Decrypts file [id] to [target] (replacing it). The Trezor confirms. */
    fun export(id: String, target: String, progress: (Long) -> Unit)

    /** Decrypts file [id] into memory only, at most [max] bytes (larger: refused first). The Trezor confirms. */
    fun read(id: String, max: Long, progress: (Long) -> Unit): ByteArray

    /** Saves [content] as file [id]'s new content (from memory); it gets a new ID. No confirmation. */
    fun write(id: String, content: ByteArray, progress: (Long) -> Unit): FileEntry

    /** Imports file [id]'s content again, from [source] (`null`: where it came from); it gets a new ID. */
    fun reimport(id: String, source: String?, progress: (Long) -> Unit): FileEntry

    /** Decrypts file [id] back to where it came from; that place. */
    fun restore(id: String, progress: (Long) -> Unit): String

    /** How the file where [file] came from compares with the vault's (it may read it whole). */
    fun status(file: FileEntry): FileStatus

    /** The size of the file at [path]; 0 if unknown. */
    fun sizeOf(path: String): Long

    /** [path] as people read it: the home folder as `~`, cut from the left to [max] characters. */
    fun shown(path: String, max: Int): String

    /** Forgets the file and deletes its encrypted content. */
    fun delete(id: String)

    /** Deletes the content of files removed (here or on another copy of the vault, then synced). */
    fun deleteRemoved()
}

/** Files on this computer, outside the vault (an export to import, say). */
interface LocalFiles {
    fun readText(path: String): String
    fun delete(path: String)
}

/** The user stopped it (on the Trezor, or in the busy window): nothing to report. */
class CancelledException(message: String = "Cancelled", cause: Throwable? = null) : Exception(message, cause)

/** Yes or no. */
interface Questions {
    fun confirm(title: String, text: String): Boolean
}

/** The front end's UI thread: what the core learns in the background (a sync) is handled there. */
interface UiThread {
    /** Runs [block] on the UI thread soon; the front end draws the state again afterwards. */
    fun post(block: () -> Unit)
}

/** A vault the platform keeps (in a folder, on the desktop), to open. */
interface VaultSource {
    /** What it tells before it's unlocked (its name, the Trezors that opened it); `null`: can't be read. */
    fun info(): VaultInfo?

    /** Opens it with [device]: one confirmation on the Trezor. */
    fun open(device: DeviceCipher): Vault

    /** The open [vault]'s encrypted files. */
    fun files(vault: Vault): ItemFiles

    /** Its sync with the places it's synced to, not started; `null`: not synced (or nowhere to). */
    fun sync(): VaultSyncer?

    /** Where it is: the folder holding it with other vaults (a data folder); `null`: not in a folder. */
    val dataFolder: String? get() = null

    /**
     * Saves a copy of the open [vault] (of this source) as a new vault named [label], in the data
     * folder [folder] (made if it isn't there; `null`: next to it): the same Trezors open it, no
     * confirmation. The copy's ID.
     */
    fun saveAs(vault: Vault, label: String, folder: String? = null): String = throw UnsupportedOperationException("Can't save a copy of this vault")

    /**
     * The vaults in the data folders [folders] that are copies of the open [vault] (Save as made
     * them, or copies of those), but not the open one itself: what Vault › Merge offers. No Trezor.
     */
    fun copies(vault: Vault, folders: List<String>): List<VaultCopy> = emptyList()

    /** What merging [copy] into the open [vault] would do; no confirmation. */
    fun planMerge(vault: Vault, copy: VaultCopy): MergePlan = throw UnsupportedOperationException("Can't merge into this vault")

    /** Merges the [groups] of [plan] from [copy] into the open [vault] (copying new files' content); how many items. */
    fun merge(vault: Vault, copy: VaultCopy, plan: MergePlan, groups: Set<MergeGroup>): Int =
        throw UnsupportedOperationException("Can't merge into this vault")
}

/** A copy of the open vault, in the data folder [folder], to merge into it (Vault › Merge). */
data class VaultCopy(
    val folder: String,
    val id: String,
    val label: String,
    /** When it was last changed (epoch millis); `null`: not known. */
    val changed: Long? = null,
    /** A copy of the open vault (Save as); `false`: another vault of the same seed (opening it asks the Trezor). */
    val copy: Boolean = true,
) {
    /** What it is, as the list of vaults to merge says it. */
    val kind: String get() = if (copy) "copy" else "same seed"
}

/** Makes a vault where the platform keeps them; it's open (and its source) afterwards. */
fun interface VaultMaker {
    fun make(device: DeviceCipher, label: String): Pair<Vault, VaultSource>
}

/** Keeps a vault synced in the background: after every change ([request]) and now and then. */
interface VaultSyncer : AutoCloseable {
    /** Starts; [onStart] and [onDone] are called from the sync's thread. */
    fun start(onStart: () -> Unit, onDone: (SyncOutcome) -> Unit)

    /** Syncs soon. */
    fun request()

    /** Runs [block] (e.g. squashing) unless a sync runs right now; whether it ran. */
    fun ifIdle(block: () -> Unit): Boolean
}

/** How a sync went: when (e.g. "14:02"), and the places it failed with. */
data class SyncOutcome(val time: String, val failures: List<SyncFailure> = emptyList())

/** A place a sync failed with: [signIn] if signing in again would help. */
data class SyncFailure(val placeId: String, val placeTitle: String, val message: String, val signIn: Boolean = false)

/** The ports a session works with; the front end provides them. */
class AppPorts(
    val tasks: Tasks,
    val notices: Notices,
    val clipboard: Clipboard,
    val device: SessionDevice,
    val progress: Progress,
    val questions: Questions,
    val ui: UiThread,
    val localFiles: LocalFiles,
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
