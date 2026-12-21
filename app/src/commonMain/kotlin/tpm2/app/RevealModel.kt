package tpm2.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import tpm2.vault.Entry
import tpm2.vault.FileEntry
import tpm2.vault.ItemFields
import tpm2.vault.ItemKind
import tpm2.vault.PaymentCard
import tpm2.vault.Revealed
import tpm2.vault.Totp
import tpm2.vault.Version
import tpm2.vault.Urls

/**
 * A revealed item's window (a password, card or seed), the core's model of it: the latest version
 * first, paging through older ones; in privacy mode the secrets masked until shown. An unprotected
 * entry's older, protected versions, if left out, are shown on request ([Next.ALL]). The caller
 * owns [revealed] (and closes it).
 */
class RevealModel(
    private val session: AppSession,
    val entry: Entry,
    private val revealed: Revealed,
    privacy: Boolean,
    files: List<FileEntry> = emptyList(),
) {
    enum class Action { SHOW, HIDE, COPY_SECRET, EDIT, COPY_SECOND, COPY_USER, DELETE, ALL_VERSIONS, CLOSE }

    /** What's next after the window closes: edit the entry, reveal all its versions, or it was deleted. */
    enum class Next { EDIT, ALL, DELETED }

    /** How a row is drawn. */
    enum class Look { TITLE, USERNAME, URL, NOTE, SECRET, SECRET_MAIN, WORDS, CODE, SECRET_NOTE }

    /** A row: its [name], its [value] in the version shown, how it looks; [lines]: the height a multi-line one needs. */
    data class Row(val name: String, val value: String, val look: Look, val lines: Int = 1)

    data class State(
        val index: Int,
        val hidden: Boolean,
        val files: List<FileEntry>,
        val next: Next? = null,
        val closed: Boolean = false,
    )

    private val versions = revealed.versions
    private val kind = entry.kind
    private val stateFlow = MutableStateFlow(State(versions.lastIndex, privacy, files))
    val state: StateFlow<State> = stateFlow.asStateFlow()
    private val now get() = stateFlow.value
    private val current: Version get() = versions[now.index]

    /** The window's title: the latest version's. */
    val title: String get() = revealed.latest.title

    /** How many older, protected versions were left out (F9 shows them). */
    val leftOut: Int get() = revealed.protectedLeftOut

    val keys: List<FormKey<Action>> get() = listOfNotNull(
        if (now.hidden) FormKey(Action.SHOW, 2, "Show") else FormKey(Action.HIDE, 2, "Hide"),
        when (kind) {
            ItemKind.CARD -> FormKey(Action.COPY_SECRET, 3, "Copy number")
            ItemKind.SEED -> null // written down, not pasted
            else -> FormKey(Action.COPY_SECRET, 3, "Copy password")
        },
        // In the trash: restored to be edited; deleted for good from here.
        if (entry.trashed) null else FormKey(Action.EDIT, 4, "Edit"),
        when {
            kind == ItemKind.CARD && any(ItemFields.CVV) -> FormKey(Action.COPY_SECOND, 5, "Copy CVC")
            kind == ItemKind.LOGIN && versions.any { it.secret.totp.isNotEmpty() } -> FormKey(Action.COPY_SECOND, 5, "Copy code")
            else -> null
        },
        if (kind == ItemKind.LOGIN) FormKey(Action.COPY_USER, 6, "Copy user") else null,
        FormKey(Action.DELETE, 8, if (entry.trashed) "Delete for good" else "Trash", danger = true),
        if (leftOut > 0) FormKey(Action.ALL_VERSIONS, 9, "All versions") else null,
        FormKey(Action.CLOSE, 10, "Close"),
    )

    private fun any(field: String) = versions.any { it.secret.fields[field].orEmpty().isNotEmpty() }
    private fun anyPublic(field: String) = versions.any { it.fields[field].orEmpty().isNotEmpty() }

    /** "2 of 3 (latest) · 2026-12-01 21:35 · unprotected   PgUp/PgDn"; [time] formats a time for people. */
    fun header(time: (Long) -> String): String = version(time) + if (versions.size > 1) "   PgUp/PgDn" else ""

    /** "2 of 3 (latest) · 2026-12-01 21:35 · unprotected": [header] without the keys (a front end with buttons for them). */
    fun version(time: (Long) -> String): String = buildString {
        val v = current
        append("${now.index + 1} of ${versions.size}")
        if (now.index == versions.lastIndex) append(" (latest)")
        append(" · ${time(v.modified)}")
        if (!v.protected) append(" · unprotected")
    }

    /** "Changed: password, 2FA key" from the version before; empty with one version. */
    val changes: String get() {
        val previous = versions.getOrNull(now.index - 1)
        return when {
            previous == null -> if (versions.size > 1) "First version. PgDn: newer." else ""
            else -> "Changed: " + changed(current, previous).joinToString(", ").ifEmpty { "nothing" }
        }
    }

    /** "2 older versions are protected: F9 shows them too (confirm on the Trezor)."; empty if none was left out. */
    val leftOutText: String get() = when (leftOut) {
        0 -> ""
        1 -> "1 older version is protected: F9 shows them too (confirm on the Trezor)."
        else -> "$leftOut older versions are protected: F9 shows them too (confirm on the Trezor)."
    }

    /** The rows, for the version shown (masked while hidden); which rows there are doesn't change while paging. */
    val rows: List<Row> get() {
        val v = current
        val s = v.secret.fields
        val hidden = now.hidden
        fun secret(value: String?, dots: Int) = when {
            value.isNullOrEmpty() -> "none"
            hidden -> "•".repeat(dots)
            else -> value
        }
        val rows = mutableListOf(Row("Title", v.title, Look.TITLE))
        when (kind) {
            ItemKind.CARD -> {
                rows += Row("Card", ItemText.card(v.fields), Look.URL)
                if (anyPublic(ItemFields.HOLDER)) rows += Row("Holder", v.fields[ItemFields.HOLDER].orEmpty(), Look.USERNAME)
            }
            ItemKind.SEED -> {
                rows += Row("Seed", ItemText.seed(v.fields), Look.URL)
                if (anyPublic(ItemFields.WALLET)) rows += Row("Wallet", v.fields[ItemFields.WALLET].orEmpty(), Look.USERNAME)
            }
            else -> {
                rows += Row("Username", v.username, Look.USERNAME)
                // Every URL, one per line (as many lines as the version with the most has).
                val lines = versions.maxOf { Urls.of(it.url).size }.coerceIn(1, 6)
                rows += Row(if (lines > 1) "URLs" else "URL", Urls.of(v.url).joinToString("\n"), Look.URL, lines)
            }
        }
        if (versions.any { it.publicNote.isNotEmpty() }) rows += Row("Public note", v.publicNote.lines().joinToString(" "), Look.NOTE)
        when (kind) {
            ItemKind.CARD -> {
                val number = s[ItemFields.NUMBER].orEmpty()
                rows += Row("Number", if (hidden) "•••• •••• •••• ${number.takeLast(4)}" else PaymentCard.grouped(number), Look.SECRET_MAIN)
                if (any(ItemFields.CVV)) rows += Row("CVC", secret(s[ItemFields.CVV], 3), Look.SECRET)
                if (any(ItemFields.PIN)) rows += Row("PIN", secret(s[ItemFields.PIN], 4), Look.SECRET)
            }
            ItemKind.SEED -> {
                val lines = versions.maxOf { ItemText.wordGrid(it.secret.fields[ItemFields.MNEMONIC].orEmpty()).lines().size }.coerceIn(3, 9)
                rows += Row("Words", if (hidden) "Hidden: F2 shows the words." else ItemText.wordGrid(s[ItemFields.MNEMONIC].orEmpty()), Look.WORDS, lines)
                if (any(ItemFields.PASSPHRASE)) rows += Row("Passphrase", secret(s[ItemFields.PASSPHRASE], 8), Look.SECRET)
            }
            else -> {
                rows += Row("Password", if (hidden) "•".repeat(12) else v.secret.password, Look.SECRET_MAIN)
                if (versions.any { it.secret.totp.isNotEmpty() }) {
                    rows += Row("2FA key", when {
                        v.secret.totp.isEmpty() -> "none"
                        hidden -> "•".repeat(12)
                        else -> v.secret.totp
                    }, Look.SECRET)
                    // The live code: the front end shows it (and counts down) from the key.
                    rows += Row("2FA code", v.secret.totp, Look.CODE)
                }
            }
        }
        if (versions.any { it.secret.note.isNotEmpty() }) {
            val lines = versions.maxOf { it.secret.note.lines().size }.coerceIn(2, 8)
            // A secret note hidden as the password is (F2 shows it); a second note isn't secret.
            val note = when {
                v.secret.note.isEmpty() -> v.secret.note
                hidden && v.protected -> "Hidden: F2 shows the note."
                else -> v.secret.note
            }
            rows += Row(if (v.protected) "Secret note" else "Second note", note, Look.SECRET_NOTE, lines)
        }
        return rows
    }

    /** Whether there's a version before (-1) or after (+1) the one shown. */
    fun canPage(step: Int): Boolean = now.index + step in versions.indices

    /** The version before (-1) or after (+1), if there's one. */
    fun page(step: Int) {
        val next = (now.index + step).coerceIn(0, versions.lastIndex)
        if (next != now.index) stateFlow.value = now.copy(index = next)
    }

    fun toggleHidden() {
        stateFlow.value = now.copy(hidden = !now.hidden)
    }

    /** Copies the version shown's password, or card number. */
    fun copySecret() {
        val v = current
        val status = when (kind) {
            ItemKind.CARD -> session.clipboard.copySecret(v.secret.fields[ItemFields.NUMBER].orEmpty(), "Card number")
            ItemKind.SEED -> return
            else -> session.clipboard.copySecret(v.secret.password)
        }
        session.notices.info(status)
    }

    /** Copies the version shown's CVC (a card), or its 2FA code now (a password). */
    fun copySecond() {
        val v = current
        session.notices.info(
            if (kind == ItemKind.CARD) {
                val cvv = v.secret.fields[ItemFields.CVV].orEmpty()
                if (cvv.isEmpty()) "This version has no CVC." else session.clipboard.copySecret(cvv, "CVC")
            } else {
                Totp.parse(v.secret.totp)?.code()?.let { session.clipboard.copySecret(it, "2FA code") } ?: "This version has no 2FA key."
            },
        )
    }

    /** Copies the version shown's username. */
    fun copyUser() {
        session.notices.info(session.clipboard.copy(current.username).let { if (it == "Copied.") "Username copied." else it })
    }

    /** Closes the window, then: edit the entry ([Next.EDIT]), or reveal all its versions ([Next.ALL]). */
    fun then(next: Next) {
        stateFlow.value = now.copy(next = next, closed = true)
    }

    /** Deletes the entry (asking first is the front end's). */
    /** What to ask before [delete]: in the trash, it's for good; `null`: nothing (to the trash). */
    val deleteQuestion: String? get() =
        if (entry.trashed) "Delete “${entry.title}” for good, with its history?\nThis cannot be undone." else null

    /** To the trash; in the trash, for good (ask [deleteQuestion] first). */
    fun delete(): Boolean {
        val done = if (entry.trashed) session.delete(entry.id) else session.trash(entry.id) // the trash: restored from there, or deleted for good
        if (!done) return false
        stateFlow.value = now.copy(next = Next.DELETED, closed = true)
        return true
    }

    /** An attached file was changed in its window (imported again: it has a new ID), or deleted (`null`). */
    fun fileChanged(old: String, file: FileEntry?) {
        stateFlow.value = now.copy(files = if (file == null) now.files.filter { it.id != old } else now.files.map { if (it.id == old) file else it })
    }

    /** What changed from [previous] to [v], in words. */
    private fun changed(v: Version, previous: Version): List<String> {
        val own = when (kind) {
            ItemKind.LOGIN, ItemKind.FILE -> listOfNotNull(
                "username".takeIf { v.username != previous.username },
                "URL".takeIf { v.url != previous.url },
                "password".takeIf { v.secret.password != previous.secret.password },
                "2FA key".takeIf { v.secret.totp != previous.secret.totp },
            )
            else -> ItemText.fieldNames.mapNotNull { (key, name) ->
                name.takeIf { (v.fields[key] ?: v.secret.fields[key]) != (previous.fields[key] ?: previous.secret.fields[key]) }
            }
        }
        return listOfNotNull("title".takeIf { v.title != previous.title }) + own + listOfNotNull(
            "public note".takeIf { v.publicNote != previous.publicNote },
            "secret note".takeIf { v.secret.note != previous.secret.note },
            (if (v.protected) "protected" else "unprotected").takeIf { v.protected != previous.protected },
        )
    }
}
