package tpm2.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import tpm2.vault.FileEntry
import tpm2.vault.FileStatus

/**
 * An encrypted file's screen (F2 Open on a file, a click on an attached one), the core's model of
 * it: its title and note, where it came from and how the file there compares, the item it belongs
 * to, and its content as text, decrypted into memory only (never to a file). A file that isn't text
 * (by its name, or once decrypted) or is too large isn't shown, and isn't decrypted to find out
 * when its name says so.
 *
 * It's shown to read; F4 Edit makes the title, the note and the text editable, F2 Save keeps them
 * (the text encrypted again: the file's new content, a new ID). Kept as it was: a byte-order mark,
 * and Windows line ends (CR LF), edited as plain lines.
 *
 * A front end draws [state] and asks what only it can: where to export to, which file to import,
 * whether to discard or delete.
 */
class FileScreenModel(private val session: AppSession, file: FileEntry, private val canDetach: Boolean = false) {
    enum class Action { HELP, SAVE, EXPORT, EDIT, RESTORE, REIMPORT, FIND, DELETE, DETACH, CLOSE }

    data class State(
        val file: FileEntry,
        val title: String = file.name,
        val note: String = file.publicNote,
        /** The text shown (editing: as typed); empty if not shown ([notShown]). */
        val text: String = "",
        /** The text as saved: what changes are measured from. */
        val savedText: String = "",
        /** Why the content isn't shown ("it isn't text"); `null`: it is. */
        val notShown: String? = null,
        /** How the file where it came from compares with the vault's. */
        val status: FileStatus = FileStatus.UNKNOWN,
        /** The title of the item it belongs to; `null`: none; "deleted" if it was meanwhile. */
        val owner: String? = null,
        /** Editable (after Edit); otherwise shown to read. */
        val editing: Boolean = false,
        val windowsLines: Boolean = false,
        val error: String? = null,
        /** The find bar shown (F7, Ctrl+F): what's looked for, where it's in the text, which one is shown. */
        val findOpen: Boolean = false,
        val findQuery: String = "",
        val matches: List<Int> = emptyList(),
        val findAt: Int = -1,
        /** Closed (or deleted, [deleted]): the front end takes it away. */
        val done: Boolean = false,
        val deleted: Boolean = false,
    ) {
        val textChanged: Boolean get() = notShown == null && text != savedText
        val changed: Boolean get() = textChanged || title != file.name || note != file.publicNote
        val lineCount: Int get() = if (text.isEmpty()) 0 else text.count { it == '\n' } + if (text.endsWith('\n')) 0 else 1

        /** Beside the text: how long it is, how its lines end; or the file's size, not shown. */
        val info: String get() = if (notShown != null) formatSize(file.size) else buildString {
            append(if (lineCount == 1) "1 line" else "$lineCount lines")
            append(" · ").append(formatSize(text.encodeToByteArray().size.toLong()))
            if (windowsLines) append(" · CR LF")
            if (editing) append(if (changed) " · changed" else " · editing")
        }

        /** The match shown: where it starts and ends in the text; `null`: none. */
        val found: IntRange? get() = matches.getOrNull(findAt)?.let { it until it + findQuery.length }

        /** Beside the find field: "3 of 12", "not found", or nothing (nothing typed). */
        val findText: String get() = when {
            findQuery.isEmpty() -> ""
            matches.isEmpty() -> "not found"
            else -> "${findAt + 1} of ${matches.size}"
        }

        /** In place of the text, when it isn't shown. */
        val notShownText: String get() = "Not shown: $notShown. F3 Export saves a decrypted copy."
    }

    private val stateFlow = MutableStateFlow(State(file))
    val state: StateFlow<State> = stateFlow.asStateFlow()
    private val now get() = stateFlow.value
    private var bom = false

    /**
     * The keys. Reading: Export, Edit (not in the trash), Restore (where it came from is known),
     * Re-import, Find (the text shown), Trash, To Window (where it can), Close. Editing: Save, Find,
     * Cancel.
     */
    val keys: List<FormKey<Action>> get() = if (now.editing) {
        listOfNotNull(
            FormKey(Action.HELP, 1, "Help"), FormKey(Action.SAVE, 2, "Save"),
            if (now.notShown == null) FormKey(Action.FIND, 7, "Find") else null,
            FormKey(Action.CLOSE, 10, "Cancel"),
        )
    } else {
        listOfNotNull(
            FormKey(Action.HELP, 1, "Help"),
            FormKey(Action.EXPORT, 3, "Export"),
            if (now.file.trashed) null else FormKey(Action.EDIT, 4, "Edit"),
            if (now.file.path != null) FormKey(Action.RESTORE, 5, "Restore") else null,
            if (now.file.trashed) null else FormKey(Action.REIMPORT, 6, "Re-import"),
            if (now.notShown == null) FormKey(Action.FIND, 7, "Find") else null,
            FormKey(Action.DELETE, 8, if (now.file.trashed) "Delete for good" else "Trash", danger = true),
            if (canDetach) FormKey(Action.DETACH, 9, "To Window") else null,
            FormKey(Action.CLOSE, 10, "Close"),
        )
    }

    /**
     * Gets it ready: how the file where it came from compares (it may read it whole), its item, and
     * its content decrypted into memory (the Trezor confirms) unless it isn't text by its name or
     * is too large. [edit]: editable at once. `false`: not opened (decrypting failed or was
     * cancelled: said why).
     */
    suspend fun open(edit: Boolean = false): Boolean {
        val file = now.file
        stateFlow.value = now.copy(status = session.fileStatus(file), owner = ownerTitle())
        val why = skipped(file)
        if (why != null) {
            stateFlow.value = now.copy(notShown = why)
        } else {
            val content = session.readFile(file, MAX_SIZE) ?: return false
            try {
                show(content.decodeText())
            } finally {
                content.fill(0)
            }
        }
        if (edit) edit()
        return true
    }

    /** Why [file]'s content isn't decrypted to show it; `null`: it is. */
    private fun skipped(file: FileEntry): String? = when {
        file.name.substringAfterLast('.', "").lowercase() in BINARY -> "it isn't text"
        file.size > MAX_SIZE -> "it's over ${MAX_SIZE / 1024} KiB"
        else -> null
    }

    /** UTF-8 without NUL characters; `null`: not text. */
    private fun ByteArray.decodeText(): String? {
        if (any { it == 0.toByte() }) return null
        return runCatching { decodeToString(throwOnInvalidSequence = true) }.getOrNull()
    }

    /** [decoded] shown (a byte-order mark and CR LF taken off, put back on saving); `null`: not text. */
    private fun show(decoded: String?) {
        var text = decoded ?: return run { stateFlow.value = now.copy(notShown = "it isn't text", text = "", savedText = "") }
        bom = text.startsWith('\uFEFF')
        if (bom) text = text.drop(1)
        val windows = "\r\n" in text
        if (windows) text = text.replace("\r\n", "\n")
        stateFlow.value = now.copy(text = text, savedText = text, windowsLines = windows, notShown = null)
        if (now.findOpen) find(now.findQuery, keep = true)
    }

    /** As saved: the byte-order mark and the line ends as they were. */
    private fun encode(text: String): ByteArray =
        ((if (bom) "\uFEFF" else "") + if (now.windowsLines) text.replace("\n", "\r\n") else text).encodeToByteArray()

    /** F4 Edit: the title, the note and the text (if shown) can be changed. */
    fun edit() {
        if (!now.file.trashed) stateFlow.value = now.copy(editing = true, error = null)
    }

    fun setTitle(text: String) {
        if (now.editing) stateFlow.value = now.copy(title = text, error = null)
    }

    fun setNote(text: String) {
        if (now.editing) stateFlow.value = now.copy(note = text, error = null)
    }

    fun setText(text: String) {
        if (now.editing && now.notShown == null && text != now.text) {
            stateFlow.value = now.copy(text = text, error = null)
            if (now.findOpen) find(now.findQuery, keep = true)
        }
    }

    /** F7, Ctrl+F: the find bar (the text shown). */
    fun openFind() {
        if (now.notShown == null) stateFlow.value = now.copy(findOpen = true)
    }

    /** Looks for [query] in the text, ignoring case: the first match shown ([keep]: the one shown stays, as near as it can). */
    fun find(query: String, keep: Boolean = false) {
        val matches = if (query.isEmpty()) emptyList() else buildList {
            var at = now.text.indexOf(query, ignoreCase = true)
            while (at >= 0) {
                add(at)
                at = now.text.indexOf(query, at + query.length, ignoreCase = true)
            }
        }
        val was = now.matches.getOrNull(now.findAt)
        val at = when {
            matches.isEmpty() -> -1
            keep && was != null -> matches.indexOfFirst { it >= was }.takeIf { it >= 0 } ?: matches.lastIndex
            else -> 0
        }
        stateFlow.value = now.copy(findQuery = query, matches = matches, findAt = at)
    }

    /** The next match ([step] 1), or the one before (-1), around the end. */
    fun findNext(step: Int) {
        val count = now.matches.size
        if (count > 0) stateFlow.value = now.copy(findAt = ((now.findAt + step) % count + count) % count)
    }

    /** Esc in the find bar: it goes (what was looked for stays, for F7 again). */
    fun closeFind() {
        stateFlow.value = now.copy(findOpen = false)
    }

    /**
     * F2 Save: the text (encrypted again: the file's new content, without asking the Trezor), then
     * the title and note (a new title asks the Trezor once); then it's shown to read.
     */
    suspend fun save(): Boolean {
        val s = now
        if (s.title.isBlank()) return false.also { stateFlow.value = now.copy(error = "The title must not be empty.") }
        if (!s.changed) return true.also { stateFlow.value = now.copy(editing = false) }
        var file = s.file
        if (s.textChanged) {
            val content = encode(s.text)
            file = try {
                session.writeFile(file, content)
            } finally {
                content.fill(0)
            } ?: return false
            stateFlow.value = now.copy(file = file, savedText = s.text)
        }
        if (s.title.trim() != file.name || s.note.trim() != file.publicNote) {
            file = session.editFile(file, s.title.trim(), s.note.trim()) ?: return false
        }
        stateFlow.value = now.copy(file = file, title = file.name, note = file.publicNote, editing = false, status = session.fileStatus(file))
        session.notices.info("Saved “${file.name}”.")
        return true
    }

    /** What to ask before [cancel] (editing, with a change); `null`: nothing. */
    val cancelQuestion: String? get() = if (now.editing && now.changed) "Discard the changes to “${now.file.name}”?" else null

    /** F10: closes it, reading or editing (the changes dropped: ask [cancelQuestion] first). */
    fun cancel() {
        stateFlow.value = revert().copy(editing = false, done = true)
    }

    /** Closes it (its window closed, the vault locked): a change dropped. */
    fun close() {
        stateFlow.value = revert().copy(editing = false, done = true)
    }

    private fun revert() = now.copy(title = now.file.name, note = now.file.publicNote, text = now.savedText, error = null)

    /** Decrypts a copy to [target] (the Trezor confirms). */
    suspend fun export(target: String): Boolean = session.exportFile(now.file, target)

    /** F6: what to ask first, if the file where it came from changed since: import that one again? */
    val reimportQuestion: String? get() = if (now.status == FileStatus.CHANGED) {
        "“${now.file.path}” differs from the vault’s\n(changed since imported, or edited here).\nImport it again? (No: choose another file.)"
    } else {
        null
    }

    /**
     * Imports it again from [source] (`null`: where it came from): saved right away, with a new ID;
     * the text shown is the new one (read from [source], not decrypted again).
     */
    suspend fun reimport(source: String?): Boolean {
        val new = session.reimportFile(now.file, source) ?: return false
        stateFlow.value = now.copy(file = new, status = session.fileStatus(new))
        val from = source ?: new.path
        val why = skipped(new)
        when {
            why != null -> stateFlow.value = now.copy(notShown = why, text = "", savedText = "")
            from != null -> show(runCatching { session.localFiles.readText(from) }.getOrNull()?.takeIf { '\u0000' !in it && '\uFFFD' !in it })
        }
        session.notices.info("Imported: saved already.")
        return true
    }

    /** Decrypts it back to where it came from (asking first if the file there changed); nothing if it's the same. */
    suspend fun restore(): Boolean {
        if (now.status == FileStatus.SAME) return false.also { session.notices.info("The file there is the same as in the vault.") }
        if (!session.restoreFile(now.file, now.status)) return false
        stateFlow.value = now.copy(status = session.fileStatus(now.file))
        return true
    }

    /** What to ask before [delete]: in the trash, it's for good; `null`: nothing (to the trash). */
    val deleteQuestion: String? get() =
        if (now.file.trashed) "Delete “${now.file.name}” for good?\nThis cannot be undone." else null

    /** To the trash; in the trash, for good (ask [deleteQuestion] first). */
    fun delete(): Boolean {
        val done = if (now.file.trashed) session.delete(now.file.id) else session.trash(now.file.id)
        if (!done) return false
        stateFlow.value = revert().copy(editing = false, done = true, deleted = true)
        return true
    }

    /** The item it belongs to may have changed (its window was open): its title again. */
    fun ownerChanged() {
        if (now.file.entryId != null) stateFlow.value = now.copy(owner = ownerTitle() ?: "deleted")
    }

    private fun ownerTitle(): String? = now.file.entryId?.let { id -> session.vault?.entries?.find { it.id == id }?.title }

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
