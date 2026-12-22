package tpm2.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import tpm2.vault.FileEntry
import tpm2.vault.FileStatus

/**
 * An encrypted file's window, the core's model of it: its title and note (saved with Save), where
 * it came from and how the file there compares, the item it belongs to; exporting, importing again,
 * restoring and deleting. Importing again is saved right away, with a new ID: [State.file] is the
 * file as it is now. A front end draws [state] and asks what only it can: where to export to,
 * which file to import, whether to delete.
 */
class FileFormModel(private val session: AppSession, file: FileEntry) {
    enum class Field { TITLE, NOTE }

    enum class Action { HELP, SAVE, EXPORT, REIMPORT, RESTORE, UPDATE, VIEW, DELETE, CANCEL }

    data class State(
        val file: FileEntry,
        val title: String,
        val note: String,
        /** How the file where it came from compares with the vault's. */
        val status: FileStatus = FileStatus.UNKNOWN,
        /** The title of the item it belongs to; `null`: none; "deleted" if it was meanwhile. */
        val owner: String? = null,
        val error: String? = null,
        /** Saved, or deleted ([deleted]): the front end closes it. */
        val done: Boolean = false,
        val deleted: Boolean = false,
    ) {
        val keys: List<FormKey<Action>> get() = listOfNotNull(
            FormKey(Action.HELP, 1, "Help"),
            FormKey(Action.SAVE, 2, "Save"),
            FormKey(Action.EXPORT, 3, "Export"),
            FormKey(Action.REIMPORT, 4, "Re-import"),
            if (file.path != null) FormKey(Action.RESTORE, 5, "Restore") else null,
            if (status == FileStatus.CHANGED) FormKey(Action.UPDATE, 6, "Update") else null,
            // Shown as text (decrypted into memory), this window closed.
            FormKey(Action.VIEW, 7, "View"),
            FormKey(Action.DELETE, 8, if (file.trashed) "Delete for good" else "Trash", danger = true),
            FormKey(Action.CANCEL, 10, "Cancel"),
        )
    }

    private val stateFlow = MutableStateFlow(State(file, file.name, file.publicNote))
    val state: StateFlow<State> = stateFlow.asStateFlow()
    private val now get() = stateFlow.value

    /** Gets it ready (call before showing it): how the file there compares (it may read it whole), its item. */
    fun start() {
        stateFlow.value = now.copy(status = session.fileStatus(now.file), owner = ownerTitle())
    }

    fun set(field: Field, text: String) {
        stateFlow.value = when (field) {
            Field.TITLE -> now.copy(title = text, error = null)
            Field.NOTE -> now.copy(note = text, error = null)
        }
    }

    /** The item it belongs to may have changed (its window was open): its title again. */
    fun ownerChanged() {
        if (now.file.entryId != null) stateFlow.value = now.copy(owner = ownerTitle() ?: "deleted")
    }

    /** Decrypts a copy to [target] (the Trezor confirms). */
    suspend fun export(target: String): Boolean = session.exportFile(now.file, target)

    /** Imports it again from [source] (`null`: where it came from, after it changed there): saved right away. */
    suspend fun reimport(source: String?): Boolean {
        val new = session.reimportFile(now.file, source) ?: return false
        stateFlow.value = now.copy(file = new, status = session.fileStatus(new))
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

    /** Saves the title and note (a new title asks the Trezor once). */
    suspend fun save(): Boolean {
        if (now.title.isBlank()) return false.also { stateFlow.value = now.copy(error = "The title must not be empty.") }
        val saved = session.editFile(now.file, now.title.trim(), now.note.trim()) ?: return false
        stateFlow.value = now.copy(file = saved, done = true)
        return true
    }

    /** Deletes it, with its encrypted content (asking first is the front end's). */
    /** What to ask before [delete]: in the trash, it's for good; `null`: nothing (to the trash). */
    val deleteQuestion: String? get() =
        if (now.file.trashed) "Delete “${now.file.name}” for good?\nThis cannot be undone." else null

    /** To the trash; in the trash, for good (ask [deleteQuestion] first). */
    fun delete(): Boolean {
        val done = if (now.file.trashed) session.delete(now.file.id) else session.trash(now.file.id) // the trash: restored from there, or deleted for good
        if (!done) return false
        stateFlow.value = now.copy(done = true, deleted = true)
        return true
    }

    private fun ownerTitle(): String? = now.file.entryId?.let { id -> session.vault?.entries?.find { it.id == id }?.title }
}
