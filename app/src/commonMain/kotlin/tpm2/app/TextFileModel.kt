package tpm2.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import tpm2.vault.FileEntry

/**
 * An encrypted file shown as text (Enter on a file, or a click on an attached one), the core's model
 * of it: decrypted into memory only, never to a file. It's shown to read; Edit makes it editable,
 * Save keeps the change (encrypted again, as the file's new content). A file that isn't text (or is
 * too large) isn't shown: [open] offers to export it instead.
 *
 * Kept as it was: a byte-order mark, and Windows line ends (CR LF): they're edited as plain lines.
 */
class TextFileModel(private val session: AppSession, file: FileEntry, private val canDetach: Boolean = false) {
    enum class Action { HELP, EDIT, SAVE, DETACH, FILE, CLOSE }

    /** What [open] found: the text (shown now), a file to export instead (asked, said yes), or nothing (said why). */
    enum class Opened { TEXT, EXPORT, NOTHING }

    data class State(
        val file: FileEntry,
        val text: String = "",
        /** The text as saved (as decrypted, or saved since): what changes are measured from. */
        val saved: String = "",
        /** Editable (after Edit); otherwise shown to read. */
        val editing: Boolean = false,
        val error: String? = null,
        /** Closed: the front end takes it away. */
        val done: Boolean = false,
        val windowsLines: Boolean = false,
    ) {
        val changed: Boolean get() = text != saved
        val lineCount: Int get() = if (text.isEmpty()) 0 else text.count { it == '\n' } + if (text.endsWith('\n')) 0 else 1

        /** Under it: how long it is, and how its lines end. */
        val info: String get() = buildString {
            append(if (lineCount == 1) "1 line" else "$lineCount lines")
            append(" · ").append(formatSize(text.encodeToByteArray().size.toLong()))
            if (windowsLines) append(" · CR LF")
            if (editing) append(if (changed) " · changed" else " · editing")
        }
    }

    private val stateFlow = MutableStateFlow(State(file))
    val state: StateFlow<State> = stateFlow.asStateFlow()
    private val now get() = stateFlow.value
    private var bom = false

    /** The keys: reading, Edit (not in the trash), Detach (where it can), the file's window, Close; editing, Save and Cancel. */
    val keys: List<FormKey<Action>> get() = if (now.editing) {
        listOf(FormKey(Action.HELP, 1, "Help"), FormKey(Action.SAVE, 2, "Save"), FormKey(Action.CLOSE, 10, "Cancel"))
    } else {
        listOfNotNull(
            FormKey(Action.HELP, 1, "Help"),
            if (now.file.trashed) null else FormKey(Action.EDIT, 4, "Edit"),
            if (canDetach) FormKey(Action.DETACH, 6, "Detach") else null,
            FormKey(Action.FILE, 7, "File"),
            FormKey(Action.CLOSE, 10, "Close"),
        )
    }

    /**
     * Decrypts it into memory (the Trezor confirms) and shows it. Not text (by its name, or once
     * decrypted) or too large: asks whether to export it instead.
     */
    suspend fun open(): Opened {
        val file = now.file
        val why = when {
            file.name.substringAfterLast('.', "").lowercase() in BINARY -> "it isn't text"
            file.size > MAX_SIZE -> "it's over ${MAX_SIZE / 1024} KiB"
            else -> null
        }
        if (why != null) return exportInstead(why)
        val content = session.readFile(file, MAX_SIZE) ?: return Opened.NOTHING
        val text = try {
            decode(content)
        } finally {
            content.fill(0)
        } ?: return exportInstead("it isn't text")
        stateFlow.value = now.copy(text = text, saved = text)
        return Opened.TEXT
    }

    private fun exportInstead(why: String): Opened =
        if (session.questions.confirm("Not shown", "“${now.file.name}” can't be shown here: $why.\nExport it (decrypt a copy to a file)?")) Opened.EXPORT
        else Opened.NOTHING

    /** The text of [content]: UTF-8 without NUL characters; `null`: not text. */
    private fun decode(content: ByteArray): String? {
        if (content.any { it == 0.toByte() }) return null
        var text = runCatching { content.decodeToString(throwOnInvalidSequence = true) }.getOrNull() ?: return null
        if (text.startsWith('\uFEFF')) {
            bom = true
            text = text.drop(1)
        }
        if ("\r\n" in text) {
            stateFlow.value = now.copy(windowsLines = true)
            text = text.replace("\r\n", "\n")
        }
        return text
    }

    /** As saved: the byte-order mark and the line ends as they were. */
    private fun encode(text: String): ByteArray =
        ((if (bom) "\uFEFF" else "") + if (now.windowsLines) text.replace("\n", "\r\n") else text).encodeToByteArray()

    /** Edit: the text can be changed. */
    fun edit() {
        if (!now.file.trashed) stateFlow.value = now.copy(editing = true, error = null)
    }

    fun setText(text: String) {
        if (now.editing) stateFlow.value = now.copy(text = text, error = null)
    }

    /** Saves a change (encrypted again: the file's new content, without asking the Trezor), then shows it to read. */
    suspend fun save(): Boolean {
        if (!now.changed) {
            stateFlow.value = now.copy(editing = false)
            return true
        }
        val content = encode(now.text)
        val saved = try {
            session.writeFile(now.file, content)
        } finally {
            content.fill(0)
        } ?: return false
        stateFlow.value = now.copy(file = saved, saved = now.text, editing = false)
        session.notices.info("Saved “${saved.name}”.")
        return true
    }

    /** What to ask before [cancel] (editing, with a change); `null`: nothing. */
    val cancelQuestion: String? get() = if (now.editing && now.changed) "Discard the changes to “${now.file.name}”?" else null

    /** F10: editing, back to reading (the change dropped: ask [cancelQuestion] first); reading, closes it. */
    fun cancel() {
        stateFlow.value = if (now.editing) now.copy(text = now.saved, editing = false, error = null) else now.copy(done = true)
    }

    /** Closes it (the file's window opens instead, or the window it's in closed): the change dropped. */
    fun close() {
        stateFlow.value = now.copy(text = now.saved, editing = false, done = true)
    }

    companion object {
        /** The largest file shown as text. */
        const val MAX_SIZE = 1024L * 1024

        /** Kinds of files that aren't text, known by their name: not decrypted to find out. */
        private val BINARY = setOf(
            "pdf", "png", "jpg", "jpeg", "gif", "bmp", "webp", "ico", "tif", "tiff", "heic",
            "zip", "gz", "tgz", "bz2", "xz", "7z", "rar", "jar", "apk", "dmg", "iso",
            "doc", "docx", "xls", "xlsx", "ppt", "pptx", "odt", "ods", "odp",
            "mp3", "mp4", "m4a", "wav", "ogg", "mkv", "avi", "mov",
            "exe", "dll", "so", "bin", "kdbx", "p12", "pfx", "der", "gpg", "sqlite", "db",
        )
    }
}
