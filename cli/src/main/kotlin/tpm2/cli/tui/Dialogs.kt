package tpm2.cli.tui

import tpm2.cli.appLog
import com.googlecode.lanterna.SGR
import com.googlecode.lanterna.TerminalSize
import com.googlecode.lanterna.TextColor
import com.googlecode.lanterna.gui2.*
import com.googlecode.lanterna.gui2.dialogs.DialogWindow
import com.googlecode.lanterna.input.KeyStroke
import com.googlecode.lanterna.input.KeyType
import com.satoshilabs.trezor.lib.protobuf.PinMatrixRequest
import tpm2.cli.openBrowser
import tpm2.sync.GoogleAuth
import tpm2.sync.GoogleDriveProvider
import tpm2.sync.SyncTargets
import tpm2.vault.DeviceHint
import tpm2.vault.SyncTarget
import kotlin.io.path.deleteIfExists
import tpm2.vault.Entry
import tpm2.vault.ItemFields
import tpm2.vault.ItemKind
import tpm2.vault.PaymentCard
import tpm2.vault.Version
import tpm2.vault.FileEntry
import tpm2.vault.FileStatus
import tpm2.vault.GeneratorSettings
import tpm2.vault.ImportAction
import tpm2.vault.ImportPlan
import tpm2.vault.PasswordGenerator
import tpm2.vault.Revealed
import tpm2.vault.Secret
import tpm2.vault.Settings
import tpm2.vault.Vault
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * A centered modal dialog with a function key bar at the bottom. Key actions call [finish] to close
 * with a result; Esc (and by convention F10) closes with `null`.
 */
internal abstract class ResultDialog<T : Any>(title: String) : DialogWindow(title) {
    private var result: T? = null

    /** Feedback on the screen's bottom line, fading (and in the log). */
    protected fun toast(text: String, error: Boolean = false) = Toast.show(textGUI, text, error)
    private val keyBar = KeyBar()

    /** What Enter does, if anything (fields that take Enter themselves, like multi-line ones, don't count). */
    protected var defaultAction: (() -> Unit)? = null

    /** Width as a share of the screen; 0 for "as small as the content allows". */
    protected open val widthPercent = 70

    /** Whether cancelling asks before discarding what was changed in the fields. */
    protected open val confirmDiscard = false

    /** Whether revealed secrets are shown: the frame is red then. */
    protected var showsSecrets = false
        set(value) {
            field = value
            textGUI?.let { gui -> theme = themeFor(gui); invalidate() }
        }

    private fun themeFor(gui: WindowBasedTextGUI) = if (showsSecrets) SECRET_THEME else gui.theme

    /** The fields' values when the dialog opened (or when [rebase] set them). */
    private val baseline = mutableMapOf<Component, Any?>()

    init {
        setHints(listOf(Window.Hint.MODAL, Window.Hint.CENTERED))
    }

    /** Whether [finish] gave a result. */
    protected val hasResult: Boolean get() = result != null

    protected fun finish(value: T) {
        result = value
        close()
    }

    /** Puts [body] (with a margin) above the key bar. */
    protected fun layout(body: Component, vararg keys: Key) {
        keyBar.keys = keys.toList()
        val padded = Panel(BorderLayout()).apply {
            addComponent(EmptySpace(TerminalSize(1, 1)), BorderLayout.Location.LEFT)
            addComponent(body, BorderLayout.Location.CENTER)
            addComponent(EmptySpace(TerminalSize(1, 1)), BorderLayout.Location.RIGHT)
        }
        component = Panel(LinearLayout(Direction.VERTICAL).setSpacing(0)).apply {
            addComponent(EmptySpace(TerminalSize(1, 1)))
            addComponent(padded, FILL_GROW)
            addComponent(EmptySpace(TerminalSize(1, 1)))
            addComponent(keyBar, FILL)
        }
    }

    protected fun setKeys(vararg keys: Key) {
        keyBar.keys = keys.toList()
    }

    /** Fits the height to the content again, after rows were added or removed. */
    protected fun refit() {
        val gui = textGUI ?: return
        fit(gui.screen.terminalSize, minWidth = size.columns)
    }

    /** Sizes the dialog for its content, [widthPercent] of the screen and at least [minWidth]. */
    private fun fit(screen: TerminalSize, minWidth: Int = 0) {
        val preferred = preferredSize
        val width = maxOf(preferred.columns, MIN_WIDTH, minWidth, screen.columns * widthPercent / 100)
            .coerceAtMost(maxOf(MAX_WIDTH, preferred.columns))
            .coerceAtMost(screen.columns - 4)
        setFixedSize(TerminalSize(width, preferred.rows.coerceAtMost(screen.rows - 2)))
    }

    protected fun cancelKey(label: String = "Cancel") = Key(KeyType.F10, label) { cancel() }

    /** F10 or Esc: closes without a result; with [confirmDiscard], asks first if a field was changed. */
    protected fun cancel() {
        val gui = textGUI as? WindowBasedTextGUI
        if (confirmDiscard && gui != null && changed() &&
            !confirm(gui, "Discard changes?", "Close without saving what you changed?")
        ) return
        close()
    }

    /** Takes [fields]' current values as their unchanged ones, e.g. after the dialog itself filled them in. */
    protected fun rebase(vararg fields: Component) {
        for (f in fields) baseline[f] = valueOf(f)
    }

    /** The parts holding the fields, for [confirmDiscard]: the content, and e.g. pages not shown. */
    protected open fun formParts(): List<Component> = listOf(component)

    /** Changes besides the fields', for [confirmDiscard]. */
    protected open fun otherChanges(): Boolean = false

    private fun allFields() = formParts().flatMap(::fields).distinct()

    private fun changed(): Boolean = otherChanges() ||
        allFields().any { it in baseline && baseline[it] != valueOf(it) } ||
        allFields().any { it !in baseline && valueOf(it).let { v -> v != "" && v != null } }

    private fun fields(c: Component?): List<Component> = when (c) {
        is TextBox, is CheckBox, is RadioBoxList<*> -> listOf(c)
        is Container -> c.children.flatMap(::fields)
        else -> emptyList()
    }

    private fun valueOf(c: Component): Any? = when (c) {
        is TextBox -> c.text
        is CheckBox -> c.isChecked
        is RadioBoxList<*> -> c.checkedItemIndex
        else -> null
    }

    override fun handleInput(key: KeyStroke): Boolean {
        val action = defaultAction
        val focusedMultiLine = (focusedInteractable as? TextBox)?.let { it.size.rows > 1 } == true
        when {
            key.keyType == KeyType.Escape -> cancel()
            keyBar.handle(key) -> {}
            // A focused button takes Enter itself.
            key.keyType == KeyType.Enter && action != null && !focusedMultiLine && focusedInteractable !is Button -> action()
            else -> return super.handleInput(key)
        }
        return true
    }

    override fun showDialog(textGUI: WindowBasedTextGUI): T? {
        result = null
        theme = themeFor(textGUI) // needed to measure the content before the window is shown
        fit(textGUI.screen.terminalSize)
        baseline.clear()
        allFields().forEach { baseline[it] = valueOf(it) }
        super.showDialog(textGUI)
        return result
    }

    private companion object {
        const val MIN_WIDTH = 56
        const val MAX_WIDTH = 120
        val SECRET_THEME by lazy { secretTheme() }
    }
}

/** A grid of "name  value/field" rows; the second column takes the rest of the width. */
internal class Form : Panel(GridLayout(2).setHorizontalSpacing(2).setVerticalSpacing(0)) {
    fun row(name: String, color: TextColor?, component: Component) = row(if (color == null) Label(name) else fieldName(name, color), component)

    /** A row whose [name] can change (e.g. Secret note / Second note). */
    fun row(name: Label, component: Component) {
        addComponent(name)
        addComponent(component, GRID_FILL)
    }

    /** A row with only the second column, for hints and options. */
    fun note(component: Component) = row("", null, component)
}

internal fun field(text: String = "", rows: Int = 1): EditField =
    if (rows == 1) EditField(TerminalSize(30, 1), text) else EditField(TerminalSize(30, rows), text, TextBox.Style.MULTI_LINE)

internal class PinDialog(type: PinMatrixRequest.PinMatrixRequestType?) : ResultDialog<String>("Trezor PIN") {
    override val widthPercent = 0

    init {
        val what = when (type) {
            PinMatrixRequest.PinMatrixRequestType.PinMatrixRequestType_NewFirst -> "new PIN"
            PinMatrixRequest.PinMatrixRequestType.PinMatrixRequestType_NewSecond -> "new PIN again"
            else -> "PIN"
        }
        val pin = EditField(TerminalSize(20, 1)).setMask('*').setValidationPattern(Regex("[1-9]*").toPattern())
        val error = ErrorLabel()
        val ok = { if (pin.text.isEmpty()) error.text = "Enter at least one digit." else finish(pin.text) }
        layout(
            Panel(LinearLayout(Direction.VERTICAL)).apply {
                addComponent(Label("Enter your $what using the layout shown on the Trezor.\nType the position of each digit (like a numeric keypad):"))
                addComponent(Label("   7 8 9\n   4 5 6\n   1 2 3").setForegroundColor(Colors.heading).addStyle(SGR.BOLD))
                addComponent(pin)
                addComponent(error)
            },
            Key(KeyType.F2, "OK", ok),
            cancelKey(),
        )
        defaultAction = ok
    }
}

internal class PassphraseDialog : ResultDialog<PassphraseDialog.Answer>("Trezor passphrase") {
    override val widthPercent = 0

    sealed interface Answer {
        class Typed(val passphrase: String) : Answer
        data object OnDevice : Answer
    }

    init {
        val passphrase = EditField(TerminalSize(40, 1)).setMask('*')
        val ok = { finish(Answer.Typed(passphrase.text)) }
        layout(
            Panel(LinearLayout(Direction.VERTICAL)).apply {
                addComponent(Label("Passphrase (leave empty for none)."))
                addComponent(hint("A different passphrase opens a different vault."))
                addComponent(passphrase, FILL)
            },
            Key(KeyType.F2, "OK", ok),
            Key(KeyType.F3, "On Trezor") { finish(Answer.OnDevice) },
            cancelKey(),
        )
        defaultAction = ok
    }
}

/** What the add/edit form returns. `null` password, secret note or 2FA key means "keep the current one". */
internal data class EntryForm(
    val title: String,
    val username: String,
    val url: String,
    val publicNote: String,
    val password: String?,
    val secretNote: String?,
    /** The TOTP key; empty: none. */
    val totp: String? = null,
    /** Seal the secrets to the entry's key, so revealing them asks the Trezor. */
    val protect: Boolean = true,
)

/**
 * Add/edit form. In privacy mode the password is masked and typed twice; otherwise it's typed once in
 * plain sight.
 *
 * When editing, the password, secret note and 2FA key stay closed, each with a button to change it
 * (or add a note or key if [hasNote] or [hasTotp] is false). [reveal] (one confirmation on the
 * Trezor) opens them with the current values filled in; it returns `null` if revealing failed (it
 * reports the error). An open 2FA key shows its live code.
 *
 * *Protect* (under the title) seals the secrets to the entry's key; it starts as the entry
 * is, or for a new one as [protectNew] says. Unprotecting a protected entry needs its secrets: saving
 * reveals it first (one confirmation) if it isn't yet.
 */
internal class EntryDialog(
    existing: Entry?,
    settings: Settings,
    reveal: (() -> Revealed?)? = null,
    hasNote: Boolean = false,
    hasTotp: Boolean = false,
    /** Open the secrets right away (they're revealed already, e.g. coming from the reveal window). */
    revealNow: Boolean = false,
    /** Whether a new entry starts protected (the vault's setting). */
    protectNew: Boolean = true,
    /** With [revealNow]: keep the password masked in privacy mode (it wasn't shown before). */
    revealMasked: Boolean = false,
    /** The files attached to the entry (editing). */
    attachedFiles: List<FileEntry> = emptyList(),
    /** F7: chooses a file and attaches it right away (not on Save); `null` if none was. */
    attachFile: (() -> FileEntry?)? = null,
    /** A click on an attached file: its edit window; the file as saved, or `null` if unchanged. */
    editFile: ((FileEntry) -> FileChange?)? = null,
) : ResultDialog<EntryForm>(if (existing == null) "New entry" else "Edit entry") {
    override val confirmDiscard = true

    private var revealed: Secret? = null

    /** Set when saving revealed the secrets (to unprotect): the caller holds them. */
    private var revealedForSave = false

    /** F8 was pressed and confirmed: the caller deletes the entry (the dialog gives no result then). */
    var deleteRequested = false
        private set

    init {
        val privacy = settings.privacyMode
        val title = field(existing?.title ?: "")
        val username = field(existing?.username ?: "")
        val url = field(existing?.url ?: "")
        val publicNote = field(existing?.publicNote ?: "", rows = 3)
        val password = field().apply { if (privacy) setMask('*'); secret = true }
        val repeat = field().apply { setMask('*'); secret = true }
        /** Secret note, or Second note when not protected (see [noteLabel]). */
        val noteName = fieldName(noteLabel(existing?.protected ?: protectNew), Colors.secret)
        val protect = CheckBox("").setChecked(existing?.protected ?: protectNew)
        protect.addListener { noteName.text = noteLabel(it) }
        val generated = hint("")
        val secretNote = field(rows = 4).apply { secret = true }
        val noteHint = hint("")
        val totp = field().apply { if (privacy) setMask('*'); secret = true }
        val totpCode = TotpCode(width = 16) { totp.text }
        val totpHint = hint("")
        // The key and its live code, right-aligned, on one line (F5 copies the code).
        val totpRow = Panel(BorderLayout()).apply {
            addComponent(totp, BorderLayout.Location.CENTER)
            addComponent(totpCode, BorderLayout.Location.RIGHT)
        }
        val copyCode = {
            val code = totpCode.code
            toast(if (code == null) "No 2FA key to copy a code of." else EditField.clipboard?.copySecret(code, "2FA code") ?: "No clipboard here.")
        }
        totp.setTextChangeListener { _, _ -> totpCode.update(); totpHint.text = "" }
        val error = ErrorLabel()
        val files = attachedFiles.toMutableList()

        // Editing: the password and the secret note open only on request.
        var passwordOpen = existing == null
        var noteOpen = existing == null
        var totpOpen = existing == null
        val form = Form()
        lateinit var keys: () -> Array<Key>
        lateinit var openPassword: () -> Unit
        lateinit var openNote: () -> Unit
        lateinit var openTotp: () -> Unit
        lateinit var attach: () -> Unit
        var fileButtons = listOf<KeyButton>()
        lateinit var fileDeleted: () -> Unit

        fun closed(text: String, button: String, open: () -> Unit) = Panel(LinearLayout(Direction.HORIZONTAL)).apply {
            addComponent(hint(text))
            addComponent(KeyButton(button, action = open))
        }
        fun buildForm() = form.apply {
            removeAllComponents()
            row("Title", Colors.title, title)
            row("Protect", null, protect)
            row("Username", Colors.username, username)
            row("URL", Colors.url, url)
            note(EmptySpace())
            row("Public note", Colors.note, publicNote)
            note(EmptySpace())
            if (passwordOpen) {
                row("Password", Colors.secret, password)
                // Typed twice only while hidden: a shown password can be checked by eye.
                if (privacy && password.mask != null) row("Repeat", Colors.secret, repeat)
                note(generated)
            } else {
                row("Password", Colors.secret, closed("saved", "Change") { openPassword() })
            }
            if (totpOpen) {
                row("2FA key", Colors.secret, totpRow)
                note(totpHint)
            } else if (hasTotp) {
                row("2FA key", Colors.secret, closed("saved", "Change") { openTotp() })
            } else {
                row("2FA key", Colors.secret, closed("none", "Add") { openTotp() })
            }
            if (noteOpen) {
                row(noteName, secretNote)
                if (existing != null) note(noteHint)
            } else if (hasNote) {
                row(noteName, closed("saved", "Change") { openNote() })
            } else {
                row(noteName, closed("none", "Add") { openNote() })
            }
            if (attachFile != null) {
                if (files.isEmpty()) {
                    row("Attached files", Colors.title, closed("none", "Attach") { attach() })
                } else {
                    val row = AttachedFiles(files, editFile) { fileDeleted() }
                    fileButtons = row.buttons
                    row("Attached files", Colors.title, row)
                }
            }
        }
        /** Rebuilds the form after a row opened; focuses [focus]. */
        fun reopen(focus: Interactable) {
            buildForm()
            setKeys(*keys()) // before refitting: new keys may need a wider window
            refit()
            focus.takeFocus()
        }
        openPassword = {
            if (!passwordOpen) {
                passwordOpen = true
                generated.text = "Leave empty to keep the current password."
                reopen(password)
            }
        }
        openTotp = {
            if (!totpOpen) {
                totpOpen = true
                totpHint.text = if (hasTotp) "Leave empty to keep the current key." else ""
                reopen(totp)
            }
        }
        openNote = {
            if (!noteOpen) {
                noteOpen = true
                noteHint.text = if (hasNote) "Leave empty to keep the current note." else ""
                reopen(secretNote)
            }
        }
        fileDeleted = { reopen(title) }
        attach = {
            attachFile?.invoke()?.let { f ->
                files += f
                reopen(title)
                fileButtons.last().takeFocus()
                toast("Attached “${f.name}”: it's saved already.")
            }
        }
        buildForm()

        val save: () -> Unit = save@{
            // Unprotecting needs the secrets as they are: reveal them now if they aren't yet.
            if (existing?.protected == true && !protect.isChecked && revealed == null && reveal != null && !revealedForSave) {
                if (reveal() == null) {
                    error.text = "Unprotecting needs the secrets: confirm on the Trezor, or check Protect again."
                    return@save
                }
                revealedForSave = true
            }
            error.text = when {
                title.text.isBlank() -> "The title must not be empty."
                existing == null && password.text.isEmpty() -> "Enter a password."
                privacy && passwordOpen && password.mask != null && password.text != repeat.text -> "The passwords don't match."
                totpOpen && !tpm2.vault.Totp.isValid(totp.text) -> "The 2FA key isn't one: paste the otpauth:// address or the secret the site shows."
                else -> {
                    // Unchanged values are fine to pass on: the vault adds a version only if something differs.
                    finish(EntryForm(
                        title = title.text.trim(),
                        username = username.text.trim(),
                        url = url.text.trim(),
                        publicNote = publicNote.text.trim(),
                        password = password.text.ifEmpty { null },
                        // An empty note keeps the current one, unless it was revealed (then it was cleared on purpose).
                        secretNote = when {
                            existing == null -> secretNote.text
                            !noteOpen -> null
                            secretNote.text.isEmpty() && revealed == null -> null
                            else -> secretNote.text
                        },
                        // Likewise: an empty key keeps the current one unless it was revealed.
                        totp = when {
                            existing == null -> totp.text.trim()
                            !totpOpen -> null
                            totp.text.isBlank() && revealed == null -> null
                            else -> totp.text.trim()
                        },
                        protect = protect.isChecked,
                    ))
                    ""
                }
            }
        }
        val generate = {
            openPassword()
            try {
                val value = PasswordGenerator.generate(settings.generator)
                password.text = value
                repeat.text = value
                generated.text = ""
                if (privacy) toast("Generated ${value.length} characters.")
            } catch (e: IllegalArgumentException) {
                generated.text = "${e.message} Fix it in the settings (F9)."
            }
        }
        fun setMasked(masked: Boolean) {
            password.setMask(if (masked) '*' else null)
            repeat.setMask(if (masked) '*' else null)
            totp.setMask(if (masked) '*' else null)
        }

        val revealKey = {
            when {
                reveal == null -> null
                revealed == null -> Key(KeyType.F4, "Reveal") {
                    val secret = reveal()?.latest?.secret
                    if (secret != null) {
                        revealed = secret
                        showsSecrets = true
                        passwordOpen = true
                        noteOpen = true
                        totpOpen = true
                        password.text = secret.password
                        repeat.text = secret.password
                        secretNote.text = secret.note
                        totp.text = secret.totp
                        rebase(password, repeat, secretNote, totp) // revealed, not changed
                        setMasked(false)
                        generated.text = ""
                        noteHint.text = ""
                        totpHint.text = ""
                        reopen(password)
                    }
                }
                // Revealed: in privacy mode F4 hides and shows the password again.
                privacy -> Key(KeyType.F4, if (password.mask == null) "Hide" else "Show") {
                    val hide = password.mask == null
                    // It was in plain sight: hidden again, it needs no second typing.
                    if (hide) repeat.text = password.text
                    setMasked(hide)
                    reopen(password)
                }
                else -> null
            }
        }
        keys = {
            listOfNotNull(
                Key(KeyType.F1, "Help") { help(existing != null) },
                Key(KeyType.F2, "Save", save),
                Key(KeyType.F3, "Generate", generate),
                revealKey(),
                if (totpOpen) Key(KeyType.F5, "Copy code", copyCode) else null,
                if (attachFile != null) Key(KeyType.F7, "Attach") { attach() } else null,
                existing?.let { entry ->
                    Key(KeyType.F8, "Delete") {
                        if (confirmDeleteEntry(textGUI as WindowBasedTextGUI, entry)) {
                            deleteRequested = true
                            close()
                        }
                    }.danger()
                },
                cancelKey(),
            ).toTypedArray()
        }
        layout(
            Panel(LinearLayout(Direction.VERTICAL)).apply {
                addComponent(form, FILL)
                addComponent(error)
            },
            *keys(),
        )
        if (revealNow) revealKey()?.action?.invoke()
        if (revealNow && revealMasked && privacy && revealed != null) {
            // Opened without asking (unprotected): masked, as before it was revealed.
            repeat.text = password.text
            setMasked(true)
            reopen(title)
        }
    }

    /** F1: what the fields and keys do. */
    private fun help(editing: Boolean) {
        fun table(rows: List<Pair<String, String>>, keys: Boolean) = helpTable(rows, keys)
        val body = Panel(LinearLayout(Direction.VERTICAL)).apply {
            addComponent(heading("Fields"))
            addComponent(table(listOf(
                "Protect" to "on: the password, 2FA key and secret note are sealed\n" +
                    "to the entry's key: showing them asks the Trezor.\n" +
                    "off: for passwords that matter less: encrypted with the\n" +
                    "vault only, shown and copied without asking; the note\n" +
                    "(Second note then) is searchable. New entries start as\n" +
                    "Settings › General says; unprotecting asks once.",
                "2FA key" to "for 2-step codes: the key a site shows for an\n" +
                    "authenticator app (otpauth:// address or secret).",
                "Secret note" to "recovery codes, PINs, answers to questions…",
            ), keys = false))
            addComponent(EmptySpace())
            addComponent(heading("Keys"))
            addComponent(table(listOfNotNull(
                "F2" to "save (a change adds a version; nothing is overwritten)",
                "F3" to "generate a password",
                if (editing) "F4" to "reveal the secrets (confirm, if protected); show, hide" else null,
                "F5" to "copy the 2FA code (it shows next to the key)",
                if (editing) "F7" to "attach a file: encrypted into the vault right away, like\nNew › File in the list; Enter or a click on its name opens it" else null,
                if (editing) "F8" to "delete the entry with its history (asks first)" else null,
                "F10, Esc" to "cancel",
            ), keys = true))
        }
        TextDialog("Help: $title", body).showDialog(textGUI as WindowBasedTextGUI)
    }

}

/**
 * Shows a revealed item (a login, card or seed), latest version first; PgUp/PgDn (or ←/→) page
 * through older versions. In privacy mode the secrets stay masked until F2. An unprotected entry's
 * older, protected versions, if left out, are shown with F9 (confirm on the Trezor).
 */
internal class RevealDialog(
    private val entry: Entry, revealed: Revealed, clipboard: Clipboard, settings: Settings,
    /** The files attached to the entry. */
    attachedFiles: List<FileEntry> = emptyList(),
    /** A click on an attached file: its edit window; the file as saved, or `null` if unchanged. */
    editFile: ((FileEntry) -> FileChange?)? = null,
) : ResultDialog<RevealDialog.Next>(revealed.latest.title) {
    /**
     * What to do after the window closes: [EDIT] the entry (its latest version), reveal [ALL] its
     * versions, or [DELETE] it (confirmed already).
     */
    enum class Next { EDIT, ALL, DELETE }

    private val kind = entry.kind
    private val versions = revealed.versions
    private var index = versions.lastIndex
    private var hidden = settings.privacyMode
    private val header = Label("").addStyle(SGR.BOLD)
    private val changes = hint("")
    private val title = Label("").setForegroundColor(Colors.title)
    /** A login's username, a card's holder, a seed's wallet. */
    private val username = Label("").setForegroundColor(Colors.username)
    /** A login's URL, a card's brand and expiry, a seed's kind. */
    private val url = Label("").setForegroundColor(Colors.url)
    private val publicNote = Label("").setForegroundColor(Colors.note)
    /** A login's password, a card's number. */
    private val password = Label("").setForegroundColor(Colors.secret).addStyle(SGR.BOLD)
    /** A login's 2FA key, a card's CVC. */
    private val totpKey = Label("").setForegroundColor(Colors.secret)
    /** A card's PIN, a seed's passphrase. */
    private val pin = Label("").setForegroundColor(Colors.secret)
    private val words = field(
        rows = versions.maxOf { ItemText.wordGrid(it.secret.fields[ItemFields.MNEMONIC].orEmpty()).lines().size }.coerceIn(3, 9),
    ).apply { secret = true }.setReadOnly(true)
    private val secretNote = field(
        rows = versions.maxOf { it.secret.note.lines().size }.coerceIn(2, 8),
    ).apply { secret = true }.setReadOnly(true)
    private val totpCode = TotpCode { versions[index].secret.totp }
    /** Secret note, or Second note in an unprotected version. */
    private val noteName = fieldName(noteLabel(true), Colors.secret)

    private fun any(field: String) = versions.any { it.secret.fields[field].orEmpty().isNotEmpty() }
    private fun anyPublic(field: String) = versions.any { it.fields[field].orEmpty().isNotEmpty() }

    init {
        showsSecrets = true
        val form = Form().apply {
            row("Version", null, header)
            if (versions.size > 1) note(changes)
            if (revealed.protectedLeftOut > 0) {
                val n = revealed.protectedLeftOut
                note(hint("${if (n == 1) "1 older version is" else "$n older versions are"} protected: F9 shows them too (confirm on the Trezor)."))
            }
            note(EmptySpace())
            row("Title", Colors.title, title)
            when (kind) {
                ItemKind.CARD -> {
                    row("Card", Colors.url, url)
                    if (anyPublic(ItemFields.HOLDER)) row("Holder", Colors.username, username)
                }
                ItemKind.SEED -> {
                    row("Seed", Colors.url, url)
                    if (anyPublic(ItemFields.WALLET)) row("Wallet", Colors.username, username)
                }
                else -> {
                    row("Username", Colors.username, username)
                    row("URL", Colors.url, url)
                }
            }
            if (versions.any { it.publicNote.isNotEmpty() }) row("Public note", Colors.note, publicNote)
            note(EmptySpace())
            when (kind) {
                ItemKind.CARD -> {
                    row("Number", Colors.secret, password)
                    if (any(ItemFields.CVV)) row("CVC", Colors.secret, totpKey)
                    if (any(ItemFields.PIN)) row("PIN", Colors.secret, pin)
                }
                ItemKind.SEED -> {
                    row("Words", Colors.secret, words)
                    if (any(ItemFields.PASSPHRASE)) row("Passphrase", Colors.secret, pin)
                }
                else -> {
                    row("Password", Colors.secret, password)
                    if (versions.any { it.secret.totp.isNotEmpty() }) {
                        row("2FA key", Colors.secret, totpKey)
                        row("2FA code", Colors.secret, totpCode)
                    }
                }
            }
            note(EmptySpace())
            if (versions.any { it.secret.note.isNotEmpty() }) row(noteName, secretNote)
            if (attachedFiles.isNotEmpty()) {
                val none = hint("")
                lateinit var buttons: AttachedFiles
                buttons = AttachedFiles(attachedFiles.toMutableList(), editFile) { if (buttons.buttons.isEmpty()) none.text = "none" }
                row("Attached files", Colors.title, Panel(LinearLayout(Direction.HORIZONTAL)).apply {
                    addComponent(buttons)
                    addComponent(none)
                })
            }
        }
        layout(
            Panel(LinearLayout(Direction.VERTICAL)).apply {
                addComponent(form, FILL)
                if (kind == ItemKind.SEED) {
                    addComponent(EmptySpace())
                    BACKUP_ADVICE.forEach { addComponent(hint(it)) }
                }
            },
        )
        val current = { versions[index] }
        lateinit var keys: () -> Array<Key>
        keys = {
            listOfNotNull(
                Key(KeyType.F2, if (hidden) "Show" else "Hide") {
                    hidden = !hidden
                    show()
                    setKeys(*keys())
                },
                when (kind) {
                    ItemKind.CARD -> Key(KeyType.F3, "Copy number") {
                        toast(clipboard.copySecret(current().secret.fields[ItemFields.NUMBER].orEmpty(), "Card number"))
                    }
                    ItemKind.SEED -> null // written down, not pasted
                    else -> Key(KeyType.F3, "Copy password") { toast(clipboard.copySecret(current().secret.password)) }
                },
                Key(KeyType.F4, "Edit") { finish(Next.EDIT) },
                when {
                    kind == ItemKind.CARD && any(ItemFields.CVV) -> Key(KeyType.F5, "Copy CVC") {
                        val cvv = current().secret.fields[ItemFields.CVV].orEmpty()
                        toast(if (cvv.isEmpty()) "This version has no CVC." else clipboard.copySecret(cvv, "CVC"))
                    }
                    kind == ItemKind.LOGIN && versions.any { it.secret.totp.isNotEmpty() } -> Key(KeyType.F5, "Copy code") {
                        toast(totpCode.code?.let { clipboard.copySecret(it, "2FA code") } ?: "This version has no 2FA key.")
                    }
                    else -> null
                },
                if (kind == ItemKind.LOGIN) {
                    Key(KeyType.F6, "Copy user") { toast(clipboard.copy(current().username).let { if (it == "Copied.") "Username copied." else it }) }
                } else null,
                Key(KeyType.F8, "Delete") {
                    if (confirmDeleteEntry(textGUI as WindowBasedTextGUI, entry)) finish(Next.DELETE)
                }.danger(),
                if (revealed.protectedLeftOut > 0) Key(KeyType.F9, "All versions") { finish(Next.ALL) } else null,
                cancelKey("Close"),
            ).toTypedArray()
        }
        setKeys(*keys())
        defaultAction = { close() }
        show()
    }

    override fun handleInput(key: KeyStroke): Boolean = when {
        // On the file buttons, left and right move between them (as in the edit window).
        focusedInteractable is Button && key.keyType in listOf(KeyType.ArrowLeft, KeyType.ArrowRight) -> super.handleInput(key)
        key.keyType == KeyType.PageUp || key.keyType == KeyType.ArrowLeft -> true.also { page(-1) }
        key.keyType == KeyType.PageDown || key.keyType == KeyType.ArrowRight -> true.also { page(+1) }
        else -> super.handleInput(key)
    }

    private fun page(step: Int) {
        val next = (index + step).coerceIn(0, versions.lastIndex)
        if (next == index) return
        index = next
        show()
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

    private fun show() {
        val v = versions[index]
        header.text = buildString {
            append("${index + 1} of ${versions.size}")
            if (index == versions.lastIndex) append(" (latest)")
            append(" · ${formatTime(v.modified)}")
            if (!v.protected) append(" · unprotected")
            if (versions.size > 1) append("   PgUp/PgDn")
        }
        val previous = versions.getOrNull(index - 1)
        changes.text = when {
            previous == null -> if (versions.size > 1) "First version. PgDn: newer." else ""
            else -> "Changed: " + changed(v, previous).joinToString(", ").ifEmpty { "nothing" }
        }
        title.text = v.title
        publicNote.text = v.publicNote.lines().joinToString(" ")
        secretNote.text = v.secret.note
        noteName.text = noteLabel(v.protected)
        val s = v.secret.fields
        fun secret(value: String?, dots: Int) = when {
            value.isNullOrEmpty() -> "none"
            hidden -> "•".repeat(dots)
            else -> value
        }
        when (kind) {
            ItemKind.CARD -> {
                username.text = v.fields[ItemFields.HOLDER].orEmpty()
                url.text = ItemText.card(v.fields)
                val number = s[ItemFields.NUMBER].orEmpty()
                password.text = if (hidden) "•••• •••• •••• ${number.takeLast(4)}" else PaymentCard.grouped(number)
                totpKey.text = secret(s[ItemFields.CVV], 3)
                pin.text = secret(s[ItemFields.PIN], 4)
            }
            ItemKind.SEED -> {
                username.text = v.fields[ItemFields.WALLET].orEmpty()
                url.text = ItemText.seed(v.fields)
                words.text = if (hidden) "Hidden: F2 shows the words." else ItemText.wordGrid(s[ItemFields.MNEMONIC].orEmpty())
                pin.text = secret(s[ItemFields.PASSPHRASE], 8)
            }
            else -> {
                username.text = v.username
                url.text = v.url
                password.text = if (hidden) "•".repeat(12) else v.secret.password
                totpKey.text = when {
                    v.secret.totp.isEmpty() -> "none"
                    hidden -> "•".repeat(12)
                    else -> v.secret.totp
                }
                totpCode.update()
            }
        }
    }
}

/** What the file window did: [Saved] the file (as it is now), or [Deleted] it. */
internal sealed interface FileChange {
    data class Saved(val file: FileEntry) : FileChange
    data object Deleted : FileChange
}

/**
 * The files attached to an item, one button each; a click opens [editFile] (its edit window). The
 * button follows a rename, and goes when the file is deleted ([onDeleted] runs then). [files] is
 * kept up to date.
 */
internal class AttachedFiles(
    private val files: MutableList<FileEntry>,
    private val editFile: ((FileEntry) -> FileChange?)?,
    private val onDeleted: () -> Unit = {},
) : Panel(LinearLayout(Direction.HORIZONTAL)) {
    val buttons = mutableListOf<KeyButton>()

    init {
        files.toList().forEach(::add)
    }

    private fun add(first: FileEntry) {
        var file = first
        lateinit var button: KeyButton
        button = KeyButton(file.name) {
            when (val change = editFile?.invoke(file)) {
                is FileChange.Saved -> {
                    files[files.indexOfFirst { it.id == file.id }] = change.file
                    file = change.file
                    button.text = file.name
                }
                FileChange.Deleted -> {
                    files.removeAll { it.id == file.id }
                    buttons.remove(button)
                    removeComponent(button)
                    onDeleted()
                }
                null -> {}
            }
        }
        buttons += button
        addComponent(button)
    }
}

/** A help window's table: names (keys in the heading color, if [keys]) and what they are. */
internal fun helpTable(rows: List<Pair<String, String>>, keys: Boolean) =
    Panel(GridLayout(2).setHorizontalSpacing(2).setVerticalSpacing(0)).apply {
        for ((name, what) in rows) {
            addComponent(Label(name).addStyle(SGR.BOLD).let { if (keys) it.setForegroundColor(Colors.heading) else it })
            addComponent(Label(what))
        }
    }

/** What the file window does with the file, in the vault; each returns `null` if it didn't happen. */
internal interface FileOps {
    /** How the file where it was imported from compares with the vault's (may read the whole file). */
    fun status(file: FileEntry): FileStatus
    /** F3: decrypts it to a place chosen. */
    fun export(file: FileEntry): Unit?
    /** F4: imports a file chosen as its content; F6 ([fromPlace]): the one where it came from. */
    fun reimport(file: FileEntry, fromPlace: Boolean): FileEntry?
    /** F5: decrypts it back to where it came from. */
    fun restore(file: FileEntry, status: FileStatus): Unit?
    /** The title of the item it's attached to; `null`: none (or it was deleted). */
    fun owner(file: FileEntry): String?
    /** Shows the item it's attached to (its reveal window). */
    fun showOwner(file: FileEntry)
}

/**
 * A file: its name and note (F2 saves them), where it came from, its SHA-256 and whether the file
 * there changed. F3 exports it, F4 imports it again from a file chosen, F5 restores it to where it
 * came from, F6 (when that changed) imports it again from there, F8 deletes it (asking first; see
 * [deleteRequested]). Importing is saved right away:
 * [file] is the file as it is now (a new content has a new ID).
 */
internal class FileDialog(
    file: FileEntry, private val ops: FileOps,
    /** "Belongs to" is a button that shows the item; false: just its title (opened from the item). */
    ownerButton: Boolean = true,
) : ResultDialog<Pair<String, String>>("Edit file") {
    override val confirmDiscard = true

    var file: FileEntry = file
        private set

    /** F8 was pressed and confirmed: the caller deletes the file (the dialog gives no result then). */
    var deleteRequested = false
        private set

    private val place = Label("").setForegroundColor(Colors.url)
    private val sha = Label("")
    private val status = Label("")
    private var known = FileStatus.UNKNOWN

    init {
        val name = field(file.name)
        val note = field(file.publicNote, rows = 3)
        val error = ErrorLabel()
        val save = {
            if (name.text.isBlank()) error.text = "The title must not be empty." else finish(name.text.trim() to note.text.trim())
        }
        lateinit var keys: () -> Array<Key>
        fun shown() {
            known = ops.status(this.file)
            // Fits 80 columns: the path cut on the left, the checksum on two lines.
            place.text = this.file.path?.let { shortPath(kotlin.io.path.Path(it), VALUE_WIDTH) } ?: "not known"
            sha.text = this.file.sha256?.chunked(32)?.joinToString("\n") ?: "not known"
            status.text = known.text
            status.setForegroundColor(when (known) {
                FileStatus.SAME -> Colors.available
                FileStatus.CHANGED, FileStatus.MISSING -> Colors.warning
                FileStatus.UNKNOWN -> Colors.hint
            })
            setKeys(*keys())
            refit()
        }
        fun reimported(fromPlace: Boolean) {
            val new = ops.reimport(this.file, fromPlace) ?: return
            this.file = new
            shown()
            toast("Imported: saved already.")
        }
        keys = {
            listOfNotNull(
                Key(KeyType.F1, "Help") { help() },
                Key(KeyType.F2, "Save", save),
                Key(KeyType.F3, "Export") { ops.export(this.file)?.let { toast("Exported.") } },
                Key(KeyType.F4, "Re-import") { reimported(fromPlace = false) },
                if (this.file.path != null) Key(KeyType.F5, "Restore") {
                    if (known == FileStatus.SAME) return@Key toast("The file there is the same as in the vault.")
                    ops.restore(this.file, known) ?: return@Key
                    shown()
                    toast("Restored to where it came from.")
                } else null,
                if (known == FileStatus.CHANGED) Key(KeyType.F6, "Update") { reimported(fromPlace = true) } else null,
                Key(KeyType.F8, "Delete") {
                    if (confirmDelete(textGUI as WindowBasedTextGUI, "Delete", "Delete the encrypted “${this.file.name}”?\nThis cannot be undone.")) {
                        deleteRequested = true
                        close()
                    }
                }.danger(),
                cancelKey(),
            ).toTypedArray()
        }
        layout(
            Panel(LinearLayout(Direction.VERTICAL)).apply {
                addComponent(Form().apply {
                    row("Title", Colors.title, name)
                    note(Label(""))
                    row("Note", Colors.note, note)
                    note(hint("A new title asks the Trezor once: shown when decrypting."))
                    note(Label(""))
                    row("Imported from", Colors.url, place)
                    row("SHA-256", null, sha)
                    row("Content", null, status)
                    ops.owner(file)?.let { title ->
                        note(Label(""))
                        if (ownerButton) {
                            lateinit var button: KeyButton
                            button = KeyButton(title, maxWidth = 40) {
                                ops.showOwner(this@FileDialog.file)
                                button.text = ops.owner(this@FileDialog.file) ?: "deleted"
                            }
                            row("Belongs to", Colors.title, Panel(LinearLayout(Direction.HORIZONTAL)).apply { addComponent(button) })
                        } else {
                            row("Belongs to", Colors.title, Label(title))
                        }
                    }
                }, FILL)
                addComponent(error)
            },
            *keys(),
        )
        shown()
    }

    private companion object {
        /** What's left of 80 columns beside "Imported from". */
        const val VALUE_WIDTH = 57
    }

    /** F1: what the fields and keys do. Fits 80×24: one line each. */
    private fun help() {
        val body = Panel(LinearLayout(Direction.VERTICAL)).apply {
            addComponent(heading("Fields"))
            addComponent(helpTable(listOf(
                "Title" to "the Trezor shows it when decrypting; not the file name",
                "Note" to "not secret; searchable",
                "Imported from" to "where it was imported from, on this computer",
                "SHA-256" to "the checksum of the content in the vault",
                "Content" to "the file there, by checksum: same, changed or missing",
                "Belongs to" to "the password it's attached to; its button shows it",
            ), keys = false))
            addComponent(EmptySpace())
            addComponent(heading("Keys"))
            addComponent(helpTable(listOf(
                "F2" to "save the title and note",
                "F3" to "export: decrypt a copy to a place you choose (confirm)",
                "F4" to "re-import: a file you choose becomes the content",
                "F5" to "restore: decrypt it back to where it came from (confirm)",
                "F6" to "update: import the changed file there again",
                "F8" to "delete it from the vault (asks first)",
                "F10, Esc" to "close",
            ), keys = true))
        }
        TextDialog("Help: Edit file", body).showDialog(textGUI as WindowBasedTextGUI)
    }
}

/** Shows what an import will do and asks to go ahead. */
internal class ImportPlanDialog(plan: ImportPlan, skipped: List<String>) : ResultDialog<Boolean>("Import") {
    init {
        fun names(action: ImportAction) =
            plan.items.filter { it.action == action }.map { it.entry.title }.let { titles ->
                if (titles.size <= 6) titles.joinToString(", ") else titles.take(6).joinToString(", ") + ", … (${titles.size - 6} more)"
            }
        val summary = Panel(GridLayout(3).setHorizontalSpacing(2).setVerticalSpacing(0)).apply {
            fun row(name: String, color: TextColor, count: Int, details: String) {
                addComponent(fieldName(name, color))
                addComponent(Label(count.toString()).addStyle(SGR.BOLD))
                addComponent(hint(details), GRID_FILL)
            }
            row("New", Colors.url, plan.added, names(ImportAction.ADD))
            row("Changed", Colors.username, plan.updated, names(ImportAction.UPDATE))
            row("Unchanged", Colors.title, plan.unchanged, "")
            if (skipped.isNotEmpty()) row("Skipped", Colors.secret, skipped.size, skipped.take(3).joinToString("; "))
        }
        val nothing = plan.added + plan.updated == 0
        layout(
            Panel(LinearLayout(Direction.VERTICAL)).apply {
                addComponent(summary, FILL)
                addComponent(EmptySpace())
                addComponent(Label(if (nothing) "The vault is already up to date." else "Changed entries get a new version; the old one stays in the history."))
            },
            Key(KeyType.F2, if (nothing) "OK" else "Import") { finish(true) },
            cancelKey(),
        )
    }
}

/** What F9 returns: the settings, and the open vault's new name (`null` if no vault is open). */
internal data class SettingsResult(
    val settings: Settings,
    val vaultLabel: String?,
    /** Whether the open vault's new entries are protected; `null`: no vault open. */
    val protectNew: Boolean? = null,
    /** All the sync targets, if they were changed. */
    val sync: List<SyncTarget>? = null,
    /** The targets set up in this dialog (to look there for vaults not here yet). */
    val addedTargets: Set<String> = emptySet(),
    /** The targets removed (to sign out of). */
    val removedTargets: List<SyncTarget> = emptyList(),
    /** Change vault… was pressed: the vault dialog opens next. */
    val changeVault: Boolean = false,
    /** A vault chosen while browsing a place: it opens next. */
    val open: VaultChoice.Open? = null,
    /** Whether the open vault is synced; `null`: no vault open. */
    val syncOn: Boolean? = null,
    /** Import… was pressed: importing into the open vault comes next. */
    val importNext: Boolean = false,
)

/** Where things are kept, shown in the settings so they can be found (and copied). */
internal data class SettingsPaths(val config: java.nio.file.Path, val log: java.nio.file.Path, val vaults: java.nio.file.Path?)

/** What Sync places works with; the defaults are the real thing, tests replace them. */
internal class SyncSetup(
    /** The open vault, if any: the one to sync or not. */
    val vaultId: String?,
    val targets: List<SyncTarget>,
    val auth: (SyncTarget) -> GoogleAuth = { SyncTargets.googleAuth(it) },
    val account: (GoogleAuth) -> String? = { GoogleDriveProvider(it).account() },
    val hasGoogleClient: () -> Boolean = { SyncTargets.hasGoogleClient() },
    val openBrowser: (String) -> Boolean = ::openBrowser,
    val settle: (SyncTarget, String?, List<SyncTarget>) -> SyncTarget = { t, a, e -> SyncTargets.settleGoogleTarget(t, a, e) },
    val forget: (SyncTarget) -> Unit = { runCatching { SyncTargets.tokenFile(it).deleteIfExists() } },
    /** Moves the sign-in of [from] to [to], replacing [to]'s. */
    val adopt: (from: SyncTarget, to: SyncTarget) -> Unit = { from, to ->
        java.nio.file.Files.move(SyncTargets.tokenFile(from), SyncTargets.tokenFile(to), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    },
    val chooseFolder: (WindowBasedTextGUI) -> java.nio.file.Path? = { FolderChooserDialog("Folder to sync to", downloadsOrHome().parent ?: downloadsOrHome()).showDialog(it) },
    /** Lists a place's vaults to check out ([BrowseDialog]); the one to open, if chosen. `null`: no browsing. */
    val browse: ((WindowBasedTextGUI, SyncTarget) -> VaultChoice.Open?)? = null,
) {
    fun signedIn(target: SyncTarget): Boolean = runCatching { auth(target).signedIn }.getOrDefault(false)
}

/** What [NewVaultDialog] returns: the name and the ID of the Trezor to use (`null`: the only or current one). */
internal data class NewVaultForm(val label: String, val trezor: String?)

/**
 * The settings, one page per window ([page]): Vault settings (the open vault's name, Trezors, whether
 * it's synced; F5 imports into it), This computer, Password generator, and Sync places (Google Drive
 * accounts and folders; every vault whose sync is on goes to every place, and F3 lists the vaults in
 * one to check them out).
 */
internal class SettingsDialog(
    current: Settings,
    vaultLabel: String?,
    devices: List<DeviceHint>,
    private val sync: SyncSetup = SyncSetup(null, emptyList()),
    private val paths: SettingsPaths? = null,
    /** The page to show (each is a window of its own): [VAULT], [COMPUTER], [GENERATOR] or [SYNC]. */
    private val page: Int = VAULT,
    /** Whether to offer Change vault… (which saves, then opens the vault dialog). */
    private val canChangeVault: Boolean = false,
    /** The connected Trezors, to tell which of the vault's are here (asked only with a vault open). */
    trezors: () -> List<ConnectedTrezor> = { emptyList() },
    /** The open vault's setting: whether new entries are protected. */
    protectNew: Boolean = true,
    /** Whether the open vault is synced (this computer's choice). */
    syncOn: Boolean = false,
    /** Whether to offer Import (which saves, then imports into the open vault). */
    private val canImport: Boolean = false,
) : ResultDialog<SettingsResult>(TITLES[page]) {
    private var changeVault = false
    private var importNext = false
    private var openVault: VaultChoice.Open? = null
    override val confirmDiscard = true

    override val widthPercent = 70

    private val targets = sync.targets.toMutableList()
    private val added = mutableSetOf<String>()
    private val removed = mutableListOf<SyncTarget>()
    private var syncWidth = 0
    private val syncTable = object : ClickableTable("Place", "Status", onMove = { updateSyncKeys() }) {
        // The columns fit the width the dialog gives (known once drawn).
        override fun onBeforeDrawing() {
            super.onBeforeDrawing()
            if (size.columns > 0 && size.columns != syncWidth) showSync()
        }
    }.apply {
        setVisibleRows(SYNC_ROWS)
        preferredSize = TerminalSize(60, SYNC_ROWS + 1)
    }
    private val syncHint = hint("")
    private val pageList: List<Component>
    private val error = ErrorLabel()
    private val saveKey: Key
    private val helpKey: Key
    /** F6 on Vault: another vault, folder or Trezor (also Vault › Open); saves the settings first. */
    private val changeVaultKey: Key
    private val importKey: Key
    private val browseKey: Key
    private val addGoogleKey: Key
    private val addFolderKey: Key
    private val signInKey: Key
    private val removeKey: Key

    init {
        val label = vaultLabel?.let { field(it) }
        val protect = CheckBox("").setChecked(protectNew)
        val syncBox = CheckBox("").setChecked(syncOn)
        val g = current.generator
        // The check boxes on the right, lined up with the seconds field.
        val privacy = CheckBox("").setChecked(current.privacyMode)
        val showTime = CheckBox("").setChecked(current.showTime)
        val showDetails = CheckBox("").setChecked(current.showDetails)
        val clipboardSeconds = EditField(TerminalSize(4, 1), current.clipboardSeconds.toString())
            .setValidationPattern(Regex("[0-9]{0,3}").toPattern())
        val debugLog = CheckBox("").setChecked(current.debugLog)
        val length = EditField(TerminalSize(5, 1), g.length.toString()).setValidationPattern(Regex("[0-9]{0,3}").toPattern())
        val lowercase = CheckBox("Lowercase letters  a-z").setChecked(g.lowercase)
        val uppercase = CheckBox("Uppercase letters  A-Z").setChecked(g.uppercase)
        val digits = CheckBox("Digits             0-9").setChecked(g.digits)
        val symbols = CheckBox("Symbols            ${GeneratorSettings.SYMBOLS}").setChecked(g.symbols)
        val avoidAmbiguous = CheckBox("Avoid look-alikes  ${GeneratorSettings.AMBIGUOUS.toList().joinToString(" ")}")
            .setChecked(g.avoidAmbiguous)

        // F1 explains; the pages themselves only name things.
        val general = Panel(LinearLayout(Direction.VERTICAL)).apply {
            if (label != null) {
                addComponent(heading("Vault"))
                addComponent(Form().apply {
                    row("Name", Colors.title, label)
                    row("Protect new entries", null, protect)
                    row("Sync", null, Panel(LinearLayout(Direction.HORIZONTAL)).apply {
                        addComponent(syncBox)
                        addComponent(hint(if (sync.targets.isEmpty()) "no places yet: Tools › Sync places" else "to every place in Tools › Sync places"))
                    })
                    paths?.vaults?.let { row("Folder", null, PathField(it)) }
                    row("Trezors", null, trezorStatus(devices, runCatching(trezors).getOrDefault(emptyList())))
                }, FILL)
            } else {
                addComponent(hint("No vault open: Vault › Open or change vault (Alt+V, O) opens one."))
                paths?.vaults?.let { addComponent(Form().apply { row("Vaults", null, PathField(it)) }, FILL) }
            }
        }
        val computerPage = Panel(LinearLayout(Direction.VERTICAL)).apply {
            addComponent(heading("This computer"))
            addComponent(Form().apply {
                row("Privacy mode", null, privacy)
                row("Show the time in the list", null, showTime)
                row("Show details under the list", null, showDetails)
                row("Clear copied passwords after", null, Panel(LinearLayout(Direction.HORIZONTAL).setSpacing(1)).apply {
                    addComponent(clipboardSeconds)
                    addComponent(Label("s"))
                })
                row("Debug detail in the log", null, debugLog)
            }, FILL)
            // The files, in a narrower label column: the paths get the room.
            if (paths != null) {
                addComponent(EmptySpace())
                addComponent(Form().apply {
                    row("Settings", null, PathField(paths.config))
                    row("Log", null, PathField(paths.log))
                }, FILL)
            }
        }
        val generatorPage = Panel(LinearLayout(Direction.VERTICAL)).apply {
            addComponent(scopeHeading("Password generator", "this computer"))
            addComponent(Panel(LinearLayout(Direction.HORIZONTAL)).apply {
                addComponent(Label("Length"))
                addComponent(length)
                addComponent(hint("${GeneratorSettings.MIN_LENGTH}–${GeneratorSettings.MAX_LENGTH}"))
            })
            listOf(lowercase, uppercase, digits, symbols, avoidAmbiguous).forEach(::addComponent)
        }
        syncTable.setSelectAction { browse() }
        val syncPage = Panel(LinearLayout(Direction.VERTICAL)).apply {
            addComponent(scopeHeading("Where vaults are synced", "this computer"))
            addComponent(syncTable, FILL)
            addComponent(syncHint)
        }
        pageList = listOf(general, computerPage, generatorPage, syncPage)

        val save = {
            val generator = GeneratorSettings(
                length = length.text.toIntOrNull() ?: 0,
                lowercase = lowercase.isChecked,
                uppercase = uppercase.isChecked,
                digits = digits.isChecked,
                symbols = symbols.isChecked,
                avoidAmbiguous = avoidAmbiguous.isChecked,
            )
            val settings = current.copy(
                privacyMode = privacy.isChecked,
                generator = generator,
                showTime = showTime.isChecked,
                showDetails = showDetails.isChecked,
                clipboardSeconds = clipboardSeconds.text.toIntOrNull() ?: 0,
                debugLog = debugLog.isChecked,
            )
            val problem = runCatching { generator.validate() }.exceptionOrNull() ?: runCatching { settings.validate() }.exceptionOrNull()
            if (problem != null) {
                changeVault = false
                openVault = null
                error.text = problem.message ?: "Invalid settings"
            } else {
                finish(
                    SettingsResult(
                        settings,
                        label?.text?.trim(),
                        protectNew = protect.isChecked.takeIf { label != null },
                        syncOn = syncBox.isChecked.takeIf { label != null },
                        importNext = importNext,
                        sync = targets.toList().takeIf { otherChanges() },
                        addedTargets = added.toSet(),
                        removedTargets = removed.toList(),
                        changeVault = changeVault,
                        open = openVault,
                    ),
                )
            }
        }
        saveKey = Key(KeyType.F2, "Save", save)
        helpKey = Key(KeyType.F1, "Help") { help() }
        changeVaultKey = Key(KeyType.F6, "Change vault") { changeVault = true; saveKey.action() }
        importKey = Key(KeyType.F5, "Import") { importNext = true; saveKey.action() }
        browseKey = Key(KeyType.F3, "Browse") { browse() }
        addGoogleKey = Key(KeyType.F5, "Google") { addGoogle() }
        addFolderKey = Key(KeyType.F6, "Folder") { addFolder() }
        signInKey = Key(KeyType.F7, "Sign in") { signInAgain() }
        removeKey = Key(KeyType.F8, "Remove") { remove() }
        layout(
            Panel(LinearLayout(Direction.VERTICAL)).apply {
                addComponent(pageList[page], FILL_GROW)
                addComponent(error)
            },
            *vaultKeys(),
        )
        showSync()
        showTab(page)
    }

    override fun formParts(): List<Component> = listOf(component) + pageList

    /** F1: what this page's settings do. */
    private fun help() {
        fun section(title: String, vararg rows: Pair<String, String>) = Panel(LinearLayout(Direction.VERTICAL)).apply {
            addComponent(heading(title))
            addComponent(Panel(GridLayout(2).setHorizontalSpacing(2).setVerticalSpacing(0)).apply {
                for ((name, what) in rows) {
                    addComponent(Label(name).addStyle(SGR.BOLD))
                    addComponent(Label(what))
                }
            })
        }
        val body = Panel(LinearLayout(Direction.VERTICAL)).apply {
            when (page) {
                VAULT -> addComponent(section(
                    "Vault: kept in the vault, the same on every computer",
                    "Name" to "shown in the vault list and the title; not secret",
                    "Protect new" to "on: new entries' secrets are sealed to their own key;\n" +
                        "revealing one asks the Trezor. Off: for passwords that\n" +
                        "matter less: shown without asking. Each entry can be\n" +
                        "changed in its form (Protect)",
                    "Sync" to "this computer syncs it to every place in Tools ›\nSync places; " +
                        "off: it stays here only (kept on this computer)",
                    "Folder" to "where the vault is on this computer",
                    "Trezors" to "the ones that opened it; any with the same seed\nand passphrase does. Armed: connected and unlocked;\nlocked: connected, PIN not entered; missing: not\nconnected",
                    "F5 Import" to "from Bitwarden into this vault; saves the settings first",
                    "F6 Change vault" to "another vault, folder or Trezor (also Vault ›\nOpen or change vault); saves the settings first",
                ))
                COMPUTER -> addComponent(section(
                    "This computer: these settings stay here",
                    "Privacy mode" to "on: passwords masked, typed twice, shown on request\noff: typed once, shown when revealed",
                    "Show the time" to "the list's Modified column to the minute",
                    "Show details" to "the selected item under the list; off: the list\ntakes the room",
                    "Clear copied" to "seconds a copied password stays in the clipboard\n(${Settings.MIN_CLIPBOARD_SECONDS}–${Settings.MAX_CLIPBOARD_SECONDS})",
                    "Debug detail" to "more in the log, to find a problem; never secrets",
                    "Settings, Log" to "the files: select and Ctrl+C to copy a path",
                ))
                GENERATOR -> addComponent(section(
                    "Password generator: F3 in the entry dialog",
                    "Length" to "${GeneratorSettings.MIN_LENGTH}–${GeneratorSettings.MAX_LENGTH} characters",
                    "Kinds" to "at least one of each kind chosen is used",
                    "Look-alikes" to "leaves out ${GeneratorSettings.AMBIGUOUS.toList().joinToString(" ")}",
                ))
                else -> addComponent(section(
                    "Sync: where vaults are copied",
                    "Places" to "every vault whose sync is on (Vault › Vault settings)\ngoes to every place, right after a change is saved and every minute;\ncopies merge without conflicts",
                    "F3 Browse" to "the vaults in a place: check out, open, remove",
                    "F5, F6" to "add a Google Drive account, or a folder another app\nsyncs (Dropbox, Proton Drive, a USB stick)",
                    "F7 Sign in" to "sign in to Google again (the same account)",
                    "F8 Remove" to "stop syncing there; what's there is kept",
                ))
            }
        }
        TextDialog("Help: ${TITLES[page]}", body).showDialog(gui())
    }

    /** A section's heading, with what it applies to: the vault (everywhere) or this computer. */
    private fun scopeHeading(title: String, scope: String?) = Panel(LinearLayout(Direction.HORIZONTAL)).apply {
        addComponent(heading(title))
        if (scope != null) addComponent(hint("($scope)"))
    }

    /** A path as a read-only field: it can be selected (drag, or Ctrl+A) and copied (Ctrl+C). */
    /** The vault's Trezors, each with whether it's here: armed (unlocked), locked, or missing. */
    private fun trezorStatus(devices: List<DeviceHint>, connected: List<ConnectedTrezor>): Component {
        if (devices.isEmpty()) return Label("-")
        return Panel(GridLayout(2).setHorizontalSpacing(2).setVerticalSpacing(0).setLeftMarginSize(0).setRightMarginSize(0)).apply {
            for (d in devices) {
                val here = connected.firstOrNull { it.hint.id == d.id }
                addComponent(Label(Vault.describe(d)))
                addComponent(
                    when {
                        here == null -> Label("missing").setForegroundColor(Colors.date)
                        here.problem != null -> Label("can't read it").setForegroundColor(Colors.unavailable)
                        here.unlocked == false -> Label("locked").setForegroundColor(Colors.date).addStyle(SGR.BOLD)
                        else -> Label("armed").setForegroundColor(Colors.available).addStyle(SGR.BOLD)
                    },
                )
            }
        }
    }

    override fun otherChanges(): Boolean = targets != sync.targets

    override fun close() {
        // Cancelled (or closed) without saving: sign out of what was signed in to here.
        if (!hasResult) added.mapNotNull { id -> targets.find { it.id == id } }.forEach(sync.forget)
        super.close()
    }

    /** The page's keys. */
    private fun showTab(index: Int) {
        error.text = ""
        when (index) {
            SYNC -> updateSyncKeys()
            VAULT -> setKeys(*vaultKeys())
            else -> setKeys(helpKey, saveKey, cancelKey())
        }
    }

    private fun vaultKeys(): Array<Key> =
        listOfNotNull(helpKey, saveKey, importKey.takeIf { canImport }, changeVaultKey.takeIf { canChangeVault }, cancelKey()).toTypedArray()

    /** Whether [t] can be looked into now: signed in, or the folder is there. */
    private fun usable(t: SyncTarget): Boolean = when (t.type) {
        SyncTarget.GOOGLE_DRIVE -> sync.signedIn(t)
        SyncTarget.FOLDER -> t.path != null && java.nio.file.Files.isDirectory(java.nio.file.Path.of(t.path))
        else -> false
    }

    /** Sync places' keys, for the highlighted place: Browse when it can be looked into, Sign in for Google. */
    private fun updateSyncKeys() {
        if (page != SYNC) return
        val t = selectedTarget()
        setKeys(
            *listOfNotNull(
                helpKey,
                saveKey,
                browseKey.takeIf { t != null && sync.browse != null && usable(t) },
                addGoogleKey,
                addFolderKey,
                signInKey.takeIf { t?.type == SyncTarget.GOOGLE_DRIVE },
                removeKey.takeIf { t != null },
                cancelKey(),
            ).toTypedArray(),
        )
    }

    /** Fills the table: the places and their state. */
    private fun showSync(select: String? = null) {
        val previous = select ?: targets.getOrNull(syncTable.selectedRow)?.id
        syncWidth = syncTable.size.columns.takeIf { it > 0 } ?: syncTable.preferredSize.columns
        // Every cell padded to its column's width; room for the gap and a scroll bar.
        val rest = (syncWidth - 2).coerceAtLeast(30)
        val placeWidth = rest * 65 / 100
        val widths = listOf(placeWidth, rest - placeWidth)
        fun fit(text: String, width: Int) = if (text.length <= width) text.padEnd(width) else text.take(width - 1) + "…"
        val model = com.googlecode.lanterna.gui2.table.TableModel<String>(fit("Place", widths[0]), fit("Status", widths[1]))
        fun row(place: String, status: String) = model.addRow(fit(place, widths[0]), fit(status, widths[1]))
        for (t in targets) {
            val state = when (t.type) {
                SyncTarget.GOOGLE_DRIVE -> if (sync.signedIn(t)) "signed in" else "sign in needed (F7)"
                SyncTarget.FOLDER -> if (usable(t)) "ok" else "folder missing"
                else -> "unknown kind: update tpm2"
            }
            row(t.title, state)
        }
        if (targets.isEmpty()) row("Nothing yet: F5 adds Google Drive, F6 a folder.", "")
        syncTable.tableModel = model
        syncTable.selectedRow = targets.indexOfFirst { it.id == previous }.coerceAtLeast(0)
        syncHint.text = if (targets.isEmpty() || sync.browse == null) "" else "F3 (or Enter) lists the vaults in a place, to check them out on this computer."
        updateSyncKeys()
    }

    private fun selectedTarget(): SyncTarget? = targets.getOrNull(syncTable.selectedRow)

    private fun replace(target: SyncTarget) {
        val i = targets.indexOfFirst { it.id == target.id }
        if (i >= 0) targets[i] = target else targets += target
    }

    /** F3: the vaults in the highlighted place; one chosen to open saves the settings and opens it. */
    private fun browse() {
        error.text = ""
        val t = selectedTarget() ?: return
        val browse = sync.browse ?: return
        if (!usable(t)) {
            error.text = if (t.type == SyncTarget.GOOGLE_DRIVE) "Sign in first (F7)." else "The folder isn't there."
            return
        }
        val chosen = browse(gui(), t) ?: return
        openVault = chosen
        saveKey.action()
    }

    private fun gui() = textGUI as WindowBasedTextGUI

    private fun addGoogle() {
        error.text = ""
        if (!sync.hasGoogleClient()) {
            error.text = "This build of tpm2 has no Google client (see docs/google-oauth.md)."
            return
        }
        val fresh = SyncTarget(id = SyncTargets.newId(SyncTarget.GOOGLE_DRIVE, (targets + removed + sync.targets).map { it.id }), type = SyncTarget.GOOGLE_DRIVE)
        val auth = try {
            sync.auth(fresh)
        } catch (e: Exception) {
            showError(gui(), e)
            return
        }
        val account = SignInDialog(auth, sync.openBrowser) { Optional(sync.account(auth)) }.showDialog(gui()) ?: return
        val settled = sync.settle(fresh, account.value, targets)
        if (settled.id == fresh.id) added += fresh.id
        replace(settled)
        showSync(select = settled.id)
        syncTable.takeFocus()
        if (settled.id != fresh.id) error.text = "${settled.title} was set up already; signed in to it again."
    }

    private fun addFolder() {
        error.text = ""
        val dir = sync.chooseFolder(gui())?.toAbsolutePath()?.normalize()?.toString() ?: return
        targets.find { it.type == SyncTarget.FOLDER && it.path == dir }?.let { t ->
            showSync(select = t.id)
            return
        }
        val t = SyncTarget(
            id = SyncTargets.newId(SyncTarget.FOLDER, (targets + removed + sync.targets).map { it.id }),
            type = SyncTarget.FOLDER,
            name = "Folder $dir",
            path = dir,
        )
        added += t.id
        replace(t)
        showSync(select = t.id)
        syncTable.takeFocus()
    }

    private fun signInAgain() {
        error.text = ""
        val t = selectedTarget() ?: return
        if (t.type != SyncTarget.GOOGLE_DRIVE) {
            error.text = "Only Google Drive needs signing in."
            return
        }
        // Signed in aside first: the place keeps its sign-in unless it's the same account.
        val scratch = t.copy(id = "${t.id}-signing-in")
        val auth = try {
            sync.auth(scratch)
        } catch (e: Exception) {
            showError(gui(), e)
            return
        }
        val account = SignInDialog(auth, sync.openBrowser, after = { Optional(sync.account(auth)) }, loginHint = t.account).showDialog(gui())
        if (account == null) {
            sync.forget(scratch)
            return
        }
        if (account.value != null && t.account != null && account.value != t.account) {
            sync.forget(scratch)
            appLog.warn { "signing in to ${t.id} as another Google account than ${t.id}'s: kept the old sign-in" }
            error.text = "Signed in as ${account.value}, not ${t.account}: nothing changed. Another account: F5 adds it."
        } else {
            try {
                sync.adopt(scratch, t)
                // A place set up without knowing its account learns it.
                if (t.account == null && account.value != null) replace(t.copy(account = account.value, name = "Google Drive (${account.value})"))
                appLog.info { "signed in to ${t.id} again" }
            } catch (e: Exception) {
                sync.forget(scratch)
                showError(gui(), e)
            }
        }
        showSync()
    }

    private fun remove() {
        error.text = ""
        val t = selectedTarget() ?: return
        val text = "Stop syncing with ${t.title}?\nWhat's there is kept."
        if (!confirm(gui(), "Remove", text)) return
        targets.remove(t)
        if (t.id in added) {
            added -= t.id
            sync.forget(t)
        } else {
            removed += t
        }
        showSync()
    }

    companion object {
        const val VAULT = 0
        const val COMPUTER = 1
        const val GENERATOR = 2
        const val SYNC = 3
        /** Each page's window title (they were tabs once). */
        private val TITLES = listOf("Vault settings", "This computer", "Password generator", "Sync places")
        private const val SYNC_ROWS = 6
    }

    /** A value that may be `null`, as a dialog's result (which must not be). */
    class Optional<T>(val value: T?)
}

internal class NewVaultDialog(folder: java.nio.file.Path, trezors: List<DeviceHint>) : ResultDialog<NewVaultForm>("New vault") {
    override val confirmDiscard = true

    init {
        val label = field()
        val choice = RadioBoxList<String>().apply {
            trezors.forEach { addItem(Vault.describe(it) + if (it.label.isNotEmpty()) "  ${it.id}" else "") }
            if (trezors.isNotEmpty()) setCheckedItemIndex(0)
        }
        val error = ErrorLabel()
        val create = {
            if (label.text.isBlank()) error.text = "Give the vault a name." else
                finish(NewVaultForm(label.text.trim(), trezors.getOrNull(choice.checkedItemIndex)?.id))
        }
        layout(
            Panel(LinearLayout(Direction.VERTICAL)).apply {
                addComponent(Form().apply {
                    row("Name", Colors.title, label)
                    note(hint("e.g. Personal, Work, Family; shown in the vault list."))
                    if (trezors.size > 1) {
                        note(EmptySpace())
                        row("Trezor", null, choice)
                        note(hint("Only Trezors with this one's seed (and passphrase) open the vault."))
                    } else if (trezors.size == 1) {
                        row("Trezor", null, Label(Vault.describe(trezors.single())))
                    }
                    note(EmptySpace())
                    note(hint("In ${shortPath(folder, 50)}"))
                }, FILL)
                addComponent(error)
            },
            Key(KeyType.F2, "Create", create),
            cancelKey(),
        )
        defaultAction = create
    }
}

/** Asks for one line of text, e.g. a name; returns it trimmed, never empty. */
internal class TextInputDialog(title: String, label: String, initial: String = "", hintText: String = "") :
    ResultDialog<String>(title) {
    override val widthPercent = 0
    override val confirmDiscard = true

    init {
        val text = field(initial)
        val error = ErrorLabel()
        val ok = { if (text.text.isBlank()) error.text = "Type a name." else finish(text.text.trim()) }
        layout(
            Panel(LinearLayout(Direction.VERTICAL)).apply {
                addComponent(Form().apply {
                    row(label, Colors.title, text)
                    if (hintText.isNotEmpty()) note(hint(hintText))
                }, FILL)
                addComponent(error)
            },
            Key(KeyType.F2, "OK", ok),
            cancelKey(),
        )
        defaultAction = ok
    }
}

/** Read-only text, closed with F10, Enter or Esc. */
internal class TextDialog(title: String, body: Component) : ResultDialog<Unit>(title) {
    override val widthPercent = 0

    init {
        layout(body, cancelKey("Close"))
        defaultAction = { close() }
    }
}

/** Yes (F2, Enter, y) or no; [danger]: it deletes, so the text and F2 [yes] are red, and Enter doesn't say yes. */
private class ConfirmDialog(title: String, text: String, danger: Boolean = false, yes: String = "Yes") : ResultDialog<Boolean>(title) {
    override val widthPercent = 0

    init {
        val label = Label(text)
        if (danger) label.setForegroundColor(TextColor.ANSI.RED_BRIGHT).addStyle(SGR.BOLD)
        // Deleting is F8, as in the lists; anything else F2.
        layout(label, Key(if (danger) KeyType.F8 else KeyType.F2, yes) { finish(true) }.apply { if (danger) danger() }, cancelKey("No"))
        if (!danger) defaultAction = { finish(true) }
    }

    override fun handleInput(key: KeyStroke): Boolean = when (key.character?.lowercaseChar()) {
        'y' -> true.also { finish(true) }
        'n' -> true.also { close() }
        else -> super.handleInput(key)
    }
}

/** Help › About: what tpm2 is. */
internal fun showAbout(gui: WindowBasedTextGUI) {
    val body = Panel(LinearLayout(Direction.VERTICAL)).apply {
        addComponent(heading("Trezor Password Manager (tpm2)"))
        addComponent(Label(
            "Passwords, cards, seeds and files, encrypted with your Trezor: the vault\n" +
                "opens only with it, and revealing a protected item asks it again.",
        ))
        addComponent(EmptySpace())
        addComponent(hint("Free software: GNU General Public License, version 2 or later."))
    }
    TextDialog("About", body).showDialog(gui)
}

/** Help for the list: the keys and how searching works. Fits 80×24. */
internal fun showHelp(gui: WindowBasedTextGUI) {
    fun keys(vararg rows: Pair<String, String>) = Panel(GridLayout(2).setHorizontalSpacing(2).setVerticalSpacing(0)).apply {
        for ((key, what) in rows) {
            addComponent(Label(key).setForegroundColor(Colors.heading).addStyle(SGR.BOLD))
            addComponent(Label(what))
        }
    }
    val body = Panel(LinearLayout(Direction.VERTICAL)).apply {
        addComponent(heading("Items: passwords, cards, seeds, files"))
        addComponent(keys(
            "Enter, F2" to "reveal (confirm, if protected: ✓ in P); a file: export it",
            "F3" to "copy the password or card number; cleared after ${Clipboard.CLEAR_AFTER_SECONDS} s",
            "F4" to "edit (a password's form: F4 reveals it)",
            "F6" to "show one type: all, passwords, cards… (or click one, under Search)",
            "F7, Ins" to "new: the New menu (password, card, seed, file)",
            "F8, Del" to "delete",
            "F9" to "this computer's settings (more in Tools; the vault's in Vault)",
            "F10, ^Q" to "quit",
            "/, Esc" to "search (or just type in the list); clear it",
            "Alt+V N I W T H" to "the menus: Vault, New, Item, View, Tools, Help (or a click)",
        ))
        addComponent(hint("Vault list: ● a connected Trezor is known to open it."))
        addComponent(EmptySpace())
        addComponent(heading("Search"))
        addComponent(Label(
            "Every word must match a whole word in the title, username, URL, notes\n" +
                "or a card's or seed's details, ignoring case. Fields: title:, user:,\n" +
                "url:, note:, type:card (password, seed, file); unused:100 (days).",
        ))
        addComponent(Label("  github pavel  user:pavel  note:\"work account\"  type:card  unused:100").setForegroundColor(Colors.url))
    }
    TextDialog("Help", body).showDialog(gui)
}

/** Asks before deleting [entry] with its history. */
internal fun confirmDeleteEntry(gui: WindowBasedTextGUI, entry: Entry): Boolean {
    val who = if (entry.username.isEmpty()) "" else " (${entry.username})"
    return confirmDelete(gui, "Delete", "Delete “${entry.title}”$who?\nThis cannot be undone.")
}

internal fun confirm(gui: WindowBasedTextGUI, title: String, text: String): Boolean =
    ConfirmDialog(title, text).showDialog(gui) == true

/** Asks before deleting something for good: in red, F8 [action] (or y) says yes. */
internal fun confirmDelete(gui: WindowBasedTextGUI, title: String, text: String, action: String = "Delete"): Boolean =
    ConfirmDialog(title, text, danger = true, yes = action).showDialog(gui) == true

/** The user stopped a long operation (F10 / Esc while it ran). */
internal class OperationCancelledException : Exception("Cancelled")

/** Shows [e] in a dialog; not when the user cancelled (they know). */
internal fun showError(gui: WindowBasedTextGUI, e: Throwable) {
    if (e is tpm2.trezor.TrezorCancelledException || e is OperationCancelledException) {
        tpm2.cli.appLog.info { "cancelled by the user" }
        return
    }
    tpm2.cli.appLog.warn(e) { "error shown: ${e.message ?: e.javaClass.simpleName}" }
    val text = when (e) {
        is tpm2.trezor.TrezorException, is tpm2.vault.VaultException, is IllegalArgumentException ->
            e.message ?: e.toString()
        else -> e.message ?: e.toString()
    }
    TextDialog("Error", Label(wrap(text, 60)).addStyle(SGR.BOLD)).showDialog(gui)
}

internal fun formatDate(millis: Long): String =
    DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(millis))

internal fun formatTime(millis: Long): String =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(millis))

private fun wrap(text: String, width: Int): String = text.lines().joinToString("\n") { line ->
    val out = StringBuilder()
    var length = 0
    for (word in line.split(' ')) {
        if (length > 0 && length + 1 + word.length > width) {
            out.append('\n')
            length = 0
        } else if (length > 0) {
            out.append(' ')
            length++
        }
        out.append(word)
        length += word.length
    }
    out
}
