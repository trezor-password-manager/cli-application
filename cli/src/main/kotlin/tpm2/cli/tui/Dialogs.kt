package tpm2.cli.tui

import com.googlecode.lanterna.SGR
import com.googlecode.lanterna.TerminalSize
import com.googlecode.lanterna.TextColor
import com.googlecode.lanterna.gui2.*
import com.googlecode.lanterna.gui2.dialogs.DialogWindow
import com.googlecode.lanterna.input.KeyStroke
import com.googlecode.lanterna.input.KeyType
import com.satoshilabs.trezor.lib.protobuf.PinMatrixRequest
import tpm2.vault.DeviceHint
import tpm2.vault.Entry
import tpm2.vault.FileEntry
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
    private val keyBar = KeyBar()

    /** What Enter does, if anything (fields that take Enter themselves, like multi-line ones, don't count). */
    protected var defaultAction: (() -> Unit)? = null

    /** Width as a share of the screen; 0 for "as small as the content allows". */
    protected open val widthPercent = 70

    /** Whether cancelling asks before discarding what was changed in the fields. */
    protected open val confirmDiscard = false

    /** The fields' values when the dialog opened (or when [rebase] set them). */
    private val baseline = mutableMapOf<Component, Any?>()

    init {
        setHints(listOf(Window.Hint.MODAL, Window.Hint.CENTERED))
    }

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

    private fun changed(): Boolean = fields(component).any { it in baseline && baseline[it] != valueOf(it) } ||
        fields(component).any { it !in baseline && valueOf(it).let { v -> v != "" && v != null } }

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
            key.keyType == KeyType.Enter && action != null && !focusedMultiLine -> action()
            else -> return super.handleInput(key)
        }
        return true
    }

    override fun showDialog(textGUI: WindowBasedTextGUI): T? {
        result = null
        theme = textGUI.theme // needed to measure the content before the window is shown
        fit(textGUI.screen.terminalSize)
        baseline.clear()
        fields(component).forEach { baseline[it] = valueOf(it) }
        super.showDialog(textGUI)
        return result
    }

    private companion object {
        const val MIN_WIDTH = 56
        const val MAX_WIDTH = 120
    }
}

/** A grid of "name  value/field" rows; the second column takes the rest of the width. */
private class Form : Panel(GridLayout(2).setHorizontalSpacing(2).setVerticalSpacing(0)) {
    fun row(name: String, color: TextColor?, component: Component) {
        addComponent(if (color == null) Label(name) else fieldName(name, color))
        addComponent(component, GRID_FILL)
    }

    /** A row with only the second column, for hints and options. */
    fun note(component: Component) = row("", null, component)
}

private fun field(text: String = "", rows: Int = 1): EditField =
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

/** What the add/edit form returns. `null` password or secret note means "keep the current one". */
internal data class EntryForm(
    val title: String,
    val username: String,
    val url: String,
    val publicNote: String,
    val password: String?,
    val secretNote: String?,
)

/**
 * Add/edit form. In privacy mode the password is masked and typed twice; otherwise it's typed once in
 * plain sight.
 *
 * When editing, the password and secret note stay closed, each with a button to change it (or add a
 * note if [hasNote] is false). [reveal] (one confirmation on the Trezor) opens both with the current
 * values filled in; it returns `null` if revealing failed (it reports the error).
 */
internal class EntryDialog(
    existing: Entry?,
    settings: Settings,
    reveal: (() -> Revealed?)? = null,
    hasNote: Boolean = false,
) : ResultDialog<EntryForm>(if (existing == null) "New entry" else "Edit entry") {
    override val confirmDiscard = true

    private var revealed: Secret? = null

    init {
        val privacy = settings.privacyMode
        val title = field(existing?.title ?: "")
        val username = field(existing?.username ?: "")
        val url = field(existing?.url ?: "")
        val publicNote = field(existing?.publicNote ?: "", rows = 3)
        val password = field().apply { if (privacy) setMask('*'); secret = true }
        val repeat = field().apply { setMask('*'); secret = true }
        val generated = hint("")
        val secretNote = field(rows = 4).apply { secret = true }
        val noteHint = hint("")
        val error = ErrorLabel()

        // Editing: the password and the secret note open only on request.
        var passwordOpen = existing == null
        var noteOpen = existing == null
        val form = Form()
        lateinit var keys: () -> Array<Key>
        lateinit var openPassword: () -> Unit
        lateinit var openNote: () -> Unit

        fun closed(text: String, button: String, open: () -> Unit) = Panel(LinearLayout(Direction.HORIZONTAL)).apply {
            addComponent(hint(text))
            addComponent(Button(button, open))
        }
        fun buildForm() = form.apply {
            removeAllComponents()
            row("Title", Colors.title, title)
            row("Username", Colors.username, username)
            row("URL", Colors.url, url)
            note(EmptySpace())
            row("Public note", Colors.note, publicNote)
            note(EmptySpace())
            if (passwordOpen) {
                row("Password", Colors.secret, password)
                if (privacy) row("Repeat", Colors.secret, repeat)
                note(generated)
            } else {
                row("Password", Colors.secret, closed("saved", "Change") { openPassword() })
            }
            if (noteOpen) {
                row("Secret note", Colors.secret, secretNote)
                if (existing != null) note(noteHint)
            } else if (hasNote) {
                row("Secret note", Colors.secret, closed("saved", "Change") { openNote() })
            } else {
                row("Secret note", Colors.secret, closed("none", "Add") { openNote() })
            }
        }
        /** Rebuilds the form after a row opened; focuses [focus]. */
        fun reopen(focus: Interactable) {
            buildForm()
            refit()
            focus.takeFocus()
            setKeys(*keys())
        }
        openPassword = {
            if (!passwordOpen) {
                passwordOpen = true
                generated.text = "Leave empty to keep the current password."
                reopen(password)
            }
        }
        openNote = {
            if (!noteOpen) {
                noteOpen = true
                noteHint.text = if (hasNote) "Leave empty to keep the current note." else ""
                reopen(secretNote)
            }
        }
        buildForm()

        val save = {
            error.text = when {
                title.text.isBlank() -> "The title must not be empty."
                existing == null && password.text.isEmpty() -> "Enter a password."
                privacy && passwordOpen && password.text != repeat.text -> "The passwords don't match."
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
                generated.text = if (privacy) "Generated ${value.length} characters." else ""
            } catch (e: IllegalArgumentException) {
                generated.text = "${e.message} Fix it in the settings (F9)."
            }
        }
        fun setMasked(masked: Boolean) {
            password.setMask(if (masked) '*' else null)
            repeat.setMask(if (masked) '*' else null)
        }

        val revealKey = {
            when {
                reveal == null -> null
                revealed == null -> Key(KeyType.F4, "Reveal") {
                    val secret = reveal()?.latest?.secret
                    if (secret != null) {
                        revealed = secret
                        passwordOpen = true
                        noteOpen = true
                        password.text = secret.password
                        repeat.text = secret.password
                        secretNote.text = secret.note
                        rebase(password, repeat, secretNote) // revealed, not changed
                        setMasked(false)
                        generated.text = "Current password and secret note revealed."
                        noteHint.text = ""
                        reopen(password)
                    }
                }
                // Revealed: in privacy mode F4 hides and shows the password again.
                privacy -> Key(KeyType.F4, if (password.mask == null) "Hide" else "Show") {
                    setMasked(password.mask == null)
                    setKeys(*keys())
                }
                else -> null
            }
        }
        keys = {
            listOfNotNull(
                Key(KeyType.F2, "Save", save),
                Key(KeyType.F3, "Generate", generate),
                revealKey(),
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
    }
}

/**
 * Shows a revealed entry, latest version first; F7/F8 (or PgUp/PgDn) page through older versions.
 * In privacy mode the password stays masked until F2.
 */
internal class RevealDialog(revealed: Revealed, clipboard: Clipboard, settings: Settings) :
    ResultDialog<Unit>(revealed.latest.title) {
    private val versions = revealed.versions
    private var index = versions.lastIndex
    private var hidden = settings.privacyMode
    private val header = Label("").setForegroundColor(Colors.heading).addStyle(SGR.BOLD)
    private val changes = hint("")
    private val title = Label("").setForegroundColor(Colors.title)
    private val username = Label("").setForegroundColor(Colors.username)
    private val url = Label("").setForegroundColor(Colors.url)
    private val publicNote = Label("").setForegroundColor(Colors.note)
    private val password = Label("").setForegroundColor(Colors.secret).addStyle(SGR.BOLD)
    private val secretNote = field(
        rows = versions.maxOf { it.secret.note.lines().size }.coerceIn(2, 8),
    ).apply { secret = true }.setReadOnly(true)
    private val status = hint("")

    init {
        val form = Form().apply {
            row("Title", Colors.title, title)
            row("Username", Colors.username, username)
            row("URL", Colors.url, url)
            if (versions.any { it.publicNote.isNotEmpty() }) row("Public note", Colors.note, publicNote)
            note(EmptySpace())
            row("Password", Colors.secret, password)
            note(EmptySpace())
            if (versions.any { it.secret.note.isNotEmpty() }) row("Secret note", Colors.secret, secretNote)
        }
        layout(
            Panel(LinearLayout(Direction.VERTICAL)).apply {
                addComponent(header)
                addComponent(changes)
                addComponent(EmptySpace())
                addComponent(form, FILL)
                addComponent(status)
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
                Key(KeyType.F3, "Copy password") { status.text = clipboard.copySecret(current().secret.password) },
                Key(KeyType.F6, "Copy user") { status.text = clipboard.copy(current().username) },
                if (versions.size > 1) Key(KeyType.F7, "Older") { page(-1) } else null,
                if (versions.size > 1) Key(KeyType.F8, "Newer") { page(+1) } else null,
                cancelKey("Close"),
            ).toTypedArray()
        }
        setKeys(*keys())
        defaultAction = { close() }
        show()
    }

    override fun handleInput(key: KeyStroke): Boolean = when (key.keyType) {
        KeyType.PageUp -> true.also { page(-1) }
        KeyType.PageDown -> true.also { page(+1) }
        else -> super.handleInput(key)
    }

    private fun page(step: Int) {
        val next = (index + step).coerceIn(0, versions.lastIndex)
        if (next == index) return
        index = next
        status.text = ""
        show()
    }

    private fun show() {
        val v = versions[index]
        header.text = buildString {
            append("Version ${index + 1} of ${versions.size}")
            if (index == versions.lastIndex) append(" (latest)")
            append(" · ${formatTime(v.modified)}")
        }
        val previous = versions.getOrNull(index - 1)
        changes.text = when {
            previous == null -> if (versions.size > 1) "First version. F8 newer." else ""
            else -> "Changed: " + listOfNotNull(
                "title".takeIf { v.title != previous.title },
                "username".takeIf { v.username != previous.username },
                "URL".takeIf { v.url != previous.url },
                "public note".takeIf { v.publicNote != previous.publicNote },
                "password".takeIf { v.secret.password != previous.secret.password },
                "secret note".takeIf { v.secret.note != previous.secret.note },
            ).joinToString(", ").ifEmpty { "nothing" }
        }
        title.text = v.title
        username.text = v.username
        url.text = v.url
        publicNote.text = v.publicNote.lines().joinToString(" ")
        password.text = if (hidden) "•".repeat(12) else v.secret.password
        secretNote.text = v.secret.note
    }
}

/** Renames an encrypted file or changes its note; returns the new name and note. */
internal class FileDialog(file: FileEntry) : ResultDialog<Pair<String, String>>("Edit file") {
    override val confirmDiscard = true

    init {
        val name = field(file.name)
        val note = field(file.publicNote, rows = 3)
        val error = ErrorLabel()
        val save = {
            if (name.text.isBlank()) error.text = "The name must not be empty." else finish(name.text.trim() to note.text.trim())
        }
        layout(
            Panel(LinearLayout(Direction.VERTICAL)).apply {
                addComponent(Form().apply {
                    row("Name", Colors.title, name)
                    note(Label(""))
                    row("Note", Colors.note, note)
                    note(hint("Not secret: readable when the vault is open; searchable."))
                    note(hint("Renaming asks the Trezor once: it shows the name when decrypting."))
                }, FILL)
                addComponent(error)
            },
            Key(KeyType.F2, "Save", save),
            cancelKey(),
        )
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
internal data class SettingsResult(val settings: Settings, val vaultLabel: String?)

/**
 * The settings of this computer and, if a vault is open ([vaultLabel] not `null`), its name and the
 * Trezors known to open it.
 */
internal class SettingsDialog(current: Settings, vaultLabel: String?, devices: List<DeviceHint>) :
    ResultDialog<SettingsResult>("Settings") {
    override val confirmDiscard = true

    override val widthPercent = 60

    init {
        val label = vaultLabel?.let { field(it) }
        val g = current.generator
        val privacy = CheckBox("Privacy mode").setChecked(current.privacyMode)
        val length = EditField(TerminalSize(5, 1), g.length.toString()).setValidationPattern(Regex("[0-9]{0,3}").toPattern())
        val lowercase = CheckBox("Lowercase letters  a-z").setChecked(g.lowercase)
        val uppercase = CheckBox("Uppercase letters  A-Z").setChecked(g.uppercase)
        val digits = CheckBox("Digits             0-9").setChecked(g.digits)
        val symbols = CheckBox("Symbols            ${GeneratorSettings.SYMBOLS}").setChecked(g.symbols)
        val avoidAmbiguous = CheckBox("Avoid look-alikes  ${GeneratorSettings.AMBIGUOUS.toList().joinToString(" ")}")
            .setChecked(g.avoidAmbiguous)
        val error = ErrorLabel()

        val save = {
            val generator = GeneratorSettings(
                length = length.text.toIntOrNull() ?: 0,
                lowercase = lowercase.isChecked,
                uppercase = uppercase.isChecked,
                digits = digits.isChecked,
                symbols = symbols.isChecked,
                avoidAmbiguous = avoidAmbiguous.isChecked,
            )
            try {
                generator.validate()
                finish(SettingsResult(Settings(privacyMode = privacy.isChecked, generator = generator), label?.text?.trim()))
            } catch (e: IllegalArgumentException) {
                error.text = e.message ?: "Invalid settings"
            }
        }
        layout(
            Panel(LinearLayout(Direction.VERTICAL)).apply {
                if (label != null) {
                    addComponent(heading("Vault"))
                    addComponent(Form().apply {
                        row("Name", Colors.title, label)
                        note(hint("Shown in the vault list; not secret."))
                        row("Trezors", null, Label(devices.joinToString("\n") { Vault.describe(it) }.ifEmpty { "-" }))
                        note(hint("Every Trezor with the same seed (and passphrase) opens it."))
                    }, FILL)
                    addComponent(EmptySpace())
                }
                addComponent(heading("Privacy"))
                addComponent(privacy)
                addComponent(hint("On: passwords are masked, typed twice and shown only on request.\nOff: typed once and shown right away."))
                addComponent(EmptySpace())
                addComponent(heading("Password generator"))
                addComponent(Panel(LinearLayout(Direction.HORIZONTAL)).apply {
                    addComponent(Label("Length"))
                    addComponent(length)
                    addComponent(hint("${GeneratorSettings.MIN_LENGTH}–${GeneratorSettings.MAX_LENGTH}"))
                })
                listOf(lowercase, uppercase, digits, symbols, avoidAmbiguous).forEach(::addComponent)
                addComponent(error)
            },
            Key(KeyType.F2, "Save", save),
            cancelKey(),
        )
    }
}

/** What [NewVaultDialog] returns: the name and the ID of the Trezor to use (`null`: the only or current one). */
internal data class NewVaultForm(val label: String, val trezor: String?)

/** Asks for a new vault's name and, with several Trezors connected, which one it belongs to. */
internal class NewVaultDialog(folder: java.nio.file.Path, trezors: List<DeviceHint>) : ResultDialog<NewVaultForm>("New vault") {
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
private class TextDialog(title: String, body: Component) : ResultDialog<Unit>(title) {
    override val widthPercent = 0

    init {
        layout(body, cancelKey("Close"))
        defaultAction = { close() }
    }
}

private class ConfirmDialog(title: String, text: String) : ResultDialog<Boolean>(title) {
    override val widthPercent = 0

    init {
        layout(Label(text), Key(KeyType.F2, "Yes") { finish(true) }, cancelKey("No"))
        defaultAction = { finish(true) }
    }

    override fun handleInput(key: KeyStroke): Boolean = when (key.character?.lowercaseChar()) {
        'y' -> true.also { finish(true) }
        'n' -> true.also { close() }
        else -> super.handleInput(key)
    }
}

/** Help for the current list: its own keys, the shared ones and how searching works. Fits 80×24. */
internal fun showHelp(gui: WindowBasedTextGUI, files: Boolean) {
    fun keys(vararg rows: Pair<String, String>) = Panel(GridLayout(2).setHorizontalSpacing(2).setVerticalSpacing(0)).apply {
        for ((key, what) in rows) {
            addComponent(Label(key).setForegroundColor(Colors.heading).addStyle(SGR.BOLD))
            addComponent(Label(what))
        }
    }
    val own = if (files) {
        arrayOf(
            "Enter, F2" to "export: decrypt to a chosen place (confirm on the Trezor)",
            "F4" to "rename the file or change its note",
            "F6" to "switch to passwords",
            "F7, Ins" to "encrypt a file into the vault folder",
            "F8, Del" to "delete the encrypted file",
        )
    } else {
        arrayOf(
            "Enter, F2" to "reveal the entry and its history (confirm on the Trezor)",
            "F3" to "copy the password; cleared after ${Clipboard.CLEAR_AFTER_SECONDS} s",
            "F4" to "edit the entry (in the form, F4 reveals the password)",
            "F5" to "import from Bitwarden",
            "F6" to "switch to encrypted files",
            "F7, Ins" to "new entry",
            "F8, Del" to "delete the entry",
        )
    }
    val body = Panel(LinearLayout(Direction.VERTICAL)).apply {
        addComponent(heading(if (files) "Encrypted files" else "Passwords"))
        addComponent(keys(
            *own,
            "F9" to "settings: vault name, privacy mode, password generator",
            "F10, ^Q" to "quit",
            "/, Esc" to "search (or just type in the list); clear it",
            "Alt+F" to "choose the folder (recent ones or another)",
            "Alt+V" to "choose a vault in the folder, or create one",
        ))
        addComponent(hint("Vault list: green ● a connected Trezor opens it, red: its Trezor isn't connected."))
        addComponent(EmptySpace())
        addComponent(heading("Search"))
        addComponent(Label(
            if (files) {
                "Every word must match a whole word in the file name or note,\nignoring case. Limit a word with title: (the name) or note:."
            } else {
                "Every word must match a whole word in the title, username, URL\nor public note, ignoring case. Limit a word to one field with\ntitle:, user:, url: or note:."
            },
        ))
        addComponent(Label(
            if (files) "    passport scan   title:passport   note:\"tax 2026\""
            else "    github pavel   user:pavel url:github   note:\"work account\"",
        ).setForegroundColor(Colors.url))
    }
    TextDialog("Help", body).showDialog(gui)
}

internal fun confirm(gui: WindowBasedTextGUI, title: String, text: String): Boolean =
    ConfirmDialog(title, text).showDialog(gui) == true

/** The user stopped a long operation (F10 / Esc while it ran). */
internal class OperationCancelledException : Exception("Cancelled")

/** Shows [e] in a dialog; not when the user cancelled (they know). */
internal fun showError(gui: WindowBasedTextGUI, e: Throwable) {
    if (e is tpm2.trezor.TrezorCancelledException || e is OperationCancelledException) return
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
