package tpm2.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import tpm2.vault.Entry
import tpm2.vault.FileEntry
import tpm2.vault.GeneratorSettings
import tpm2.vault.ItemKind
import tpm2.vault.PasswordGenerator
import tpm2.vault.Revealed
import tpm2.vault.Secret
import tpm2.vault.Totp
import tpm2.vault.Urls

/** A key of a dialog: its F-key, what it says, whether it deletes (drawn in red). */
data class FormKey<A>(val action: A, val fKey: Int, val label: String, val danger: Boolean = false)

/**
 * A password's form, new or editing [entry]: the core's model of it; a front end draws [state] and
 * sends it what's typed and pressed. In privacy mode the password is masked and typed twice;
 * otherwise once, in plain sight.
 *
 * Editing, the password, the secret note and the 2FA key stay closed, each opening on request (to
 * change it, or to add a note or a key); Reveal (one confirmation on the Trezor; none for an
 * unprotected entry, which opens revealed) opens them with their values. *Protect* seals the secrets
 * to the entry's key; unprotecting needs them: saving reveals them first if they aren't yet.
 * [already]: revealed by the caller (it closes it), e.g. coming from the reveal window.
 */
class EntryFormModel(
    private val session: AppSession,
    /** The entry edited; `null`: a new one. */
    val entry: Entry?,
    private val privacy: Boolean,
    private val generator: GeneratorSettings,
    protectNew: Boolean = true,
    private val already: Revealed? = null,
) {
    enum class Field { TITLE, USERNAME, URL, PUBLIC_NOTE, PASSWORD, REPEAT, NOTE, TOTP }

    /** The secrets' rows, closed while editing until opened. */
    enum class Row { PASSWORD, TOTP, NOTE }

    enum class Action { HELP, SAVE, GENERATE, REVEAL, HIDE, SHOW, COPY_PASSWORD, COPY_CODE, PURGE, ATTACH, DELETE, CLONE, CANCEL }

    /**
     * An older version shown in place of the form, read-only (to look at, or copy from): the
     * [index]th (the oldest is 0), its [values], when it was saved; [secrets]: its secrets are known
     * (revealed), otherwise its values are the public ones only.
     */
    data class Older(val index: Int, val values: Map<Field, String>, val modified: Long, val protected: Boolean, val secrets: Boolean) {
        fun value(field: Field) = values[field].orEmpty()
    }

    data class State(
        val isNew: Boolean,
        val values: Map<Field, String>,
        val protect: Boolean,
        /** The rows open (the others show "saved" or "none" and a button to open them). */
        val open: Set<Row>,
        /** Whether there's a secret note and a 2FA key saved (a closed row says "saved" or "none"). */
        val hasNote: Boolean = false,
        val hasTotp: Boolean = false,
        /** The secrets are revealed: shown filled in. */
        val revealed: Boolean = false,
        /** The password and the 2FA key are masked (privacy mode, until shown). */
        val masked: Boolean,
        val privacy: Boolean,
        /** A hint under a row, e.g. "Leave empty to keep the current password." */
        val hints: Map<Row, String> = emptyMap(),
        /** Why saving didn't happen; `null`: nothing wrong. */
        val error: String? = null,
        val files: List<FileEntry> = emptyList(),
        /**
         * Files picked to attach to a new entry (their paths): attached on Save, once the entry is
         * there to link them to. An entry being edited attaches right away (see [attach]).
         */
        val pending: List<String> = emptyList(),
        /** Saved (or deleted): the front end closes it. */
        val done: Boolean = false,
        /** How many versions there are (editing): more than one, they can be paged through. */
        val versions: Int = 0,
        /** An older version shown (PgUp), read-only; `null`: the form, editing. */
        val older: Older? = null,
        /** A new entry cloned from the one titled so ([clone]): not saved yet. */
        val copyOf: String? = null,
    ) {
        fun value(field: Field) = values[field].orEmpty()

        /** What's shown in [field]: the older version's, if one is shown; else what's typed. */
        fun shown(field: Field) = older?.value(field) ?: value(field)

        /** The note's name: secret when protected, else a second note (not secret: searchable). */
        val noteLabel: String get() = if (protect) "Secret note" else "Second note"

        /** The password is typed twice while it's hidden; a shown one can be checked by eye. */
        val repeatShown: Boolean get() = privacy && Row.PASSWORD in open && masked

        /** The pending files' names, as shown. */
        val pendingNames: List<String> get() = pending.map(::fileName)

        val keys: List<FormKey<Action>> get() = if (older != null) olderKeys else listOfNotNull(
            FormKey(Action.HELP, 1, "Help"),
            FormKey(Action.SAVE, 2, "Save"),
            FormKey(Action.GENERATE, 3, "Generate"),
            when {
                isNew -> null
                !revealed -> FormKey(Action.REVEAL, 4, "Reveal")
                privacy -> if (masked) FormKey(Action.SHOW, 4, "Show") else FormKey(Action.HIDE, 4, "Hide")
                else -> null
            },
            if (Row.TOTP in open) FormKey(Action.COPY_CODE, 5, "Copy code") else null,
            purgeKey,
            FormKey(Action.ATTACH, 7, "Attach"),
            if (!isNew) FormKey(Action.DELETE, 8, "Trash", danger = true) else null,
            if (!isNew) FormKey(Action.CLONE, 9, "Clone") else null,
            FormKey(Action.CANCEL, 10, "Cancel"),
        )

        /** An older version shown: nothing to save there, only to copy. */
        private val olderKeys: List<FormKey<Action>> get() = listOfNotNull(
            FormKey(Action.HELP, 1, "Help"),
            if (older?.secrets == true) FormKey(Action.COPY_PASSWORD, 3, "Copy password") else null,
            when {
                older?.secrets != true -> FormKey(Action.REVEAL, 4, "Reveal")
                privacy -> if (masked) FormKey(Action.SHOW, 4, "Show") else FormKey(Action.HIDE, 4, "Hide")
                else -> null
            },
            if (older?.value(Field.TOTP).orEmpty().isNotBlank()) FormKey(Action.COPY_CODE, 5, "Copy code") else null,
            purgeKey,
            FormKey(Action.CANCEL, 10, "Cancel"),
        )

        /** Several versions: F6 purges the older ones (a new item from the latest, the old one to the trash). */
        private val purgeKey: FormKey<Action>? get() = if (!isNew && versions > 1) FormKey(Action.PURGE, 6, "Purge") else null
    }

    private val stateFlow = MutableStateFlow(
        State(
            isNew = entry == null,
            values = mapOf(
                Field.TITLE to entry?.title.orEmpty(), Field.USERNAME to entry?.username.orEmpty(),
                Field.URL to entry?.url.orEmpty(), Field.PUBLIC_NOTE to entry?.publicNote.orEmpty(),
            ),
            protect = entry?.protected ?: protectNew,
            open = if (entry == null) Row.entries.toSet() else emptySet(),
            masked = privacy,
            privacy = privacy,
        ),
    )
    val state: StateFlow<State> = stateFlow.asStateFlow()
    private val now get() = stateFlow.value

    /** Revealed here (for saving: unprotecting, a new title); closed by [close]. */
    private var revealed: Revealed? = null

    /**
     * Gets it ready (call once, before showing it): whether there's a note and a 2FA key; an entry
     * revealed already, or unprotected, opens revealed. `false` if it can't be edited now.
     */
    suspend fun start(): Boolean {
        val entry = entry ?: return true
        if (entry.kind == ItemKind.LOGIN) {
            val secrets = session.openLogin(entry.id) ?: return false
            stateFlow.value = now.copy(hasNote = secrets.hasNote, hasTotp = secrets.hasTotp)
        }
        stateFlow.value = now.copy(files = session.vault?.attachedFiles(entry.id).orEmpty(), versions = history.size)
        if (already != null || !entry.protected) {
            reveal()
            // Opened without asking (unprotected): masked as before, in privacy mode.
            if (already == null && privacy) stateFlow.value = now.copy(masked = true)
        }
        return true
    }

    fun set(field: Field, text: String) {
        if (now.older != null || now.value(field) == text) return
        stateFlow.value = now.copy(values = now.values + (field to text), error = null, hints = if (field == Field.TOTP) now.hints - Row.TOTP else now.hints)
    }

    fun setProtect(on: Boolean) {
        stateFlow.value = now.copy(protect = on)
    }

    /** Opens a closed row (to change the secret, or add one), saying that empty keeps it. */
    fun open(row: Row) {
        if (row in now.open) return
        val hint = when (row) {
            Row.PASSWORD -> "Leave empty to keep the current password."
            Row.TOTP -> if (now.hasTotp) "Leave empty to keep the current key." else ""
            Row.NOTE -> if (now.hasNote) "Leave empty to keep the current note." else ""
        }
        stateFlow.value = now.copy(open = now.open + row, hints = now.hints + (row to hint))
    }

    /** The entry a new form saved when a password was generated ([generate]); Save saves to it then. */
    private var created: String? = null

    /**
     * What Generate asks first, editing: a new version is saved right away; `null` for a new entry
     * (nothing saved to change yet).
     */
    fun generateQuestion(): String? {
        if (entry == null) return null
        val kinds = listOfNotNull(
            "lowercase".takeIf { generator.lowercase }, "uppercase".takeIf { generator.uppercase },
            "digits".takeIf { generator.digits }, "symbols".takeIf { generator.symbols },
        ).joinToString(", ")
        return buildString {
            append("A new version of “${entry.title}” will be saved right away, with a generated password")
            append(" (${generator.length} characters: $kinds).\n")
            append("The current password stays in the history.")
            if (now.older == null && changedOtherThanPassword()) append("\nWhat else you changed isn't in it: F2 Save saves that.")
        }
    }

    /** Whether something besides the password was typed in (Generate doesn't save it). */
    private fun changedOtherThanPassword(): Boolean {
        val entry = entry ?: return false
        val v = now
        return v.value(Field.TITLE) != entry.title || v.value(Field.USERNAME) != entry.username ||
            Urls.joined(v.value(Field.URL)) != Urls.joined(entry.url) || v.value(Field.PUBLIC_NOTE) != entry.publicNote ||
            v.protect != entry.protected
    }

    /**
     * A new password, as the generator settings say, saved right away, so it isn't lost if the
     * form is cancelled (or tpm2 ends) after it went into a site: editing, as a new version (the
     * old password stays in the history); new, as the entry, titled after its site if it has no
     * title yet. Save saves the rest as usual. Whether it was saved.
     */
    suspend fun generate(): Boolean {
        open(Row.PASSWORD)
        val value = try {
            PasswordGenerator.generate(generator)
        } catch (e: IllegalArgumentException) {
            stateFlow.value = now.copy(hints = now.hints + (Row.PASSWORD to "${e.message} Fix it in Tools › Password generator."))
            return false
        }
        stateFlow.value = now.copy(values = now.values + (Field.PASSWORD to value) + (Field.REPEAT to value), hints = now.hints - Row.PASSWORD)
        val count = if (privacy) "${value.length} characters" else "a password"
        val id = entry?.id ?: created
        if (id != null) {
            if (!session.edit(id, ItemChanges(password = value), revealed ?: already)) return false
            if (entry != null) stateFlow.value = now.copy(versions = history.size)
            session.notices.info("Generated $count and saved it: the old password is in the history.")
            return true
        }
        val v = now
        val title = v.value(Field.TITLE).trim().ifEmpty {
            Urls.of(v.value(Field.URL)).firstNotNullOfOrNull { BrowserMatch.host(if ("://" in it) it else "https://$it") } ?: "New password"
        }
        created = session.add(NewItem(
            ItemKind.LOGIN, title, Secret(value), v.value(Field.USERNAME).trim(), Urls.joined(v.value(Field.URL)),
            v.value(Field.PUBLIC_NOTE).trim(), v.protect,
        )) ?: return false
        if (v.value(Field.TITLE).isBlank()) stateFlow.value = now.copy(values = now.values + (Field.TITLE to title))
        session.notices.info("Generated $count and saved it as “$title”: Cancel keeps it.")
        return true
    }

    /** Reveals the secrets (the Trezor confirms, if protected) and opens them filled in. */
    suspend fun reveal(): Boolean {
        val entry = entry ?: return false
        // An older, protected version shown: all the versions (revealing an unprotected entry leaves those out).
        val all = now.older?.protected == true
        val had = revealed ?: already
        val secrets = if (had != null && !(all && had.protectedLeftOut > 0)) had else {
            val got = session.reveal(entry.id, all) ?: return false
            revealed?.close()
            revealed = got
            got
        }
        val secret = secrets.latest.secret
        stateFlow.value = now.copy(
            values = now.values + mapOf(Field.PASSWORD to secret.password, Field.REPEAT to secret.password, Field.NOTE to secret.note, Field.TOTP to secret.totp),
            open = Row.entries.toSet(), revealed = true, masked = false, hints = emptyMap(),
        )
        // An older version shown: now with its secrets.
        now.older?.let { show(it.index) }
        return true
    }

    /** The entry's versions (oldest first), their public fields: paged through without the Trezor. */
    private val history: List<tpm2.vault.Version> get() = entry?.let { session.publicHistory(it.id) }.orEmpty()

    /** The version shown: the latest (the one edited) unless an older one is ([State.older]). */
    val shownIndex: Int get() = now.older?.index ?: (now.versions - 1)

    /** Whether there's a version before (-1) or after (+1) the one shown. */
    fun canPage(step: Int): Boolean = shownIndex + step in 0 until now.versions

    /**
     * Shows the version before (-1) or after (+1), read-only; back at the latest, the form again
     * (what was typed kept).
     */
    fun page(step: Int) {
        if (canPage(step)) show(shownIndex + step)
    }

    /** Shows version [index] (read-only), with its secrets if they're revealed; the latest: the form. */
    private fun show(index: Int) {
        val versions = history
        if (index >= versions.lastIndex) {
            stateFlow.value = now.copy(older = null, versions = versions.size)
            return
        }
        val v = versions[index]
        val secret = revealedSecret(revealed ?: already, versions, index)
        val values = mapOf(
            Field.TITLE to v.title, Field.USERNAME to v.username, Field.URL to Urls.of(v.url).joinToString("\n"), Field.PUBLIC_NOTE to v.publicNote,
        ) + if (secret == null) emptyMap() else mapOf(Field.PASSWORD to secret.password, Field.NOTE to secret.note, Field.TOTP to secret.totp)
        stateFlow.value = now.copy(older = Older(index, values, v.modified, v.protected, secret != null), versions = versions.size, error = null)
    }

    /** "Version 2 of 5 · 2026-12-01 21:35 · read-only"; empty with one version (or before Reveal). [time] formats a time. */
    fun versionLine(time: (Long) -> String): String {
        val versions = history
        if (versions.size < 2) return ""
        return versionText(versions, now.older?.let { Triple(it.index, it.modified, it.protected) }, time)
    }

    /** Copies the older version's password shown. */
    fun copyPassword() {
        if (now.older?.secrets == false) return session.notices.info("Reveal it first (F4).")
        val password = now.older?.value(Field.PASSWORD) ?: now.value(Field.PASSWORD)
        session.notices.info(if (password.isEmpty()) "No password to copy." else session.clipboard.copySecret(password))
    }

    /** Revealed, in privacy mode: hides the password and the 2FA key again, or shows them. */
    fun toggleMask() {
        if (!now.revealed) return
        // It was in plain sight: hidden again, it needs no second typing.
        val values = if (!now.masked) now.values + (Field.REPEAT to now.value(Field.PASSWORD)) else now.values
        stateFlow.value = now.copy(masked = !now.masked, values = values)
    }

    /** Copies the 2FA code now. */
    fun copyCode() {
        val code = Totp.parse(now.shown(Field.TOTP))?.code()
        session.notices.info(if (code == null) "No 2FA key to copy a code of." else session.clipboard.copySecret(code, "2FA code"))
    }

    /**
     * Attaches the file at [source]: to an entry being edited right away (saved already, not on
     * Save); to a new one on Save (it's [State.pending] till then). Whether it was.
     */
    suspend fun attach(source: String): Boolean {
        val entry = entry
        if (entry == null) {
            if (source !in now.pending) stateFlow.value = now.copy(pending = now.pending + source)
            session.notices.info("“${fileName(source)}” is attached when you save.")
            return true
        }
        val file = session.addFile(source, entry.id) ?: return false
        stateFlow.value = now.copy(files = now.files + file)
        session.notices.info("Attached “${file.name}”: it's saved already.")
        return true
    }

    /** Doesn't attach the pending file [source] after all. */
    fun dropPending(source: String) {
        stateFlow.value = now.copy(pending = now.pending - source)
    }

    /** An attached file was changed in its window (imported again: it has a new ID). */
    fun fileSaved(old: String, file: FileEntry) {
        stateFlow.value = now.copy(files = now.files.map { if (it.id == old) file else it })
    }

    /** An attached file was deleted in its window. */
    fun fileDeleted(id: String) {
        stateFlow.value = now.copy(files = now.files.filter { it.id != id })
    }

    /** Checks the form and saves it: a new entry, or a new version. Whether it did ([State.done] then). */
    suspend fun save(): Boolean {
        if (now.older != null) return fail("An older version is shown: PgDn back to the latest to save.")
        val s = now
        // Unprotecting needs the secrets as they are: reveal them now if they aren't yet.
        if (entry?.protected == true && !s.protect && !s.revealed && !reveal()) {
            return fail("Unprotecting needs the secrets: confirm on the Trezor, or check Protect again.")
        }
        val v = now
        val problem = when {
            v.value(Field.TITLE).isBlank() -> "The title must not be empty."
            entry == null && v.value(Field.PASSWORD).isEmpty() -> "Enter a password."
            v.repeatShown && v.value(Field.PASSWORD) != v.value(Field.REPEAT) -> "The passwords don't match."
            Row.TOTP in v.open && !Totp.isValid(v.value(Field.TOTP)) -> "The 2FA key isn't one: paste the otpauth:// address or the secret the site shows."
            else -> null
        }
        if (problem != null) return fail(problem)
        val title = v.value(Field.TITLE).trim()
        val password = v.value(Field.PASSWORD)
        val target = entry?.id ?: created
        val saved = if (target == null) {
            val id = session.add(NewItem(
                ItemKind.LOGIN, title, Secret(password, v.value(Field.NOTE), v.value(Field.TOTP).trim()),
                v.value(Field.USERNAME).trim(), Urls.joined(v.value(Field.URL)), v.value(Field.PUBLIC_NOTE).trim(), v.protect,
            ))
            // Now it's there: its files. One that fails is said (by the session); the entry stays saved.
            if (id != null) for (source in v.pending) session.addFile(source, id)
            id != null
        } else {
            // Unchanged values are fine to pass on: the vault adds a version only if something differs.
            // An empty note or key keeps the current one, unless it was revealed (then it was cleared on purpose).
            fun secret(row: Row, field: Field) = when {
                row !in v.open -> null
                (if (field == Field.TOTP) v.value(field).isBlank() else v.value(field).isEmpty()) && !v.revealed -> null
                else -> if (field == Field.TOTP) v.value(field).trim() else v.value(field)
            }
            val edited = session.edit(
                target,
                ItemChanges(
                    title, v.value(Field.USERNAME).trim(), Urls.joined(v.value(Field.URL)), v.value(Field.PUBLIC_NOTE).trim(),
                    password.ifEmpty { null }, secret(Row.NOTE, Field.NOTE), secret(Row.TOTP, Field.TOTP), v.protect,
                ),
                revealed ?: already,
            )
            // Saved when its password was generated: the files are attached now, as for a new one.
            if (edited && entry == null) for (source in v.pending) session.addFile(source, target)
            edited
        }
        if (saved) stateFlow.value = now.copy(done = true)
        return saved
    }

    /** Deletes the entry (asking first is the front end's). */
    fun delete(): Boolean {
        val entry = entry ?: return false
        val deleted = session.trash(entry.id) // to the trash: restored from there, or deleted for good
        if (deleted) stateFlow.value = now.copy(done = true)
        return deleted
    }

    /** What to ask before [purge]. */
    fun purgeQuestion(): String? {
        val entry = entry ?: return null
        val q = session.purgeQuestion(entry)
        return if (changedOtherThanPassword()) "$q\nWhat you changed here and haven't saved is lost." else q
    }

    /** Purges the older versions ([AppSession.purgeHistory]); the form closes then. Whether it did. */
    suspend fun purge(): Boolean {
        val entry = entry ?: return false
        session.purgeHistory(entry.id, revealed ?: already) ?: return false
        stateFlow.value = now.copy(done = true)
        return true
    }

    /**
     * A new entry's form, filled in from this one as it's shown (what was typed too), its title
     * marked "(copy)": no history, no files, saved only by its Save. The secrets are revealed for
     * it first if they aren't yet (the Trezor confirms, if protected). `null` if they can't be.
     * This form stays as it was: the front end closes it.
     */
    suspend fun clone(): EntryFormModel? {
        val entry = entry ?: return null
        if (now.older != null) return null
        if (!now.revealed && !reveal()) return null
        val v = now
        val copy = EntryFormModel(session, null, privacy, generator, v.protect)
        val password = v.value(Field.PASSWORD)
        copy.stateFlow.value = copy.now.copy(
            values = v.values + mapOf(Field.TITLE to copyTitle(v.value(Field.TITLE).trim()), Field.REPEAT to password),
            copyOf = entry.title,
        )
        return copy
    }

    /** Done with it: wipes the secrets revealed here. */
    fun close() {
        revealed?.close()
        revealed = null
    }

    private fun fail(problem: String): Boolean {
        stateFlow.value = now.copy(error = problem)
        return false
    }
}

/**
 * The secrets of [versions]' [index]th, if it's among the versions [revealed]: all of them, the same
 * one by its place; otherwise told by when it was saved and its title (revealing an unprotected
 * entry leaves its protected versions out, and a version saved since isn't in it).
 */
internal fun revealedSecret(revealed: Revealed?, versions: List<tpm2.vault.Version>, index: Int): Secret? {
    val all = revealed?.versions ?: return null
    if (all.size == versions.size) return all[index].secret
    val v = versions[index]
    return all.firstOrNull { it.modified == v.modified && it.title == v.title }?.secret
}

/**
 * A form's version line: "Version 5 of 5 (latest, editing) · …", or, an [older] one shown (its
 * index, when it was saved, whether protected), "Version 2 of 5 · … · read-only".
 */
internal fun versionText(versions: List<tpm2.vault.Version>, older: Triple<Int, Long, Boolean>?, time: (Long) -> String): String =
    if (older == null) {
        "Version ${versions.size} of ${versions.size} (latest, editing) · ${time(versions.last().modified)}"
    } else {
        "Version ${older.first + 1} of ${versions.size} · ${time(older.second)}" + (if (older.third) "" else " · unprotected") + " · read-only"
    }

/** A clone's title: "Bank (copy)"; empty stays empty (a card's or seed's title is made up then). */
internal fun copyTitle(title: String) = if (title.isEmpty()) "" else "$title (copy)"

/** The file name in a path (either separator: the core doesn't know the platform's). */
internal fun fileName(path: String) = path.substringAfterLast('/').substringAfterLast('\\')
